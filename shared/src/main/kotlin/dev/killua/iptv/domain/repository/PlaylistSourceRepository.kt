package dev.killua.iptv.domain.repository

import dev.killua.iptv.core.network.StreamUrlRefusal
import dev.killua.iptv.domain.playlist.PlaylistSource
import dev.killua.iptv.domain.playlist.PlaylistSources
import kotlinx.coroutines.flow.Flow

/**
 * The playlists the viewer keeps, and the only way to change that list.
 *
 * Separate from `SessionRepository` on purpose. That one answers "which library am I looking at",
 * and its `logout` clears everything scoped to the answer; this one answers "which libraries do I
 * have", and must survive exactly that. Folding them together is how the list would get deleted
 * with an account one day.
 */
interface PlaylistSourceRepository {
    /**
     * The list as storage currently holds it, re-checked on every emission.
     *
     * Derived from the store rather than kept alongside it, so there is no second copy that can
     * disagree after a write - and every emission has been through `PlaylistSources.restore`,
     * which is what re-applies the current address rule to addresses written by older versions.
     */
    val sources: Flow<PlaylistSources>

    /** The list once, for a caller that needs an answer rather than a subscription. */
    suspend fun current(): PlaylistSources

    /**
     * Adds an address, after checking it is one.
     *
     * The list rules are applied first and the network only afterwards: an address that is already
     * in the list, or that the address rule refuses, is answered without opening a connection.
     */
    suspend fun add(url: String, name: String): AddSourceOutcome

    /**
     * Takes a playlist the viewer is already signed in to into the list.
     *
     * **Does not probe, and that is the difference from [add].** This address is serving the
     * library right now; opening it a second time at launch would be a request on every start that
     * can only tell us what the sign-in already knows. [add] probes because it is being handed an
     * address nobody has checked.
     *
     * Idempotent, because identity is derived from the address: adopting the same playlist twice
     * finds the first one. An existing entry is returned **unchanged** - a name the viewer gave it
     * here outranks the one the sign-in carries, and a later launch must not overwrite it.
     *
     * Null when it could not be taken, which at this point means only that the list is full or
     * that the address no longer passes the rule. Neither is worth interrupting a launch over.
     */
    suspend fun adopt(url: String, name: String): PlaylistSource?

    /** Removes it, and everything keyed to it becomes unreferenced. The destructive one. */
    suspend fun remove(id: String)

    suspend fun rename(id: String, name: String)

    /** Takes it out of the library without giving it up. See [PlaylistSource.isEnabled]. */
    suspend fun setEnabled(id: String, isEnabled: Boolean)
}

/**
 * Everything adding an address can end as, flattened into one thing a screen can switch on.
 *
 * The list rules and the probe answer different questions and fail differently, but a viewer who
 * pressed one button wants one answer, and a screen that had to combine two results would be
 * where the two got worded inconsistently.
 */
sealed interface AddSourceOutcome {
    data class Added(val source: PlaylistSource) : AddSourceOutcome

    data class AlreadyPresent(val existing: PlaylistSource) : AddSourceOutcome

    /** The address rule would not open it. Never carries the address. */
    data class Refused(val reason: StreamUrlRefusal) : AddSourceOutcome

    data object Full : AddSourceOutcome

    /** It answered, and what came back was not a playlist. A Kodi repository looks like this. */
    data object NotAPlaylist : AddSourceOutcome

    data object Unreachable : AddSourceOutcome
}
