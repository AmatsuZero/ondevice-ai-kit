#!/usr/bin/env python3
# Copyright (c) 2026 AmatsuZero. All rights reserved.
# SPDX-License-Identifier: Apache-2.0
"""Package the prebuilt iOS 18 ODAIKitMLXRuntime.framework as an embed-only XCFramework.

Usage:
    rtk proxy python3 tools/package_kmp_mlx_runtime.py package \
        --device-products <Xcode Products dir for iphoneos> \
        --simulator-products <Xcode Products dir for iphonesimulator> \
        --output <nonexistent output directory>

    rtk proxy python3 tools/package_kmp_mlx_runtime.py copy-resources \
        --package <directory created by `package`> \
        --platform iphoneos|iphonesimulator \
        --destination <built App resource directory>

This tool packages existing build products and does not use model weights.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import plistlib
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

FRAMEWORK_NAME = "ODAIKitMLXRuntime"
EXPECTED_C_ABI_EXPORTS = frozenset(
    {
        "_odai_mlx_runtime_create_v1",
        "_odai_mlx_runtime_release_v1",
        "_odai_mlx_operation_start_v1",
        "_odai_mlx_operation_cancel_v1",
        "_odai_mlx_operation_release_v1",
        "_odai_mlx_video_start_v1",
    }
)

EXPECTED_BUNDLES = (
    "OnDeviceAIKitAppleMLX_ODAIKitAppleMLXVLM.bundle",
    "mlx-swift_Cmlx.bundle",
    "swift-crypto_Crypto.bundle",
    "swift-transformers_Hub.bundle",
)
MAIN_BUNDLE = "OnDeviceAIKitAppleMLX_ODAIKitAppleMLXVLM.bundle"
METALLIB_BUNDLE = "mlx-swift_Cmlx.bundle"
METALLIB_NAME = "default.metallib"
MANIFEST_NAME = "smolvlm2-model.json"
RECEIPT_NAME = "receipt.json"
SCHEMA_VERSION = 1

# Mach-O load command constants (vtool -show-build symbolic names)
PLATFORM_IOS = "IOS"
PLATFORM_IOSSIMULATOR = "IOSSIMULATOR"
REQUIRED_MINOS = "18.0"


class PackageError(Exception):
    """Fatal, user-facing packaging error."""


def run_command(argv: list[str], *, env: dict[str, str] | None = None) -> str:
    proc = subprocess.run(
        argv,
        check=False,
        capture_output=True,
        text=True,
        env=env,
    )
    if proc.returncode != 0:
        detail = (proc.stderr or proc.stdout or "").strip()
        raise PackageError(f"command failed ({proc.returncode}): {' '.join(argv)}\n{detail}")
    return proc.stdout


def xcrun(tool: str, *args: str) -> str:
    return run_command(["xcrun", tool, *args])


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def check_no_symlinks(path: Path) -> None:
    """Check exactly the selected input directory tree, no symlink traversal."""
    for dirpath, dirnames, filenames in os.walk(path, followlinks=False):
        for name in dirnames + filenames:
            entry = Path(dirpath) / name
            if entry.is_symlink():
                raise PackageError(f"symlink not permitted: {entry}")


def framework_executable(framework: Path) -> Path:
    info = framework / "Info.plist"
    if not info.is_file():
        raise PackageError(f"missing framework Info.plist: {info}")
    with info.open("rb") as handle:
        try:
            plist = plistlib.load(handle)
        except (plistlib.InvalidFileException, ValueError, OSError) as exc:
            raise PackageError(f"invalid framework Info.plist {info}: {exc}") from exc
    name = plist.get("CFBundleExecutable")
    if not isinstance(name, str) or not name:
        raise PackageError(f"missing CFBundleExecutable in {info}")
    if "/" in name or name in {".", ".."}:
        raise PackageError(f"unsafe CFBundleExecutable in {info}: {name!r}")
    executable = framework / name
    if not executable.is_file() or executable.is_symlink():
        raise PackageError(f"missing framework executable: {executable}")
    return executable


def verify_exports(executable: Path) -> None:
    output = xcrun("nm", "-gU", str(executable))
    exports = {line.split()[-1] for line in output.splitlines() if line.strip()}
    if exports != set(EXPECTED_C_ABI_EXPORTS):
        missing = sorted(EXPECTED_C_ABI_EXPORTS - exports)
        extra = sorted(exports - EXPECTED_C_ABI_EXPORTS)
        raise PackageError(
            f"unexpected external exports in {executable}: "
            f"missing={missing}, extra={extra}"
        )


def verify_macho(executable: Path, *, expected_platform: str, platform_name: str) -> None:
    # xcrun lipo -archs: require exactly arm64 (rejects unexpected universal/fat content).
    archs = xcrun("lipo", "-archs", str(executable)).strip().split()
    if archs != ["arm64"]:
        raise PackageError(
            f"expected arm64-only Mach-O in {executable}, got: {archs}"
        )

    # vtool -show-build emits symbolic platform names (IOS / IOSSIMULATOR) and minos.
    vtool_out = xcrun("vtool", "-show-build", str(executable))
    blocks = [b for b in vtool_out.split("\n\n") if "platform" in b]
    if not blocks:
        raise PackageError(f"no build-version load command found in {executable}")
    for block in blocks:
        fields: dict[str, str] = {}
        for line in block.splitlines():
            parts = line.strip().split()
            if len(parts) >= 2 and parts[0] in {"platform", "minos"}:
                fields[parts[0]] = parts[1]
        platform = fields.get("platform")
        if platform != expected_platform:
            raise PackageError(
                f"unexpected platform in {executable}: "
                f"expected {platform_name} ({expected_platform}), got {platform}"
            )
        if fields.get("minos") != REQUIRED_MINOS:
            raise PackageError(
                f"unexpected minos in {executable}: "
                f"expected {REQUIRED_MINOS}, got {fields.get('minos')}"
            )


def verify_bundle(path: Path) -> None:
    if not path.is_dir() or path.is_symlink():
        raise PackageError(f"missing or non-directory bundle: {path}")
    check_no_symlinks(path)
    info = path / "Info.plist"
    if not info.is_file() or info.is_symlink():
        raise PackageError(f"bundle missing Info.plist: {info}")
    try:
        with info.open("rb") as handle:
            plist = plistlib.load(handle)
    except (plistlib.InvalidFileException, ValueError, OSError) as exc:
        raise PackageError(f"invalid bundle Info.plist {info}: {exc}") from exc
    if not isinstance(plist, dict):
        raise PackageError(f"invalid bundle Info.plist root: {info}")


def verify_resource_bundles(products: Path) -> None:
    for name in EXPECTED_BUNDLES:
        verify_bundle(products / name)

    metallib = products / METALLIB_BUNDLE / METALLIB_NAME
    if not metallib.is_file() or metallib.is_symlink() or metallib.stat().st_size == 0:
        raise PackageError(f"missing or empty {METALLIB_NAME} in {METALLIB_BUNDLE}")
    with metallib.open("rb") as handle:
        if handle.read(4) != b"MTLB":
            raise PackageError(f"not a Metal library (missing MTLB magic): {metallib}")

    manifest = products / MAIN_BUNDLE / MANIFEST_NAME
    if not manifest.is_file() or manifest.is_symlink() or manifest.stat().st_size == 0:
        raise PackageError(f"missing or empty {MANIFEST_NAME} in {MAIN_BUNDLE}")
    try:
        json.loads(manifest.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise PackageError(f"invalid {MANIFEST_NAME}: {exc}") from exc

    suspect_weights = [
        p
        for p in (products / MAIN_BUNDLE).rglob("*")
        if p.is_file() and p.suffix.lower() in {".safetensors", ".bin", ".gguf", ".mlmodel", ".mlpackage"}
    ]
    if suspect_weights:
        raise PackageError(f"bundled weights are not allowed: {suspect_weights}")


def prepare_framework(products: Path, staging_root: Path, *, platform: str) -> Path:
    src = products / f"{FRAMEWORK_NAME}.framework"
    if not src.is_dir():
        raise PackageError(f"missing {FRAMEWORK_NAME}.framework in {products}")
    check_no_symlinks(src)
    executable = framework_executable(src)
    verify_exports(executable)
    if platform == "iphoneos":
        verify_macho(executable, expected_platform=PLATFORM_IOS, platform_name="iOS")
    else:
        verify_macho(executable, expected_platform=PLATFORM_IOSSIMULATOR, platform_name="iOS Simulator")

    dst = staging_root / platform / f"{FRAMEWORK_NAME}.framework"
    # Strip Swift-only Modules/Headers; the runtime is consumed exclusively through
    # its versioned C ABI and is never imported by the host. Xcode rejects
    # Swift Modules without a .swiftinterface when creating an XCFramework.
    shutil.copytree(
        src,
        dst,
        ignore=shutil.ignore_patterns("Modules", "Headers", "*.swiftinterface", "*.swiftmodule", "*.swiftdoc"),
        symlinks=False,
    )
    staged_executable = framework_executable(dst)
    if sha256_file(staged_executable) != sha256_file(executable):
        raise PackageError(f"staged executable differs from source: {staged_executable}")

    # Remove a stale source signature if present; host Xcode signs the embedded framework.
    code_signature = dst / "CodeResources"
    if code_signature.exists() and not code_signature.is_dir():
        code_signature.unlink()
    return dst


def write_receipt(output: Path, files: dict[str, dict[str, object]]) -> None:
    receipt = {
        "schemaVersion": SCHEMA_VERSION,
        "framework": FRAMEWORK_NAME,
        "platforms": ["iphoneos", "iphonesimulator"],
        "generatedBy": "tools/package_kmp_mlx_runtime.py",
        "signing": "Unsigned staging artifacts; Xcode Embed & Sign of the runtime XCFramework is performed by the host.",
        "files": files,
    }
    path = output / RECEIPT_NAME
    tmp = output / f".{RECEIPT_NAME}.tmp"
    tmp.write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    os.replace(tmp, path)


def package_command(args: argparse.Namespace) -> None:
    output = Path(args.output)
    if output.exists() or output.is_symlink():
        raise PackageError(f"output must not exist: {output}")
    device_products = Path(args.device_products)
    simulator_products = Path(args.simulator_products)
    for products in (device_products, simulator_products):
        if not products.is_dir():
            raise PackageError(f"products directory does not exist: {products}")
        # Inspect only the exact selected inputs; never recurse into all Xcode products.
        check_no_symlinks(products / f"{FRAMEWORK_NAME}.framework")
        verify_resource_bundles(products)

    output.parent.mkdir(parents=True, exist_ok=True)
    staging_parent = Path(tempfile.mkdtemp(prefix=".odai-mlx-runtime-stage-", dir=output.parent))
    try:
        device_fw = prepare_framework(device_products, staging_parent, platform="iphoneos")
        sim_fw = prepare_framework(simulator_products, staging_parent, platform="iphonesimulator")
        xcframework = staging_parent / f"{FRAMEWORK_NAME}.xcframework"
        xcrun(
            "xcodebuild",
            "-create-xcframework",
            "-framework", str(device_fw),
            "-framework", str(sim_fw),
            "-output", str(xcframework),
        )

        # Build the whole deliverable tree inside staging (with output as parent),
        # then atomically rename it to the nonexistent output path.
        staged_output = staging_parent / "deliverable"
        staged_output.mkdir()
        xcframework.rename(staged_output / f"{FRAMEWORK_NAME}.xcframework")
        for platform, products in (
            ("iphoneos", device_products),
            ("iphonesimulator", simulator_products),
        ):
            dest = staged_output / "Resources" / platform
            dest.mkdir(parents=True)
            for name in EXPECTED_BUNDLES:
                shutil.copytree(products / name, dest / name, symlinks=False)

        files: dict[str, dict[str, object]] = {}
        for path in sorted(p for p in staged_output.rglob("*") if p.is_file()):
            rel = path.relative_to(staged_output).as_posix()
            files[rel] = {"size": path.stat().st_size, "sha256": sha256_file(path)}
        # receipt.json is not hashed into itself.
        write_receipt(staged_output, files)
        os.rename(staged_output, output)
    except Exception:
        shutil.rmtree(staging_parent, ignore_errors=True)
        raise
    else:
        shutil.rmtree(staging_parent, ignore_errors=True)


def load_receipt(package: Path) -> dict[str, dict[str, object]]:
    path = package / RECEIPT_NAME
    if not path.is_file():
        raise PackageError(f"missing receipt: {path}")
    try:
        receipt = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise PackageError(f"invalid {RECEIPT_NAME}: {exc}") from exc
    if not isinstance(receipt, dict) or receipt.get("schemaVersion") != SCHEMA_VERSION:
        raise PackageError(f"unsupported {RECEIPT_NAME} schemaVersion in {path}")
    files = receipt.get("files")
    if not isinstance(files, dict):
        raise PackageError(f"missing files map in {path}")
    return files


def copy_resources_command(args: argparse.Namespace) -> None:
    platform = args.platform
    if platform not in {"iphoneos", "iphonesimulator"}:
        raise PackageError(f"unsupported platform: {platform}")
    package = Path(args.package)
    destination = Path(args.destination)
    files = load_receipt(package)
    prefix = f"Resources/{platform}/"

    # Validate every expected file of the platform against the receipt (bytes + SHA256)
    # before copying anything; no symlink traversal on resource directories.
    expected: dict[str, dict[str, object]] = {}
    for name in EXPECTED_BUNDLES:
        bundle = package / "Resources" / platform / name
        if not bundle.is_dir() or bundle.is_symlink():
            raise PackageError(f"missing or non-directory bundle: {bundle}")
        check_no_symlinks(bundle)
        for path in sorted(p for p in bundle.rglob("*") if p.is_file()):
            rel = path.relative_to(package).as_posix()
            if not rel.startswith(prefix):
                raise PackageError(f"unexpected resource path: {rel}")
            expected[rel] = {"size": path.stat().st_size, "sha256": sha256_file(path)}

    for rel, actual in expected.items():
        recorded = files.get(rel)
        if not isinstance(recorded, dict):
            raise PackageError(f"resource not in receipt: {rel}")
        if recorded.get("size") != actual["size"] or recorded.get("sha256") != actual["sha256"]:
            raise PackageError(f"resource does not match receipt: {rel}")

    recorded_paths = {rel for rel in files if rel.startswith(prefix)}
    if expected.keys() != recorded_paths:
        raise PackageError(f"incomplete resource trees for {platform}")

    destination.mkdir(parents=True, exist_ok=True)
    for name in EXPECTED_BUNDLES:
        dst = destination / name
        if dst.exists() or dst.is_symlink():
            verify_bundle(dst)
            source = package / "Resources" / platform / name
            actual_paths = {p.relative_to(dst) for p in dst.rglob("*") if p.is_file()}
            source_paths = {p.relative_to(source) for p in source.rglob("*") if p.is_file()}
            if actual_paths != source_paths or any(
                sha256_file(dst / p) != sha256_file(source / p) for p in source_paths
            ):
                raise PackageError(f"stale destination bundle: {dst}; clean the target build directory")
    for name in EXPECTED_BUNDLES:
        dst = destination / name
        if not dst.exists():
            shutil.copytree(package / "Resources" / platform / name, dst)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    p_package = sub.add_parser("package", help="create the private embed-only XCFramework package")
    p_package.add_argument("--device-products", required=True)
    p_package.add_argument("--simulator-products", required=True)
    p_package.add_argument("--output", required=True)
    p_copy = sub.add_parser("copy-resources", help="validate receipt and copy 4 resource bundles for pre-sign")
    p_copy.add_argument("--package", required=True)
    p_copy.add_argument("--platform", required=True, choices=("iphoneos", "iphonesimulator"))
    p_copy.add_argument("--destination", required=True)
    args = parser.parse_args(argv)

    try:
        if args.command == "package":
            package_command(args)
        elif args.command == "copy-resources":
            copy_resources_command(args)
        else:
            parser.error(f"unsupported command: {args.command}")
    except PackageError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
    print(f"{args.command}: ok")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
