#!/usr/bin/env python3
# Copyright (c) 2026 AmatsuZero. All rights reserved.
# SPDX-License-Identifier: Apache-2.0
"""Verify a signed KMP iOS consumer artifact for the optional MLX runtime layout.

Usage:
    rtk proxy python3 tools/verify_kmp_mlx_app.py <App.app|App.xcarchive|App.ipa> \
        --mode without-mlx|with-mlx --minimum-os 15.1 \
        [--runtime-package <dir created by tools/package_kmp_mlx_runtime.py>]

Static local verification only; it makes no Apple App Store validation claim and
never reads model assets from external sources.
"""

from __future__ import annotations

import argparse
import posixpath
import plistlib
import stat
import sys
import tempfile
import unicodedata
import zipfile
from dataclasses import dataclass, field
from pathlib import Path, PurePosixPath

from package_kmp_mlx_runtime import (
    EXPECTED_BUNDLES,
    FRAMEWORK_NAME,
    RECEIPT_NAME,
    REQUIRED_MINOS,
    PackageError,
    check_no_symlinks,
    framework_executable,
    load_receipt,
    run_command,
    sha256_file,
    verify_exports,
    verify_resource_bundles,
    xcrun,
)

DYLIB_COMMANDS = {
    "LC_LOAD_DYLIB": "load",
    "LC_LOAD_WEAK_DYLIB": "weak",
    "LC_REEXPORT_DYLIB": "reexport",
    "LC_LOAD_UPWARD_DYLIB": "upward",
    "LC_LAZY_LOAD_DYLIB": "lazy",
}
KNOWN_COMMANDS = frozenset(DYLIB_COMMANDS) | {
    "LC_RPATH", "LC_ID_DYLIB", "LC_BUILD_VERSION",
}
SYSTEM_PATH_PREFIXES = ("/usr/lib/", "/System/Library/")
WEIGHT_SUFFIXES = frozenset({
    ".safetensors", ".gguf", ".onnx", ".pt", ".pth", ".tflite",
    ".task", ".pte", ".mnn", ".mlmodel", ".mlpackage", ".mlmodelc",
})
WEIGHT_BIN_HINTS = (
    "model", "weight", "ckpt", "checkpoint", "tensor", "param",
    "state_dict", "mlx", "quant",
)
MLX_ALIASES = frozenset({"odaikitmlxruntime", "delayedmlxbridge"})


@dataclass
class MachInfo:
    loads: list[tuple[str, str]] = field(default_factory=list)
    rpaths: list[str] = field(default_factory=list)
    id_name: str | None = None
    ios_minos: list[tuple[str, str]] = field(default_factory=list)


def normalize_version(raw: str) -> str:
    parts = raw.strip().split(".")
    if not (1 <= len(parts) <= 3) or not all(p.isdigit() for p in parts):
        raise PackageError(f"invalid version string: {raw!r}")
    nums = [int(p) for p in parts]
    while len(nums) > 2 and nums[-1] == 0:
        nums.pop()
    while len(nums) < 2:
        nums.append(0)
    return ".".join(str(n) for n in nums)


def version_key(value: str) -> tuple[int, ...]:
    return tuple(int(p) for p in value.split("."))


def strip_offset(value: str) -> str:
    return value.split(" (offset ")[0].strip()


def is_mlx_name(name: str) -> bool:
    """Match basename/framework stem components, not arbitrary absolute dirs."""
    parts = [p for p in name.split("/") if p]
    if not parts:
        return False
    stems = [Path(parts[-1]).stem.lower()]
    if len(parts) >= 2 and parts[-2].endswith(".framework"):
        stems.append(Path(parts[-2]).stem.lower())
    return stems[0] in MLX_ALIASES or (
        (len(stems) > 1 or parts[-1].lower().endswith(".dylib")) and any("mlx" in s for s in stems)
    )


def load_plist(path: Path) -> dict:
    if not path.is_file() or path.is_symlink():
        raise PackageError(f"missing Info.plist: {path}")
    try:
        with path.open("rb") as handle:
            plist = plistlib.load(handle)
    except (plistlib.InvalidFileException, ValueError, OSError) as exc:
        raise PackageError(f"invalid Info.plist {path}: {exc}") from exc
    if not isinstance(plist, dict):
        raise PackageError(f"invalid Info.plist root: {path}")
    return plist


def parse_macho(path: Path) -> MachInfo:
    archs = xcrun("lipo", "-archs", str(path)).strip().split()
    if not archs:
        raise PackageError(f"no Mach-O slices: {path}")
    info = MachInfo()
    for arch in archs:
        text = xcrun("otool", "-l", "-arch", arch, str(path))
        cmd, platform = "", ""
        builds = 0
        for line in text.splitlines():
            s = line.strip()
            if s.startswith("Load command "):
                cmd, platform = "", ""
            elif s.startswith("cmd "):
                cmd = s[4:].strip()
                builds += cmd == "LC_BUILD_VERSION"
            if cmd not in KNOWN_COMMANDS:
                continue
            if cmd in DYLIB_COMMANDS and s.startswith("name "):
                info.loads.append((DYLIB_COMMANDS[cmd], strip_offset(s[5:])))
            elif cmd == "LC_RPATH" and s.startswith("path "):
                info.rpaths.append(strip_offset(s[5:]))
            elif cmd == "LC_ID_DYLIB" and s.startswith("name "):
                info.id_name = strip_offset(s[5:])
            elif cmd == "LC_BUILD_VERSION" and s.startswith("platform "):
                platform = s.split()[1] if len(s.split()) > 1 else ""
            elif (
                cmd == "LC_BUILD_VERSION"
                and s.startswith("minos ")
                and platform in {"2", "IOS"}
            ):
                info.ios_minos.append((arch, normalize_version(s.split()[1])))
        if builds != 1 or sum(slice_arch == arch for slice_arch, _ in info.ios_minos) != 1:
            raise PackageError(f"{path} [{arch}]: expected one device iOS LC_BUILD_VERSION")
    return info


def validate_ipa(ipa: Path) -> None:
    with zipfile.ZipFile(ipa) as archive:
        seen: set[str] = set()
        for entry in archive.infolist():
            name = entry.filename
            if not name:
                raise PackageError(f"{ipa}: empty IPA entry name")
            if name.startswith("/") or "\\" in name or ".." in PurePosixPath(name).parts:
                raise PackageError(f"{ipa}: unsafe IPA entry name: {name}")
            normalized = unicodedata.normalize("NFC", name.rstrip("/")).casefold()
            if any(part in {"", ".", ".."} for part in name.rstrip("/").split("/")):
                raise PackageError(f"{ipa}: ambiguous IPA entry: {name}")
            if normalized in seen:
                raise PackageError(f"{ipa}: duplicate IPA entry: {name}")
            seen.add(normalized)
            kind = stat.S_IFMT(entry.external_attr >> 16)
            if kind not in {0, stat.S_IFREG, stat.S_IFDIR}:
                raise PackageError(f"{ipa}: special IPA entry not permitted: {name}")


def single_app(directory: Path, label: str) -> Path:
    apps = sorted(
        p for p in directory.iterdir()
        if p.is_dir() and not p.is_symlink() and p.suffix == ".app"
    )
    if len(apps) != 1:
        raise PackageError(
            f"{label}: expected exactly one .app in {directory}, found {len(apps)}"
        )
    return apps[0]


def locate_app(target: Path, tmp: Path) -> Path:
    if target.suffix == ".app":
        if not target.is_dir():
            raise PackageError(f"missing .app directory: {target}")
        return target
    if target.suffix == ".xcarchive":
        apps_dir = target / "Products" / "Applications"
        if not apps_dir.is_dir():
            raise PackageError(f"{target}: missing Products/Applications directory")
        return single_app(apps_dir, str(target))
    if target.suffix == ".ipa":
        validate_ipa(target)
        # ditto preserves permissions and signature resources that zipfile would drop.
        run_command(["ditto", "-x", "-k", str(target), str(tmp)])
        payload = tmp / "Payload"
        if not payload.is_dir() or payload.is_symlink():
            raise PackageError(f"{target}: missing Payload directory")
        return single_app(payload, str(target))
    raise PackageError(f"unsupported input (expected .app/.xcarchive/.ipa): {target}")


def compare_receipt(app: Path, package: Path) -> None:
    if not package.is_dir():
        raise PackageError(f"runtime package is not a directory: {package}")
    files = load_receipt(package)
    prefix = "Resources/iphoneos/"
    recorded = {
        k: v for k, v in files.items()
        if isinstance(v, dict) and k.startswith(prefix)
    }
    if not recorded:
        raise PackageError(f"empty Resources/iphoneos in {RECEIPT_NAME}: {package}")

    def digest_map(base: Path, rel_base: Path) -> dict[str, dict[str, object]]:
        result: dict[str, dict[str, object]] = {}
        check_no_symlinks(base)
        for path in sorted(p for p in base.rglob("*") if p.is_file()):
            key = (rel_base / path.relative_to(base)).as_posix()
            result[key] = {"size": path.stat().st_size, "sha256": sha256_file(path)}
        return result

    pkg_files: dict[str, dict[str, object]] = {}
    app_files: dict[str, dict[str, object]] = {}
    for name in EXPECTED_BUNDLES:
        src = package / "Resources" / "iphoneos" / name
        dst = app / name
        if not src.is_dir() or src.is_symlink():
            raise PackageError(f"missing package bundle: {src}")
        pkg_files.update(digest_map(src, Path(prefix + name)))
        app_files.update(digest_map(dst, Path(prefix + name)))

    for label, actual in (("package", pkg_files), ("embedded", app_files)):
        if actual.keys() != recorded.keys():
            raise PackageError(
                f"{label} Resources/iphoneos path set does not match {RECEIPT_NAME}"
            )
        for key, meta in recorded.items():
            if actual[key] != {"size": meta.get("size"), "sha256": meta.get("sha256")}:
                raise PackageError(f"{label} resource differs from receipt: {key}")


def verify_app(
    app: Path, *, mode: str, floor: str, runtime_package: str | None, structural_only: bool = False,
) -> None:
    if app.is_symlink():
        raise PackageError(f"symlink app not permitted: {app}")
    app = app.resolve()
    check_no_symlinks(app)

    def rel(path: Path) -> str:
        return path.relative_to(app).as_posix()

    bundles = [app] + sorted(
        p for p in app.rglob("*")
        if p.is_dir() and p.suffix in {".app", ".appex", ".framework"} and p != app
    )
    binaries: list[tuple[Path, MachInfo]] = []
    executables: set[Path] = set()
    for bundle in bundles:
        plist = load_plist(bundle / "Info.plist")
        raw = plist.get("MinimumOSVersion")
        if not isinstance(raw, str) or not raw.strip():
            raise PackageError(f"missing MinimumOSVersion in {rel(bundle / 'Info.plist')}")
        plist_floor = normalize_version(raw)
        exe = framework_executable(bundle)
        info = parse_macho(exe)
        if not info.ios_minos:
            raise PackageError(f"no iOS LC_BUILD_VERSION minos in {rel(exe)}")
        if any(value != plist_floor for _, value in info.ios_minos):
            raise PackageError(f"{rel(exe)}: plist floor {plist_floor} differs from Mach-O {info.ios_minos}")
        runtime = bundle == app / "Frameworks" / f"{FRAMEWORK_NAME}.framework"
        if bundle == app and plist_floor != floor:
            raise PackageError(f"{rel(exe)}: host floor {plist_floor} != requested {floor}")
        if runtime and mode == "with-mlx" and not plist_floor == floor == REQUIRED_MINOS:
            raise PackageError(f"{rel(exe)}: MLX floor {plist_floor}, host {floor}; both must be {REQUIRED_MINOS}")
        if version_key(plist_floor) > version_key(floor):
            raise PackageError(f"{rel(exe)}: floor {plist_floor} exceeds host {floor}")
        binaries.append((exe, info))
        executables.add(exe)

    for dylib in sorted(
        p for p in app.rglob("*.dylib") if p.is_file() and p not in executables
    ):
        info = parse_macho(dylib)
        if any(version_key(v) > version_key(floor) for _, v in info.ios_minos):
            raise PackageError(f"{rel(dylib)}: Mach-O floor exceeds host {floor}")
        binaries.append((dylib, info))

    fw_name = f"{FRAMEWORK_NAME}.framework"
    fw_hits = sorted(p for p in app.rglob(fw_name) if p.name == fw_name and p.is_dir())
    expected_fw = app / "Frameworks" / fw_name
    if mode == "with-mlx":
        if fw_hits != [expected_fw]:
            raise PackageError(
                f"{rel(expected_fw)}: expected exactly one {fw_name} in root App Frameworks, "
                f"found {[rel(p) for p in fw_hits]}"
            )
    elif fw_hits:
        raise PackageError(f"{rel(fw_hits[0])}: {fw_name} forbidden in without-mlx mode")

    mlx_binaries = {
        exe for exe, info in binaries
        if is_mlx_name(rel(exe)) or (info.id_name and is_mlx_name(info.id_name))
    }
    if mode == "with-mlx":
        expected_exe = framework_executable(expected_fw)
        verify_exports(expected_exe)
        if mlx_binaries != {expected_exe}:
            raise PackageError(
                f"MLX private binaries mismatch: expected {rel(expected_exe)}, "
                f"got {[rel(p) for p in sorted(mlx_binaries)]}"
            )
    elif mlx_binaries:
        raise PackageError(
            f"{rel(sorted(mlx_binaries)[0])}: MLX private binary forbidden in without-mlx mode"
        )

    for exe, info in binaries:
        if mode == "without-mlx":
            marker = "odai_mlx_operation_start_v1"
            data = exe.read_bytes()
            if any(marker.encode(encoding) in data for encoding in ("ascii", "utf-16-le")):
                raise PackageError(f"{rel(exe)}: MLX C ABI marker present in without-mlx binary")
        if exe not in mlx_binaries:
            for kind, dep in info.loads:
                if is_mlx_name(dep):
                    raise PackageError(f"{rel(exe)}: {kind} load of MLX library {dep} forbidden")
        for dep in info.rpaths:
            if dep.startswith("/") and not posixpath.normpath(dep).startswith(SYSTEM_PATH_PREFIXES):
                raise PackageError(f"{rel(exe)}: non-system absolute rpath {dep}")
        for kind, dep in info.loads:
            if dep.startswith("/") and not posixpath.normpath(dep).startswith(SYSTEM_PATH_PREFIXES):
                raise PackageError(f"{rel(exe)}: {kind} non-system absolute load path {dep}")

    _, main_info = binaries[0]

    def expand(template: str, loader: Path) -> Path:
        if template == "@executable_path":
            return app
        if template == "@loader_path":
            return loader.parent
        if template.startswith("@executable_path/"):
            return app / template[len("@executable_path/"):]
        if template.startswith("@loader_path/"):
            return loader.parent / template[len("@loader_path/"):]
        return Path(template)

    def within_app(path: Path) -> bool:
        try:
            path.resolve().relative_to(app)
            return True
        except ValueError:
            return False

    for exe, info in binaries:
        roots: list[Path] = []
        for template, loader in [(p, exe) for p in info.rpaths] + [
            (p, binaries[0][0]) for p in main_info.rpaths
        ]:
            root = expand(template, loader)
            if not within_app(root) and not posixpath.normpath(str(root)).startswith(SYSTEM_PATH_PREFIXES):
                raise PackageError(f"{rel(exe)}: rpath escapes app: {template}")
            roots.append(root)
        unique_roots = list(dict.fromkeys(roots))
        for kind, dep in info.loads:
            if kind == "weak" or dep.startswith("/"):
                continue
            if dep.startswith("@rpath/"):
                tail = dep[len("@rpath/"):]
                candidates = [r / tail for r in unique_roots]
            elif dep.startswith(("@executable_path/", "@loader_path/")):
                candidates = [expand(dep, exe)]
            else:
                continue
            if not any(
                within_app(c) and c.is_file() and not c.is_symlink()
                for c in candidates
            ):
                raise PackageError(f"{rel(exe)}: unresolved {kind} dependency {dep}")

    hits = {name: [] for name in EXPECTED_BUNDLES}
    for path in sorted(app.rglob("*")):
        if path.name in hits:
            hits[path.name].append(path.relative_to(app).as_posix())
    if mode == "without-mlx":
        for name, paths in hits.items():
            if paths:
                raise PackageError(f"{paths[0]}: {name} forbidden in without-mlx mode")
    else:
        for name, paths in hits.items():
            if paths != [name]:
                raise PackageError(f"{name}: expected root-only bundle, found {paths}")
        verify_resource_bundles(app)
        compare_receipt(app, Path(runtime_package or ""))

    for path in sorted(app.rglob("*")):
        suffix = path.suffix.lower()
        if suffix in WEIGHT_SUFFIXES:
            raise PackageError(f"{path}: model weight artifact forbidden")
        if suffix == ".bin" and path.is_file() and (
            any(h in path.stem.lower() for h in WEIGHT_BIN_HINTS)
            or path.stat().st_size >= 16 * 1024 * 1024
        ):
            raise PackageError(f"{path}: weight-like .bin forbidden")

    if not structural_only:
        run_command(["codesign", "--verify", "--deep", "--strict", str(app)])


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", help=".app, .xcarchive, or .ipa")
    parser.add_argument("--mode", required=True, choices=("without-mlx", "with-mlx"))
    parser.add_argument("--minimum-os", required=True)
    parser.add_argument("--runtime-package", help="required only for --mode with-mlx")
    parser.add_argument("--structural-only", action="store_true", help="skip signature check for unsigned local builds")
    args = parser.parse_args(argv)

    if args.mode == "with-mlx" and not args.runtime_package:
        parser.error("--runtime-package is required for --mode with-mlx")
    if args.mode == "without-mlx" and args.runtime_package:
        parser.error("--runtime-package is only allowed for --mode with-mlx")

    try:
        floor = normalize_version(args.minimum_os)
        target = Path(args.target)
        if not target.exists():
            raise PackageError(f"input does not exist: {target}")
        with tempfile.TemporaryDirectory(prefix=".odai-verify-") as tmp:
            app = locate_app(target, Path(tmp))
            verify_app(
                app,
                mode=args.mode,
                floor=floor,
                runtime_package=args.runtime_package,
                structural_only=args.structural_only,
            )
    except (PackageError, OSError, zipfile.BadZipFile) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
    scope = "structure only" if args.structural_only else "structure and signature"
    print(f"verify: ok ({args.mode}, minimum-os {floor}, {scope})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
