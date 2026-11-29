package dev.killua.iptv.data.repository

import dev.killua.iptv.core.database.PlaylistSourceDao
import dev.killua.iptv.core.database.PlaylistSourceEntity
import dev.killua.iptv.core.database.toDomain
import dev.killua.iptv.core.database.toEntity
import dev.killua.iptv.core.network.StreamUrlRefusal
import dev.killua.iptv.data.playlist.PlaylistProbe
import dev.killua.iptv.data.playlist.PlaylistProbeResult
import dev.killua.iptv.domain.playlist.AddSourceResult
import dev.killua.iptv.domain.playlist.PlaylistSource
import dev.killua.iptv.domain.playlist.PlaylistSources
import dev.killua.iptv.domain.repository.AddSourceOutcome
import dev.killua.iptv.domain.repository.PlaylistSourceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The playlists, backed by the table that holds them.
 *
 * The list is read back out of the store rather than cached beside it. With a ceiling of ten rows
 * the read costs nothing, and it removes the failure this class would otherwise be shaped around:
 * an in-memory copy that a write updated and a concurrent read did not.
 */
class DefaultPlaylistSourceRepository(
    private val dao: PlaylistSourceDao,
    private val probe: PlaylistProbe,
    /** A seam, so a test can add two sources at known times instead of at whatever now is. */
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * Told when a playlist stops contributing to the library, so its channels can go with it.
     *
     * A callback rather than a dependency on the live repository, which would point this class at
     * a library it has no business knowing about - the list of playlists outlives any library and
     * is deliberately not scoped to an account. `AppContainer` is where the two meet.
     *
     * Failures here are swallowed by the caller: the list is the source of truth and a refresh
     * will sweep whatever this missed.
     */
    private val onPlaylistDropped: suspend (sourceId: String) -> Unit = {},
) : PlaylistSourceRepository {

    /**
     * One writer at a time.
     *
     * Not about the database, which serialises its own writes, but about the gap between deciding
     * and writing. [add] reads the list, applies the limit to it, opens a connection, and only
     * then writes - and two presses of the same button overlapping in that gap is how an eleventh
     * source gets past a ceiling of ten.
     */
    private val mutationMutex = Mutex()

    override val sources: Flow<PlaylistSources> = dao.observe().map(::restore)

    override suspend fun current(): PlaylistSources = restore(dao.all())

    override suspend fun add(url: String, name: String): AddSourceOutcome =
        mutationMutex.withLock {
            // The list rules first, and the network only if they pass. An address already in the
            // list, or one the address rule refuses, is worth no connection at all - and refusing
            // before opening one means a mistyped address cannot be used to make the program
            // fetch something on the typist's behalf.
            val candidate = when (val result = restore(dao.all()).add(url, name, now())) {
                is AddSourceResult.Added -> result.source
                is AddSourceResult.AlreadyPresent ->
                    return@withLock AddSourceOutcome.AlreadyPresent(result.existing)
                is AddSourceResult.Refused ->
                    return@withLock AddSourceOutcome.Refused(result.reason)
                AddSourceResult.Full -> return@withLock AddSourceOutcome.Full
            }

            val probed = probe.probe(candidate.url)
            if (probed !is PlaylistProbeResult.Ok) return@withLock probed.asFailure()

            dao.upsert(candidate.toEntity())
            AddSourceOutcome.Added(candidate)
        }

    override suspend fun adopt(url: String, name: String): PlaylistSource? =
        mutationMutex.withLock {
            when (val result = restore(dao.all()).add(url, name, now())) {
                is AddSourceResult.Added -> result.source.also { dao.upsert(it.toEntity()) }
                // Returned as it stands. A name given on the playlists screen outranks the one the
                // sign-in carries, so a later launch must not write over it.
                is AddSourceResult.AlreadyPresent -> result.existing
                is AddSourceResult.Refused, AddSourceResult.Full -> null
            }
        }

    override suspend fun remove(id: String) {
        mutationMutex.withLock { dao.delete(id) }
        dropFromLibrary(id)
    }

    override suspend fun rename(id: String, name: String) = mutationMutex.withLock {
        // Through the domain, so a name is bounded and stripped the same way wherever it enters.
        val renamed = restore(dao.all()).rename(id, name)[id] ?: return@withLock
        dao.setName(id, renamed.name)
    }

    override suspend fun setEnabled(id: String, isEnabled: Boolean) {
        mutationMutex.withLock { dao.setEnabled(id, isEnabled) }
        // Switching off takes the channels out now; switching on cannot put them back without a
        // refresh, because they were never downloaded. The library screen asks for that refresh.
        if (!isEnabled) dropFromLibrary(id)
    }

    /**
     * Outside the mutation lock, on purpose.
     *
     * This reaches the library, which takes the account coordinator's lock, and holding two locks
     * in an order nothing else uses is how a deadlock gets built. The list has already been
     * written by the time this runs, so a failure here leaves the list right and the library
     * merely stale - which the next refresh fixes.
     */
    private suspend fun dropFromLibrary(id: String) {
        try {
            onPlaylistDropped(id)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            // The list is the source of truth; a refresh sweeps whatever this missed.
        }
    }

    private fun restore(rows: List<PlaylistSourceEntity>): PlaylistSources =
        PlaylistSources.restore(rows.map { it.toDomain() })

    /**
     * What a probe that did not say yes means to a caller adding a source.
     *
     * The refusal arrives as a name rather than as the value, and one that does not parse is a
     * disagreement between two versions of the same rule rather than a verdict. Nothing is stored
     * either way; saying the address could not be reached is the honest reading of "we no longer
     * know what this answer meant".
     */
    private fun PlaylistProbeResult.asFailure(): AddSourceOutcome = when (this) {
        PlaylistProbeResult.NotAPlaylist -> AddSourceOutcome.NotAPlaylist
        PlaylistProbeResult.Unreachable -> AddSourceOutcome.Unreachable
        is PlaylistProbeResult.Refused ->
            StreamUrlRefusal.entries.firstOrNull { it.name == reasonName }
                ?.let(AddSourceOutcome::Refused)
                ?: AddSourceOutcome.Unreachable
        is PlaylistProbeResult.Ok -> AddSourceOutcome.Unreachable
    }
}
