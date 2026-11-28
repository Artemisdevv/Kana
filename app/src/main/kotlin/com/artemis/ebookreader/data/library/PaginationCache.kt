package com.artemis.ebookreader.data.library

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Query
import androidx.room.Transaction

@Entity(
    tableName = "pagination_cache",
    primaryKeys = ["assetSha256", "layoutKey"],
    foreignKeys = [ForeignKey(
        ImportedFile::class, ["sha256"], ["assetSha256"], onDelete = ForeignKey.CASCADE,
    )],
)
internal data class PaginationCacheEntry(
    val assetSha256: String,
    val layoutKey: String,
    val pageCounts: String,
)

@Dao
internal abstract class PaginationCacheDao {
    @Query("SELECT pageCounts FROM pagination_cache WHERE assetSha256 = :digest AND layoutKey = :key")
    abstract suspend fun read(digest: String, key: String): String?

    // Only append to an agreed, still-present prefix. A slower writer cannot replace a
    // longer map, and deletion of either the asset or its prefix stops a late writer.
    @Transaction
    open suspend fun append(digest: String, key: String, previous: String, updated: String) {
        if (previous.isEmpty()) insertFirst(digest, key, updated)
        else extend(digest, key, previous, updated)
    }

    @Query("""
        INSERT OR IGNORE INTO pagination_cache (assetSha256, layoutKey, pageCounts)
        SELECT :digest, :key, :updated
        WHERE EXISTS (SELECT 1 FROM imported_files WHERE sha256 = :digest)
    """)
    protected abstract suspend fun insertFirst(digest: String, key: String, updated: String)

    @Query("""
        UPDATE pagination_cache SET pageCounts = :updated
        WHERE assetSha256 = :digest AND layoutKey = :key AND pageCounts = :previous
    """)
    protected abstract suspend fun extend(digest: String, key: String, previous: String, updated: String)

    @Query("DELETE FROM pagination_cache WHERE assetSha256 = :digest AND layoutKey = :key AND pageCounts = :expected")
    abstract suspend fun discard(digest: String, key: String, expected: String)
}

/** A terminated prefix makes appends and exact comparisons unambiguous. */
internal fun decodePageCounts(encoded: String, spineSize: Int): List<Int>? {
    if (encoded.isEmpty() || !encoded.endsWith(',') || encoded.length > spineSize.toLong() * 11) return null
    val counts = encoded.dropLast(1).split(',').map { token ->
        token.toIntOrNull()?.takeIf { it > 0 && it.toString() == token } ?: return null
    }
    return counts.takeIf { it.size <= spineSize }
}
