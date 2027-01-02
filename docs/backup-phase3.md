# Backup and restore on Android

See [the v1 writer](backup-v1.md) and [the v1 reader](restore-v1.md) for the archive contract. The earlier .ebookbackup proposal is historical.

## Screen walkthrough

The following sketches illustrate the Settings workflow.

```
Settings / Backup & restore
  Backup
    Full backup                Books, reading data and settings
    Reading data backup        Everything except book files
  Restore
    Restore from backup        Choose a .kanabk file to verify and review
  Information
    Last successful backup     Never
    Local and offline          Provider may sync
    Unencrypted                Keep personal reading data private

Create backup
  [ Full | Data only ]
  [ ] Book files               Original sources and converted EPUBs
  [x] Reading progress         [x] Reading history
  [x] Bookmarks                [x] Highlights
  [x] Reader preferences       [x] App settings
  Advanced options             Balanced
  [Create backup]

Verified backup
  Version and date             Existing and new books
  Annotation and history counts, space estimate, missing files
  [Show details]
  Restore categories           Only categories in this archive
  Preference choices           Network opt-ins initially off
  (o) Merge                    ( ) Replace selected data
  [Review selection]           [Cancel]

Confirm restoration
  Scope, selected categories, saved choices and replacement effects
  [Change selection]           [Replace selected data]   [Cancel]
```

The regular Settings page transitions, split pane, back handler, typography, themed surfaces and dividers are used. First-launch onboarding also supports restoring a `.kanabk` backup in the background and navigating to Home while the operation continues. When **Book files** is selected, backups include deduplicated book cover thumbnails (`cover` role in `objects/<sha256>`) and restore installs them into `book-covers/`. Running work and the verified preview live in the application. Back or Run in background leaves the operation accessible from Settings. The notification returns to that page. Configuration changes preserve the operation. After process death, reselect documents. There is no export resume.

## Execution and safety

User actions start a non-exported dataSync foreground service, with a notification channel on API 26+, foreground permission on 28+, optional notification permission on 33+ and a declared dataSync permission and type for 34+. The service uses temporary URI access. Providers may rename files, refuse reopening or block reads. Kana stores no archive URI or persistent grant. The picker uses a generic binary type for creation to avoid asking providers to append .zip. Inspection accepts any openable MIME type and delegates all verification to the engine.

The application owns the request, cancellation hook and flow. The service promotes immediately, samples notification updates once per second, stops on completion and returns START_NOT_STICKY. On modern Android dataSync timeout, request cooperative cancellation and stop the service promptly. An already committed restore must finish in process or recover next startup. Force stop, provider stalls and process death can leave partial exports. The app records an active marker before engine work and a timestamp only on export success. The marker cannot cover a kill between document creation and service execution.

File byte progress describes the uncompressed file pass. Inspection and restore count input bytes. Review and execution use the verified input length as a reference. The indicator becomes indeterminate at the end of the byte pass because validation and finalization remain. Reader and import activity can continue during streaming. The existing gates and Room transaction reject stale plans.

Review reopens and verifies the exact category selection and mode. Confirmation freezes the verified manifest, selected preferences and mode. Replacement also compares the reviewed Room revision before commitment. Changes to the selected tables can require a fresh review even on unrelated books. The journal still uses its original before and after revisions. No schema migration is needed.

Startup checks the existing main process and UID guard before scheduling journal recovery on IO. The main shell, EPUB opening and library-backed PDF operations wait for the decision. A failed replay leaves evidence and keeps the library locked. Preserve private storage for diagnosis if freeing space and restarting fails. The normal library file audit starts after journal recovery and can continue while the UI loads. An in-process post-decision failure disables the shell. Already scheduled writes and multiple reader tasks around such failures still need fault testing.

Unavailable library entries route to details. The locate action hashes the staged import once and verifies the original digest before conversion or promotion. Existing matching and repair logic handles normalized publication compatibility.

External history can now include an optional SHA-256 mapping in the manifest. See [the writer](backup-v1.md) and [the reader](restore-v1.md) for compatibility and persistence. Backup & restore lists detached positions. Enable External PDF history, choose the original PDF and allow the fingerprint check to finish. A match creates a durable local link for History. A conflict, unavailable provider or mismatch keeps the detached position. Older records without fingerprints remain visible without a link action.

## Device coverage checklist

The API 36 regression suite covered restore, persistence and identity checks. The scenarios below are a coverage checklist, not a claim of verification across all devices. For separately authorized runs, follow the local device-qualification safety rules and use disposable data. Capture screenshots, accessibility trees, elapsed times, peak heap and before/after database and file hashes. Run BackupDeviceTest and ArchiveSettingsDeviceTest first.

| Physical device | Exercises | Acceptance |
| --- | --- | --- |
| API 24 or 25, low memory | Local Downloads, cancelled picker, missing provider, revoked URI, small screen, rotation | No crash or duplication, readable errors, no timestamp on failure |
| API 26 to 28 | Notification channel, SD card, background, notification return and cancellation, isolated MOBI import | One request, correct task, no parser recovery, cleanup attempted |
| API 29 to 32 | Scoped storage, renamed document, non-seekable and one-shot streams, full storage, provider close/delete errors | Engine verifies content independently, warns about partial files, no false success |
| API 33 and 34 | Notifications allowed and denied, blocked service start, TalkBack, large fonts, reduced motion, dark and AMOLED, predictive back | No hidden critical controls, Settings remains usable without notification permission |
| API 35 and 36 | Foreground timeout, app backgrounding, task removal, split pane, concurrent PDF and EPUB sessions, process termination | Commit boundary respected, replay idempotent, conflicting revision stays locked |
| All representative devices | Full and data only, custom subsets, every compression policy, corrupt archive, opt-ins, missing converted sources, mismatched reimport, same-title PDFs | No wrong association, unrelated data preserved, no inherited grants or silent opt-ins |
| High storage and low RAM | Multi-GiB ZIP64, large annotations, concurrent repair, reading, deletion and import | Measure pauses, capture consistency, memory and exact post-restore counts |
| Fault-injection build | Kill before decision, between each rename and sync, after SQLite commit, during preference writes and cleanup | Compare before/after revisions, retain evidence on mismatch, verify restart twice |

## Local instrumentation inputs

The existing Android test source set reads build/mobi-fixtures. Supply authorized local copies there before assembling the mixed-format tests. These files are excluded from source distribution. SHA-256 identifies the qualified inputs.

- `alice.azw3` - `db91b58616a5bd224b622fca5778098a80a8485161a64b81c703247491057fcd`
- `alice.epub` - `4fff10b997b1e42043a8b40b44200efadcf4d4304bd24932241701b7236f513a`
- `frankenstein.mobi` - `fee7aed4d78f987fb0c3f51ca85b237e672b2b38b88dca3cfcaabdb1408c6578`
- `kana4a8c52.fb2` - `3b54f8f2d382ba1ee6d07d293c2b07c89a06fde2db11c45b7ba506d2b74e2345`
- `kana4a8c52.fb2.zip` - `994d0445605533bb7a94f9fff863414db702d81ae44e15318f22ac88ad021b83`
- `text.pdf` - `6f8178ecbb5e38b41550f4b6100ec93d826eb654b4086f3afdd9f5f10f35dd92`
