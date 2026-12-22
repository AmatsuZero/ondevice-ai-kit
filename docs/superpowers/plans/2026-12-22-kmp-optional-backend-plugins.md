# Phase C: Optional Heavy Native Backend KMP Plugins Plan

**Goal:** Add 3 opt-in KMP plugin modules (`kmp/speech-sherpa`, `kmp/multimodal-litertlm`, `kmp/identity-opencv`) gated by Gradle properties so the default 24-module zero-heavy-dep SDK baseline stays untouched, and document the 2 Apple SwiftPM optional extensions (`native/apple-mlx`, `native/apple-opencv`).

**Spec:** `docs/superpowers/specs/2026-12-22-kmp-optional-backend-plugins-design.md`

## Tasks

1. Create `kmp/speech-sherpa/` (`build.gradle.kts`, `commonMain`, `androidMain`, `commonTest`).
2. Create `kmp/multimodal-litertlm/` (`build.gradle.kts`, `commonMain`, `androidMain`, `commonTest`, `androidHostTest`).
3. Create `kmp/identity-opencv/` (`build.gradle.kts`, `commonMain`, `androidMain`, `commonTest`, `androidHostTest` — enforcing `IdentityCalibrationState.UNVERIFIED` safety boundary).
4. Wire opt-in Gradle flags in `settings.gradle.kts`.
5. Update `kmp/README.md`, `README.md`, `docs/sdk/architecture.md`, and `docs/sdk/usage-guide.md`.
6. Verify:
   - `make check-copyright` & `./gradlew spotlessCheck`
   - Default (flags off): `publish-kmp-nexus.sh` unaffected / dry-run config intact
   - Opt-in (flags on): `-PenableLiteRtLmPlugin=true -PenableOpenCvIdentityPlugin=true` compile & pass `testAndroidHostTest` + `iosSimulatorArm64Test` on `:kmp:kmp-multimodal-litertlm` and `:kmp:kmp-identity-opencv` (note `kmp-speech-sherpa` requires `SHERPA_REPO` for `sherpa-onnx` AAR).
   - Commit & fast-forward merge to `main`.
