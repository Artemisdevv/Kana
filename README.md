<p align="center">
  <img src="docs/assets/kana-logo.png" width="128" alt="Kana">
</p>

<p align="center">
  <strong>Kana</strong>
</p>

<p align="center">
  Free and open-source ebook reader for Android.
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/github/license/Artemisdevv/Kana?color=green&label=License" alt="License"></a>
  <a href="https://kotlinlang.org/"><img src="https://img.shields.io/badge/Kotlin-blue?logo=kotlin" alt="Kotlin"></a>
</p>

## Download

Minimum supported Android version: API 24 (Android 7.0 Nougat).

Download the APK from [Kana v2.0.0](https://github.com/Artemisdevv/Kana/releases/tag/v2.0.0) or the [latest GitHub release](https://github.com/Artemisdevv/Kana/releases/latest). Open the APK on your Android device, allow installation from your browser or file manager if prompted, and tap **Install**. To update, install over your existing copy.

In Kana, use **Settings → Updates → Check for updates** to look for a newer release. Automatic checks are enabled by default. Downloads and installation require your approval.

See the [changelog](CHANGELOG.md) for what changed in each documented version.

> [!IMPORTANT]
> **Kana v1.2.0 and v1.2.1 users must update manually.** The built-in updater may crash. Download the [v1.2.2 APK](https://github.com/Artemisdevv/Kana/releases/download/v1.2.2/Kana-v1.2.2-vc8-minsdk24-release.apk) directly from GitHub and install it over your existing Kana installation.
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

- Import one or more DRM-free **EPUB, PDF, FB2, FB2.ZIP, MOBI or AZW3** files through the system file picker
- Keep a single Library entry for identical files, even under different names
- Browse by file type, search and sort in grid or list view
- Resume from your saved reading position on Home or revisit books in History
- Paginated reading and continuous scrolling
- Table of contents and bookmarks
- Highlights with notes, colors, copy, and dictionary lookup
- Adjust fonts, text size, spacing, margins and alignment in reflowable books
- Reader themes, fullscreen mode, and an optional battery indicator
- Full-book page numbers for reflowable EPUBs once pagination completes
- Light and dark themes, optional AMOLED black and Material You colors
- Offline dictionary (WordNet) and online dictionary (Wiktionary)
- Export books to a directory
- Search the web and read results in an expandable in-app browser sheet

### Backup & restore

Open **Settings → Data & storage → Backup & restore** to save your library, reading progress, history, bookmarks, highlights and preferences. Include book files for a portable copy, or choose a reading-data-only backup and keep the originals separately.

Choose what to restore. Kana merges by default. You can also replace selected data for books in the backup. To reconnect a missing book with its reading data, reimport the same original file. You can also relink supported external PDFs.

### Offline reading and privacy

Your library and reading data stay on your device unless you export or share them. Reading and the WordNet dictionary work offline without an account. Online lookups, web searches and update checks use the internet.

## Known limitations

- Drop caps (oversized opening letters) may render incorrectly and overlap surrounding text in certain EPUBs. Disabling publisher formatting does not currently resolve this issue.


## Building from source

Use JDK 17 and install Android SDK Platform 37.0 and Android SDK Build-Tools 36.0.0. Set `ANDROID_HOME` to the SDK directory or open this project in Android Studio and let it configure the local SDK path. The app supports API 24 and up and targets API 36.

On Windows:

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

On macOS or Linux:

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`.

The release build uses the permanent signing key configured in the local, ignored `keystore.properties` file. See the [release build and distribution guide](docs/RELEASING.md) for build variants, signing, versioning and APK verification.

See the [architecture overview](docs/ARCHITECTURE.md), [data model](docs/DATA_MODEL.md), and [backup format status](docs/BACKUP_FORMAT.md) for developer documentation.

## Contributing

Report bugs and suggest improvements using [GitHub Issues](https://github.com/Artemisdevv/Kana/issues).

## Credits

- [Readium Kotlin Toolkit](https://github.com/readium/kotlin-toolkit) (BSD-3-Clause) — EPUB parsing and navigation
- [AndroidX / Jetpack](https://developer.android.com/jetpack) (Apache-2.0) — Compose, Room, DataStore, and other libraries
- [Kotlin](https://kotlinlang.org/) (Apache-2.0) — programming language
- [Open English WordNet 2025 Plus](https://en-word.net/) (CC BY 4.0), derived from [Princeton WordNet](https://wordnet.princeton.edu/) (WordNet license) — adapted offline dictionary data and inflection exceptions
- [Wiktionary](https://dictionaryapi.dev/) (CC BY-SA) — online dictionary lookups
- Bundled fonts (SIL Open Font License 1.1): Inter, JetBrains Mono, Lora, Literata, Atkinson Hyperlegible
- OpenDyslexic (CC BY 3.0 and Bitstream)
- [Noto Sans CJK JP](https://fonts.google.com/noto/specimen/Noto+Sans+CJK+JP) (SIL Open Font License 1.1) — launcher icon glyph

See `app/src/main/assets/licenses/` and the bundled font `OFL.txt` files for license texts.

## License

[GPL-3.0-only](LICENSE)

Copyright (C) 2026 Artemisdevv.

Distributed modified versions of Kana must comply with GPLv3: the entire work must be licensed under GPLv3, corresponding source code must be made available to recipients, and modified versions must be marked as changed. This license does not permit incorporating Kana into proprietary programs.
