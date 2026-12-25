#!/usr/bin/env python3
"""Local convenience: discover JAVA_HOME/Android SDK and reuse HTTP(S)_PROXY with Gradle."""
import os
from pathlib import Path
import subprocess
import sys
from urllib.parse import urlparse
root = Path(__file__).resolve().parents[1]
env = os.environ.copy()
jdk_candidates = (
    root / "artifacts/toolchains/jdk-21.0.2.jdk/Contents/Home",
    Path("/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"),
    Path("/usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"),
)
if "JAVA_HOME" not in env:
    for candidate in jdk_candidates:
        if candidate.is_dir():
            env["JAVA_HOME"] = str(candidate)
            break
if not env.get("ANDROID_HOME") and not env.get("ANDROID_SDK_ROOT"):
    android_candidates = (
        Path.home() / "Library/Android/sdk",
        Path("/opt/homebrew/share/android-commandlinetools"),
        Path("/usr/local/share/android-commandlinetools"),
        Path("/Applications/Android Studio.app/Contents/sdk"),
    )
    for candidate in android_candidates:
        if (candidate / "platforms").is_dir():
            env["ANDROID_HOME"] = str(candidate)
            env["ANDROID_SDK_ROOT"] = str(candidate)
            break
args = [env.get("ODAI_GRADLE_BIN", str(root / "gradlew"))]
proxy = urlparse(env.get("https_proxy") or env.get("HTTPS_PROXY") or "")
if proxy.hostname:
    if proxy.username or proxy.password:
        sys.exit("Authenticated proxy: configure Gradle credentials locally; helper does not expose secrets")
    for scheme in ("http", "https"):
        args.extend([f"-D{scheme}.proxyHost={proxy.hostname}", f"-D{scheme}.proxyPort={proxy.port or 80}"])
args.extend(sys.argv[1:])
sys.exit(subprocess.call(args, cwd=root, env=env))
