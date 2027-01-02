# Architecture

Kana is a multi-module Android ebook and PDF reader. The app uses Kotlin, Jetpack Compose and Material 3 for its interface; AndroidX Room (schema v9) for the local catalog and reading records; Preferences DataStore and PDF `SharedPreferences` for settings; Readium Kotlin Toolkit 3.4.0 for EPUB parsing and navigation; an isolated PDFium process (`:reader-pdf`) for PDF viewing; and a local conversion pipeline (`:book-formats`) for FB2, FB2.ZIP, MOBI, and AZW3 books. The project targets Android API 36, compiles against API 37, and supports API 24 and later (with PDF functionality automatically disabled below API 26). The Android Gradle Plugin, Kotlin, and library versions are listed in `gradle/libs.versions.toml`.

## Application structure

```text
Compose UI (onboarding, app shell, library, history, settings)
        │ book IDs and user actions
        ▼
LibraryRepository ───── ReaderAppearanceSettings / PDF prefs
        │
        ├── Room / SQLite (v9) + app-private books & cover thumbnails
        ├── :book-formats (FB2/FB2.ZIP + isolated libmobi JNI → EPUB 3)
        ├── :reader-pdf (isolated PDFium process, API 26+)
        ├── data/backup (.kanabk ZIP64 export/restore + roll-forward journal)
        ├── data/update (GitHub Releases checker + cached release notes)
        └── EpubEngine ── Readium Publication ── EPUB Navigator Fragment
                                                   └── dual-worker pagination
                                                       (optional :readium-pagination)
```

`EBookReaderApplication` owns process-level setup, startup restore recovery, and background operation state. `ReaderShell` hosts the Compose destinations and connects UI actions to the library, backup, updater, and settings state. Screen and reader classes own presentation behavior; repositories and storage helpers coordinate persistence and file operations.

| Component | Responsibility |
| --- | --- |
| `:app` (`app/`) | Android application module, Compose UI, Room database, backup/restore engine, updater, resources, tests, and build variants (`debug`, `release`, `performance` / `Kana Perf`). |
| `:book-formats` (`book-formats/`) | Local DRM-free format identification and normalization of FB2, FB2.ZIP, MOBI, and AZW3 into durable EPUB 3 publications, with an isolated `libmobi` JNI service. |
| `:reader-pdf` (`reader-pdf/`) | Isolated-process PDFium parser and PDF reader activity with crash containment, recovery, search, zoom/pan, and API 26+ capability gating. |
| `:readium-pagination` (`tools/readium-pagination/`) | Optional Gradle module included when `-PreadiumSnapshot=true` is passed; compiles the patched Readium 3.4.0 navigator for snapshot-based pagination across all build types. |
| `feature/home`, `feature/library`, `feature/history`, `feature/onboarding`, `feature/settings` | Compose screens, SHA-256 pull-to-refresh folder discovery, onboarding background restore → Home, and settings/updater UI. |
| `feature/reader` | `ReaderActivity`, Readium navigator lifecycle, reader controls, saved positions, bookmarks/highlights, offline/online dictionary, and dual-worker full-book pagination. |
| `data/library` | Room entities and DAOs, catalog queries, import/export, bookmarks, highlights, unresolved positions, external PDF history, and pagination cache access. |
| `data/backup` | Portable `.kanabk` ZIP64 writer/reader, deduplicated book and cover thumbnail archiving, foreground service execution, and roll-forward restore journal. |
| `data/update` | GitHub Releases update checker, APK download/verification, and GitHub-sourced in-app release notes with local caching and bundled fallback. |
| `data/preferences` | Global reader appearance and library preferences backed by Preferences DataStore. |
| `data/storage` | Digest-based filenames, safe file operations, cover thumbnail storage, and export naming. |
| `publication` | Readium publication opening, saved locator conversion, chapter presentation, and resource lifetime handling. |
| `app/src/main/assets/` | Offline OEWN 2025 Plus dictionary, bundled fonts, and third-party license notices. |
| `docs/` | Public developer, backup/restore, and release documentation, screenshots, and logo. |
| `app/schemas/` | Exported Room schemas (`1.json`–`9.json`) used to review and test database migrations. |

## Import, conversion, and storage

The system document picker or Library pull-to-refresh folder discovery supplies URIs. Kana streams contents into app-owned storage while computing a SHA-256 digest, identifies the format, validates native EPUB/PDF inputs, or converts FB2/FB2.ZIP/MOBI/AZW3 locally through `:book-formats` into a normalized EPUB 3 while retaining the original source for export and sharing. Pull-to-refresh discovery skips files already present in the library by SHA-256 content hash, even when renamed or moved.

The content digest identifies the immutable payload and is unique in the catalog. Reimporting identical bytes reuses the existing book; if a payload is missing, importing matching bytes relinks the existing entry. Room stores metadata and relationships; book bytes and derived cover thumbnails live in app-private storage. File and database mutations are coordinated by `LibraryRepository` under a process-wide backup/mutation gate.

## Readers and pagination

- **EPUB and converted ebooks:** `EpubEngine` opens the local EPUB as a Readium `Publication`, displayed by `EpubNavigatorFragment` in `ReaderActivity`. Remote resource requests are disabled. Background full-book pagination schedules up to two workers (with adaptive fallback) to measure reflowable page counts and caches them by book digest and effective layout without replacing the foreground navigator's durable reading position. Passing `-PreadiumSnapshot=true` replaces the stock Maven `readium-navigator` with `:readium-pagination` and `app/src/readiumSnapshot/kotlin` for snapshot-assisted pagination.
- **PDF (`:reader-pdf`):** On Android 8.0 (API 26) and later, PDF parsing and rendering run in an isolated Android process (`PDFium` via `PdfiumAndroidKt`), isolating crashes and allowing recovery without restarting the main app. On Android 7.0–7.1 (API 24–25), PDF functionality is automatically disabled while all ebook features remain available.

## Persistence, backup, and updates

- **Room (v9)** stores imported-file records, books, reading state, unresolved positions, external PDF history, bookmarks, highlights, and derived pagination counts. See [the data model](DATA_MODEL.md).
- **Preferences DataStore** stores global app and EPUB appearance/layout settings; `pdf_reader` `SharedPreferences` stores PDF viewer settings.
- **Portable backups (`.kanabk`)** export and restore books, deduplicated cover thumbnails, reading progress, history, bookmarks, highlights, and allowlisted preferences in a ZIP64 container with roll-forward journal recovery. See [backup v1](backup-v1.md), [restore v1](restore-v1.md), and [Android backup workflow](backup-phase3.md).
- **Updates and release notes** query public GitHub Releases without sign-in; in-app release notes are fetched from GitHub with local caching and a bundled fallback.

## Build and contribution

Use JDK 17 and the Android SDK/NDK/CMake components described in [Building from source](../README.md#building-from-source). Build variants (`debug`, `release`, `performance` / `Kana Perf`), `-PreadiumSnapshot=true`, and signed release packaging are documented in [Releasing](RELEASING.md). Unit tests are in `app/src/test`, `book-formats/src/test`, and `reader-pdf/src/test`; Android instrumentation tests are in `androidTest` source sets.
