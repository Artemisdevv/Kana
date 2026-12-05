package com.artemis.ebookreader.feature.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PaginationCacheIdentityTest {
    @Test
    fun applicationVersionCodeIsNotAnIdentityInput() {
        assertFalse(
            PaginationCacheIdentity::class.java.declaredFields
                .any { it.name.contains("applicationVersionCode", ignoreCase = true) },
        )
        assertNotEquals(inputs().legacyKey(6), inputs().legacyKey(7))
    }

    @Test
    fun versionCodeSevenMigratesCompatibleVersionCodeSixCacheKey() {
        val identity = inputs()

        assertNotEquals(identity.key(), identity.legacyKey(applicationVersionCode = 6))
        assertEquals(6, LegacyPaginationCacheApplicationVersionCode)
        assertEquals(identity.legacyKey(6), identity.legacyKey(LegacyPaginationCacheApplicationVersionCode))
        assertNotEquals(identity.legacyKey(6), identity.legacyKey(7))
        assertNotEquals(identity.legacyKey(6), identity.copy(protocolVersion = "pagination-v3").legacyKey(6))
        assertNotEquals(identity.legacyKey(6), identity.copy(rendererVersionName = "next-version").legacyKey(6))
        assertNotEquals(identity.legacyKey(6), identity.copy(layout = "different layout").legacyKey(6))
    }

    @Test
    fun protocolVersionChangesInvalidatePaginationIdentity() {
        val identity = inputs()

        assertNotEquals(identity.key(), identity.copy(protocolVersion = "pagination-v3").key())
    }

    @Test
    fun rendererAndWebViewChangesInvalidatePaginationIdentity() {
        val identity = inputs()

        assertNotEquals(identity.key(), identity.copy(rendererPackageName = "other.webview").key())
        assertNotEquals(identity.key(), identity.copy(rendererVersionName = "next-version").key())
        assertNotEquals(identity.key(), identity.copy(rendererLastUpdateTime = 101L).key())
    }

    @Test
    fun deviceAndEffectiveLayoutChangesInvalidatePaginationIdentity() {
        val identity = inputs()

        assertNotEquals(identity.key(), identity.copy(buildFingerprint = "other-build").key())
        assertNotEquals(identity.key(), identity.copy(uiMode = 2).key())
        assertNotEquals(identity.key(), identity.copy(fullscreen = false).key())
        assertNotEquals(identity.key(), identity.copy(layout = "different viewport or preferences").key())
        assertNotEquals(identity.key(), identity.copy(normalizedResources = listOf("different.xhtml")).key())
    }

    private fun inputs() = PaginationCacheIdentity(
        protocolVersion = "pagination-v2",
        buildFingerprint = "device-build",
        rendererPackageName = "com.google.android.webview",
        rendererVersionName = "157.0.8103.50",
        rendererLastUpdateTime = 100L,
        locales = "en-US",
        locale = "en-US",
        layoutDirection = 0,
        uiMode = 1,
        fullscreen = true,
        layout = "viewport and effective layout settings",
        normalizedResources = listOf("chapter.xhtml", "chapter-2.xhtml"),
    )
}
