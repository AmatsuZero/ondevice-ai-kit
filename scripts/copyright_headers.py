#!/usr/bin/env python3
#
# Copyright (c) 2026 AmatsuZero. All rights reserved.
# SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
#

"""Check or apply copyright headers on SDK source files (Kotlin, Swift, C/C headers).

Third-party shaders and notice files are explicitly excluded.
"""

from __future__ import annotations

import argparse
from pathlib import Path
import sys

REPO_ROOT = Path(__file__).resolve().parent.parent

KOTLIN_HEADER = (
    "/*\n"
    " * Copyright (c) 2026 AmatsuZero. All rights reserved.\n"
    " * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal\n"
    " */\n\n"
)

SWIFT_HEADER = (
    "//\n"
    "// Copyright (c) 2026 AmatsuZero. All rights reserved.\n"
    "// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal\n"
    "//\n\n"
)

EXPECTED_MARKER = "SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal"

SDK_ROOTS = (
    "kmp",
    "android",
    "apple/Sources",
    "apple/Tests",
    "apple-cbridge",
)

EXCLUDED_PARTS = {
    "build",
    ".build",
    "notices",
    "shaders",
    "assets",
}


def is_excluded(path: Path) -> bool:
    rel_parts = set(path.relative_to(REPO_ROOT).parts)
    if rel_parts & EXCLUDED_PARTS:
        return True
    rel = path.relative_to(REPO_ROOT).as_posix()
    # Keep third-party or generated paths untouched.
    if rel.startswith("apple-cbridge/realtime-sr/notices/"):
        return True
    if rel.startswith("apple-cbridge/realtime-sr/shaders/"):
        return True
    if rel.startswith("kmp/realtime-sr/src/androidMain/assets/"):
        return True
    return False


def header_for(path: Path) -> str | None:
    if path.suffix == ".kt":
        return KOTLIN_HEADER
    if path.suffix in {".swift", ".h", ".c"}:
        return SWIFT_HEADER
    return None


def iter_sdk_files(targets: list[str] | None = None) -> list[Path]:
    files: list[Path] = []
    if targets:
        for raw in targets:
            p = (REPO_ROOT / raw).resolve() if not Path(raw).is_absolute() else Path(raw).resolve()
            if not p.is_file():
                continue
            try:
                rel = p.relative_to(REPO_ROOT).as_posix()
            except ValueError:
                continue
            if not any(rel == root or rel.startswith(root + "/") for root in SDK_ROOTS):
                continue
            if not is_excluded(p) and header_for(p) is not None:
                files.append(p)
        return sorted(set(files))

    for root_rel in SDK_ROOTS:
        root = REPO_ROOT / root_rel
        if not root.exists():
            continue
        for p in root.rglob("*"):
            if not p.is_file() or is_excluded(p):
                continue
            if header_for(p) is not None:
                files.append(p)
    return sorted(set(files))


def has_header(text: str) -> bool:
    head = "\n".join(text.splitlines()[:12])
    return EXPECTED_MARKER in head and "Copyright (c)" in head


def apply_header(path: Path, text: str) -> str:
    header = header_for(path)
    assert header is not None
    # Preserve leading shebang if ever present.
    if text.startswith("#!"):
        newline = text.find("\n")
        if newline != -1:
            return text[: newline + 1] + "\n" + header + text[newline + 1 :].lstrip("\n")
    return header + text.lstrip("\n")


def main() -> int:
    parser = argparse.ArgumentParser(description="Check or apply SDK copyright headers.")
    parser.add_argument("--apply", action="store_true", help="Insert missing copyright headers in place.")
    parser.add_argument("--files", nargs="*", help="Check/apply only these specific repository paths.")
    args = parser.parse_args()

    files = iter_sdk_files(args.files if args.files is not None else None)
    missing: list[Path] = []
    updated: list[Path] = []

    for path in files:
        text = path.read_text(encoding="utf-8")
        if has_header(text):
            continue
        if args.apply:
            path.write_text(apply_header(path, text), encoding="utf-8")
            updated.append(path)
        else:
            missing.append(path)

    if args.apply:
        print(f"Updated {len(updated)} file(s) out of {len(files)} SDK source file(s).")
        return 0

    if missing:
        print(f"Missing copyright header in {len(missing)} file(s):", file=sys.stderr)
        for path in missing:
            print(f"  - {path.relative_to(REPO_ROOT).as_posix()}", file=sys.stderr)
        print("Run `python3 scripts/copyright_headers.py --apply` or `./gradlew spotlessApply`.", file=sys.stderr)
        return 1

    print(f"OK: {len(files)} SDK source file(s) have valid copyright headers.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
