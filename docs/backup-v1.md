# Kana portable backup v1

Export runs from Settings > Backup & restore. Create a fresh document with ACTION_CREATE_DOCUMENT, MIME application/octet-stream, and backupFilename() (local time, Kana_Backup_YYYY-MM-DD_HH-mm-ss.kanabk). Pass the new URI to NewBackupDocument. Never give this adapter an existing user file since cancellation or failure requests deletion. The foreground service posts progress. Export needs no persistent grant, account or network connection. The user may select a provider that syncs externally. Treat the archive as sensitive. It contains plaintext personal data, potentially entire books. Compression, CRC and SHA-256 provide neither confidentiality nor authenticity.

## Operation

Call library.backupOperation().run(destination, categories, compression, report) once from a coroutine. Category.full and Category.readingOnly are customizable sets, the second omits only FILES. An empty selection fails. Each operation runs on Dispatchers.IO. The synchronous observer must be quick and marshal UI work elsewhere. PREPARING captures records and file leases. With history selected, EXTERNAL_PDFS reports the one-based reference index, total references and cumulative bytes read for fingerprinting. The byte total is unknown. FILES starts a new byte counter and reports cumulative uncompressed unique file bytes against the planned total (null before planning, excludes CRC passes and JSON). METADATA counts completed catalog records. Entry count includes both closing entries. FINALIZING writes the integrity records, directory and flushes. Only Success after stream close and lease cleanup commits the operation to the caller. Surface missing roles, total external references and the count of unavailable or unverified external sources even on success.

cancel() requests cooperative cancellation, checked between stages, files, chunks and records. It returns a Cancelled outcome from run. Parent coroutine cancellation propagates after cleanup. A blocked provider, queued mutex or in-flight Room call may delay cancellation. Cancellation racing the final flush may arrive after completion. Failure and Cancelled expose destinationRemoved. False means the user should check the destination for a partial file. A provider can report success before durable storage, or fail on close after accepting a valid archive. Neither durable remote writes nor deletion after process death can be guaranteed. Never infer success from a filename or a progress counter.

## Container and validation contract

Single-disk ZIP64, ASCII entry names, no encryption. ZIP64 sizes and offsets are explicit even for small archives. Raw DEFLATE entries use signed ZIP64 data descriptors, STORE has CRC and size in the local header. Use a ZIP64 central-directory reader. A local-header stream reader may guess the wrong descriptor width. The logical order is binary objects, data entries, manifest.json, complete.sha256, central directory and end records. Require the final two entries and a valid directory ending at EOF. Validate complete.sha256 as exactly 64 lowercase ASCII hexadecimal digits and LF, the SHA-256 of uncompressed manifest.json. The manifest indexes every other payload, excluding itself and the completion record to avoid self-reference. Validate exact path set, method, lengths, CRC and SHA-256 of uncompressed payloads before applying anything.

All text is UTF-8 without BOM. JSON uses integer millisecond Unix timestamps, integer byte sizes, zero-based indices unless a stored opaque locator specifies otherwise, nullable values as JSON null and finite numeric progression. Data entries contain one compact JSON object per LF-terminated line, zero lines for empty lists. No Room schema or binary database dependency.

### Manifest schema

| Field | v1 contract |
| --- | --- |
| formatVersion, minimumReaderVersion | integers, both 1 |
| kanaVersion, createdAt | build version name string and export timestamp |
| categories | unique strings from files, progress, history, bookmarks, highlights, reader, settings |
| externalPdfSha256 | optional object mapping decimal externalId strings to lowercase SHA-256 strings for history references |
| required | capabilities zip64, sha256, records-v1 |
| books | array of identities below |
| entries | array of {path: string, size: int64, sha256: hex, method: store or deflate} |

Each identity contains bookId (archive catalog key), format (epub, pdf, fb2, fb2.zip, mobi or azw3), nullable integer converterVersion, nullable spineHash, original, nullable normalized, and nullable cover. Each role contains sha256, size (nullable for an unknown historic source length), status and path. Included roles use status included and path objects/<sha256>. Missing roles use missing with null path. Unselected files use omitted with null path and are not probed. For native EPUB and PDF the original is the reading asset. Converted books use sourceSha256/sourceBytes for original, and imported_files.sha256/byteLength for the normalized EPUB. When files is selected, each book's cached cover thumbnail (when present) is emitted under the nullable cover role and deduplicated in objects/<sha256> alongside book payloads. FB2.ZIP uses the stored .zip source, AZW3 covers KF8 according to the existing importer. Preserve the stored format and generation without sniffing or converting. One object per digest, independent catalog rows and role statuses. Missing or nonregular files are reported individually. Unexpected sizes, hash mismatches and I/O errors fail the operation. Catalog availability flags are device-local and recalculated on restore.

### Optional external PDF identities

The key externalPdfSha256 is omitted when no identities are known. Each key is the canonical decimal spelling of a zero-based externalId in history. Values are 64 lowercase hexadecimal characters computed over all document bytes. For example, the map can contain only key `"1"` when the first of two references cannot be read. The manifest completion hash covers the mapping. V1 required capabilities and the six fields of the external history record are unchanged. The digest identifies content and does not authenticate authorship.

The writer reads accessible local sources sequentially on IO using 64 KiB buffers with cooperative cancellation. No external bytes enter ZIP objects through history. A separate imported library asset follows the normal files selection. No provider address, local key, path or grant is serialized for external access. Selecting history may cause a chosen provider to fetch a document. Kana performs no network transfer itself.

A new inaccessible, empty or unreadable source retains the original record without a digest. A detached reference preserves its archived digest, when present. A linked checkpoint keeps its verified original digest even if the provider now serves different bytes or revokes access. Report the failed verification and never reassign that position to the replacement bytes. A title, URI, size, timestamp or page count is never evidence of content equality.

### Data entries and selection

Each selected nonbinary category has data/<category>.ndjson. Include data/catalog.ndjson for files or any referenced library book. Settings alone expose no library. Fields below retain the original scalar types. IDs are strings except archiveId and externalId. Nullable strings and numbers stay nullable.

| Entry | Source and fields |
| --- | --- |
| catalog | books joined to imported_files by assetSha256. bookId, title, authorsJson (JSON array encoded as the stored string), pdfPageCount. With files also language, publisher, identifier, sourceName and originalFilename (basenames), importedAt. |
| progress | reading_state and unresolved_positions.previous. bookId, previousDigest, archiveId, positionUpdatedAt, locator, section, progression. Completion is derived from progression or current PDF page and page count. There is no separate completion flag. Preserve raw SavedLocation and pdf:1/pdf:2 checkpoints. |
| history | Same keys bookId, previousDigest, archiveId with lastReadAt and historyHiddenAt, including reset and hidden state. No session log exists. Both entries use null previousDigest and archiveId for live rows, old publication digest and archive-local numeric row ID for unresolved rows. |
| history, external variant | external_pdf_history as externalId (archive-local ordinal), title, pageCount, lastReadAt, checkpoint and fileStatus externalExcluded. Always reference only, even if accessible. No URI, grant, permission or implied file match. Requires explicit relinking. |
| bookmarks | bookmarks as bookId, bookmarkId, locationKey, locator, chapter, excerpt, createdAt, spineIndex, resourceProgression, totalProgression. |
| highlights | highlights as bookId, highlightId, rangeKey, locator, selectedText, chapter, colorKey, note, createdAt, modifiedAt, spineIndex, resourceProgression. Keep unresolved: keys and locator strings exactly, including stale or undecodable anchors. |
| reader | One object with reader and pdf maps. DataStore reader font, theme, fullscreen, page numbers, awake, battery, size, weight, line height and paragraph spacing including custom values, scroll, margins, alignment and publisher styles. pdf_reader SharedPreferences paginated, fullscreen, keep_awake, snap_to_fit_width and external_history. |
| settings | One DataStore map with app theme, color theme, AMOLED, library view, columns, display name, sorting, file filter version and types, automatic online definitions and automatic update check opt-ins. |

PortableRecords.kt freezes the preference wire keys by explicit allowlist. Strings, booleans and integers retain their type, string sets become sorted arrays. Absent keys mean unset. No dismissed update version, downloaded updater files, credentials, device IDs, signing data, grants, dictionary files, cache tables, staging files or pagination state. Generated book cover thumbnails are archived as deduplicated binary objects (`objects/<sha256>`) referenced by each book's `cover` role when `files` is selected; there is no custom cover store or separate selectable cover category in this version. Book metadata and user text can themselves contain sensitive information.

## Consistency and cost

Use the application's single library repository. Serialize exports within the app process. Read one immutable DataStore snapshot and then one PDF preference map when requested. They are individually consistent but not atomic together or with Room. Queued reader writes and preferences changed after those reads belong to a later backup.

Under fileGate take one Room transaction over catalog, assets and selected tables. After the transaction, still under fileGate, capture lengths and register immutable original and reading generations. Regular files only. The application uses one LibraryRepository. Its process-wide backup mutex serializes exports with inspection, restore and recovery. Neither Room nor fileGate stays locked for archive streaming. The export retains at most two read-only descriptors during capture. All further files wait under in-memory leases. One descriptor serves all probe, CRC and payload passes for each object, with a rewind between passes. SHA-256 must match the captured role.

The lease monitor serializes open with repository moves and reclamation. Imports publish by atomic rename. Deletion moves to trash, rollback moves back and committed deletion retires any still-waiting inode by rename into private backup-pins. Conversion retirement and orphan cleanup use the same rule. Reimport at a freed name cannot replace a retired generation. Only replacement over a still-waiting live path needs a private copy of the outgoing file before atomic overwrite. Copy failure aborts that mutation before publication. No full-library staging, hard links, external storage permissions or durable lease table are needed. Deletion can defer reclaiming the entire deleted payload until export ends. Same-path repair can require additional space and delay other file operations.

Success, failure and cooperative cancellation close descriptors and reclaim retired files in finally. Process death closes descriptors and abandons the export. Startup and the next export clear the private retirement directory under export exclusion. Normal trash and conversion recovery resolve their own pending moves. Cleanup failures may leave files until a successful retry. In-place writes and independent writers bypassing repository ownership are unsupported. Missing or changed leased bytes cannot produce a successful mismatched archive.

Room lists, metadata, the object index and ZIP directory use memory proportional to selected records and entries. Large annotation sets can pressure the heap and extend capture time. File I/O uses 64 KiB chunks, no book-sized allocation, destination seek or archive staging. JSON is emitted per row and per identity. STORE needs a source CRC pass then a streaming hash pass. EPUB, FB2.ZIP and all objects larger than 128 MiB use STORE. This protects even a highly compressible prefix against the streaming expansion guard. For other formats including smaller PDFs, probe the first up to 64 KiB with raw level 1 DEFLATE. Require greater than 3% savings, otherwise STORE. This heuristic can miss compressible regions later in a file. Eligible data and JSON use Fast 1, Balanced 6 (default) or Maximum 9. The archive writer uses 64-bit counters independently of the current per-import size limit.

## Export limits

The writer and reader share ReadLimits. See the [restore limits table](restore-v1.md#reader-and-limits). Preflight accounts for selected rows, unique objects, mandatory entries and minimum ZIP overhead. During streaming count all local headers, compressed bodies, descriptors, central records and final ZIP64 structures. Expanded bytes include metadata. Metadata includes the manifest, optional external identity mapping, NDJSON terminators and completion record. A line limit excludes its LF. JSON depth and punctuation budgets cover the entire manifest across fragments, each NDJSON value and nested authors JSON.

Android reuses nested EPUB validation and zipped FB2 identification on the captured descriptor before export. This costs an extra validation pass. Reaching a limit exactly is allowed. Exceeding a limit aborts the operation and requests destination deletion. Keep the prior completion timestamp and advise selecting fewer categories. A compatible archive still requires sufficient device storage and usable publications.

## Compatibility and failure handling

The writer checks each selected external PDF checkpoint with the strict archive decoder and requires a positive page count before emitting bytes. An invalid checkpoint leaves local history and the last successful export time unchanged. Reopen the original PDF to save a new position or deselect Reading history. If the provider refuses cleanup, inspect the destination for a partial document.

See [restore semantics](restore-v1.md) and [Settings and operational limits](backup-phase3.md).
