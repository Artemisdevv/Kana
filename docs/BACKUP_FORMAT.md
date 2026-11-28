# Backup format

## Implementation status

Kana does not currently create or restore a combined backup of its library and settings. The Backup entry in Settings is marked as coming soon. The existing **Export** action copies an individual EPUB to a destination chosen by the user; it does not include catalog records, bookmarks, highlights, reading positions, or preferences.

The archive described below is a **proposed format**, not a format emitted or accepted by the current app. Its details may change before implementation.

## Proposed archive

The proposal uses a ZIP container with a `.ebookbackup` extension and UTF-8 JSON metadata:

| Entry | Proposed contents |
| --- | --- |
| `manifest.json` | Format identifier, format version, backup mode, creation time, and a digest and uncompressed length for each other entry. |
| `library.json` | Portable book metadata, file identities, reading state, bookmarks, highlights, and collection data if supported by the app at implementation time. |
| `settings.json` | Portable user preferences with stable keys and JSON types. |
| `books/<sha256>.epub` | In full mode, one original EPUB payload per available book, named by its content digest. |

The proposed lightweight mode contains metadata but no EPUB payloads. Full mode includes available EPUB files and would record books whose source files were already missing. Derived cover images and database files would not be archived; covers can be regenerated from EPUBs.

## Compatibility and integrity proposal

The archive version would be independent of the Android app version and Room schema version. Readers should reject unsupported versions before changing the local library. Compatible additive optional fields could be introduced within a version; incompatible changes would require a new format version and an explicit migration path.

Manifest lengths and SHA-256 digests would detect incomplete or damaged entries and confirm EPUB identity. They would not authenticate the author or encrypt the archive. The proposal does not define encryption or a signed manifest.

Until this format is implemented and tested, it should not be used to exchange data between Kana installations. For current file transfer, use the Library's EPUB export action; reading records and preferences are not included.
