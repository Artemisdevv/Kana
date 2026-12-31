# Kana changelog

## v2.1.2

Kana v2.1.2 combines the v2.1.0 UI, library, and pagination improvements with the v2.1.1 onboarding, backup, and release-notes updates.

- Restored all v2.1.0 UI and library refinements: Home Reading Now card and cover protrusion, larger Home/Library titles and taller Library top bar, transparent grid cover backing, bottom-sheet sorting, floating scroll-aware Library search bar, larger History covers, and SHA-256 content-based pull-to-refresh for new books.
- Restored v2.1.0 EPUB pagination worker scheduling and Readium snapshot pagination packaging (`-PreadiumSnapshot=true`), along with the `Kana Perf` build variant.
- Kept all v2.1.1 additions: background onboarding restore navigating to Home, deduplicated book thumbnail backup and restore, and GitHub-sourced in-app release notes with local caching and bundled fallback.

---

## v2.1.0

Kana v2.1.0 improves Library browsing, ebook reading, PDF reliability and backup recovery.

- Refined Home Reading Now, Library covers and search, sorting controls, and History cover sizing.
- Added Library pull-to-refresh discovery that excludes books already present by content, including renamed or moved copies. New books still require import confirmation.
- Improved EPUB pagination worker scheduling and saved-passage location handling.
- Improved PDF isolation and recovery. PDF support remains unavailable on Android 7.0 and 7.1.

Install the signed APK over an existing Kana installation to update while retaining app data. Verify the APK with SHA-256 before installing.

APK SHA-256: 46CE647CF937C10F78287923524CE6FA02640A0A5A2A85A747C391E866F916B8

Dedicated older-device checks for background import, restored reader entry and timeout-to-retry recovery remain unverified.

---

## v2.0.0

A major update bringing more ebook formats, portable backups, a safer PDF reader and a significantly smaller app download.

## New features

- **More ebook formats:** Import and read DRM-free FB2, FB2.ZIP, MOBI and AZW3 books alongside EPUBs and PDFs.
- **Backup & restore:** Create portable backups of your library, reading progress, history, bookmarks, highlights and preferences.
- **Selective restoration:** Choose what to restore. Kana merges your selection by default. You can explicitly replace selected data for books in the backup.
- **External PDF relinking:** Reconnect supported missing PDF files while preserving their associated reading data.

## PDF reader improvements

- PDF processing now runs in an isolated process for improved security and crash containment.
- Recover from PDF processing failures without restarting the entire app.
- Improved scrolling, zooming and rendering responsiveness.
- More reliable reading position preservation when switching reading modes.
- Improved protection against incorrect reading progress when externally opened PDF files change.

## Performance and reliability

- Reduced memory consumption in the isolated PDF reader.
- Improved handling of ebook imports and conversion.
- Improved backup and restore reliability.
- Various reader, navigation and updater fixes.

## Smaller download

Despite the additional features, Kana's universal APK is now approximately **26.23 MB — 23.5% smaller than v1.3.1**.

All supported processor architectures, bundled fonts and dictionaries remain included.

Kana remains offline-first, with no account required.

---

**Android requirement:** Android 7.0 or later.

Existing users can install this update directly over their current Kana installation.

## v1.3.1

### PDF Continuous scrolling fixes (hotfix)

- **Missing page rendering while zoomed:** Pages pan into view through the canvas transform now schedule renders for the zoomed-visible document region, so newly visible pages render instead of staying black until zoom is reset.
- **Missing scroll inertia while zoomed:** Zoomed panning now uses `VelocityTracker` and `OverScroller` for natural vertical, horizontal and diagonal fling momentum, with immediate touch-to-stop interruption matching RecyclerView at 100% zoom.
- **Rendering state after zooming:** Returning to fit width forces a viewport refresh so previously prefetched pages are scheduled instead of staying blank.
- **Paginated → Continuous on the final page:** Mode switching now clamps the restored viewport to natural document boundaries instead of centering the last page and leaving unreachable blank space below it.
- **Theme-aware page background:** Page background respects system dark mode (AMOLED black) in both Continuous and Paginated mode.

## v1.3.0

### PDF support

- Import PDFs into Kana alongside EPUBs, or open them directly from another app. Add an external PDF to your library from the reader, or opt in to showing external PDFs in History.
- Read in Continuous or Paginated mode. Pinch to zoom, pan across a zoomed page, snap to fit width, or enter fullscreen. Kana saves your exact reading position and zoom.
- Search selectable PDF text, highlight matches, and move between results. Use Go to page for a specific page or the floating button to return to the start. Search and Go to page keep the document viewport steady when the keyboard opens.
- Track progress by page across Home, Library, History, and Book Details. Filter the Library by EPUB and PDF.
- Manage PDF reading mode, fullscreen, snap to fit width, keep screen awake, and external PDF history under **Settings → PDF preferences**. EPUB reading preferences remain under **EPUB preferences**.

### EPUB improvements

- Saved bookmarks, highlights, and notes show page numbers when available. Opening a saved passage restores its location more reliably, and Kana tells you if it can only open nearby.
- Manage bookmarks on the current page directly, with an option to see all bookmarks. If a note fails to save, the draft stays open so you can retry.
- The dictionary sheet has clearer typography and layout, with a more prominent online lookup action.
- Fixed a crash when the battery indicator was updated before its view was available.

## v1.2.2

- Fixed a crash when opening the software updater or when an automatic check found a new version.
- Automatic checks now run in the background once per fresh launch when enabled. Updates wait until you leave the reader, and failed checks stay quiet.
- Manual checks now fetch fresh release information and share any check already in progress.

## v1.2.1

### Improvements
- Animated bottom navigation icons with smoother color transitions and touch feedback.
- Smoother transitions between main screens and Settings pages.
- Improved library scrolling animations and book-cover transitions.
- Refined Book Details layout with a larger cover and clearer metadata and reading progress.
- Improved animations when entering and exiting the reader.
- Smoother animations for floating reader controls.
- Refined customization sheet, tab switching and font selection transitions.
- Smoother software updater transitions.
- Center tapping during fullscreen reading now reveals both Android status and navigation bars alongside the reader controls.
- Improved customization sheet performance by reducing unnecessary UI composition overhead.

### Bug Fixes
- Fixed stuttering when opening the reader customization sheet in fullscreen mode.
- Fixed the Fullscreen Reading preference not taking effect until the book was reopened. Changes now apply immediately without closing the customization sheet.
- Fixed a crash when repeatedly toggling fullscreen reading.
- Improved reading position preservation when switching between fullscreen and windowed reading.
- Fixed unnecessary invalidation of cached page calculations after app updates that do not affect pagination compatibility.

## v1.2.0

### New Features
- **Web search with in-app browser** — Search selected text directly from the reader and browse results in an expandable browser without leaving your book.
- **Full-screen software updater** — A redesigned update experience with the Kana app icon, release notes, download progress and installation controls.
- **Paragraph spacing** — Customize spacing between paragraphs independently of line height, with Default and Custom options.
- **Library display names** — Choose whether books are displayed using their title or filename.

### Improvements
- **Improved dictionary experience** — Upgraded the offline dictionary to Open English WordNet 2025 Plus, improved matching for contractions, inflections and compound words, and introduced automatic online definitions alongside offline results with configurable preferences and privacy controls.
- **Expanded font selection** — Added five bundled fonts: Bitter, EB Garamond, IBM Plex Sans, Source Sans 3 and Source Serif 4.
- **Redesigned font picker** — A dedicated font selection screen with categorized fonts and visual previews, accessible from both Settings and the reader.
- **Refined reading preferences** — Improved organization of typography, appearance and layout controls, with clearer spacing options and an option to restore publisher formatting.
- **Improved library sorting** — Expanded sorting controls with clearer options and ascending or descending ordering.
- **Refined battery indicator** — Improved battery icon proportions, thickness and overall appearance in the reader footer.
- **Fullscreen reading improvements** — The Android status bar now appears and disappears alongside the floating reader controls.
- **Redesigned update settings** — View the installed version and live update status directly from Settings.
- **Background update downloads** — Continue using Kana while an update downloads.
- **Persistent update dismissal** — Dismiss an available update without being repeatedly prompted for the same release.
- **Improved update installation handling** — Install downloaded updates later, recover downloaded packages after restarting the app and handle installation permissions and failures more gracefully.

### Bug Fixes
- Improved page-number stability during page turns, reducing temporary missing page numbers.
- Fixed unnecessary full-book pagination recalculations when changing reader colors and compatible themes.
- Fixed unnecessary pagination recalculations when modifying inactive custom spacing preferences.
- Fixed uneven reader footer spacing caused by EPUB margins.

Updating from v1.1.0 preserves your library, reading history, saved positions, bookmarks, highlights and preferences.

## v1.1.0

Kana now shows your page number and the total number of pages across a reflowable EPUB. Page counts are saved for your layout, so reopening a book can reuse them. Kana waits for a pause in page turning before starting more counting.

- See your battery level and charging status in the reader footer. You can turn the indicator off in Reading preferences.
- Adjust text and margins with refreshed reader controls that follow your selected theme.
- Reopen, rotate, and switch between books more reliably. Fixed a crash that could occur when leaving a book while it was still loading.
- Cancelling a batch import stops the remaining imports and keeps books that have already been added.

Updating from v1.0.1 preserves your library, reading history, saved positions, bookmarks, highlights, and preferences.
