#!/usr/bin/env python3
"""Validate Maven Central required metadata in every staged POM."""

import argparse
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

try:
    from checked_inputs import parse_xml_file
except ModuleNotFoundError:  # imported as tools.central_pom_check
    from tools.checked_inputs import parse_xml_file


def text_at(root: ET.Element, path: str) -> str:
    element = root.find(path)
    return "" if element is None or element.text is None else element.text.strip()


def validate_pom(path: Path) -> list[str]:
    try:
        root = parse_xml_file(path)
    except ET.ParseError as error:
        return [f"invalid XML: {error}"]
    missing: list[str] = []
    required = {
        "modelVersion": "{*}modelVersion",
        "groupId": "{*}groupId",
        "artifactId": "{*}artifactId",
        "version": "{*}version",
        "name": "{*}name",
        "description": "{*}description",
        "url": "{*}url",
        "license name": "{*}licenses/{*}license/{*}name",
        "license URL": "{*}licenses/{*}license/{*}url",
        "developer name": "{*}developers/{*}developer/{*}name",
        "SCM connection": "{*}scm/{*}connection",
        "SCM developer connection": "{*}scm/{*}developerConnection",
        "SCM URL": "{*}scm/{*}url",
    }
    for label, expression in required.items():
        if not text_at(root, expression):
            missing.append(label)
    version = text_at(root, "{*}version")
    if version.endswith("-SNAPSHOT"):
        missing.append("non-SNAPSHOT release version")
    return missing


def validate_staging(staging: Path) -> list[str]:
    poms = sorted(staging.rglob("*.pom"))
    if not poms:
        return ["no staged POM files found"]
    failures: list[str] = []
    for pom in poms:
        missing = validate_pom(pom)
        if missing:
            failures.append(f"{pom.relative_to(staging)}: missing {', '.join(missing)}")
    return failures


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("staging", type=Path)
    args = parser.parse_args()
    staging = args.staging.resolve()
    failures = validate_staging(staging)
    for failure in failures:
        print(failure, file=sys.stderr)
    if failures:
        print(f"CENTRAL_POM_CHECK_FAILED: {len(failures)} POM failure(s)", file=sys.stderr)
        return 1
    count = len(list(staging.rglob("*.pom")))
    print(f"CENTRAL_POM_OK: {count} staged POMs")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
