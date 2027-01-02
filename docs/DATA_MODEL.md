# Data model

Kana separates the local catalog and reading records (Room/SQLite), global preferences (Preferences DataStore and PDF `SharedPreferences`), and book/cover payloads (app-private files). Room is currently at **schema version 9**. Exported schemas (`1.json`–`9.json`) are under [`app/schemas`](../app/schemas/).

## Room entities

| Entity | Stored data and relationship |
| --- | --- |
| `ImportedFile` (`imported_files`) | One row per reading-asset SHA-256 digest (`sha256`), with `format`, `byteLength`, and `state`. For converted formats (FB2, FB2.ZIP, MOBI, AZW3), also stores unique `sourceSha256`, `sourceBytes`, `converterVersion`, `originalAvailable`, and `spineHash`. |
| `Book` (`books`) | Title, ordered authors (`authorsJson`), language, publisher, identifier, `sourceName`, `originalFilename`, `importedAt`, and nullable `pdfPageCount`. `assetSha256` uniquely references an `ImportedFile`. |
| `ReadingState` (`reading_state`) | One row per book for `lastReadAt`, saved `locator`, `positionUpdatedAt`, `section`, `progression`, and `historyHiddenAt`. |
| `UnresolvedPosition` (`unresolved_positions`) | Archived reading-state rows (`digest` + embedded `ReadingState`) preserved when a book's normalized rendition changes or a restored anchor cannot safely map to the live publication. |
| `ExternalPdfReading` (`external_pdf_history`) | Reading history for externally opened PDFs (`uri`, `title`, `lastReadAt`, `checkpoint`, `pageCount`, `ownsReadGrant`), including `kana-detached:` and `kana-linked:` keys used by `.kanabk` backup and relinking. |
| `Bookmark` (`bookmarks`) | A saved locator and display snapshot for a position in a book. Duplicate `(bookId, locationKey)` entries are prevented. |
| `Highlight` (`highlights`) | Selected text, locator/range identity, color, optional note, and timestamps. Duplicate `(bookId, rangeKey)` entries are prevented. |
| `PaginationCacheEntry` (`pagination_cache`) | Derived page counts keyed by publication digest and layout key. Cache data is independent of saved reader position. |

`ReadingState`, `UnresolvedPosition`, `Bookmark`, and `Highlight` reference `Book`; deleting a book cascades to those child tables. File identity is content-based, not title-based, so separate editions with identical metadata can coexist. A missing book payload does not require deleting the catalog entry (`state = 'MISSING'`).

```text
ImportedFile (sha256, unique sourceSha256) 1 ─── 0..1 Book (assetSha256)
                                                        │
                                                        ├── 0..1 ReadingState
                                                        ├── 0..* UnresolvedPosition
                                                        ├── 0..* Bookmark
                                                        └── 0..* Highlight

ExternalPdfReading (uri) is independent of Book
PaginationCacheEntry is keyed by (assetSha256, layoutKey)
```

## Storage responsibilities

- **Room (v9)** stores catalog metadata, reading state, unresolved positions, external PDF history, bookmarks, highlights, and pagination cache records.
- **App-private files** store imported native EPUB/PDF bytes, original converted sources (FB2, FB2.ZIP, MOBI, AZW3), and normalized EPUB 3 renditions under digest-derived managed paths.
- **Cover thumbnails** are generated and stored in app-private storage (`book-covers/`) keyed by publication digest. They can be regenerated from book files and are also included as deduplicated binary objects (`"cover"` role) in full `.kanabk` backups.
- **Preferences DataStore (`reader_appearance`)** stores global app and EPUB preferences (theme, Material You/AMOLED, typography, font weight, spacing, scrolling, margins, alignment, publisher styling, page-number/battery visibility, keep-screen-awake, library layout/sorting/filters, and network opt-ins).
- **PDF `SharedPreferences` (`pdf_reader`)** stores PDF reading mode (`paginated`), `fullscreen`, `keep_awake`, `snap_to_fit_width`, and `external_history`.
- **Portable backups (`.kanabk`)** export and restore catalog records, book payloads, deduplicated cover thumbnails, reading state, unresolved positions, external PDF references, bookmarks, highlights, and allowlisted DataStore + PDF preferences. See [backup v1](backup-v1.md) and [restore v1](restore-v1.md).

## Reading state and preferences

EPUB locators (`SavedLocation`) and PDF checkpoints (`pdf:1`/`pdf:2`) are persisted with the book's digest and version information. A missing progression remains unknown rather than being inferred from unrelated metadata. The foreground reader owns this durable position; pagination measurements are cached separately.

Preference values are validated when read; missing or unknown values fall back to defaults. Resetting reader settings does not delete Room records. Backup/restore uses an explicit allowlist (`PortableRecords.kt`) so device-local state (such as dismissed update versions, downloaded APKs, and URI grants) stays local.

## Pagination cache

Each pagination cache entry is keyed by `(assetSha256, layoutKey)`. The cached page-count map represents a measured prefix of the EPUB spine; counts are derived data and can be discarded and recomputed. Layout identity incorporates effective reading layout, rendering inputs, and snapshot protocol version so counts are not reused after a material layout change. Cache writes extend the expected prefix rather than overwriting a newer result.

## Schema evolution

`LibraryDatabase` declares Room version 9 with automatic migrations for every step from 1→2 through 8→9. Exported schema JSON files are checked in under `app/schemas`; Android instrumentation tests exercise opening databases across supported schema upgrades. Room schema versioning is independent of the saved-locator envelope and the `.kanabk` v1 archive format version.
