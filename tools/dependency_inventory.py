#!/usr/bin/env python3
"""Export CycloneDX 1.5 reports and a GitHub Dependency Submission snapshot v0.

Reads the graph emitted by gradle/dependency-inventory.init.gradle and
native/apple-mlx/Package.resolved. Writes local files only; no API writes.
"""
import argparse
from datetime import datetime, timezone
import json
import re
import sys
import uuid
from pathlib import Path
from urllib.parse import quote, unquote, urlsplit

DETECTOR = "odai-dependency-inventory"
TOOL_VERSION = "1.0.0"
INTERNAL_MARKERS = ("/private/", "file://", "mavenLocal")


def purl_quote(value):
    return quote(value, safe="-._~")


def parse_purl(purl):
    body = purl.split("#", 1)[0].split("?", 1)[0]
    if not body.startswith("pkg:"):
        return None
    ptype, _, rest = body[4:].partition("/")
    if "/" in rest:
        namespace, name = rest.rsplit("/", 1)
    else:
        namespace, name = "", rest
    version = ""
    if "@" in name:
        name, version = name.rsplit("@", 1)
    namespace = "/".join(unquote(s) for s in namespace.split("/")) if namespace else ""
    return ptype, namespace, unquote(name), unquote(version)


def relative_path(value, label):
    text = str(value).replace("\\", "/")
    if not text or text.startswith("/") or ".." in Path(text).parts or any(m in text for m in INTERNAL_MARKERS):
        raise ValueError("invalid or internal %s: %s" % (label, text))
    return text


def safe_filename(key):
    return re.sub(r"[^A-Za-z0-9._-]+", "_", key).strip("_") + ".json"


def swift_purl(pin):
    if pin.get("kind") != "remoteSourceControl":
        return None
    parsed = urlsplit(pin.get("location", ""))
    if parsed.scheme != "https" or parsed.netloc.lower() != "github.com":
        return None
    parts = [p for p in parsed.path.split("/") if p]
    if len(parts) != 2:
        return None
    owner = parts[0]
    repo = parts[1][:-4] if parts[1].endswith(".git") else parts[1]
    state = pin.get("state") or {}
    version = state.get("version") or state.get("revision")
    if not version:
        return None
    return "pkg:swift/github.com/" + purl_quote(owner) + "/" + purl_quote(repo) + "@" + purl_quote(version)


def load_swift(path):
    data = json.loads(path.read_text(encoding="utf-8"))
    entries, skipped = {}, []
    for pin in data.get("pins", []):
        purl = swift_purl(pin)
        if purl is None:
            skipped.append({"identity": pin.get("identity"), "reason": "unsupported location or missing version/revision"})
        else:
            entries[purl] = {"direct": None, "immediateDependencies": []}
    return entries, skipped


def cdx_report(key, source_file, input_file, packages, manager, *, edges=True):
    components, dependencies = [], []
    for purl in sorted(packages):
        parsed = parse_purl(purl)
        if parsed is None:
            continue
        ptype, namespace, name, version = parsed
        info = packages[purl]
        component = {"type": "library", "bom-ref": purl, "purl": purl, "name": name, "version": version}
        if namespace:
            component["group"] = namespace
        components.append(component)
        if edges:
            dependencies.append({"ref": purl, "dependsOn": info["immediateDependencies"]})
    metadata = {
        "tools": [{"name": DETECTOR, "version": TOOL_VERSION}],
        "component": {"type": "application", "name": key, "bom-ref": "urn:odai:inventory:" + uuid.uuid5(uuid.NAMESPACE_URL, key).hex},
        "properties": [
            {"name": "gitlab:meta:schema_version", "value": "1"},
            {"name": "gitlab:dependency_scanning:source_file:path", "value": source_file},
            {"name": "gitlab:dependency_scanning:input_file:path", "value": input_file},
            {"name": "gitlab:dependency_scanning:package_manager:name", "value": manager},
        ],
    }
    if edges:
        dependencies.insert(0, {"ref": metadata["component"]["bom-ref"],
                                "dependsOn": sorted(purl for purl, info in packages.items() if info["direct"])})
    report = {
        "bomFormat": "CycloneDX",
        "specVersion": "1.5",
        "serialNumber": "urn:uuid:" + str(uuid.uuid5(uuid.NAMESPACE_URL, "odai:" + key)),
        "version": 1,
        "metadata": metadata,
        "components": components,
    }
    if edges:
        report["dependencies"] = dependencies
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gradle-graph", required=True, help="JSON emitted by gradle/dependency-inventory.init.gradle")
    parser.add_argument("--swift-resolved", default="native/apple-mlx/Package.resolved")
    parser.add_argument("--output", required=True, help="Explicit output directory (local files only)")
    parser.add_argument("--format", choices=("all", "cyclonedx", "github"), default="all")
    parser.add_argument("--sha", help="Commit SHA for the GitHub snapshot")
    parser.add_argument("--ref", help="Ref for the GitHub snapshot")
    parser.add_argument("--job-id", default=DETECTOR)
    parser.add_argument("--job-correlator", help="Correlator for the GitHub snapshot job")
    args = parser.parse_args(argv)
    want_github = args.format in ("all", "github")
    if want_github and (not re.fullmatch(r"[0-9a-f]{40}|[0-9a-f]{64}", args.sha or "")
                        or not (args.ref or "").startswith("refs/")):
        parser.error("GitHub output requires --sha with the checkout SHA and --ref with a full refs/ name")

    graph_doc = json.loads(Path(args.gradle_graph).read_text(encoding="utf-8"))
    graphs = graph_doc["graphs"]
    if graph_doc["schemaVersion"] != 1 or not graphs:
        parser.error("empty or unsupported Gradle dependency graph")

    manifests = {}
    reports = {}
    maven_packages = set()
    for key, graph in sorted(graphs.items()):
        if graph["status"] != "resolved":
            parser.error(f"unresolved Gradle configuration: {key}")
        source = relative_path(key.split("#", 1)[0], "Gradle manifest path")
        packages = graph["packages"]
        if not packages:
            continue
        resolved = {}
        for purl, info in packages.items():
            if not purl.startswith("pkg:maven/") or not set(info["immediateDependencies"]) <= packages.keys():
                parser.error(f"invalid package or dangling edge in {key}")
            resolved[purl] = {
                "package_url": purl,
                "scope": "runtime",
                "relationship": "direct" if info["direct"] else "indirect",
                "dependencies": info["immediateDependencies"],
            }
        maven_packages.update(packages)
        manifests[key] = {"name": key, "file": {"source_location": source}, "resolved": resolved}
        reports[key] = cdx_report(key, source, source, packages, "gradle")
    if not maven_packages:
        parser.error("no Maven packages were resolved")

    swift_key = relative_path(args.swift_resolved, "Swift lock path")
    swift_entries, swift_skipped = load_swift(Path(swift_key))
    if not swift_entries or swift_skipped:
        parser.error(f"empty Swift lock or unsupported Swift pins: {swift_skipped}")
    manifests[swift_key] = {
        "name": swift_key,
        "file": {"source_location": swift_key},
        "resolved": {purl: {"package_url": purl} for purl in swift_entries},
    }
    swift_manifest = str(Path(swift_key).with_name("Package.swift"))
    reports[swift_key] = cdx_report(swift_key, swift_manifest, swift_key, swift_entries, "swift", edges=False)

    output = Path(args.output)
    output.mkdir(parents=True, exist_ok=True)

    def write(path, data):
        path.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    if args.format in ("all", "cyclonedx"):
        cdx_dir = output / "cyclonedx"
        cdx_dir.mkdir(exist_ok=True)
        filenames = {key: safe_filename(key) for key in reports}
        if len(set(filenames.values())) != len(reports):
            parser.error("conflicting CycloneDX report file names")
        for key, report in reports.items():
            write(cdx_dir / filenames[key], report)
    if want_github:
        snapshot = {
            "version": 0,
            "sha": args.sha,
            "ref": args.ref,
            "job": {"id": args.job_id, "correlator": args.job_correlator or DETECTOR},
            "detector": {
                "name": DETECTOR, "version": TOOL_VERSION,
                "url": "https://github.com/AmatsuZero/ondevice-ai-kit",
            },
            "scanned": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            "manifests": manifests,
        }
        write(output / "github-dependency-submission.json", snapshot)
    summary = {
        "gradleConfigurations": len(graphs),
        "mavenPackages": len(maven_packages),
        "swiftPins": len(swift_entries),
    }
    write(output / "inventory-summary.json", summary)
    print(json.dumps(summary, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
