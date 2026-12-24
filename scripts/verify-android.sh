#!/bin/sh
set -eu
cd "$(dirname "$0")/.."

GRADLE_FLAGS="${ODAI_GRADLE_FLAGS:---console=plain}"

python3 scripts/gradle-local.py :android:multimodal:testDebugUnitTest :android:multimodal:lintDebug :android:video:testDebugUnitTest :android:video:lintDebug :android:identity:testDebugUnitTest :android:identity:lintDebug :android:speech:testDebugUnitTest :android:backend-system-tts:testDebugUnitTest :android:backend-system-asr:testDebugUnitTest :android:sdk-core:testDebugUnitTest :android:model-store:testDebugUnitTest :android:face:testDebugUnitTest :android:backend-mlkit:testDebugUnitTest :demo:androidApp:testDebugUnitTest :demo:androidApp:lintDebug :demo:androidApp:assembleDebug $GRADLE_FLAGS "$@"
scripts/verify-android-consumers.sh "$@"
echo 'Android JVM tests, lint and APK builds passed. Device inference remains a separate gate.'
