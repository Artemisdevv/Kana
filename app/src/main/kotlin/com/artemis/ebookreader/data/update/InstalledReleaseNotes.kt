package com.artemis.ebookreader.data.update

internal class InstalledReleaseNotes(
    private val releases: GithubReleases,
    private val files: UpdateFiles,
) {
    suspend fun get(version: String): String? {
        files.cachedNotes(version)?.let { return it }
        val notes = releases.installed(version)?.notes?.takeIf(String::isNotBlank) ?: return null
        runCatching { files.cacheNotes(version, notes) }
        return notes
    }
}
