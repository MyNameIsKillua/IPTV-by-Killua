package dev.killua.iptv.domain.presence

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RichPresenceTest {

    private val now = 1_800_000_000_000L
    private val since = now - 20 * 60_000L
    private val playing = PresenceClock(playing = true)

    private val channel = Watching(WatchingKind.Live, "DE | Testkanal 1 HD")
    private val film = Watching(WatchingKind.Movie, "Ein Testfilm")
    private val episode = Watching(WatchingKind.Episode, "S2 E7 · Die Folge", seriesName = "Testserie")

    private fun activity(
        watching: Watching?,
        detail: PresenceDetail,
        clock: PresenceClock = playing,
    ) = RichPresence.activityFor(watching, detail, clock, now, since)

    @Test
    fun `nothing playing shows nothing`() {
        assertThat(activity(null, PresenceDetail.Title)).isNull()
    }

    @Test
    fun `the default level says what kind of thing plays and never its name`() {
        assertThat(PresenceDetail.DEFAULT).isEqualTo(PresenceDetail.Kind)
        val live = activity(channel, PresenceDetail.Kind)!!
        val movie = activity(film, PresenceDetail.Kind, PresenceClock(true, 0, 90 * 60_000L))!!
        val series = activity(episode, PresenceDetail.Kind, PresenceClock(true, 0, 45 * 60_000L))!!

        assertThat(live.details).isEqualTo("Watching live TV")
        assertThat(movie.details).isEqualTo("Watching a film")
        assertThat(series.details).isEqualTo("Watching a series")
        listOf(live, movie, series).forEach {
            assertThat(it.state).isNull()
            assertThat(it.toString()).doesNotContain("Test")
        }
    }

    @Test
    fun `minimal says only that something is watched, with no clock`() {
        val shown = activity(film, PresenceDetail.Minimal, PresenceClock(true, 0, 90 * 60_000L))!!
        assertThat(shown).isEqualTo(PresenceActivity(details = "Watching"))
        assertThat(activity(film, PresenceDetail.Minimal, PresenceClock(false))!!.details)
            .isEqualTo("Paused")
    }

    @Test
    fun `the title level names the channel, the film, and the series with its episode`() {
        assertThat(activity(channel, PresenceDetail.Title)!!.let { it.details to it.state })
            .isEqualTo("DE | Testkanal 1 HD" to "Live TV")
        assertThat(activity(film, PresenceDetail.Title)!!.let { it.details to it.state })
            .isEqualTo("Ein Testfilm" to "Film")
        assertThat(activity(episode, PresenceDetail.Title)!!.let { it.details to it.state })
            .isEqualTo("Testserie" to "S2 E7 · Die Folge")
    }

    @Test
    fun `an episode whose series is unknown is named by its own label`() {
        val shown = activity(episode.copy(seriesName = null), PresenceDetail.Title)!!
        assertThat(shown.details to shown.state).isEqualTo("S2 E7 · Die Folge" to "Series")
    }

    @Test
    fun `a live channel counts up from when it started`() {
        val shown = activity(channel, PresenceDetail.Kind)!!
        assertThat(shown.startEpochSeconds).isEqualTo(since / 1000)
        assertThat(shown.endEpochSeconds).isNull()
    }

    @Test
    fun `a film counts down what is left`() {
        val clock = PresenceClock(playing = true, positionMs = 30 * 60_000L, lengthMs = 90 * 60_000L)
        val shown = activity(film, PresenceDetail.Kind, clock)!!
        assertThat(shown.endEpochSeconds).isEqualTo(now / 1000 + 60 * 60)
        assertThat(shown.startEpochSeconds).isNull()
    }

    @Test
    fun `a film with no known length counts up instead of inventing an end`() {
        val shown = activity(film, PresenceDetail.Kind, PresenceClock(true, 5_000, 0))!!
        assertThat(shown.startEpochSeconds).isEqualTo(since / 1000)
        assertThat(shown.endEpochSeconds).isNull()
    }

    @Test
    fun `paused says so and shows no clock`() {
        val paused = PresenceClock(playing = false, positionMs = 1_000, lengthMs = 90 * 60_000L)
        val kind = activity(film, PresenceDetail.Kind, paused)!!
        val title = activity(film, PresenceDetail.Title, paused)!!
        assertThat(kind).isEqualTo(PresenceActivity("Watching a film", "Paused"))
        assertThat(title).isEqualTo(PresenceActivity("Ein Testfilm", "Paused"))
    }

    @Test
    fun `a title that looks like an address falls back to the kind`() {
        listOf(
            "http://provider.example/live/user/pass/1.ts",
            "Sender www.provider.example",
            "get?username=someone&password=hunter2",
            "Kanal list.m3u",
        ).forEach { title ->
            val shown = activity(Watching(WatchingKind.Live, title), PresenceDetail.Title)!!
            assertThat(shown.details).isEqualTo("Watching live TV")
            assertThat(shown.state).isNull()
        }
    }

    @Test
    fun `text is folded, and cut to what Discord accepts`() {
        assertThat(RichPresence.safeText("  Ein\tFilm \n mit  Zeilen ")).isEqualTo("Ein Film mit Zeilen")
        assertThat(RichPresence.safeText("X")).isNull()
        assertThat(RichPresence.safeText("   ")).isNull()
        val long = RichPresence.safeText("a".repeat(500))!!
        assertThat(long.length).isEqualTo(RichPresence.MAX_TEXT)
        assertThat(long).endsWith("…")
    }

    @Test
    fun `a one-letter channel name is not sent, because Discord would refuse the whole activity`() {
        val shown = activity(Watching(WatchingKind.Live, "X"), PresenceDetail.Title)!!
        assertThat(shown.details).isEqualTo("Watching live TV")
    }

    @Test
    fun `a clock that drifts a little is not a change, a seek is`() {
        val base = PresenceActivity("Watching a film", endEpochSeconds = 10_000)
        assertThat(RichPresence.differs(base, base.copy(endEpochSeconds = 10_003))).isFalse()
        assertThat(RichPresence.differs(base, base.copy(endEpochSeconds = 10_300))).isTrue()
        assertThat(RichPresence.differs(base, base.copy(endEpochSeconds = null))).isTrue()
        assertThat(RichPresence.differs(base, base.copy(state = "Paused"))).isTrue()
        assertThat(RichPresence.differs(null, base)).isTrue()
        assertThat(RichPresence.differs(base, null)).isTrue()
        assertThat(RichPresence.differs(null, null)).isFalse()
    }

    @Test
    fun `an unknown stored level falls back to the default rather than to showing more`() {
        assertThat(PresenceDetail.fromName(null)).isEqualTo(PresenceDetail.Kind)
        assertThat(PresenceDetail.fromName("Everything")).isEqualTo(PresenceDetail.Kind)
        assertThat(PresenceDetail.fromName("Title")).isEqualTo(PresenceDetail.Title)
    }

    @Test
    fun `the image is always the project's own asset`() {
        val shown = activity(film, PresenceDetail.Title)!!
        assertThat(shown.largeImage).isEqualTo("logo")
        assertThat(shown.largeText).isEqualTo("Killua IPTV")
    }
}
