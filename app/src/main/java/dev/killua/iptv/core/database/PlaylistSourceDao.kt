package dev.killua.iptv.core.database

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * The viewer's playlists.
 *
 * Reads come back in the order `PlaylistSources` sorts by - oldest first, then by id - so the
 * list a screen renders and the list the domain holds cannot disagree about where an entry sits.
 * Doing it in SQL rather than after the fact keeps that promise on the one path that does not go
 * through the domain type at all: the export.
 *
 * There is no `deleteAll`. Signing out of an Xtream account clears everything scoped to it, and
 * the playlists are not scoped to it - they belong to the install. A method that tempted a caller
 * to clear them alongside an account would be a way to lose the list by accident.
 */
@Dao
interface PlaylistSourceDao {
    @Upsert
    suspend fun upsert(source: PlaylistSourceEntity)

    @Query("SELECT * FROM playlist_sources ORDER BY addedAtEpochMillis ASC, sourceId ASC")
    suspend fun all(): List<PlaylistSourceEntity>

    @Query("SELECT * FROM playlist_sources ORDER BY addedAtEpochMillis ASC, sourceId ASC")
    fun observe(): Flow<List<PlaylistSourceEntity>>

    @Query("SELECT * FROM playlist_sources WHERE sourceId = :sourceId LIMIT 1")
    suspend fun get(sourceId: String): PlaylistSourceEntity?

    @Query("SELECT COUNT(*) FROM playlist_sources")
    suspend fun count(): Int

    @Query("UPDATE playlist_sources SET name = :name WHERE sourceId = :sourceId")
    suspend fun setName(sourceId: String, name: String)

    @Query("UPDATE playlist_sources SET isEnabled = :isEnabled WHERE sourceId = :sourceId")
    suspend fun setEnabled(sourceId: String, isEnabled: Boolean)

    @Query("DELETE FROM playlist_sources WHERE sourceId = :sourceId")
    suspend fun delete(sourceId: String)
}
