# Android speech consumer fixture

From the repository root, run `bash scripts/verify-android-consumers.sh` to stage the native Maven artifacts and compile the contract, system TTS, and system ASR flavors.

To verify Sherpa, follow the [backend preparation instructions](../../../../../../native/android/backend-sherpa-asr/README.md), then run:

```sh
bash scripts/verify-android-consumers.sh -PenableSherpaAsr=true -PsherpaMavenRepo="$PWD/artifacts/sherpa-asr/m2"
```

The optional flavor checks client construction, recognition API wiring, and cleanup. The calling app supplies models and permissions. Device evidence is in the [Sherpa ASR runbook](../../../../../../docs/validation/android-sherpa-asr.md).
