package dev.killua.iptv.domain.playlist

import dev.killua.iptv.core.network.StreamUrlPolicy
import dev.killua.iptv.core.network.StreamUrlRefusal
import dev.killua.iptv.core.network.StreamUrlVerdict
import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * One playlist the viewer has added, as a thing that persists rather than as a sign-in.
 *
 * Today a playlist *is* the session: `SessionRepository.loginWithPlaylist` makes an account out of
 * it, and pointing the program at a second file means signing out of the first and losing
 * everything scoped to it. That is the whole reason this type exists - a source is something the
 * viewer keeps a list of, and the list outlives any one of its entries.
 */
data class PlaylistSource(
    /** See [PlaylistSources.identityOf]. Derived from [url], never random. */
    val id: String,
    /** Canonical, and already past [StreamUrlPolicy]. Never the text the viewer typed. */
    val url: String,
    /** What the viewer called it. Blank is allowed and means "no name", not "unnamed". */
    val name: String,
    /**
     * Whether its channels appear in the library.
     *
     * Disabling is deliberately not removing. A provider that is down for a week, or a list the
     * viewer wants out of the way for an evening, should not cost them the source and everything
     * keyed to it - [PlaylistSources.remove] is the destructive one, and it is the only one.
     */
    val isEnabled: Boolean,
    /**
     * Reported, never refused. [StreamUrlPolicy] allows `http` because a real playlist is a mixture
     * of both and always will be; carrying the answer here lets the screen say so.
     */
    val isCleartext: Boolean,
    val addedAtEpochMillis: Long,
) {
    /**
     * The host, and the only part of [url] that is safe to put in front of anyone.
     *
     * A provider's playlist address carries the account in its query - `?username=…&password=…` is
     * the ordinary shape of one - so the whole address is a credential and belongs on a screen as
     * little as a password does. [StreamUrlPolicy] already refuses the `user:pass@host` spelling,
     * which is the other way one hides in an address; this covers the spelling it cannot refuse,
     * because refusing it would refuse most real playlists.
     *
     * Exposed rather than left to each screen to work out, so that showing the safe thing is the
     * easy thing. Falls back to the whole address only when it could not be parsed, which cannot
     * happen for a stored source - every one of them has been through the address rule.
     */
    val host: String
        get() = url.toHttpUrlOrNull()?.host ?: url

    /**
     * What to put on screen: the viewer's own name, else the host.
     *
     * The host rather than the whole address, because the address can be several hundred characters
     * of path and query and none of it helps someone tell two entries apart at a glance.
     */
    val label: String
        get() = name.ifBlank { host }
}

sealed interface AddSourceResult {
    data class Added(val sources: PlaylistSources, val source: PlaylistSource) : AddSourceResult

    /**
     * Reported rather than silently ignored, so the screen can point at the entry the viewer
     * already has instead of appearing to do nothing.
     */
    data class AlreadyPresent(val existing: PlaylistSource) : AddSourceResult

    data class Refused(val reason: StreamUrlRefusal) : AddSourceResult

    data object Full : AddSourceResult
}

/**
 * The viewer's playlists, and the rules for changing that list.
 *
 * Immutable: every change returns a new instance. The list is read while a refresh walks it and
 * written from a screen, and a value that cannot be modified in place removes the question of what
 * happens when those meet.
 *
 * **Nothing here does any I/O.** Whether an address is reachable, and whether what it serves is
 * really a playlist, is `PlaylistProbe`'s answer and is asked before [add] is ever called. This type
 * answers the questions that have an answer without a network: is the address one this program is
 * willing to open, is it already in the list, is there room for it.
 */
class PlaylistSources private constructor(
    /** Stable order: oldest first, then by id, so an entry never moves on its own. */
    val all: List<PlaylistSource>,
) {

    /** The sources a refresh should actually read. See [PlaylistSource.isEnabled]. */
    val enabled: List<PlaylistSource> get() = all.filter { it.isEnabled }

    val isEmpty: Boolean get() = all.isEmpty()

    val isFull: Boolean get() = all.size >= MAX_SOURCES

    operator fun get(id: String): PlaylistSource? = all.firstOrNull { it.id == id }

    /**
     * Adds an address, or says why it did not.
     *
     * The order of the checks is the order the viewer would want to hear them: a refused address is
     * wrong whether or not the list is full, and an address already in the list is worth saying
     * even then.
     */
    fun add(rawUrl: String, name: String, nowEpochMillis: Long): AddSourceResult {
        val allowed = when (val verdict = StreamUrlPolicy.check(rawUrl)) {
            is StreamUrlVerdict.Refused -> return AddSourceResult.Refused(verdict.reason)
            is StreamUrlVerdict.Allowed -> verdict
        }

        val id = identityOf(allowed.url)
        get(id)?.let { return AddSourceResult.AlreadyPresent(it) }
        if (isFull) return AddSourceResult.Full

        val source = PlaylistSource(
            id = id,
            url = allowed.url,
            name = cleanName(name),
            isEnabled = true,
            isCleartext = allowed.isCleartext,
            addedAtEpochMillis = nowEpochMillis,
        )
        return AddSourceResult.Added(sorted(all + source), source)
    }

    /** Unknown ids are not an error: the screen and the list can disagree for an instant. */
    fun remove(id: String): PlaylistSources = sorted(all.filterNot { it.id == id })

    fun rename(id: String, name: String): PlaylistSources =
        mapping(id) { it.copy(name = cleanName(name)) }

    fun setEnabled(id: String, isEnabled: Boolean): PlaylistSources =
        mapping(id) { it.copy(isEnabled = isEnabled) }

    private fun mapping(id: String, change: (PlaylistSource) -> PlaylistSource): PlaylistSources {
        if (get(id) == null) return this
        return sorted(all.map { if (it.id == id) change(it) else it })
    }

    override fun equals(other: Any?): Boolean = other is PlaylistSources && other.all == all

    override fun hashCode(): Int = all.hashCode()

    override fun toString(): String = "PlaylistSources(${all.size})"

    companion object {
        /**
         * Ten, and the number is about refresh cost rather than about screen space.
         *
         * Every enabled source is a whole file downloaded and parsed on every refresh, and a
         * provider's playlist is six figures of channels. Ten of those is already a minute of work
         * and a good deal of memory on a television; a limit someone can reason about beats
         * discovering the ceiling as a crash.
         */
        const val MAX_SOURCES = 10

        /**
         * A name is viewer text that reaches a screen and an exported file, so it is bounded and
         * stripped of anything that is not printable. Long enough for a sentence, short enough that
         * it cannot push a layout around.
         */
        const val MAX_NAME_CHARACTERS = 60

        private const val ID_HEX_CHARACTERS = 32

        val EMPTY: PlaylistSources = PlaylistSources(emptyList())

        /**
         * Rebuilds a list that was stored, dropping anything no longer allowed.
         *
         * Storage is not a promise that a value is still valid: [StreamUrlPolicy] can tighten
         * between releases, and an address written by an older version has never been checked by
         * the current rule. Re-checking on the way in means a source that would be refused today
         * cannot be reached tomorrow just because it was written down yesterday.
         *
         * Duplicates collapse to the first, and the excess past [MAX_SOURCES] is dropped, because a
         * file can say anything and neither is worth failing over.
         */
        fun restore(stored: List<PlaylistSource>): PlaylistSources {
            val kept = LinkedHashMap<String, PlaylistSource>()
            for (source in stored) {
                if (kept.size >= MAX_SOURCES) break
                val allowed = StreamUrlPolicy.check(source.url) as? StreamUrlVerdict.Allowed
                    ?: continue
                val id = identityOf(allowed.url)
                if (kept.containsKey(id)) continue
                kept[id] = source.copy(
                    id = id,
                    url = allowed.url,
                    name = cleanName(source.name),
                    isCleartext = allowed.isCleartext,
                )
            }
            return sorted(kept.values.toList())
        }

        /**
         * Identity is the address, hashed - never a fresh random id.
         *
         * `loginWithPlaylist` mints a `UUID.randomUUID()` today, and the cost is invisible until
         * someone removes a playlist and adds it back: the second one is a different account, and
         * everything they had watched under the first is deleted as another account's data. A
         * derived id makes that round trip free, and makes "is this already in the list" the same
         * question as "do I already have this id".
         *
         * The same SHA-256 prefix `M3uPlaylistParser` uses for a channel, for the same reason: it
         * is stable for as long as the address is, and it carries none of the address with it.
         */
        fun identityOf(canonicalUrl: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(canonicalUrl.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte) }
                .take(ID_HEX_CHARACTERS)

        private fun cleanName(raw: String): String =
            raw.filterNot(Char::isISOControl).trim().take(MAX_NAME_CHARACTERS)

        private fun sorted(sources: List<PlaylistSource>): PlaylistSources =
            PlaylistSources(sources.sortedWith(compareBy({ it.addedAtEpochMillis }, { it.id })))
    }
}
