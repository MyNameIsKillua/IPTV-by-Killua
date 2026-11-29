package dev.killua.iptv.domain.sync

/**
 * Seven quick taps on the version number reveal Sync, in both clients.
 *
 * The owner's choice: sync is in the public build, but nobody else needs to see a section that asks
 * for a server they do not have. This hides it, nothing more — it is not a lock, and nothing about
 * sync depends on it being found, because there is no address or login in the build to find.
 *
 * Taps further apart than [windowMillis] start the count again, so seven idle clicks over an
 * evening do not add up to an unlock.
 */
class TapUnlock(
    private val tapsNeeded: Int = TAPS,
    private val windowMillis: Long = WINDOW_MILLIS,
) {
    private var count = 0
    private var lastTap = Long.MIN_VALUE

    /** Counts one tap; true on the one that completes the sequence. */
    fun tap(nowEpochMillis: Long): Boolean {
        if (lastTap == Long.MIN_VALUE || nowEpochMillis - lastTap > windowMillis) count = 0
        lastTap = nowEpochMillis
        count++
        if (count < tapsNeeded) return false
        count = 0
        return true
    }

    companion object {
        const val TAPS = 7
        const val WINDOW_MILLIS = 2_000L
    }
}
