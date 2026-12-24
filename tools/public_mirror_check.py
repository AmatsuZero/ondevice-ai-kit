#!/usr/bin/env python3
"""Check tracked and untracked source files for public-mirror infrastructure leaks."""

import argparse
import ipaddress
import os
import re
import subprocess
import sys
from pathlib import Path

IPV4_CANDIDATE = re.compile(r"(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.])")
PRIVATE_NETWORKS = tuple(
    ipaddress.ip_network((packed, prefix))
    for packed, prefix in ((0x0A000000, 8), (0xAC100000, 12), (0xC0A80000, 16))
)


def forbidden_tokens(*values: str) -> list[str]:
    tokens: set[str] = set()
    for value in values:
        for token in re.split(r"[\s,]+", value):
            token = token.strip().lower()
            if token:
                tokens.add(token)
    return sorted(tokens)


def private_ipv4_line(text: str) -> int | None:
    for match in IPV4_CANDIDATE.finditer(text):
        try:
            address = ipaddress.ip_address(match.group(0))
        except ValueError:
            continue
        if any(address in network for network in PRIVATE_NETWORKS):
            return text.count("\n", 0, match.start()) + 1
    return None


def scan_text(path: str, text: str, tokens: list[str]) -> list[tuple[str, int, str]]:
    findings: list[tuple[str, int, str]] = []
    lowered = text.lower()
    for token in tokens:
        offset = lowered.find(token)
        if offset >= 0:
            findings.append((path, text.count("\n", 0, offset) + 1, "forbidden internal host"))
    line = private_ipv4_line(text)
    if line is not None:
        findings.append((path, line, "private IPv4 address"))
    return findings


def scan_files(root: Path, relative_paths: list[str], tokens: list[str]) -> list[tuple[str, int, str]]:
    findings: list[tuple[str, int, str]] = []
    for relative_path in sorted(relative_paths):
        data = (root / relative_path).read_bytes()
        if b"\0" in data:
            continue
        try:
            text = data.decode("utf-8")
        except UnicodeDecodeError:
            continue
        findings.extend(scan_text(relative_path, text, tokens))
    return findings


def tracked_files(root: Path) -> list[str]:
    result = subprocess.run(
        ["git", "ls-files", "--cached", "--others", "--exclude-standard", "-z"], cwd=root, check=True, stdout=subprocess.PIPE
    )
    return [path.decode("utf-8") for path in result.stdout.split(b"\0") if path]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--forbidden", action="append", default=[])
    args = parser.parse_args()
    root = args.root.resolve()
    tokens = forbidden_tokens(os.environ.get("PUBLIC_MIRROR_FORBIDDEN", ""), *args.forbidden)
    paths = tracked_files(root)
    findings = scan_files(root, paths, tokens)
    for path, line, reason in findings:
        print(f"{path}:{line}: {reason}", file=sys.stderr)
    if findings:
        print(f"PUBLIC_MIRROR_CHECK_FAILED: {len(findings)} finding(s)", file=sys.stderr)
        return 1
    print(f"PUBLIC_MIRROR_OK: {len(paths)} source files checked")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
