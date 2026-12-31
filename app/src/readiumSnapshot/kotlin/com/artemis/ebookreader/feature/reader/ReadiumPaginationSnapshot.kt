package com.artemis.ebookreader.feature.reader

import android.webkit.WebView
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.shared.util.Url

internal const val NativePaginationSnapshotAvailable = true
private val requests = AtomicLong()

internal suspend fun EpubNavigatorFragment.readNativePaginationSnapshot(
    href: Url,
    view: WebView,
): Pair<Int, Int>? = suspendCancellableCoroutine { continuation ->
    val requestId = requests.incrementAndGet()
    requestPaginationSnapshot(requestId, href, view) { result ->
        if (!continuation.isActive || result.requestId != requestId) return@requestPaginationSnapshot
        val snapshot = result as? EpubNavigatorFragment.PaginationSnapshot.Ready
        continuation.resume(snapshot?.let { it.pageIndex to it.count })
    }
}
