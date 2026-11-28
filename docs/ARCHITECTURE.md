# Architecture

Kana is a single-module Android EPUB reader. The app uses Kotlin, Jetpack Compose and Material 3 for its interface; AndroidX Room for the local catalog and reading records; Preferences DataStore for settings; and Readium Kotlin Toolkit 3.4.0 for EPUB parsing and navigation. The project targets Android API 36, compiles against API 37, and supports API 24 and later. The Android Gradle Plugin, Kotlin, and library versions are listed in `gradle/libs.versions.toml`.

## Application structure

```text
Compose UI (app shell, library, settings)
        │ book IDs and user actions
        ▼
LibraryRepository ───── ReaderAppearanceSettings
        │                         │
        ├── Room / SQLite         └── Preferences DataStore
        ├── app-private EPUB files
        └── EpubEngine ── Readium Publication ── EPUB Navigator Fragment
```

The app is organized by feature and responsibility rather than separate Gradle modules. `EBookReaderApplication` owns process-level setup. `ReaderShell` hosts the Compose destinations and connects UI actions to the library and settings state. Screen and reader classes own presentation behavior; repositories and storage helpers coordinate persistence and file operations.

| Component | Responsibility |
| --- | --- |
| `app/` | Android application module, resources, tests, manifest, and build variants. |
| `feature/home`, `feature/library`, `feature/history`, `feature/settings` | Compose screens and screen-specific interactions. |
| `feature/reader` | Reader activity, Readium navigator lifecycle, reader controls, saved positions, and background full-book pagination. |
| `data/library` | Room entities and DAOs, catalog queries, import/export of EPUB files, bookmarks, highlights, reading records, and pagination cache access. |
| `data/preferences` | Global reader appearance and library preferences backed by Preferences DataStore. |
| `data/storage` | Digest-based filenames, safe file operations, and export naming. |
| `publication` | Readium publication opening, saved locator conversion, chapter presentation, and resource lifetime handling. |
| `app/src/main/assets/` | Offline dictionary, bundled fonts, and third-party license notices. |
| `docs/` | Public developer and format documentation, screenshots, and logo. |
| `app/schemas/` | Exported Room schemas used to review and test database migrations. |

## EPUB import and storage

The system document picker supplies a URI. Kana streams its contents into app-owned storage while computing a SHA-256 digest, validates the EPUB archive and opens it through Readium before adding catalog records. The digest identifies the immutable EPUB payload and is unique in the catalog. Reimporting identical bytes reuses the existing book; if the matching payload is missing, importing those bytes relinks the existing entry. The original provider URI is not needed after import.

Room stores metadata and relationships; EPUB bytes are separate files in app-private storage. File and database mutations are coordinated by `LibraryRepository`, which also handles recovery and active file use. A deleted or unavailable payload can be represented as missing without discarding its book metadata or reading records. Covers are derived from the EPUB and can be regenerated.

## Reader and Readium

`EpubEngine` validates and opens the local file as a Readium `Publication`. The reader displays the publication with Readium's `EpubNavigatorFragment`, hosted by `ReaderActivity`. `ReaderActivity` applies global typography and layout settings to the navigator and saves Readium locators as the reader reports position changes. The saved locator is associated with the EPUB digest so a position cannot silently attach to different book bytes.

The reader keeps the publication alive for as long as navigator resources may use it. EPUB resources are served from the local publication; remote resource requests are disabled. A separate navigator worker measures full-book page counts for reflowable content. Its derived counts are cached by book digest and effective layout, and do not replace the foreground navigator's durable reading position.

## Persistence and data flow

- Room stores imported-file records, books, reading state, bookmarks, highlights, and derived pagination counts. See [the data model](DATA_MODEL.md).
- Preferences DataStore stores global reader appearance, typography, layout, and footer settings. Defaults and validation are applied when values are read.
- App-private storage contains imported EPUB files. Content digests determine their managed identity and filename.
- Library, Home, History, and detail screens observe repository queries. Home and History combine book metadata with reading state; the reader writes checkpoints back through the repository.
- Kana can export original EPUB files to a user-selected destination. It does not currently export or restore a combined library-and-settings archive; the [archive format](BACKUP_FORMAT.md) is a proposal.

## Build and contribution

Use JDK 17 and the Android SDK components described in [Building from source](../README.md#building-from-source). Build variants and signed release packaging are documented in [Releasing](RELEASING.md). Unit tests are in `app/src/test`; Android instrumentation tests are in `app/src/androidTest`.
