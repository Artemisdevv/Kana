# Building and releasing

This guide describes the build configuration in the repository. Release publication is performed through GitHub Releases; this document does not publish a release automatically.

## Prerequisites

- JDK 17
- Android SDK Platform 37
- Android SDK Build-Tools with `aapt` and `apksigner` (the project README specifies Build-Tools 36.0.0)
- Android NDK `28.2.13676358` and CMake `3.22.1` (for native libraries in `:book-formats` and `:reader-pdf`)
- Android SDK location available to Gradle through Android Studio configuration or `ANDROID_HOME`
- Staged Readium 3.4.0 navigator sources (via `tools/readium-pagination/stage-source.ps1`) when building with `-PreadiumSnapshot=true` (required by `release.ps1`; see [Readium pagination snapshot](../tools/readium-pagination/README.md))
- For a production release build, the permanent release keystore and local `keystore.properties`

Dependency and plugin versions are centralized in `gradle/libs.versions.toml`. The Gradle wrapper is the supported way to invoke the build.

## Build variants

| Variant | Purpose | Signing and optimization |
| --- | --- | --- |
| `debug` | Local development and instrumentation | Debuggable, `.debug` application ID suffix, Android debug key. |
| `release` | Production APK or app bundle | Minification and resource shrinking enabled; requires the configured permanent release key when packaging. |
| `performance` (`Kana Perf`) | Non-debuggable performance qualification | Minified and resource-shrunk with `.debug` application ID suffix and dedicated `Kana Perf` label/icon (`app/src/performance/`); uses the debug key and is not a distributable production release. |

Passing `-PreadiumSnapshot=true` includes `:readium-pagination` and `app/src/readiumSnapshot/kotlin` for all build types (`debug`, `performance`, and `release`). Without the property, Gradle builds against the stock Maven `readium-navigator` artifact and `app/src/readiumStock/kotlin`.

Useful commands:

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest :app:lintDebug
./gradlew :app:assemblePerformance -PreadiumSnapshot=true
```

On Windows, use `.\gradlew.bat` in PowerShell in place of `./gradlew`.

## Release signing

Release packaging requires `keystore.properties` in the repository root. The file provides `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`; `storeFile` identifies the private keystore. Keep both the properties file and keystore private and out of version control. A placeholder is provided in [`keystore.properties.example`](../keystore.properties.example). Do not place credential values in source, documentation, build logs, or release notes.

The Gradle release packaging tasks fail early if the configured keystore or required properties are missing. Use the same permanent signing identity for updates to an installed production app.

## Versioning

The Android version is declared in `app/build.gradle.kts`:

- `versionName` is the user-facing semantic version, such as `1.1.0`.
- `versionCode` is the monotonically increasing integer used by Android and the updater.
- `minSdk` contributes to the published APK filename.

Published release tags use `vMAJOR.MINOR.PATCH`; the tag without `v` should match `versionName`. Increase `versionCode` for every distributed update.

## Build and verify a release APK

On Windows, `release.ps1` runs the JVM unit tests and builds the release APK with `-PreadiumSnapshot=true` (`:app:testDebugUnitTest :app:assembleRelease -PreadiumSnapshot=true`), checks that there is one universal APK, verifies its signature and certificate, and checks package ID, version, minimum SDK, and debuggable status. Stage Readium 3.4.0 sources with `tools/readium-pagination/stage-source.ps1` before running `release.ps1`. It writes the APK and SHA-256 sidecar under the ignored `releases/` directory and refuses to overwrite an artifact with the same versioned filename.

```powershell
.\release.ps1
```

For manual packaging, Gradle requires local signing configuration (and staged Readium sources when passing `-PreadiumSnapshot=true`):

```bash
./gradlew :app:assembleRelease -PreadiumSnapshot=true
```

Before distribution, verify the APK with Android SDK `apksigner`, confirm its package and version metadata with `aapt`, and calculate a SHA-256 checksum. Smoke-test the signed build on supported Android versions and check that an in-place update preserves app data.

## Distribution

Publish a stable GitHub Release with a `vMAJOR.MINOR.PATCH` tag and one universal APK asset named:

```text
Kana-v<VERSION>-vc<CODE>-minsdk<API>-release.apk
```

The asset name, tag, APK metadata, and version values must agree. Add concise release notes and provide the APK checksum. The in-app updater discovers stable GitHub Releases and expects the matching asset naming convention. Confirm the published release and downloadable asset after upload.
