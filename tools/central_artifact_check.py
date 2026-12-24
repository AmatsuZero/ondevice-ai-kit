#!/usr/bin/env python3
"""Validate Maven Central artifact completeness in a staged repository.

Central requires, for every non-pom coordinate:

* a main artifact (``.jar`` / ``.aar`` / ``.klib``)
* a matching ``-sources.jar``
* a matching ``-javadoc.jar``
* ``.md5`` and ``.sha1`` checksums for every deployed file
* a ``.asc`` signature for every deployed file (when signatures are required)

The checker reports file paths and reasons only; it never prints artifact contents.
"""

import argparse
import sys
from pathlib import Path

CHECKSUMS = (".md5", ".sha1")
ALL_CHECKSUM_SUFFIXES = (".md5", ".sha1", ".sha256", ".sha512")
SECONDARY_SUFFIXES = ("-sources.jar", "-javadoc.jar", "-metadata.jar")
MAIN_SUFFIXES = (".jar", ".aar", ".klib")


def is_checksum(name: str) -> bool:
    return name.endswith(ALL_CHECKSUM_SUFFIXES)


def is_signature(name: str) -> bool:
    return name.endswith(".asc")


def is_ignored_metadata(name: str) -> bool:
    return (
        name.startswith("maven-metadata")
        or name.startswith("_remote.repositories")
        or name == ".locks"
        or name.endswith(".locks")
    )


def deployed_files(coordinate: Path) -> list[Path]:
    return sorted(
        path
        for path in coordinate.iterdir()
        if path.is_file()
        and not is_checksum(path.name)
        and not is_signature(path.name)
        and not is_ignored_metadata(path.name)
    )


def is_main_artifact(path: Path) -> bool:
    name = path.name
    if not name.endswith(MAIN_SUFFIXES):
        return False
    return not any(secondary in name for secondary in SECONDARY_SUFFIXES)


def has_companion(coordinate: Path, path: Path, suffix: str) -> bool:
    stem = path.name[: -len(path.suffix)] if path.suffix else path.name
    return (coordinate / f"{stem}{suffix}").is_file()


def validate_coordinate(coordinate: Path, require_signature: bool) -> list[str]:
    failures: list[str] = []
    files = deployed_files(coordinate)
    poms = [path for path in files if path.name.endswith(".pom")]
    if not poms:
        return [f"{coordinate}: no .pom file"]

    for path in files:
        for checksum in CHECKSUMS:
            if not (coordinate / f"{path.name}{checksum}").is_file():
                failures.append(f"{path.name}: missing {checksum} checksum")
        if require_signature and not (coordinate / f"{path.name}.asc").is_file():
            failures.append(f"{path.name}: missing .asc signature")

    for pom in poms:
        name = pom.name
        if name.endswith(".pom"):
            stem = name[: -len(".pom")]
        else:
            continue
        main_artifacts = [
            path
            for path in files
            if is_main_artifact(path) and path.name.startswith(stem)
        ]
        if not main_artifacts:
            failures.append(f"{name}: no main artifact for this coordinate")
        for suffix in ("-sources.jar", "-javadoc.jar"):
            if not (coordinate / f"{stem}{suffix}").is_file():
                failures.append(f"{name}: missing {suffix}")
    return failures


def iter_coordinates(staging: Path):
    for pom in sorted(staging.rglob("*.pom")):
        yield pom.parent


def validate_staging(staging: Path, require_signature: bool) -> tuple[list[str], int, int]:
    failures: list[str] = []
    coordinates = list(dict.fromkeys(iter_coordinates(staging)))
    total_files = 0
    for coordinate in coordinates:
        failures.extend(validate_coordinate(coordinate, require_signature))
        total_files += sum(1 for path in coordinate.iterdir() if path.is_file())
    return failures, len(coordinates), total_files


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("staging", type=Path, help="Staged Maven repository root")
    parser.add_argument(
        "--require-signature",
        action="store_true",
        help="Also require a .asc signature for every deployed file",
    )
    args = parser.parse_args()
    staging = args.staging.resolve()
    if not staging.is_dir():
        print(f"CENTRAL_ARTIFACT_CHECK_FAILED: not a directory: {staging}", file=sys.stderr)
        return 1

    failures, coordinates, total_files = validate_staging(staging, args.require_signature)
    if coordinates == 0:
        failures.append("no staged POM files found")
    for failure in failures:
        print(failure, file=sys.stderr)
    if failures:
        print(
            f"CENTRAL_ARTIFACT_CHECK_FAILED: {len(failures)} problem(s) across {coordinates} coordinates",
            file=sys.stderr,
        )
        return 1
    mode = "signed" if args.require_signature else "unsigned"
    print(
        f"CENTRAL_ARTIFACT_OK: {coordinates} coordinates, {total_files} files ({mode} mode)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
