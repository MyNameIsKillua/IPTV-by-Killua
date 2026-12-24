package dev.killua.iptv.desktop

import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.domain.presence.PresenceActivity
import org.junit.Test
import java.io.IOException

class PresenceSessionTest {

    private class FakeConnection(
        var refuseType: Boolean = false,
        var refuseAll: Boolean = false,
        var gone: Boolean = false,
    ) : PresenceConnection {
        val sent = mutableListOf<Pair<PresenceActivity?, Boolean>>()
        var closed = false

        override fun setActivity(activity: PresenceActivity?, withType: Boolean): Boolean {
            if (gone) throw IOException("pipe closed")
            sent += activity to withType
            return !(refuseAll || (refuseType && withType))
        }

        override fun close() {
            closed = true
        }
    }

    private var available: FakeConnection? = FakeConnection()
    private var connects = 0
    private val session = PresenceSession(
        connect = {
            connects++
            available
        },
        minGapMillis = 5_000,
        retryMillis = 30_000,
        reconnectMillis = 5_000,
    )

    private val live = PresenceActivity("Watching live TV", startEpochSeconds = 1_000)
    private val film = PresenceActivity("Watching a film", endEpochSeconds = 9_000)

    @Test
    fun `off and nothing playing never open Discord`() {
        session.reconcile(PresenceTarget.Off, 0)
        assertThat(session.status).isEqualTo(DiscordStatus.Off)
        session.reconcile(PresenceTarget.Nothing, 0)
        assertThat(session.status).isEqualTo(DiscordStatus.Idle)
        assertThat(connects).isEqualTo(0)
    }

    @Test
    fun `something playing connects and shows it, as Watching`() {
        session.reconcile(PresenceTarget.Show(live), 0)
        assertThat(session.status).isEqualTo(DiscordStatus.Showing)
        assertThat(available!!.sent).containsExactly(live to true)
    }

    @Test
    fun `the same activity is not sent twice, nor a clock that only drifted`() {
        session.reconcile(PresenceTarget.Show(film), 0)
        session.reconcile(PresenceTarget.Show(film), 10_000)
        session.reconcile(PresenceTarget.Show(film.copy(endEpochSeconds = 9_004)), 20_000)
        assertThat(available!!.sent).hasSize(1)
        assertThat(connects).isEqualTo(1)
    }

    @Test
    fun `a change inside the gap waits for a later tick instead of being lost`() {
        session.reconcile(PresenceTarget.Show(live), 0)
        session.reconcile(PresenceTarget.Show(film), 2_000)
        assertThat(available!!.sent.map { it.first }).containsExactly(live)
        session.reconcile(PresenceTarget.Show(film), 5_000)
        assertThat(available!!.sent.map { it.first }).containsExactly(live, film).inOrder()
    }

    @Test
    fun `a Discord that is not running is asked again only after the retry interval`() {
        available = null
        session.reconcile(PresenceTarget.Show(live), 0)
        assertThat(session.status).isEqualTo(DiscordStatus.NotRunning)
        session.reconcile(PresenceTarget.Show(live), 2_000)
        session.reconcile(PresenceTarget.Show(live), 29_000)
        assertThat(connects).isEqualTo(1)

        available = FakeConnection()
        session.reconcile(PresenceTarget.Show(live), 30_000)
        assertThat(connects).isEqualTo(2)
        assertThat(session.status).isEqualTo(DiscordStatus.Showing)
    }

    @Test
    fun `Discord going away mid-session gets a quicker second chance`() {
        session.reconcile(PresenceTarget.Show(live), 0)
        available!!.gone = true
        session.reconcile(PresenceTarget.Show(film), 6_000)
        assertThat(session.status).isEqualTo(DiscordStatus.NotRunning)
        assertThat(available!!.closed).isTrue()

        available = FakeConnection()
        session.reconcile(PresenceTarget.Show(film), 8_000)
        assertThat(connects).isEqualTo(1)
        session.reconcile(PresenceTarget.Show(film), 11_000)
        assertThat(connects).isEqualTo(2)
        assertThat(available!!.sent.map { it.first }).containsExactly(film)
    }

    @Test
    fun `a Discord that refuses the activity type is asked again without it, and never with it again`() {
        available = FakeConnection(refuseType = true)
        session.reconcile(PresenceTarget.Show(live), 0)
        session.reconcile(PresenceTarget.Show(film), 10_000)
        assertThat(available!!.sent).containsExactly(live to true, live to false, film to false).inOrder()
        assertThat(session.status).isEqualTo(DiscordStatus.Showing)
    }

    @Test
    fun `a refused activity is reported and not retried every tick`() {
        available = FakeConnection(refuseAll = true)
        session.reconcile(PresenceTarget.Show(live), 0)
        session.reconcile(PresenceTarget.Show(live), 10_000)
        session.reconcile(PresenceTarget.Show(live), 20_000)
        assertThat(session.status).isEqualTo(DiscordStatus.Refused)
        assertThat(available!!.sent).hasSize(2)
    }

    @Test
    fun `stopping playback clears what is shown and lets go of the pipe`() {
        session.reconcile(PresenceTarget.Show(live), 0)
        val connection = available!!
        session.reconcile(PresenceTarget.Nothing, 1_000)
        assertThat(connection.sent.last()).isEqualTo(null to false)
        assertThat(connection.closed).isTrue()
        assertThat(session.status).isEqualTo(DiscordStatus.Idle)

        // The next title connects afresh and is not held back by the old connection's gap.
        available = FakeConnection()
        session.reconcile(PresenceTarget.Show(film), 1_500)
        assertThat(available!!.sent.map { it.first }).containsExactly(film)
    }

    @Test
    fun `turning it off clears and closes, and says so`() {
        session.reconcile(PresenceTarget.Show(live), 0)
        val connection = available!!
        session.reconcile(PresenceTarget.Off, 1_000)
        assertThat(connection.closed).isTrue()
        assertThat(session.status).isEqualTo(DiscordStatus.Off)
    }

    @Test
    fun `a connect that throws is treated as Discord not running`() {
        val throwing = PresenceSession(connect = { throw IllegalStateException("boom") })
        throwing.reconcile(PresenceTarget.Show(live), 0)
        assertThat(throwing.status).isEqualTo(DiscordStatus.NotRunning)
    }
}
