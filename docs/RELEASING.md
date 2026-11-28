# Building and releasing

This guide describes the build configuration in the repository. Release publication is performed through GitHub Releases; this document does not publish a release automatically.

## Prerequisites

- JDK 17
- Android SDK Platform 37
- Android SDK Build-Tools with `aapt` and `apksigner` (the project README specifies Build-Tools 36.0.0)
- Android SDK location available to Gradle through Android Studio configuration or `ANDROID_HOME`
- For a production release build, the permanent release keystore and local `keystore.properties`

Dependency and plugin versions are centralized in `gradle/libs.versions.toml`. The Gradle wrapper is the supported way to invoke the build.

## Build variants

| Variant | Purpose | Signing and optimization |
| --- | --- | --- |
| `debug` | Local development and instrumentation | Debuggable, `.debug` application ID suffix, Android debug key. |
| `release` | Production APK or app bundle | Minification and resource shrinking enabled; requires the configured permanent release key when packaging. |
| `performance` | Non-debuggable performance qualification | Minified and resource-shrunk; uses the debug key and is not a distributable production release. |

Useful commands:

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest :app:lintDebug
./gradlew :app:assemblePerformance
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

On Windows, `release.ps1` runs the JVM unit tests, builds the release APK, checks that there is one universal APK, verifies its signature and certificate, and checks package ID, version, minimum SDK, and debuggable status. It writes the APK and SHA-256 sidecar under the ignored `releases/` directory. It refuses to overwrite an artifact with the same versioned filename.

```powershell
.\release.ps1
```

For manual packaging, Gradle requires local signing configuration:

```bash
./gradlew :app:assembleRelease
```

Before distribution, verify the APK with Android SDK `apksigner`, confirm its package and version metadata with `aapt`, and calculate a SHA-256 checksum. Smoke-test the signed build on supported Android versions and check that an in-place update preserves app data.

## Distribution

Publish a stable GitHub Release with a `vMAJOR.MINOR.PATCH` tag and one universal APK asset named:

```text
Kana-v<VERSION>-vc<CODE>-minsdk<API>-release.apk
```

The asset name, tag, APK metadata, and version values must agree. Add concise release notes and provide the APK checksum. The in-app updater discovers stable GitHub Releases and expects the matching asset naming convention. Confirm the published release and downloadable asset after upload.
