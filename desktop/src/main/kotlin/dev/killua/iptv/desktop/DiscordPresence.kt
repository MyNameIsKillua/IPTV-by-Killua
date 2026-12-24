package dev.killua.iptv.desktop

import dev.killua.iptv.domain.presence.PresenceActivity
import dev.killua.iptv.domain.presence.RichPresence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.Executors

/** What the Discord card in Settings says. */
enum class DiscordStatus {
    /** Turned off in Settings. Nothing is opened. */
    Off,

    /** On, and nothing is playing, so nothing is shown and no connection is held. */
    Idle,

    /** On, and Discord is showing the current activity. */
    Showing,

    /** On, something is playing, and no Discord answered on this computer. */
    NotRunning,

    /** Discord answered and refused the activity. */
    Refused,
}

/** What should be on Discord right now. */
sealed interface PresenceTarget {
    /** The feature is off: clear anything shown and let go of the pipe. */
    data object Off : PresenceTarget

    /** On, with nothing playing. */
    data object Nothing : PresenceTarget

    data class Show(val activity: PresenceActivity) : PresenceTarget
}

/**
 * The decisions, with no thread and no clock of its own, so every one of them is testable.
 *
 * - **Connects only when there is something to show**, and lets go when there is not: a closed
 *   pipe is how Discord knows to stop showing anything, and an idle client has no business holding
 *   one open.
 * - **Bounded retries.** A Discord that is not running is asked again every [retryMillis], not in a
 *   loop; one that went away mid-session gets a quicker second chance, since that is usually a
 *   restart.
 * - **Rate-limited and de-duplicated.** Discord throttles activity updates, and a film's clock is
 *   recomputed every tick; only a real change is sent, and never closer together than
 *   [minGapMillis]. A change held back by the gap goes out on a later tick, because the caller
 *   keeps asking.
 * - **Never throws.** Every failure becomes a [DiscordStatus]; nothing about Discord may disturb
 *   playback.
 */
internal class PresenceSession(
    private val connect: () -> PresenceConnection?,
    private val minGapMillis: Long = MIN_GAP_MILLIS,
    private val retryMillis: Long = RETRY_MILLIS,
    private val reconnectMillis: Long = RECONNECT_MILLIS,
) {
    var status: DiscordStatus = DiscordStatus.Off
        private set

    private var connection: PresenceConnection? = null
    private var shown: PresenceActivity? = null
    private var lastSentAt = Long.MIN_VALUE
    private var nextAttemptAt = Long.MIN_VALUE

    /**
     * Whether Discord takes the activity type. Assumed until it refuses one; then left out for the
     * rest of the run rather than costing every update a refusal first.
     */
    private var typeAccepted = true

    fun reconcile(target: PresenceTarget, nowMillis: Long) {
        when (target) {
            PresenceTarget.Off -> {
                letGo()
                nextAttemptAt = Long.MIN_VALUE
                status = DiscordStatus.Off
            }

            PresenceTarget.Nothing -> {
                letGo()
                nextAttemptAt = Long.MIN_VALUE
                status = DiscordStatus.Idle
            }

            is PresenceTarget.Show -> show(target.activity, nowMillis)
        }
    }

    private fun show(activity: PresenceActivity, nowMillis: Long) {
        val open = connection ?: run {
            if (nowMillis < nextAttemptAt) return
            val opened = runCatching(connect).getOrNull()
            if (opened == null) {
                status = DiscordStatus.NotRunning
                nextAttemptAt = nowMillis + retryMillis
                return
            }
            connection = opened
            shown = null
            lastSentAt = Long.MIN_VALUE
            opened
        }
        if (!RichPresence.differs(shown, activity)) return
        if (lastSentAt != Long.MIN_VALUE && nowMillis - lastSentAt < minGapMillis) return

        try {
            var accepted = open.setActivity(activity, withType = typeAccepted)
            if (!accepted && typeAccepted) {
                typeAccepted = false
                accepted = open.setActivity(activity, withType = false)
            }
            lastSentAt = nowMillis
            // Remembered even when refused: the same activity would be refused again, and asking
            // every tick would spend the rate limit proving it.
            shown = activity
            status = if (accepted) DiscordStatus.Showing else DiscordStatus.Refused
        } catch (gone: IOException) {
            drop()
            status = DiscordStatus.NotRunning
            nextAttemptAt = nowMillis + reconnectMillis
        } catch (broken: RuntimeException) {
            drop()
            status = DiscordStatus.NotRunning
            nextAttemptAt = nowMillis + retryMillis
        }
    }

    /** Clears what is shown, as a courtesy, and closes. Either may fail; neither matters. */
    private fun letGo() {
        val open = connection ?: return
        if (shown != null) runCatching { open.setActivity(null, withType = false) }
        drop()
    }

    private fun drop() {
        connection?.let { runCatching { it.close() } }
        connection = null
        shown = null
        lastSentAt = Long.MIN_VALUE
    }

    companion object {
        /** Discord allows a handful of updates per twenty seconds; one every five stays well clear. */
        const val MIN_GAP_MILLIS = 5_000L
        const val RETRY_MILLIS = 30_000L
        const val RECONNECT_MILLIS = 5_000L
    }
}

/**
 * Rich Presence for the Windows client: a [PresenceSession] run on a thread of its own.
 *
 * The window only ever calls [set], which never blocks. Every pipe read and write happens on the
 * daemon thread here, so a Discord that stops answering can stall what Discord shows and nothing
 * else - not the window, not playback, not closing the program. Closing the program closes the
 * pipe, and Discord clears the activity by itself when that happens.
 */
class DiscordPresence internal constructor(
    private val session: PresenceSession,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val target = MutableStateFlow<PresenceTarget>(PresenceTarget.Off)
    private val _status = MutableStateFlow(DiscordStatus.Off)
    val status: StateFlow<DiscordStatus> = _status.asStateFlow()

    private val thread = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "discord-presence").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + thread)

    init {
        scope.launch {
            while (isActive) {
                val wanted = target.value
                session.reconcile(wanted, clock())
                _status.value = session.status
                // Back round on the next tick, or at once when the window asks for something else.
                // The tick is what sends a change the rate limit held back, and what retries.
                withTimeoutOrNull(TICK_MILLIS) { target.first { it != wanted } }
            }
        }
    }

    fun set(wanted: PresenceTarget) {
        target.value = wanted
    }

    companion object {
        private const val TICK_MILLIS = 2_000L

        /**
         * Discord's local pipe is a Windows named pipe here. macOS and Linux use a Unix socket, which
         * this does not speak yet, so the setting is not offered there.
         */
        val isSupported: Boolean =
            System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

        fun forThisComputer(): DiscordPresence = DiscordPresence(
            PresenceSession(
                connect = {
                    DiscordConnection.open(
                        applicationId = DISCORD_APPLICATION_ID,
                        pid = ProcessHandle.current().pid(),
                        openPipe = WindowsIpcPipe::open,
                    )
                },
            ),
        )
    }
}
