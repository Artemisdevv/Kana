# Data model

Kana separates the local catalog and reading records (Room/SQLite), global preferences (Preferences DataStore), and EPUB payloads (app-private files). Room is currently at schema version 6. Exported schemas are under [`app/schemas`](../app/schemas/).

## Room entities

| Entity | Stored data and relationship |
| --- | --- |
| `ImportedFile` (`imported_files`) | One row per SHA-256 digest, with detected format, byte length, and availability state. It represents the managed EPUB payload. |
| `Book` (`books`) | Title, ordered authors, language, publisher, identifier, source filename, and import time. `assetSha256` uniquely references an `ImportedFile`. |
| `ReadingState` (`reading_state`) | One row per book for last-read time, saved locator, position update time, chapter/section, overall progression, and History visibility state. |
| `Bookmark` (`bookmarks`) | A saved locator and display snapshot for a position in a book. Duplicate location keys are prevented within a book. |
| `Highlight` (`highlights`) | Selected text, locator/range identity, color, optional note, and timestamps. Duplicate range keys are prevented within a book. |
| `PaginationCacheEntry` (`pagination_cache`) | Derived page counts keyed by EPUB digest and a layout key. Cache data is independent of saved reader position. |

`ReadingState`, `Bookmark`, and `Highlight` reference `Book`; deleting a book cascades to its reading records, bookmarks, and highlights. File identity is content-based, not title-based, so separate editions with identical metadata can coexist. A missing EPUB payload does not require deleting the catalog entry.

```text
ImportedFile (sha256) 1 ─── 0..1 Book (assetSha256)
                              │
                              ├── 0..1 ReadingState
                              ├── 0..* Bookmark
                              └── 0..* Highlight

PaginationCacheEntry is keyed by (assetSha256, layoutKey)
```

## Storage responsibilities

- **Room** stores catalog metadata, reading state, bookmarks, highlights, and pagination cache records.
- **App-private files** store the original imported EPUB bytes under digest-derived managed paths. Room stores the digest, format, size, and availability state rather than the file contents.
- **Preferences DataStore** stores global settings. It is not part of the Room database and does not currently have a backup/export flow.
- **Derived covers** are generated from EPUB content and are not canonical catalog data.

## Reading state and preferences

Readium locator data is persisted with the book's digest and version information. The saved position includes the locator and, when available, a section label and overall progression. A missing progression remains unknown rather than being inferred from unrelated metadata. The foreground reader owns this durable position; pagination measurements are cached separately.

Preferences DataStore named `reader_appearance` stores the reader theme, fullscreen state, typography, font weight, scrolling mode, margins, alignment, publisher styling, page-number and battery visibility, and keep-screen-awake setting. Values are validated when read; missing or unknown values fall back to defaults. The library grid/list selection is also stored as an app preference. Resetting reader settings does not delete Room records.

## Pagination cache

Each pagination cache entry is keyed by `(assetSha256, layoutKey)`. The cached page-count map represents a measured prefix of the EPUB spine; counts are derived data and can be discarded and recomputed. Layout identity incorporates effective reading layout and rendering inputs so counts are not reused after a material layout change. Cache writes extend the expected prefix rather than overwriting a newer result.

## Schema evolution

`LibraryDatabase` declares Room version 6 and automatic migrations from versions 1→2, 2→3, 3→4, 4→5, and 5→6. The current schema JSON files are checked in under `app/schemas`; Android instrumentation coverage exercises opening databases across supported schema upgrades. Room schema versioning is separate from the versioned saved-locator envelope and from the proposed backup archive version.
