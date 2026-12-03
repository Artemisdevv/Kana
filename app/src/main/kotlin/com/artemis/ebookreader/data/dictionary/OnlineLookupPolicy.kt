package com.artemis.ebookreader.data.dictionary

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun loadOnlineDefinition(
    query: DictionaryQuery,
    automatic: Boolean?,
    manual: Boolean,
    connected: () -> Boolean,
    provider: suspend (DictionaryQuery) -> DictionaryResult,
): DictionaryResult? {
    if (automatic != true && !manual) return null
    if (!connected()) return DictionaryResult.Unavailable
    val result = provider(query)
    // Even a provider that completes after cancellation must not publish a stale result.
    currentCoroutineContext().ensureActive()
    return result
}
