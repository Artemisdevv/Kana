# Kana native ebook extraction

## Provenance

Kana uses [libmobi v0.12](https://github.com/bfabiszewski/libmobi/tree/85dcfe803fc2a21020ddcf15c3eb66b93d388add), commit `85dcfe803fc2a21020ddcf15c3eb66b93d388add`. The C and header files in `src/main/cpp/libmobi` are byte-for-byte copies of their upstream `src/` counterparts. The source import used a shallow HTTPS clone of tag v0.12, a Git object consistency check and per-file comparisons to the pinned Git tree. This verification is not a claim of an upstream signature.

To repeat the comparison from this module's directory in PowerShell, use a clean scratch directory for the upstream checkout.

```powershell
$upstream = Join-Path $env:TEMP ("kana-libmobi-" + [guid]::NewGuid())
git -c core.autocrlf=false clone --branch v0.12 --depth 1 --single-branch https://github.com/bfabiszewski/libmobi.git $upstream
if ((git -C $upstream rev-parse HEAD) -ne '85dcfe803fc2a21020ddcf15c3eb66b93d388add') { throw "Different version" }
git -C $upstream fsck --full
if ($LASTEXITCODE) { throw "Git verification failed" }
Get-ChildItem src/main/cpp/libmobi -File | ForEach-Object {
    if ((git hash-object --no-filters $_.FullName) -ne (git -C $upstream rev-parse "HEAD:src/$($_.Name)")) {
        throw "Different content in $($_.Name)"
    }
}
```

Only the parser, metadata, reconstruction, XML writer and their supporting files are used. The native library uses Android's system zlib. No bundled miniz, libxml2, executable tools, encryption implementation or runtime downloads are required. Kana's CMake target explicitly undefines USE_ENCRYPTION. Defining this macro to zero would still enable upstream conditional code.

## Building and replacing the native library

The APK contains `assets/licenses/kana-mobi-source.zip`. Unzip it to obtain the exact native library sources, the JNI caller and the build instructions. The standalone native build needs the Android NDK 28.2.13676358, CMake 3.22.1 and Ninja. Adjust the following PowerShell SDK path for your installation. Run from the module directory or the extracted source directory.

```powershell
$sdk = Join-Path $env:LOCALAPPDATA "Android/Sdk"
$tools = Join-Path $sdk "cmake/3.22.1/bin"
$toolchain = Join-Path $sdk "ndk/28.2.13676358/build/cmake/android.toolchain.cmake"
foreach ($abi in 'arm64-v8a','armeabi-v7a','x86','x86_64') {
    & "$tools/cmake.exe" -S src/main/cpp -B "out/$abi" -G Ninja "-DCMAKE_MAKE_PROGRAM=$tools/ninja.exe" "-DCMAKE_TOOLCHAIN_FILE=$toolchain" "-DANDROID_ABI=$abi" -DANDROID_PLATFORM=android-24 -DCMAKE_BUILD_TYPE=Release
    if ($LASTEXITCODE) { throw "Configuration failed for $abi" }
    & "$tools/cmake.exe" --build "out/$abi" --target kana_mobi
    if ($LASTEXITCODE) { throw "Build failed for $abi" }
}
```

To relink, edit or replace the library files and rebuild `libkana_mobi.so` for each target. Keep the JNI contract in `mobi_jni.c`. In a matching Kana source checkout, substitute the changed native source directory under `book-formats/src/main/cpp` and run `gradlew.bat :app:assembleDebug` from the checkout root. Alternatively replace the corresponding uncompressed `lib/<abi>/libkana_mobi.so` entries in a copy of the APK with the standalone outputs, realign with Android SDK Build Tools `zipalign -P 16 -f 4`, and sign the aligned APK with `apksigner sign` and your own key. Use a separate test device or emulator for a differently signed APK. The distributor's private key is unnecessary. No Kotlin or Android dependency is needed to build the standalone C shared library.

## Distribution

The upstream library is copyright Bartek Fabiszewski and licensed under LGPL-3.0-or-later. Kana's JNI glue is GPL-3.0. The library's notices, LGPLv3 and GPLv3 texts travel with the APK. The APK source archive provides the library source and the complete code needed to relink the replaceable native shared object. Keep that archive, the license notices and instructions in distributed packages. Do not restrict modifications, relinking or reverse engineering for debugging library modifications. Distributors must also make matching full Kana source and build scripts available under Kana's GPL terms with each distributed binary, including all local changes. The native archive alone does not replace the full application source distribution.

## Parser contract

Only the isolated service loads `libkana_mobi.so`. A JNI call duplicates the read-only descriptor, owns its own stream and libmobi objects, copies reconstructed parts through synchronous byte-array callbacks, then frees the raw markup, book and stream. The caller owns its original descriptor. No native pointer is persisted. Callers must discard any partial callbacks when the final status is negative or the worker exits unexpectedly.

The status is 0 for legacy, 1 for a hybrid's legacy rendition, 2 for a standalone KF8 extraction, -1 for invalid data, -2 for protected data, -3 for unsupported variants and -4 for resource limits. The loader selects the legacy rendition before loading hybrid files. Both headers are checked before text extraction.

The native layer accepts regular files up to 96 MiB, a monotone Palm record directory with up to 32,768 records and an 8 MiB maximum record. It caps declared and reconstructed text at 16 MiB, individual emitted resources at 8 MiB, emitted parts at 2,048, total emitted data at 64 MiB and EXTH metadata at 1,024 headers and 1 MiB. A single metadata field may use up to 64 KiB. A single-worker cumulative allocation budget of 384 MiB covers direct malloc, calloc, realloc and strdup requests linked from the native target, including reallocations. This budget is separate from Java memory and indirect system allocations. The isolated process and its host timeout remain necessary.

## Host normalization and recovery

The wire type prefixes m, f and r distinguish reconstructed markup, flows and resources. Numeric IDs are local to their collection. The service owns one request at a time using a Binder token. Only the owning token can abort it. Host imports stream parts into a private unlinked scratch file, index one document at a time and replay the identical bytes in order to emit chapters. Never retain DOM handles across these passes. The preorder traversal must agree in both passes.

Version 1 includes the original converter and the first correctness fixes. Version 2 introduces collection-aware references and staged replay. Increment ConversionVersion whenever generated publication bytes or locator semantics change. A version change alone never upgrades a healthy copy. A missing or damaged copy may be regenerated from the exact original. When the ZIP changes, only a matching ordered chapter fingerprint permits reusing native positions. Unproven positions are archived. Highlights may be matched by unique quote and context in the same spine slot and resource. Preserve all unmatched records.

## Mandatory instrumentation fixtures

NativeFixtures.kt in src/androidTest constructs original Palm databases from invented text and an inline single-pixel PNG also used by Kana's synthetic tests. No external publications are required. The legacy database has one or more plain PalmDOC records. Hybrid EXTH 121 points past a BOUNDARY record to a second header. Standalone KF8 uses an FDST with an SVG flow numbered 1 and a separate PNG resource numbered 1. Protected and truncated cases are derived in memory. These generators and MandatoryFormatTest are test-only and do not belong in main assets or the native source archive.

Run from the repository root on a connected Android test device in PowerShell.

~~~powershell
.\gradlew.bat :book-formats:connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=com.artemis.ebookreader.formats.MandatoryFormatTest,com.artemis.ebookreader.formats.MobiExtractionTest#parserProcessDeathDuringOutputIsRecoverable,com.artemis.ebookreader.formats.ConversionCorrectnessTest"
~~~

Require all selected methods to execute with zero skips. Missing generators break test compilation. The optional published corpus in build/mobi-fixtures remains separate. Record its skips independently. Repeat on API 24-28 and API 29 or newer, including rapid cancel and rebind.
