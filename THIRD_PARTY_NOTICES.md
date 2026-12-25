# Third-Party Notices — OnDevice AI Kit KMP SDK (`0.5.0-SNAPSHOT`)

This document records the project license, all third-party runtime dependencies, and all embedded third-party assets shipped by the **24-module / 60-coordinate zero-Swift-glue KMP SDK** (`io.ondeviceai:kmp-*` and its 12 Android backing modules).

> **Project Own License**
> Original project code and compiled forms are governed by [LICENSE](LICENSE) (`SPDX-License-Identifier: Apache-2.0`). Distributions must retain `LICENSE`, this `THIRD_PARTY_NOTICES.md`, and all applicable third-party licenses/notices below. Every published Maven coordinate therefore attaches a `-notices.zip` artifact containing these files and the shader provenance bundle; its classifier and extension are declared in each POM as `odai.notices.classifier=notices` and `odai.notices.extension=zip`. Third-party dependencies and embedded shaders (including CuNNy LGPL-3.0-or-later) remain subject to their own licenses.

---

## 1. Published SDK Scope (24 Modules / 60 Maven Coordinates)

- **12 KMP modules** (each publishes `root`, `-android`, `-iosarm64`, `-iossimulatorarm64`):
  - `kmp-core`, `kmp-video`, `kmp-video-litert`, `kmp-video-cunny`, `kmp-realtime-sr`, `kmp-face`, `kmp-face-mlkit`, `kmp-speech`, `kmp-speech-system`, `kmp-voice-effects`, `kmp-multimodal`, `kmp-identity`
- **12 Android backing modules**:
  - `sdk-core`, `model-store`, `video`, `backend-litert-sr`, `face`, `backend-mlkit`, `speech`, `backend-system-tts`, `backend-system-asr`, `voice-effects`, `multimodal`, `identity`
- **8 Apple static CBridge archives** (embedded inside `iosarm64` / `iossimulatorarm64` `.klib`s):
  - `libODAIKitCoreCBridge.a`, `libODAIKitVideoCBridge.a`, `libODAIKitVideoCuNNyCBridge.a`, `libODAIKitRealtimeSRCBridge.a`, `libODAIKitFaceCBridge.a`, `libODAIKitSpeechCBridge.a`, `libODAIKitVoiceEffectsCBridge.a`, `libODAIKitIdentityCBridge.a`

**Explicitly NOT included in the `0.5.0-SNAPSHOT` KMP SDK artifacts**: Sherpa ONNX / ONNX Runtime (`backend-sherpa-asr`, opt-in `kmp-speech-sherpa`), OpenCV (`apple-opencv`, `backend-opencv-identity`, opt-in `kmp-identity-opencv`), Apple MLX VLM (`apple-mlx`), Google LiteRT-LM (`backend-litertlm`, opt-in `kmp-multimodal-litertlm`), WeMM-Video-2B / `llama.cpp`, and all AI model weight files. Those optional/experimental modules remain outside the 24-module KMP SDK release and carry their own notices when separately enabled.

---

## 2. Third-Party Maven Dependencies (Transitive, Not Re-Bundled)

| Maven Coordinate | License / Terms | Introducing SDK Module(s) | Distribution Mode & Obligation |
| --- | --- | --- | --- |
| `org.jetbrains.kotlin:kotlin-stdlib:2.4.0` | Apache License 2.0 | All KMP & Android modules (Kotlin compiler runtime) | Transitive Maven dependency; retain Apache-2.0 notice in downstream apps |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2` / `1.11.0` (incl. `-jvm`, `-iosarm64`, `-iossimulatorarm64` platform coordinates) | Apache License 2.0 | `sdk-core`, `kmp-core` | Transitive Maven dependency; retain Apache-2.0 notice in downstream apps |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2` | Apache License 2.0 | 11 Android backing modules (`model-store` .. `identity`) | Transitive Maven dependency; retain Apache-2.0 notice in downstream apps |
| `com.google.ai.edge.litert:litert:1.4.2` | Apache License 2.0 | Optional `:kmp:kmp-video-litert` → `:android:backend-litert-sr` | Transitive Maven dependency (omitted if `kmp-video-litert` is not added); retain Apache-2.0 notice |
| `com.google.mlkit:face-detection:16.1.7` | Google ML Kit Terms of Service + Apache-2.0 wrapper / Play Services notices | Optional `:kmp:kmp-face-mlkit` → `:android:backend-mlkit` | Transitive Maven dependency (omitted if `kmp-face-mlkit` is not added); downstream app must comply with Google ML Kit Terms of Service and retain bundled Play Services / ML Kit notices |

---

## 3. Embedded Third-Party & Internal-Provenance Shaders

| Component | Copyright & License | Packaging Location | Provenance & Compliance Notes |
| --- | --- | --- | --- |
| **CuNNy 1×8 BOX shaders** (`cunny0.comp`, `cunny1.comp`, `cunny2.comp`, `PlaybackEnhancementCuNNy.metal`) | Copyright (c) 2024 funnyplanter — **GNU LGPL-3.0-or-later** | Android: `kmp-realtime-sr-android.aar` → `assets/odai-sr/cunny{0,1,2}.comp` (accompanied by `LICENSE` [LGPL-3.0], `GPL-3.0.txt`, `SOURCE.md`).<br>iOS: statically embedded as C byte array in `libODAIKitRealtimeSRCBridge.a` inside `kmp-realtime-sr-ios*.klib`; consumed by `kmp-video-cunny`. | Upstream CuNNy revision `906031bb00c15dd6a6bbbaa21c0eb0b724ca8437` (SHA-256 `d1ec82236af13bf2dbd23f9488ad69d3bdc3a3a1a8c471c4ca3d84ba710d9fda`). Full license texts and original shader source reside in `apple-cbridge/realtime-sr/notices/` (`LGPL-3.0.txt`, `GPL-3.0.txt`, `CuNNy.metal.txt`, `PROVENANCE.json`, `README.txt`) and `kmp/realtime-sr/src/androidMain/assets/odai-sr/`.<br>**Compliance boundary**: Internal distribution must retain both LGPL-3.0 and GPL-3.0 texts plus CuNNy copyright/source provenance. Because iOS statically links `libODAIKitRealtimeSRCBridge.a`, **external distribution outside the authorized organization** of apps including `kmp-realtime-sr` or `kmp-video-cunny` requires legal review (e.g., LGPL relinking compliance or omitting those two optional modules). |
| **Spatial 2× shader** (`PlaybackEnhancementSpatial.metal`, `spatial.comp`) | Internal UGreen provenance (`comp-uhplayersdk` commit `7d40dfe94f007c808c30cdb3b8004444f0405cdc`, no UHPlayerSDK link dependency) | Android: `kmp-realtime-sr-android.aar` → `assets/odai-sr/spatial.comp`.<br>iOS: embedded in `libODAIKitRealtimeSRCBridge.a`. | See `apple-cbridge/realtime-sr/notices/PROVENANCE.json` (`SHA-256: 68d3b5aab7138f336848a18f2475e90b3d6e6f299c5e0bc1106f5c472de5f99b`) and `kmp/realtime-sr/src/androidMain/assets/odai-sr/SOURCE.md`. |

---

## 4. OS System Libraries (Not Redistributed)

- **Apple iOS System Frameworks** (iOS 15+ compile floor; VideoToolbox SR gated at iOS 26+): `Foundation`, `AVFoundation`, `AVFAudio`, `CoreMedia`, `CoreVideo`, `CoreGraphics`, `CoreImage`, `CoreML`, `CryptoKit`, `ImageIO`, `Metal`, `Security`, `Vision`, `Speech`, `VideoToolbox`.
- **Android Platform SDK** (minSdk 26 / compileSdk 36): `android.media.*`, `android.opengl.*`, `android.speech.*`, `android.graphics.*`.

---

## 5. Automated Enforcement

`scripts/publish-kmp-nexus.sh` automatically validates every staged release build (`--dry-run` and `--upload`) against:
1. Exact 60-coordinate set equality (`12` Android + `12 × 4` KMP) and zero `-SNAPSHOT` references across all `.pom`, `.module`, and `maven-metadata.xml` files.
2. The exact external Maven dependency allowlist in Section 2 across both staged `.pom` files and Gradle Module Metadata (`.module` `variants[].dependencies` and `dependencyConstraints`); any undocumented external dependency fails the release.
3. Presence and byte-for-byte SHA-256 match of `assets/odai-sr/LICENSE`, `assets/odai-sr/GPL-3.0.txt`, `assets/odai-sr/SOURCE.md`, and shader files inside `kmp-realtime-sr-android-<version>.aar` (plus secondary LGPL-3.0-or-later `<license>` metadata on `kmp-realtime-sr` and `kmp-video-cunny` POMs).
4. Presence of `THIRD_PARTY_NOTICES.md`, `LICENSE`, and all five notice files under `apple-cbridge/realtime-sr/notices/`.
5. Presence of exactly one `<artifactId>-<version>-notices.zip` companion artifact in every one of the 60 staged Maven coordinates, declaration of `odai.notices.classifier` / `odai.notices.extension` in every POM, and byte-for-byte SHA-256 equality of the notice bundle members against the repository files (root `LICENSE`, `THIRD_PARTY_NOTICES.md`, Apple notices, and Android CuNNy/provenance assets).
