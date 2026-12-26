# Kana 2.1.0 PDF validation

Use the release-candidate worktree and a dedicated test environment after emulator access is confirmed. Keep the baseline at abbdcb2 and compare against the final candidate on the same image, ABI, screen size, memory class and build type. The debug instrumentation tests require a debug target. Use the optimized performance APK for size and packaging checks.

## Host checks

Run the focused debug unit tests for PdfCapabilityTest, FolderDiscoveryTest, ImportDetailsTest, UpdateLifecycleTest, GuardedPdfSessionTest, PdfParserProtocolTest and ParserAdmissionTest. Assemble the app and reader-pdf debug instrumentation APKs and app performance APK. Check the merged manifest and compiled resource table for the chooser alias, parser services, API 26 and 29 boundaries and app zygote. Compare native entries by path and SHA-256. Verify 16 KB ZIP alignment and compare total APK bytes. Record any difference and investigate material regressions before release.

## Device matrix

| API | Checks | Expected result |
| --- | --- | --- |
| 24 and 25 | Run PdfAvailabilityTest before first launch. Check content and file PDF intents, onboarding, settings, direct imports, mixed folder selection, restored reader tasks and background import. Open EPUB, FB2, FB2.ZIP, MOBI and AZW3 fixtures. | No PDF handler or parser process. PDF skips indicate the Android requirement. Ebook reading and import work. |
| 24 and 25 | Restore a full backup created on a supported device with a PDF, reading position, bookmarks and external history. Export it again. Compare the catalog, file hashes, progress and annotations after restoring on API 26+. | Data survives both transfers. PDF payloads receive archive integrity and header checks on the older device. Full PDFium inspection requires a supported device. |
| 26, 27 and 28 | Run PdfAvailabilityTest, PdfIsolationTest, PdfPixelSlotTest, PdfDescriptorIdentityTest and PdfiumDocumentOpenerTest. Open four documents and then a fifth. Cancel a queued open and retry after a slot becomes free. | Four distinct isolated UIDs. Excess opens wait up to ten seconds. A used component stays unavailable until unbinding and Binder death. API 26 uses the pipe. API 27 and 28 also exercise shared pixels. |
| 29 and newer | Repeat isolation and rendering tests. Check concurrent session identity, app zygote startup where supported, external intent grants, library imports, search, zoom, paging and manual recovery. Run MixedFormatBackupRestoreTest. | Unique isolated instances, correct page pixels and independent document lifetimes. |
| 16 KB image | Repeat open, render, tile, search and close with the packaged native libraries. | Successful native loading and rendering on a 16 KB device. |

## Failure and pressure cases

Exercise malformed headers, off-by-one and oversized dimensions, inconsistent tile bounds, invalid lengths, truncated replies and incorrect sequence numbers. Verify rejection before bitmap allocation for invalid geometry. Use several readers with pinned pages, simultaneous allocations and large zoom requests. Observe the process-wide limit and verify that prefetch yields before visible work. Check eviction, last-pin release, slot fallback and cache recovery after closing a reader.

Run the blocked submission test in PdfIsolationTest. Exercise failed binding, silent replies, trickled replies, cancellation during open and render, process death, stale results and repeated failures. Verify a single failure notification, asynchronous unbinding without CLOSE, a fresh worker for retry and preservation of the last valid position. Record parser exit separately from host invalidation. A stalled parser can outlive the deadline.

## Performance comparison

Use PdfMeasurementTest and PdfReaderMeasurementTest with matched baseline and candidate runs. Record cold and warm first page, geometry, subsequent page and tile timings, visible frames, gesture latency, peak and steady PSS, descriptors and process counts. Repeat the six-run sample across multiple fresh launches. Compare medians and tail latency, including long and scanned documents and two overlapping readers. Confirm cleanup after close. Escalate material differences for approval.
