# Source checks

Run from the repository root. CI uses the same lint checks.

| Command | Requirements | Enforced scope |
| --- | --- | --- |
| `make lint-python` | uv, or a Ruff executable provided as `RUFF=...` | Syntax and undefined-name checks for `tools/` and `scripts/` |
| `make lint-swift` | SwiftLint 0.65.1; on macOS, `bash tools/install-swiftlint.sh <bin-dir>` installs a verified copy | Apple SDK, Swift CBridge files and the iOS Demo |
| `make lint-kotlin` | JDK 17+ and the Gradle Wrapper | SDK and Demo source sets and their Gradle scripts; no Android SDK required |

Kotlin enforces a small ktlint rule set that passes on the existing tree. To review the remaining formatting debt, run `./gradlew -p gradle/lint spotlessCheck -PodaiLintFull=true --continue`. That report is outside the merge gate. The separate copyright checks used by documentation builds remain in place.

SwiftLint checks the configured rules in strict mode without a baseline. Fix any reported violation before merging. GitHub Actions and GitLab CI run the same lint script in the official SwiftLint Linux image. When upgrading SwiftLint, update the pinned image digest in both CI configurations, the script's version check, and the macOS installer.

SAST results are independent of lint results. On GitHub, verify an analysis for the relevant commit and language in Code Scanning. On GitLab, verify that the default branch's `semgrep-sast` job completed and uploaded `gl-sast-report.json` as a SAST report. Zero alerts can be a valid result.

GitHub CodeQL scans Python without a build, compiles the default KMP Android variants and Android Core for Kotlin, and builds the `native/apple` Swift package for Swift. The compiled-language jobs cover what those builds actually compile; they do not cover iOS-only Kotlin sources, the demo apps, optional backends, or separate Apple packages.

GitLab's current deployment uses a native ARM64 analyzer selected by the `ODAI_SAST_IMAGE` project variable. If the project moves to a Linux amd64 Docker Runner, use the official template image and remove the ARM64-only override and signature compatibility step. Do not copy internal image addresses or registry credentials into workflows.
