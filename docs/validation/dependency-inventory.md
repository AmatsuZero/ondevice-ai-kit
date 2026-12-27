# GitLab / GitHub dependency inventory

Both CI jobs resolve the same dependency inputs at the checkout they scan.
GitLab uploads CycloneDX 1.5 reports; GitHub uploads a Dependency Submission
snapshot on a push to `main`. Pull requests generate downloadable artifacts
with read-only permissions. The GitHub submit job takes the artifact from the
same run and does not check out or execute repository code.

## Coverage

- Gradle: released Android runtime classpaths for standalone SDK modules
  (including backends) and the default Android Demo. KMP and the shared Demo
  use their Android runtime classpaths. This includes resolved transitive
  Maven dependencies and the Sherpa KMP module. The inventory stages only the
  pinned Sherpa POM, the same Maven metadata used by the build fixture with
  the validated AAR. The build and test jobs still require the actual AAR. A module missing its expected
  classpath or any unresolved non-constraint dependency fails the job.
- SwiftPM: the pinned public Swift packages in
  `native/apple-mlx/Package.resolved`. The lock records package identities and
  versions (or revisions), with no dependency edges or directness.
- Gradle project modules are not emitted as third-party packages. A package
  introduced by another project module is transitive unless also declared
  directly by the module being reported.
- This inventory does not inspect the bytes of an APK, AAR, XCFramework or
  model. It omits embedded native libraries, Kotlin/Native Gradle classpaths,
  build tools, test dependencies, CocoaPods and opt-in configurations that
  are not enabled by this job. Compare with release provenance before using
  it as the composition of a shipped binary. Platform advisory matching
  may cover a subset of the reported ecosystems.

## Generate and verify

With the Android SDK and this project's JDK installed, run
`bash scripts/dependency-inventory.sh`. With an existing pinned Sherpa
repository, supply `SHERPA_REPO=/path/to/m2`. Pass `--offline` if Gradle's
cache already contains the required metadata and dependencies.

The default output is `build/dependency-inventory/`, containing the resolved
Gradle graph, inventory counts, and CycloneDX reports. Supply both
`--sha "$(git rev-parse HEAD)"` and `--ref refs/heads/main` to also export
a GitHub snapshot locally. This command never submits artifacts.

After merging, verify the default-branch pipeline uploads its reports and
GitLab **Secure → Dependency List** shows dependencies from that pipeline.
GitLab must support ingesting CycloneDX into Dependency List. In GitHub,
verify the main workflow's submit job succeeds and **Insights → Dependency
graph** shows the submitted packages. Dependabot alerts are configured
separately. A successful local export or pull-request build does not prove
default-branch ingestion.
