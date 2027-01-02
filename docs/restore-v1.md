# Kana .kanabk restore v1

Restore uses the [portable archive](backup-v1.md) from [Settings](backup-phase3.md). The foreground service reports progress and supports cancellation before commitment.

## Calling the operation

Use the application LibraryRepository. Supply BackupDocument with a ContentResolver and a user-selected SAF content URI, or supply a BackupInput that opens a fresh stream. Run suspend functions off UI callbacks. Each inspection or restore pass consumes one stream and closes it. Reopen the document between preview and execution. If the provider cannot reopen a one-shot grant, request another selection. No source URI or grant goes into the recovery journal.

1. Call library.restoreOperation().inspect(input). The optional preliminary callback gives the measured expansion, entry count and estimated total length before the directory has been validated. Do not use this for confirmation. Only a successful final preview is verified. Verification covers the container, metadata, references and all payload hashes. Native book opening runs during file restore. Unsupported formats or required capabilities fail inspection. Treat all text as untrusted. A digest detects corruption, never authorship.
2. Preview shows archive creation time, creating version, format version, categories, counts, planned matches, missing roles, detached external references, conflicts, estimated storage and warnings. Request another inspection with a narrower selection to preview its scope. Existing and new counts describe targeted catalog identities. Record totals describe the source NDJSON including catalog and settings rows.
3. Pass RestoreOptions(categories) for merge. An empty or unavailable selection fails. Use preferenceKeys to limit individual settings. An empty set keeps all preferences. Supply confirmedManifest from the verified preview to bind execution to that content. Replace requires both replace=true and this digest. Settings binds confirmation to the selection, manifest and reviewed database revision. The scrollable list identifies each affected book by title, author when available, filename and digest prefix. The caller owns user consent. A digest alone cannot establish consent.
4. Call restore on a fresh operation. It validates the new input again and rebuilds the plan against local state. Stage events include bytes consumed, parsed records, total when known and whether cancellation is still possible. Keep callbacks fast, nonblocking and free of repository reentry. cancel() is cooperative. Blocking provider calls and native inspection may delay response. Coroutine cancellation propagates. A cancelled caller should consult recovery status before reporting the outcome.
5. Success reports the preview, prior recovery status and counts of added, merged, skipped and unresolved changes. Counts describe planner decisions, not ZIP entries. A joined live state can represent two categories. Unresolved positions may be retained in addition to a history change. Preferences use a separate patch. Failure with REQUIRED means keep the journal and retry recovery, never repeat a destructive request blindly. CLEANUP_REQUIRED indicates failed precommit staging cleanup. Success with cleanupPending=true indicates committed changes and recoverable housekeeping, even if removal of temporary files or the last directory sync failed.

## Reader and limits

ArchiveInput consumes the exact single-disk ZIP64 dialect written by StreamingZip. STORE lengths are checked on input. DEFLATE uses raw Inflater with bounded input, output and pushback. It counts actual bytes, validates signed 64-bit descriptors and compares every local entry with the corresponding central record, including offsets, method, flags, sizes and CRC. The directory, locator, both end records and EOF must agree. Unknown paths, arbitrary ZIP extras, aliases, duplicates, absolute names, traversal, links, other encodings, passwords, trailers and unsupported methods fail closed. Restored filenames are constructed from verified lowercase digests and known format extensions only.

The final manifest and completion record must match. Object names, hashes and references must agree in both directions. Records require the v1 compact JSON spelling produced by the writer. Reformatting or repacking outside Kana may make an archive unreadable. JSON depth is bounded before parsing and canonical comparison rejects duplicate keys. Input must be valid UTF-8. NDJSON requires LF termination. IDs, category dependencies, role statuses, source and publication mappings, checkpoints, selected field types and nullable values are validated. Unknown required capabilities, future converter generations and unknown formats are rejected. Opaque unresolved data stays opaque.

| Resource | Default |
| --- | --- |
| Compressed input / expanded bytes | 260 GiB / 256 GiB |
| Entries / NDJSON records | 100,000 / 200,000 |
| Metadata total / manifest / single line | 32 MiB / 12 MiB / 2 MiB |
| JSON depth / structural punctuation per value | 32 / 500,000 |
| Object expansion over 128 MiB | At most 1,000 times compressed input consumed |
| Streaming buffers | 64 KiB each |
| Additional free space | 16 MiB reserve and a conservative two extra metadata copies before commit |

On Android, file restore also runs the existing format identifier for converted sources, checks PDF metadata through the existing opener and opens EPUBs through Readium. The existing ZIP directory preflight runs before nested EPUB expansion. Check actual entry sizes and CRC, 512 MiB per nested entry, 2 GiB total per EPUB and a ratio bound with 64 KiB slack. Recompute available chapter fingerprints. MOBI and KF8 share an identification path. Exact variant detection would require conversion, so retain the manifest variant. A valid archive cannot prove that an alleged original and normalized rendition have the same literary content. Treat untrusted book contents with the same caution as direct imports.

Inspection hashes and discards objects. All passes stage bounded metadata in private storage. File restore stages every unique object once (including deduplicated book cover thumbnails referenced by `cover` roles), including objects that may be reused, because objects precede the manifest and the stream can be non-seekable. It never stages a second compressed archive. Existing files remain until after the decision. Recheck space as data is written (accounting for both book payloads and cover thumbnail bytes). There is no reservation against other processes consuming disk space. Hashing and decompression memory is bounded. Parsed metadata, the directory, selected local rows and transaction comparisons scale with record count. Very large annotated libraries still need device heap and latency qualification.

## Merge, pending books and replacement

Room v9 already has a safe missing-file representation. Create a real imported_files row and a book linked by its unique asset digest with state MISSING when reading bytes are absent. These rows appear as unavailable and cannot be opened as healthy publications. No new table, fake book bytes or schema migration is needed. Store data using the existing foreign keys. Native reimport relinks by reading digest. Converted reimport looks up sourceSha256, reuses identical normalized bytes or invokes the existing repair plan. A pending unverified spine alone cannot authorize cross-publication relocation. Resume can read a saved checkpoint even with no lastReadAt, so progress-only restore does not fabricate history.

Match the original digest and stored format, retaining the local catalog ID. Allocate deterministic local IDs for new sources. Identical titles are irrelevant. V9 has unique source and reading digests. Identical aliases map to one physical catalog identity and their reading records are remapped. Reject contradictory role ownership. Preserve a valid local publication when another rendition is supplied. Repair individual missing or corrupt matching roles from verified staged bytes. Never substitute a different normalized digest for a live publication. Source-only converted backups can retain the original while awaiting reimport. No conversion runs during restore.

| Category | Merge | Confirmed replace |
| --- | --- | --- |
| Files | Reuse or repair book files and restore included deduplicated cover thumbnails (`book-covers/<publicationDigest>` via `RestoreOperation.coverFile`), add new catalog rows | Also replace portable metadata on compatible represented books. Keep healthy local roles absent from the backup. |
| Progress | Prefer newer positionUpdatedAt. A known time wins over an unknown time. Ties keep local. Archive incompatible anchors. | Clear only the represented position fields, then apply compatible values or preserve unresolved data. |
| History | Prefer newer lastReadAt. Keep local hidden markers. historyHiddenAt may be a monotonic reset token and must never be compared with wall-clock time. | Clear only history fields in scope and replace the detached reference collection. Preserve local URI-bound entries and grants. |
| Bookmarks, highlights | Match mapped book plus anchor and stored fields. Retain conflicting notes, colors or locations as deterministic unresolved copies. | Replace only the selected annotation tables for represented books. |
| Reader, settings | Apply selected supported keys present in the archive. | Also remove selected supported keys absent from the archive to reset them. |

Full and reading-only replacement both operate on the represented identities. Neither performs a device-wide wipe. Unrelated books remain. Reading-only archives cannot clear data for books with no identity in the archive. No deletion cascades through books. For unresolved positions the selected fields are projected independently from unselected fields. A different reading digest never gets a live locator through a title, source, chapter hash or percentage heuristic. Existing SavedLocation, PDF checkpoint and highlight validators control compatible records. Conflicting user-authored content stays recoverable.

External history becomes a deterministic local kana-detached: reference without a grant. The normal openable history query excludes this namespace. Backups retain it. No archive path is opened. V1 accepts the optional externalPdfSha256 manifest object only with history. Validate canonical nonnegative decimal indices against actual externalId ordinals, reject duplicate or unknown keys and require 64 lowercase hexadecimal digits per value. Missing mappings, including older archives, are valid and remain unverified. The metadata fingerprint in a legacy detached key never qualifies as a content digest.

Room v9 stores the reference under `kana-detached:<metadata fingerprint>[:<content digest>]`. The optional suffix distinguishes otherwise identical records. Verified local links use `kana-linked:<content digest>:<local SAF URI>`. Only local selection can supply the URI. These application keys are persisted in the existing text primary key. The history list projects only the local URI. The restore journal includes the keys in private revision checks. Repeated merge retains identical linked checkpoints and deduplicates identical detached records.

Relinking requires enabled external history, a fresh matching SAF selection and durable local read access. Stream and compare SHA-256 before a Room transaction rechecks the detached row, rejects existing history at that URI and exchanges the detached key for a linked key. Preserve title, timestamp, page count and checkpoint text. On mismatch, inaccessible source or missing identity, do not associate a position. Recheck linked bytes before returning a saved reader session. If a provider changes content, suppress the saved position and preserve the original record.

The allowlist is shared with export. Unsupported values, unknown keys, updater dismissal state, permissions and private settings stay local. Automatic lookup, update checks and external history need explicit key selection. DataStore patches use edit and SharedPreferences uses commit. A concurrent local write to a selected key can be superseded by the restore or recovery patch.

## Commit and recovery

The process-wide backup mutex serializes export, inspection, restore and recovery. Planning, verification and staging run without the library file or reading locks. File stamps and selected Room rows are checked again under the repository locks. A concurrent change aborts a stale plan. Existing import promotion also rechecks converted asset ownership. Reads and writes can continue during streaming. The final Room transaction does compare selected rows, write changes and hash the resulting state, so it can stall writers on very large collections.

A single journal-owned mutation gate protects the application repository. Commit acquires file ownership, then reading ownership, then admission for independent mutations. Each writer checks admission after acquiring its corresponding lock. This includes queued reading sessions, resets, import promotions, deletion, repair, annotation and availability updates, external history and settings edits. Ordinary DataStore edits drain before decision. Synchronous PDF setters use a short monitor and skip writes during the closed interval. Restore applies its own preference patches directly. A blocked coroutine mutation is cancelled. Read-only queries and unrelated pagination cache activity can continue.

The gate closes before the Room decision and stays closed while a commit file exists. A failed operation releases coroutine locks. Startup checks the private decision before accepting writes, even if the service or UI is gone. Replay checks the selected database revision even when an applied marker exists. A mismatch keeps the journal and gate intact. After preference replay, removal and sync of the decision reopen admission. Recovery does not provide atomic visibility across stores.

The journal lives under noBackupFilesDir/restore-v1 on production storage. Input metadata, object bytes and the private options/index are synced before commitment. Room first applies the planned changes inside an uncommitted transaction. The exact commit decision is publication by atomic rename of the synced commit file containing before and after revisions and the index hash, followed by directory sync. The final cooperative cancellation check precedes this decision. Publication renames and directory sync occur before Room returns from the transaction. The applied marker follows SQLite commit. Preference patches run next, followed by removal of the decision and private staging.

This is roll-forward recovery, without cross-store atomic visibility. A provider failure or cancellation before the decision leaves existing files and database changes untouched. After the decision the operation is noncancellable. A failure can leave a durable obligation to finish even when SQLite rolled back. Repository startup recovery, the next inspection or restore, or explicit recover() handles it.

| Interrupted phase | Recovery |
| --- | --- |
| No commit file | Discard orphan staging. |
| Decision with pre-transaction revision | Validate private index and metadata, verify staged or already moved objects, reconstruct the plan and require the expected after revision. Finish publication and Room transaction. |
| Decision with after revision | Avoid repeating destructive SQL. Mark the database applied. |
| Neither revision matches | Stop and retain evidence for review. Never overwrite intervening edits. |
| Applied marker | Require the expected after revision, reapply preference patches idempotently, then clean up. |
| Decision removed | Reclaim remaining private staging. Repeated recovery becomes a no-op. |

If the device permanently loses the journal, storage is corrupt, or another writer changes the database in the uncertain commit window, automatic completion is not guaranteed. Preserve the app's private files and resolve the conflict before another restore. A pending recovery keeps the library locked.

History replacement that clears a live entry invalidates affected reader sessions. Unselected progress survives. Reopen the book to write new checkpoints. Adding a linked PDF to the library retires its protected history and owned grant only if the imported digest matches the link.
