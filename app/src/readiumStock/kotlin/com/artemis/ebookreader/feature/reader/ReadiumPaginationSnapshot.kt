package com.artemis.ebookreader.feature.reader

import android.webkit.WebView
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.shared.util.Url

internal const val NativePaginationSnapshotAvailable = false

internal suspend fun EpubNavigatorFragment.readNativePaginationSnapshot(
    href: Url,
    view: WebView,
): Pair<Int, Int>? = error("Native pagination snapshots require the debug Readium patch")
