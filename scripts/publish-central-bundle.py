#!/usr/bin/env python3
"""Build a Maven Central deployment bundle from a staged repository and upload it.

Central Publisher API reference: https://central.sonatype.org/publish/publish-portal-api
Credentials are read from ODAI_CENTRAL_USERNAME / ODAI_CENTRAL_PASSWORD (Portal User Token)
and never printed or written to disk.
"""

import argparse
import base64
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
from central_artifact_check import validate_staging  # noqa: E402
from central_pom_check import validate_pom  # noqa: E402
from checked_inputs import (  # noqa: E402
    CENTRAL_HOSTS,
    MAX_API_RESPONSE_BYTES,
    InputTooLarge,
    UnsafeRedirectError,
    https_opener,
    open_checked,
    parse_xml_file,
    read_bounded,
    strict_https_url,
)

API_BASE = "https://central.sonatype.com/api/v1/publisher"
CENTRAL_OPENER = https_opener(CENTRAL_HOSTS, allow_redirects=False)
EXPECTED_GROUP = "io.github.amatsuzero"
PUBLISHING_TYPES = ("USER_MANAGED", "AUTOMATIC")
STATUS_RETRIES = 3
ERROR_SUMMARY_LIMIT = 500


class PublishError(RuntimeError):
    pass


def is_excluded(name: str) -> bool:
    if any(
        part.startswith(".") or part.startswith("maven-metadata") or
        part.startswith("staging-manifest") or part.startswith("_remote.repositories") or
        part.endswith(".locks")
        for part in name.split("/")
    ):
        return True
    if name.endswith(".asc.md5") or name.endswith(".asc.sha1"):
        return True
    if name.endswith(".asc.sha256") or name.endswith(".asc.sha512"):
        return True
    return False


def collect_files(staging: Path) -> list[Path]:
    return sorted(
        (
            path
            for path in staging.rglob("*")
            if path.is_file() and not is_excluded(path.relative_to(staging).as_posix())
        ),
        key=lambda path: path.relative_to(staging).as_posix(),
    )


def write_bundle(staging: Path, bundle_out: Path) -> int:
    if bundle_out.resolve().is_relative_to(staging.resolve()):
        raise PublishError(f"--bundle-out must be outside the staging directory: {bundle_out}")
    bundle_out.parent.mkdir(parents=True, exist_ok=True)
    files = collect_files(staging)
    if not files:
        raise PublishError(f"no deployable files found in {staging}")
    with zipfile.ZipFile(bundle_out, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for path in files:
            archive.write(path, path.relative_to(staging).as_posix())
    return len(files)


def check_staging(staging: Path, expected_group: str = EXPECTED_GROUP) -> list[str]:
    failures, _, _ = validate_staging(staging, require_signature=True)
    for file in sorted(staging.rglob("*.pom")):
        failures.extend(f"{file.relative_to(staging)}: {item}" for item in validate_pom(file))
        try:
            root = parse_xml_file(file)
        except ET.ParseError:
            continue
        group = (root.findtext("{*}groupId") or "").strip()
        version = (root.findtext("{*}version") or "").strip()
        if group != expected_group:
            failures.append(f"{file.relative_to(staging)}: unexpected groupId {group!r}, expected {expected_group!r}")
        if version != staging.name:
            failures.append(f"{file.relative_to(staging)}: POM version {version!r} != staging directory {staging.name!r}")
        if version.endswith("-SNAPSHOT"):
            failures.append(f"{file.relative_to(staging)}: SNAPSHOT version cannot be published")
    return failures


def bearer_token(username: str, password: str) -> str:
    raw = f"{username}:{password}".encode("utf-8")
    return base64.b64encode(raw).decode("ascii")


def multipart_body(bundle: Path, boundary: str) -> bytes:
    prefix = (
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="bundle"; filename="{bundle.name}"\r\n'
        "Content-Type: application/octet-stream\r\n\r\n"
    ).encode("utf-8")
    return prefix + bundle.read_bytes() + f"\r\n--{boundary}--\r\n".encode("utf-8")


def summarize_error(body: bytes, status: int) -> str:
    try:
        data = json.loads(body.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return "no JSON error details" if status == 401 else "no JSON error details"
    details = data.get("errors") or data.get("message") or data if isinstance(data, dict) else data
    return json.dumps(details, ensure_ascii=False, sort_keys=True)[:ERROR_SUMMARY_LIMIT]


def api_request(endpoint: str, token: str, body: bytes | None = None, content_type: str | None = None) -> bytes:
    url = strict_https_url(API_BASE + endpoint, CENTRAL_HOSTS)
    headers = {"Authorization": f"Bearer {token}"}
    if content_type:
        headers["Content-Type"] = content_type
    if body is not None:
        headers["Content-Length"] = str(len(body))
    request = urllib.request.Request(
        url,
        data=body,
        headers=headers,
        method="POST",
    )
    try:
        with open_checked(CENTRAL_OPENER, url, CENTRAL_HOSTS, timeout=180, request=request) as response:
            return read_bounded(response, MAX_API_RESPONSE_BYTES)
    except UnsafeRedirectError as error:
        raise PublishError(f"Central API refused redirect: {error}") from None
    except urllib.error.HTTPError as error:
        try:
            detail = summarize_error(read_bounded(error, MAX_API_RESPONSE_BYTES), error.code)
        except InputTooLarge:
            detail = "error response exceeds size limit"
        finally:
            error.close()
        hint = " (check ODAI_CENTRAL_USERNAME / ODAI_CENTRAL_PASSWORD)" if error.code == 401 else ""
        raise PublishError(f"Central API HTTP {error.code}{hint}: {detail}") from None
    except InputTooLarge as error:
        raise PublishError(f"Central API response too large: {error}") from None
    except (urllib.error.URLError, TimeoutError) as error:
        raise PublishError(f"Central API connection failed: {type(error).__name__}") from None


def parse_deployment_id(raw: bytes) -> str:
    value = raw.decode("utf-8").strip().strip('"').strip("'").strip()
    try:
        return str(uuid.UUID(value))
    except ValueError:
        raise PublishError(f"Central API returned an invalid deployment ID: {value[:80]!r}") from None


def upload_bundle(bundle: Path, token: str, publishing_type: str, name: str | None) -> str:
    query = {"publishingType": publishing_type}
    if name:
        query["name"] = name
    boundary = "odai-" + uuid.uuid4().hex
    body = multipart_body(bundle, boundary)
    content_type = f"multipart/form-data; boundary={boundary}"
    raw = api_request("/upload?" + urllib.parse.urlencode(query), token, body, content_type)
    return parse_deployment_id(raw)


def deployment_status(deployment_id: str, token: str) -> dict:
    raw = api_request("/status?" + urllib.parse.urlencode({"id": deployment_id}), token)
    try:
        result = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        raise PublishError("Central API returned invalid status JSON") from None
    if not isinstance(result, dict) or result.get("deploymentId") != deployment_id:
        raise PublishError("Central API returned an unexpected deployment ID")
    return result


def save_deployment(record_path: Path, deployment_id: str, publishing_type: str) -> None:
    record_path.parent.mkdir(parents=True, exist_ok=True)
    record_path.write_text(
        json.dumps({"deploymentId": deployment_id, "publishingType": publishing_type}, indent=2) + "\n",
        encoding="utf-8",
    )


def status_with_retry(deployment_id: str, token: str, retries: int = STATUS_RETRIES) -> dict:
    # Only status polling is retried; upload is never auto-retried to avoid duplicate deployments.
    for attempt in range(retries + 1):
        try:
            return deployment_status(deployment_id, token)
        except PublishError as error:
            if "connection failed" not in str(error) or attempt == retries:
                raise
            time.sleep(min(2 ** (attempt + 1), 8))
    raise PublishError("Central API status polling failed") from None


def poll_deployment(deployment_id: str, token: str, publishing_type: str, interval: int, timeout: int) -> int:
    deadline = time.monotonic() + timeout
    last_state = None
    while time.monotonic() < deadline:
        result = status_with_retry(deployment_id, token)
        state = result.get("deploymentState")
        if state != last_state:
            print(f"Central deployment {deployment_id}: {state}", flush=True)
            last_state = state
        if state == "FAILED":
            errors = json.dumps(result.get("errors", {}), ensure_ascii=False, sort_keys=True)
            raise PublishError(f"Central validation failed: {errors[:ERROR_SUMMARY_LIMIT]}")
        if state == "PUBLISHED" or (publishing_type == "USER_MANAGED" and state == "VALIDATED"):
            if state == "VALIDATED":
                print("VALIDATED: open https://central.sonatype.com/ to publish the deployment manually.", flush=True)
            return 0
        time.sleep(interval)
    raise PublishError(f"Central deployment {deployment_id} did not finish within {timeout}s; check Portal before retrying")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("staging", type=Path, help="Staged Maven repository version directory")
    parser.add_argument("--bundle-out", type=Path, help="Output zip path (default build/central-bundle/<version>-bundle.zip)")
    parser.add_argument("--publishing-type", choices=PUBLISHING_TYPES, default="USER_MANAGED")
    parser.add_argument("--name", help="Optional deployment name shown in the Portal UI")
    parser.add_argument("--poll-interval", type=int, default=10)
    parser.add_argument("--poll-timeout", type=int, default=1800)
    parser.add_argument("--deployment-id", help="Poll an existing deployment instead of uploading")
    parser.add_argument("--dry-run", action="store_true", help="Validate and package only; do not upload")
    args = parser.parse_args(argv)

    staging = args.staging.resolve()
    if not staging.is_dir():
        raise PublishError(f"staging directory not found: {staging}")
    bundle_out = args.bundle_out or (ROOT / "build" / "central-bundle" / f"{staging.name}-bundle.zip")
    bundle_out = bundle_out.resolve()
    record_path = ROOT / "build" / "central-bundle" / f"{staging.name}-deployment.json"

    failures = check_staging(staging)
    if failures:
        for failure in failures:
            print(failure, file=sys.stderr)
        raise PublishError(f"staging validation failed: {len(failures)} problem(s)")

    count = write_bundle(staging, bundle_out)
    print(f"CENTRAL_BUNDLE_READY: {bundle_out} ({count} files)", flush=True)
    if args.dry_run:
        return 0

    username = os.environ.get("ODAI_CENTRAL_USERNAME", "")
    password = os.environ.get("ODAI_CENTRAL_PASSWORD", "")
    if not username or not password:
        raise PublishError("ODAI_CENTRAL_USERNAME and ODAI_CENTRAL_PASSWORD are required")
    token = bearer_token(username, password)

    if args.deployment_id:
        deployment_id = str(uuid.UUID(args.deployment_id))
    else:
        deployment_id = upload_bundle(bundle_out, token, args.publishing_type, args.name)
        print(f"CENTRAL_DEPLOYMENT_ID: {deployment_id}", flush=True)
    save_deployment(record_path, deployment_id, args.publishing_type)
    print(f"deployment record: {record_path}", flush=True)
    return poll_deployment(deployment_id, token, args.publishing_type, args.poll_interval, args.poll_timeout)


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except PublishError as error:
        print(f"CENTRAL_PUBLISH_FAILED: {error}", file=sys.stderr)
        raise SystemExit(1) from None
