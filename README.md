<p align="center">
  <img src="docs/assets/kana-logo.png" width="128" alt="Kana">
</p>

<p align="center">
  <strong>Kana</strong>
</p>

<p align="center">
  A free, open-source ebook and PDF reader for Android. Read offline without an account.
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/github/license/Artemisdevv/Kana?color=green&label=License" alt="License"></a>
  <a href="https://kotlinlang.org/"><img src="https://img.shields.io/badge/Kotlin-blue?logo=kotlin" alt="Kotlin"></a>
</p>

## Download

Download the APK from [Kana v2.1.2](https://github.com/Artemisdevv/Kana/releases/tag/v2.1.2) or the [latest GitHub release](https://github.com/Artemisdevv/Kana/releases/latest). Open the APK on your Android device, allow installation from your browser or file manager if prompted, and tap **Install**. To update, install over your existing copy.

In Kana, open **Settings → Updates → Check for updates**. Automatic checks are enabled by default. You choose when to download and install an update. In-app release notes are fetched from GitHub with local caching and a bundled fallback.

See the [changelog](CHANGELOG.md) for release notes.

### Android compatibility

**Minimum Android version:** Android 7.0 (API 24) or later.

**PDF viewing on Android 7.0 and 7.1:** The bundled native PDF engine requires system functions introduced in Android 8.0 (API 26). Starting with v2.1.0, Kana retains Android 7.0 (API 24) support and automatically disables PDF functionality on devices running Android 7.0 or 7.1. EPUB, FB2, MOBI, and AZW3 reading and all other app features remain fully functional on Android 7.0 and 7.1.

Older Kana releases remain available on [GitHub Releases](https://github.com/Artemisdevv/Kana/releases) for users of older Android devices.

### Updating from Kana v1.2.0 or v1.2.1

> [!IMPORTANT]
> **Update manually.** The built-in updater may crash. Download the [v1.2.2 APK](https://github.com/Artemisdevv/Kana/releases/download/v1.2.2/Kana-v1.2.2-vc8-minsdk24-release.apk) directly from GitHub and install it over your existing Kana installation.
>
> **Do not uninstall Kana or clear its data.** Installing over your existing installation preserves your library, reading progress and preferences.

## Screenshots

<p align="center">
  <img src="docs/assets/screenshots/screenshot-home.png" alt="Home" width="150">
  <img src="docs/assets/screenshots/screenshot-library.png" alt="Library" width="150">
  <img src="docs/assets/screenshots/screenshot-history.png" alt="History" width="150">
  <img src="docs/assets/screenshots/screenshot-settings.png" alt="Settings" width="150">
  <img src="docs/assets/screenshots/screenshot-reader.png" alt="Reader" width="150">
</p>

## Features

### Library

Import one or more DRM-free **EPUB, PDF, FB2, FB2.ZIP, MOBI or AZW3** files with Android’s file picker, or pull to refresh in the Library to discover new books from your folder while skipping files already present by SHA-256 content hash (even when renamed or moved). Kana keeps one Library entry for identical files, even when their names differ.

Search, sort and filter by format in grid or list view. Resume reading from Home, revisit books in History or export books to a folder.

### Ebook reading

- Read EPUBs and other ebooks page by page or scroll continuously. Navigate by table of contents, save bookmarks and return to your last reading position.
- Highlight text in different colors, add notes, copy passages and look up words. Search the web in an expandable browser sheet.
- Customize fonts, text size, line and paragraph spacing, margins and alignment in reflowable books. Reflowable EPUBs show full-book page numbers once pagination finishes.
- Choose a reading theme such as Warm Paper, Soft Dark or AMOLED Black. Read fullscreen and optionally show the battery indicator. The app also supports light and dark modes, AMOLED black and Material You colors.

### PDF reading

Open a PDF from your Library or another app. Switch between continuous scrolling and page-by-page reading, zoom and pan, jump to a page or search the document’s text. Kana remembers your reading position and can save positions for external PDFs when you enable **External PDF history**.

Kana processes PDFs in an isolated Android process. If the parser stops, the reader can reopen the document without restarting the app.

### Backup & restore

Open **Settings → Data & storage → Backup & restore** (or restore a backup during first-launch onboarding, which continues in the background and navigates to Home). A **Full backup** includes book files, deduplicated book cover thumbnails, reading progress, history, bookmarks, highlights and preferences. A **Reading data backup** leaves out the book files, so keep the originals separately.

Choose what to restore from a `.kanabk` file. Kana merges your selection by default. You can explicitly replace selected records for books in the backup. Reimport the same original file to reconnect missing books with their reading data, or relink a matching external PDF.

### Offline reading and privacy

Your library and reading data stay on your device. Reading and the WordNet dictionary work offline. Online dictionary lookups, web searches and update checks use the internet. You can turn off automatic online definitions and update checks in Settings.

Backups are unencrypted. Keep them private and restore only trusted files. Your chosen storage provider may sync backups or exports.

## Known limitations

- Drop caps (oversized opening letters) may render incorrectly and overlap surrounding text in certain EPUBs. Disabling publisher formatting does not currently resolve this issue.

## Building from source

Use JDK 17 and install Android SDK Platform 37, Build-Tools 36.0.0, NDK 28.2.13676358 and CMake 3.22.1. Set `ANDROID_HOME` to the SDK directory or open this project in Android Studio and let it configure the local SDK path. The v2.1.2 build targets API 36.

On Windows:

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

On macOS or Linux:

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

To build with the Readium 3.4.0 pagination snapshot module used in release builds, stage the Readium sources first (see [Readium pagination snapshot](tools/readium-pagination/README.md)) and pass `-PreadiumSnapshot=true` to Gradle.

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`.

The release build uses the permanent signing key configured in the local, ignored `keystore.properties` file. See the [release build and distribution guide](docs/RELEASING.md) for build variants, signing, versioning and APK verification.

See the [architecture overview](docs/ARCHITECTURE.md), [data model](docs/DATA_MODEL.md), [backup format](docs/backup-v1.md), and [restore specification](docs/restore-v1.md) for developer documentation.

## Contributing

Report bugs and suggest improvements using [GitHub Issues](https://github.com/Artemisdevv/Kana/issues).

## Credits

- [Readium Kotlin Toolkit](https://github.com/readium/kotlin-toolkit) (BSD-3-Clause) — EPUB parsing and navigation
- [PDFium](https://pdfium.googlesource.com/pdfium/) (BSD-style license) and [PdfiumAndroidKt](https://github.com/johngray1965/PdfiumAndroidKt) (Apache-2.0) — PDF rendering and Android bindings
- [libmobi](https://github.com/bfabiszewski/libmobi) (LGPL-3.0-or-later) — MOBI and AZW3 parsing
- [jsoup](https://jsoup.org/) (MIT) — HTML parsing
- [AndroidX / Jetpack](https://developer.android.com/jetpack) (Apache-2.0) — Compose, Room, DataStore, and other libraries
- [Kotlin](https://kotlinlang.org/) (Apache-2.0) — programming language
- [Open English WordNet 2025 Plus](https://en-word.net/) (CC BY 4.0), derived from [Princeton WordNet](https://wordnet.princeton.edu/) (WordNet license) — adapted offline dictionary data and inflection exceptions
- [Wiktionary](https://dictionaryapi.dev/) (CC BY-SA) — online dictionary lookups
- Bundled fonts (SIL Open Font License 1.1): Atkinson Hyperlegible, Bitter, EB Garamond, IBM Plex Sans, Inter, JetBrains Mono, Literata, Lora, Source Sans 3, Source Serif 4
- OpenDyslexic (CC BY 3.0 and Bitstream)
- [Noto Sans CJK JP](https://fonts.google.com/noto/specimen/Noto+Sans+CJK+JP) (SIL Open Font License 1.1) — launcher icon glyph

See the [app licenses](app/src/main/assets/licenses/), [ebook format licenses](book-formats/src/main/assets/licenses/) and bundled font `OFL.txt` files. The [book-formats guide](book-formats/README.md) explains how to obtain and build the bundled libmobi source.

## License

[GPL-3.0-only](LICENSE)

Copyright (C) 2026 Artemisdevv.

Distributed modified versions of Kana must comply with GPLv3: the entire work must be licensed under GPLv3, corresponding source code must be made available to recipients, and modified versions must be marked as changed. This license does not permit incorporating Kana into proprietary programs.
