package dev.killua.iptv.domain.playlist

/**
 * A category in a library assembled from more than one playlist.
 *
 * [playlistSourceId] is the source it came from, or **null when more than one carried it**. Null
 * here means "several", never "unknown" - a category that reached this type came from at least one
 * playlist by construction.
 */
data class MergedCategory(
    /** The group name, which is also its key. See [MergedCategories]. */
    val id: String,
    val name: String,
    val sortOrder: Int,
    val playlistSourceId: String?,
)

/**
 * Folds the categories of several playlists into the one list a viewer browses.
 *
 * **Categories merge by name.** Two playlists that each carry a `group-title` of "News" become one
 * News, holding both their channels. The alternative - keeping them apart as "News (Kitchen)" and
 * "News (Bedroom)" - was rejected because it scales the wrong way: three playlists of twenty
 * groups each would put sixty entries in front of someone who has four kinds of channel. Merging
 * is also what the table already does, since a playlist category is keyed by its own name.
 *
 * **This is the one thing in a merge that may be held in memory.** A playlist is six figures of
 * channels and the parser stays a `Sequence` for exactly that reason, but its *groups* are dozens.
 * Accumulating those is bounded in a way accumulating channels is not, which is why this type
 * exists at all and why it never sees a channel.
 *
 * **Duplicate channels are not its problem, deliberately.** The same address can appear in two
 * playlists; a channel's id is a hash of its address, so both write the same key and the table
 * keeps one row - the later one. Detecting that here would mean holding every channel id of every
 * source, which at ten sources is the heap exhaustion this project has already met once. The
 * database does it for free and the answer is the same.
 */
class MergedCategories(private val limit: Int = MAX_CATEGORIES) {
    private val seen = LinkedHashMap<String, Entry>()

    /**
     * Records that [sourceId] carries a category called [name].
     *
     * Idempotent per source: a playlist naming the same group on four hundred channels is four
     * hundred calls and one category. Blank names are not categories and are ignored - an
     * `#EXTINF` without a `group-title` has no group, which is not the same as having an unnamed
     * one.
     */
    fun observe(name: String, sourceId: String) {
        val key = name.trim()
        if (key.isEmpty()) return
        val existing = seen[key]
        if (existing == null) {
            // A playlist is untrusted input and could name an unbounded number of groups. Past the
            // limit the rest are dropped rather than the library refused: the channels in them
            // still arrive, and a channel whose group was dropped is browsable everywhere a
            // category is not the path to it.
            if (seen.size >= limit) return
            seen[key] = Entry(sourceId = sourceId, isShared = false)
            return
        }
        if (existing.sourceId != sourceId) existing.isShared = true
    }

    /**
     * The merged list, in the order the categories were first met.
     *
     * Stable for a given set of playlists read in a given order, which is what keeps a category
     * from moving under someone between refreshes. Switching a playlist on or off does change the
     * set, and with it the order - that is a change the viewer asked for.
     */
    fun result(): List<MergedCategory> = seen.entries.mapIndexed { index, (name, entry) ->
        MergedCategory(
            id = name,
            name = name,
            sortOrder = index,
            playlistSourceId = entry.sourceId.takeUnless { entry.isShared },
        )
    }

    private class Entry(val sourceId: String, var isShared: Boolean)

    companion object {
        /**
         * Two hundred, which is far past any real playlist and far short of a problem.
         *
         * The parser already bounds how many *entries* it will read; nothing bounded how many
         * distinct group names those entries could carry, and every one of them is a string held
         * until the refresh ends.
         */
        const val MAX_CATEGORIES = 200
    }
}
