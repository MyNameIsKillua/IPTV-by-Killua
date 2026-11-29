package dev.killua.iptv.domain.repository

import androidx.paging.PagingData
import dev.killua.iptv.domain.model.EpgEntry
import dev.killua.iptv.domain.model.LiveCategory
import dev.killua.iptv.domain.model.SearchSection
import dev.killua.iptv.domain.model.LiveChannel
import dev.killua.iptv.domain.model.LiveFilter
import kotlinx.coroutines.flow.Flow

data class LiveSyncResult(
    val categoryCount: Int,
    val channelCount: Int,
    val finishedAtEpochMillis: Long,
)

interface LiveRepository {
    /**
     * The next few programmes on one channel, newest fetch reused for a short while.
     *
     * Returns an empty list rather than failing when the provider has no guide for the channel or
     * cannot answer: a missing guide must never stop a channel from playing.
     */
    suspend fun epg(accountId: String, streamId: String): List<EpgEntry>

    /** Global search over cached channel names, bounded by [limit]. */
    suspend fun search(accountId: String, term: String, limit: Int): SearchSection<LiveChannel>

    fun observeCategories(accountId: String): Flow<List<LiveCategory>>

    /** Heuristic languages actually present in the cached library, for the language filter. */
    fun observeLanguages(accountId: String): Flow<List<String>>

    fun channels(accountId: String, filter: LiveFilter): Flow<PagingData<LiveChannel>>
    fun observeRecent(accountId: String, limit: Int = 12): Flow<List<LiveChannel>>
    suspend fun getChannel(accountId: String, streamId: String): LiveChannel?
    suspend fun hasCachedLibrary(accountId: String): Boolean

    /** [onProgress] reports the running channel count after each written batch. */
    suspend fun refresh(accountId: String, onProgress: (Int) -> Unit = {}): LiveSyncResult

    /**
     * Takes one playlist's channels out of the library, without a refresh.
     *
     * For the moment a playlist is removed or switched off. The next refresh would sweep them
     * anyway, but "the next refresh" can be a day away, and until then the channels of a playlist
     * someone just removed are still listed and still play - which reads as the removal having
     * failed rather than as it being pending.
     *
     * A category the playlist shared with another is left standing: the other one's channels are
     * still in it. Its attribution is repaired on the next refresh.
     */
    suspend fun dropPlaylist(accountId: String, playlistSourceId: String)

    suspend fun markRecent(accountId: String, streamId: String)
}
