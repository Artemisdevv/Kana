package com.artemis.ebookreader.feature.reader

import java.security.MessageDigest

internal const val LegacyPaginationCacheApplicationVersionCode = 6

/**
 * Inputs that can change the measured page map. Application version is intentionally absent.
 * Bump [protocolVersion] when rendering or measurement behavior changes compatibility.
 */
internal data class PaginationCacheIdentity(
    val protocolVersion: String,
    val buildFingerprint: String,
    val rendererPackageName: String,
    val rendererVersionName: String?,
    val rendererLastUpdateTime: Long,
    val locales: String,
    val locale: String,
    val layoutDirection: Int,
    val uiMode: Int,
    val fullscreen: Boolean,
    val layout: String,
    val normalizedResources: List<String>,
) {
    fun key(): String = digest(identityParts().joinToString("\u0000"))

    /** Key format used before app-version-independent cache identity was introduced. */
    fun legacyKey(applicationVersionCode: Int): String =
        digest((listOf(protocolVersion, applicationVersionCode) + identityParts().drop(1)).joinToString("\u0000"))

    private fun identityParts(): List<String> = listOf(
        protocolVersion,
        buildFingerprint,
        rendererPackageName,
        rendererVersionName ?: "null",
        rendererLastUpdateTime.toString(),
        locales,
        locale,
        layoutDirection.toString(),
        uiMode.toString(),
        fullscreen.toString(),
        layout,
    ) + normalizedResources

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
}
