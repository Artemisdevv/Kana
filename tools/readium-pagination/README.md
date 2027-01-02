# Readium 3.4.0 pagination snapshot experiment

The patch changes three navigator source files. It records a WebView load generation and adds a read of the active reflowable pager's existing native metrics after a visual checkpoint. The snapshot echoes the request ID and identifies the resource and WebView. A stale, detached, or unusable view returns an invalidated or failed result. Kana checks the browser document revision before and after this read.

Stage pristine Readium Kotlin Toolkit 3.4.0 sources with the bundled navigator assets, then build with `-PreadiumSnapshot=true`:

```powershell
./tools/readium-pagination/stage-source.ps1 -ReadiumSource <path-to-readium-3.4.0>
./gradlew.bat -PreadiumSnapshot=true :app:assembleDebug :app:assembleDebugAndroidTest
```

The script preserves the original source tree and applies the patch only under the ignored Gradle staging directory. The optional `:readium-pagination` module compiles the staged navigator against the released Readium shared artifact and the navigator's declared dependencies. Kotlin source directories are registered through the Android Gradle plugin's built-in Kotlin source sets. When `-PreadiumSnapshot=true` is present, `:app` swaps in `:readium-pagination` and `app/src/readiumSnapshot/kotlin` for **all** build types (`debug`, `performance`, and `release`), and `release.ps1` passes `-PreadiumSnapshot=true` to `:app:assembleRelease`. Builds without `-PreadiumSnapshot` use the stock Maven `readium-navigator` artifact and `app/src/readiumStock/kotlin`.

The opt-in pagination instrumentation accepts `Baseline`, `Optimized`, `EventRefresh`, and `EventSnapshot` for `paginationPolicy`, and 1 or 2 for `paginationWorkers`. Start with exact resource parity before using throughput results to compare configurations. A patched debug build uses a separate pagination cache protocol.

When rebasing, compare the upstream load and native count paths, restage the pinned source, and repeat exact parity, stale-request and foreground tests. An upstream native snapshot API could replace this patch and its local build module.
