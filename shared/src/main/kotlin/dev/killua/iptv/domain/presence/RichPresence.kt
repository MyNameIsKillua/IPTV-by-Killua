package dev.killua.iptv.domain.presence

/**
 * What Discord is told while something plays, and nothing else.
 *
 * Off unless the viewer turns it on, because everything here ends up in front of every friend and
 * every server the viewer shares on Discord. The diagnostics report was built so that no title can
 * reach it; this is the one feature whose *point* is to show what is on, so the amount it shows is
 * the viewer's choice in three steps, and the middle one — what kind of thing, never which — is the
 * default.
 *
 * Only names travel. A channel, a film, an episode label; never a server, an account, a stream or
 * artwork address, a provider category. Artwork is the one that would be easy to get wrong: a
 * provider's poster address can carry the account in it, which is why the only image is the one
 * uploaded to the project's own Discord application ([LARGE_IMAGE]).
 *
 * Platform-neutral on purpose, though only the Windows client uses it: the decision about what may
 * be shown is a rule, and a rule belongs where it can be tested without Discord running.
 */
object RichPresence {
    /** The art asset's key in the Discord application. */
    const val LARGE_IMAGE = "logo"
    const val APP_NAME = "Killua IPTV"

    /** Discord rejects an activity whose text is shorter or longer than this. */
    const val MIN_TEXT = 2
    const val MAX_TEXT = 128

    /**
     * How far a clock may drift before it is worth telling Discord again.
     *
     * A film's end time is worked out from "now plus what is left", so it moves by a few
     * milliseconds every time it is computed. Resending each of those would spend Discord's rate
     * limit on nothing; a seek moves it by far more than this and is resent.
     */
    const val CLOCK_TOLERANCE_SECONDS = 15L

    /**
     * The activity for [watching], or null when nothing should be shown.
     *
     * [sinceMillis] is when this title started playing, which is what a live channel counts up from:
     * it has no length to count down. A film or an episode counts down what is left instead, and
     * only while it plays — a paused film says so and shows no clock, because a countdown that does
     * not move reads as a bug.
     */
    fun activityFor(
        watching: Watching?,
        detail: PresenceDetail,
        clock: PresenceClock,
        nowMillis: Long,
        sinceMillis: Long,
    ): PresenceActivity? {
        watching ?: return null
        if (detail == PresenceDetail.Minimal) {
            return PresenceActivity(details = if (clock.playing) "Watching" else "Paused")
        }

        val kindLine = when (watching.kind) {
            WatchingKind.Live -> "Watching live TV"
            WatchingKind.Movie -> "Watching a film"
            WatchingKind.Episode -> "Watching a series"
        }
        val named = if (detail == PresenceDetail.Title) titled(watching) else null
        val details = named?.first ?: kindLine
        val state = if (clock.playing) named?.second else "Paused"

        if (!clock.playing) return PresenceActivity(details = details, state = state)
        val nowSeconds = nowMillis / 1000L
        return when {
            watching.kind == WatchingKind.Live || clock.lengthMs <= 0L ->
                PresenceActivity(details, state, startEpochSeconds = sinceMillis / 1000L)

            else -> {
                val leftSeconds = ((clock.lengthMs - clock.positionMs).coerceAtLeast(0L)) / 1000L
                PresenceActivity(details, state, endEpochSeconds = nowSeconds + leftSeconds)
            }
        }
    }

    /**
     * True when [next] says something [previous] did not.
     *
     * Text has to match exactly; a clock only has to be within [CLOCK_TOLERANCE_SECONDS]. Going from
     * a clock to none, or the other way, is a change.
     */
    fun differs(previous: PresenceActivity?, next: PresenceActivity?): Boolean {
        if (previous == null || next == null) return previous != next
        if (previous.details != next.details || previous.state != next.state) return true
        return clockDiffers(previous.startEpochSeconds, next.startEpochSeconds) ||
            clockDiffers(previous.endEpochSeconds, next.endEpochSeconds)
    }

    /**
     * A provider's name for something, made fit to show, or null when it is not.
     *
     * Whitespace and control characters are folded, the length is cut to what Discord accepts, and
     * anything that looks like an address is refused outright rather than cleaned: a provider that
     * puts a URL in a title has put something there that may well carry the account, and the safe
     * answer is to fall back to saying what kind of thing is playing.
     */
    fun safeText(raw: String?): String? {
        raw ?: return null
        val folded = raw
            .map { if (it.isISOControl() || it.isWhitespace()) ' ' else it }
            .joinToString("")
            .replace(Regex(" {2,}"), " ")
            .trim()
        if (folded.length < MIN_TEXT) return null
        if (ADDRESS.containsMatchIn(folded)) return null
        if (folded.length <= MAX_TEXT) return folded
        return folded.take(MAX_TEXT - 1).trimEnd() + "…"
    }

    /** The name and the line under it, for the one level that shows names. */
    private fun titled(watching: Watching): Pair<String, String?>? = when (watching.kind) {
        WatchingKind.Live -> safeText(watching.title)?.let { it to "Live TV" }
        WatchingKind.Movie -> safeText(watching.title)?.let { it to "Film" }
        WatchingKind.Episode -> {
            val series = safeText(watching.seriesName)
            val episode = safeText(watching.title)
            when {
                series != null -> series to episode
                episode != null -> episode to "Series"
                else -> null
            }
        }
    }

    private fun clockDiffers(a: Long?, b: Long?): Boolean {
        if (a == null || b == null) return a != b
        return kotlin.math.abs(a - b) > CLOCK_TOLERANCE_SECONDS
    }

    /**
     * What an address looks like, loosely and on purpose: a scheme, a `www.`, or the query keys a
     * provider's own links use for the account. Refusing a film that happens to be called
     * "username=" is a price worth paying for never showing one that is an address.
     */
    private val ADDRESS = Regex(
        """(?i)([a-z][a-z0-9+.-]*://|www\.|username=|password=|\.m3u8?\b|/get\.php|/player_api\.php)""",
    )
}

/** How much of what is playing Discord may show. Stored by name. */
enum class PresenceDetail {
    /** Only that something is being watched in Killua IPTV. */
    Minimal,

    /** Live TV, a film or a series — never which one. The default. */
    Kind,

    /** The channel, the film, or the series and episode, by name. Only when the viewer chooses it. */
    Title,
    ;

    companion object {
        val DEFAULT = Kind

        /** Unknown or missing names fall back to the default rather than to showing more. */
        fun fromName(name: String?): PresenceDetail = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

enum class WatchingKind { Live, Movie, Episode }

/** What is playing, as far as presence is concerned: names only, never an address. */
data class Watching(
    val kind: WatchingKind,
    /** The channel or film name, or the episode's own label. */
    val title: String,
    /** The series an episode belongs to, where the screen that started it knew. */
    val seriesName: String? = null,
)

/** Where playback is, for the clock Discord draws. */
data class PresenceClock(
    val playing: Boolean,
    val positionMs: Long = 0L,
    val lengthMs: Long = 0L,
)

/** One activity as Discord will show it. The image and its caption are always the project's own. */
data class PresenceActivity(
    val details: String,
    val state: String? = null,
    val startEpochSeconds: Long? = null,
    val endEpochSeconds: Long? = null,
) {
    val largeImage: String get() = RichPresence.LARGE_IMAGE
    val largeText: String get() = RichPresence.APP_NAME
}
