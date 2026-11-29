package dev.killua.iptv.domain.sync

import dev.killua.iptv.domain.userdata.CURRENT_FORMAT_VERSION
import dev.killua.iptv.domain.userdata.MarkRecord
import dev.killua.iptv.domain.userdata.ProgressRecord
import dev.killua.iptv.domain.userdata.RemovedRecord
import dev.killua.iptv.domain.userdata.UserDataExport
import dev.killua.iptv.domain.userdata.WatchlistRecord

/** The five lists, by the name a [RemovedRecord] carries. Written into files: never rename one. */
object SyncKind {
    const val PROGRESS = "progress"
    const val MOVIE_FAVORITE = "movieFavorite"
    const val SERIES_FAVORITE = "seriesFavorite"
    const val WATCHLIST = "watchlist"
    const val RECENT_CHANNEL = "recentChannel"
}

/**
 * What a sync asks this device to change about its own data: rows to write, rows to take out.
 *
 * Applied on top of whatever the device holds **at the moment of applying**, not of planning — see
 * [applying]. A sync talks to a server for a second or two, and a mark set during that second must
 * not be overwritten by a plan that was made before it existed.
 */
data class SyncChanges(
    val progress: List<ProgressRecord> = emptyList(),
    val movieFavorites: List<MarkRecord> = emptyList(),
    val seriesFavorites: List<MarkRecord> = emptyList(),
    val watchlist: List<WatchlistRecord> = emptyList(),
    val recentChannels: List<MarkRecord> = emptyList(),
    val removed: List<RemovedRecord> = emptyList(),
) {
    val count: Int
        get() = progress.size + movieFavorites.size + seriesFavorites.size + watchlist.size +
            recentChannels.size + removed.size

    val isEmpty: Boolean get() = count == 0

    fun removedOf(kind: String): List<RemovedRecord> = removed.filter { it.kind == kind }
}

/** This device's file as it should now read on the server, and what to change here to match it. */
data class SyncResult(val upload: UserDataExport, val changes: SyncChanges) {
    /**
     * Whether the server copy needs rewriting. Same content as last time — ignoring when it was
     * written — is not worth a request, and a sync that runs every few minutes would otherwise
     * rewrite an unchanged file every few minutes.
     */
    fun uploadNeeded(previous: UserDataExport?): Boolean =
        previous == null || previous.copy(exportedAtEpochMillis = 0) !=
            upload.copy(exportedAtEpochMillis = 0)
}

/**
 * The whole merge rule for keeping several devices in step, as one pure function.
 *
 * **Each row has a timestamp and the newest event wins** — a row being present, at the time it was
 * marked or last watched, or a row being removed, at the time it was taken out. That is a
 * last-writer-wins set, the plainest rule that converges: every device that has seen the same files
 * arrives at the same lists, whatever order it saw them in, and reconciling twice changes nothing.
 * Present wins a tie, because losing a mark to a coincidence is worse than keeping one.
 *
 * **Removals are worked out, not recorded.** Neither client notes the moment something is removed,
 * and making both do so would mean touching every path that deletes — on Android, a schema change.
 * Instead each device keeps the file it last uploaded: a row that was in it and is not in the
 * device's data now was removed here since, and is written down as removed *now*. The cost is
 * precision — a removal is dated to the sync that noticed it, not the tap — which is why the clients
 * sync shortly after a change rather than only on a timer.
 *
 * A removal learned from another device keeps **that device's** time. Re-dating it to now would let
 * it beat a row a third device added in between, and the third device would lose its mark.
 *
 * **One guard against the worst case.** A device whose data is empty while its last upload was not
 * has been wiped — reinstalled, signed out, its storage cleared — not emptied by hand, and treating
 * that as "remove everything" would empty every other device on the next sync. So nothing is
 * worked out as removed then, and the other devices' files simply fill it back up. Removing the very
 * last row someone has therefore does not travel; that is the price, and it is a small one.
 */
object SyncReconciler {

    /** How long a removal is remembered. A device away longer than this may hand a row back. */
    const val REMOVAL_RETENTION_MILLIS: Long = 365L * 24 * 60 * 60 * 1000

    fun reconcile(
        local: UserDataExport,
        previous: UserDataExport?,
        remotes: List<UserDataExport>,
        deviceId: String,
        nowEpochMillis: Long,
    ): SyncResult {
        val wiped = previous != null && local.recordCount == 0 && previous.recordCount > 0
        val derived = if (previous == null || wiped) emptyList() else removedSince(previous, local, nowEpochMillis)
        val knownRemovals = derived + previous?.removed.orEmpty() + remotes.flatMap { it.removed }
        val oldestKept = nowEpochMillis - REMOVAL_RETENTION_MILLIS

        val progress = merge(
            kind = SyncKind.PROGRESS,
            local = local.watchProgress,
            remote = remotes.map { it.watchProgress },
            removals = knownRemovals,
            key = { Key(it.contentType, it.contentId) },
            stamp = { it.updatedAtEpochMillis },
            oldestKept = oldestKept,
            finish = { winner, all ->
                // Only the device that opened the series knows which one an episode belongs to.
                // Keep that knowledge even when another device's newer position wins.
                if (winner.seriesId != null) winner
                else winner.copy(seriesId = all.firstNotNullOfOrNull { it.seriesId })
            },
            // ...but do not call it a change on its own. The phone has nowhere to keep a series id
            // it did not work out itself, so a row differing only in that would be "changed" on
            // every sync, forever, for nothing.
            same = { a, b -> a.copy(seriesId = null) == b.copy(seriesId = null) },
        )
        val movieFavorites = mergeMarks(SyncKind.MOVIE_FAVORITE, local.movieFavorites, remotes.map { it.movieFavorites }, knownRemovals, oldestKept)
        val seriesFavorites = mergeMarks(SyncKind.SERIES_FAVORITE, local.seriesFavorites, remotes.map { it.seriesFavorites }, knownRemovals, oldestKept)
        val recentChannels = mergeMarks(SyncKind.RECENT_CHANNEL, local.recentChannels, remotes.map { it.recentChannels }, knownRemovals, oldestKept)
        val watchlist = merge(
            kind = SyncKind.WATCHLIST,
            local = local.watchlist,
            remote = remotes.map { it.watchlist },
            removals = knownRemovals,
            key = { Key(it.contentType, it.contentId) },
            stamp = { it.addedAtEpochMillis },
            oldestKept = oldestKept,
        )

        val upload = UserDataExport(
            formatVersion = CURRENT_FORMAT_VERSION,
            exportedAtEpochMillis = nowEpochMillis,
            accountFingerprint = local.accountFingerprint,
            watchProgress = progress.present,
            movieFavorites = movieFavorites.present,
            seriesFavorites = seriesFavorites.present,
            watchlist = watchlist.present,
            recentChannels = recentChannels.present,
            deviceId = deviceId,
            removed = (progress.removed + movieFavorites.removed + seriesFavorites.removed +
                watchlist.removed + recentChannels.removed)
                .sortedWith(compareBy({ it.kind }, { it.contentType.orEmpty() }, { it.contentId })),
        )
        val changes = SyncChanges(
            progress = progress.upserts,
            movieFavorites = movieFavorites.upserts,
            seriesFavorites = seriesFavorites.upserts,
            watchlist = watchlist.upserts,
            recentChannels = recentChannels.upserts,
            removed = progress.removals + movieFavorites.removals + seriesFavorites.removals +
                watchlist.removals + recentChannels.removals,
        )
        return SyncResult(upload, changes)
    }

    /** Rows in the last upload that this device no longer has: removed here, dated now. */
    private fun removedSince(
        previous: UserDataExport,
        local: UserDataExport,
        now: Long,
    ): List<RemovedRecord> {
        fun <R> gone(kind: String, before: List<R>, after: List<R>, key: (R) -> Key): List<RemovedRecord> {
            val still = after.mapTo(HashSet(), key)
            return before.map(key).filter { it !in still }
                .map { RemovedRecord(kind = kind, contentId = it.contentId, atEpochMillis = now, contentType = it.contentType) }
        }
        val typed = { r: ProgressRecord -> Key(r.contentType, r.contentId) }
        val saved = { r: WatchlistRecord -> Key(r.contentType, r.contentId) }
        val mark = { r: MarkRecord -> Key(null, r.contentId) }
        return gone(SyncKind.PROGRESS, previous.watchProgress, local.watchProgress, typed) +
            gone(SyncKind.MOVIE_FAVORITE, previous.movieFavorites, local.movieFavorites, mark) +
            gone(SyncKind.SERIES_FAVORITE, previous.seriesFavorites, local.seriesFavorites, mark) +
            gone(SyncKind.WATCHLIST, previous.watchlist, local.watchlist, saved) +
            gone(SyncKind.RECENT_CHANNEL, previous.recentChannels, local.recentChannels, mark)
    }

    private fun mergeMarks(
        kind: String,
        local: List<MarkRecord>,
        remote: List<List<MarkRecord>>,
        removals: List<RemovedRecord>,
        oldestKept: Long,
    ) = merge(kind, local, remote, removals, { Key(null, it.contentId) }, { it.atEpochMillis }, oldestKept)

    private fun <R> merge(
        kind: String,
        local: List<R>,
        remote: List<List<R>>,
        removals: List<RemovedRecord>,
        key: (R) -> Key,
        stamp: (R) -> Long,
        oldestKept: Long,
        finish: (winner: R, all: List<R>) -> R = { winner, _ -> winner },
        same: (R, R) -> Boolean = { a, b -> a == b },
    ): Merged<R> {
        val localByKey = local.associateBy(key)
        // Local first, so that on equal timestamps `maxBy` — which keeps the first maximum — keeps
        // what this device already has rather than churning it for an identical-age copy.
        val presentByKey = (local + remote.flatten()).groupBy(key)
        val removedByKey = removals.asSequence()
            .filter { it.kind == kind }
            .groupBy { Key(it.contentType, it.contentId) }
            .mapValues { (_, all) -> all.maxBy { it.atEpochMillis } }

        val present = ArrayList<R>()
        val stillRemoved = ArrayList<RemovedRecord>()
        val upserts = ArrayList<R>()
        val removalsHere = ArrayList<RemovedRecord>()
        for (k in (presentByKey.keys + removedByKey.keys).sortedWith(KEY_ORDER)) {
            val candidates = presentByKey[k].orEmpty()
            val newest = candidates.maxByOrNull(stamp)
            val removal = removedByKey[k]
            if (newest != null && (removal == null || stamp(newest) >= removal.atEpochMillis)) {
                val winner = finish(newest, candidates)
                present += winner
                val mine = localByKey[k]
                if (mine == null || !same(mine, winner)) upserts += winner
            } else if (removal != null) {
                if (removal.atEpochMillis >= oldestKept) stillRemoved += removal
                if (k in localByKey) removalsHere += removal
            }
        }
        return Merged(present, stillRemoved, upserts, removalsHere)
    }

    private data class Key(val contentType: String?, val contentId: String)

    private class Merged<R>(
        val present: List<R>,
        val removed: List<RemovedRecord>,
        val upserts: List<R>,
        val removals: List<RemovedRecord>,
    )

    private val KEY_ORDER = compareBy<Key>({ it.contentType.orEmpty() }, { it.contentId })
}

/**
 * Lays [changes] over this state, never over anything newer than they are.
 *
 * A row written or a removal noted after the plan was made — a mark set while the server was being
 * asked — has a newer timestamp than anything in the plan, and survives. The phone applies the same
 * rule inside its database transaction; this is the desktop client's version, whose whole state is
 * an export in memory.
 */
fun UserDataExport.applying(changes: SyncChanges): UserDataExport {
    fun <R> apply(
        current: List<R>,
        upserts: List<R>,
        removals: List<RemovedRecord>,
        key: (R) -> Pair<String?, String>,
        stamp: (R) -> Long,
    ): List<R> {
        val rows = LinkedHashMap<Pair<String?, String>, R>()
        current.forEach { rows[key(it)] = it }
        for (row in upserts) {
            val existing = rows[key(row)]
            if (existing == null || stamp(existing) <= stamp(row)) rows[key(row)] = row
        }
        for (removal in removals) {
            val k = removal.contentType to removal.contentId
            val existing = rows[k] ?: continue
            if (stamp(existing) <= removal.atEpochMillis) rows.remove(k)
        }
        return rows.values.toList()
    }
    val typedProgress = { r: ProgressRecord -> r.contentType to r.contentId }
    val typedSaved = { r: WatchlistRecord -> r.contentType to r.contentId }
    val mark = { r: MarkRecord -> null to r.contentId }
    return copy(
        watchProgress = apply(watchProgress, changes.progress, changes.removedOf(SyncKind.PROGRESS), typedProgress) { it.updatedAtEpochMillis },
        movieFavorites = apply(movieFavorites, changes.movieFavorites, changes.removedOf(SyncKind.MOVIE_FAVORITE), mark) { it.atEpochMillis },
        seriesFavorites = apply(seriesFavorites, changes.seriesFavorites, changes.removedOf(SyncKind.SERIES_FAVORITE), mark) { it.atEpochMillis },
        watchlist = apply(watchlist, changes.watchlist, changes.removedOf(SyncKind.WATCHLIST), typedSaved) { it.addedAtEpochMillis },
        recentChannels = apply(recentChannels, changes.recentChannels, changes.removedOf(SyncKind.RECENT_CHANNEL), mark) { it.atEpochMillis },
    )
}
