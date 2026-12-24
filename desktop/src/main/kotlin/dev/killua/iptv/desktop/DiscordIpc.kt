package dev.killua.iptv.desktop

import dev.killua.iptv.domain.presence.PresenceActivity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.Closeable
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * The project's own Discord application.
 *
 * Public by design: it is what Discord shows as the activity's name and where the `logo` asset
 * lives. It unlocks nothing and identifies nobody, which is why it can be in the code when the sync
 * server's address may not.
 */
internal const val DISCORD_APPLICATION_ID = "1576879048641085531"

/**
 * One end of the local pipe the Discord desktop app listens on.
 *
 * An interface so the protocol can be tested against bytes in memory. The only real one is
 * [WindowsIpcPipe]; nothing here ever opens a network connection.
 */
internal interface IpcPipe : Closeable {
    fun write(bytes: ByteArray)
    fun readFully(into: ByteArray)
}

/**
 * `\\.\pipe\discord-ipc-N`, opened as a file.
 *
 * `RandomAccessFile` because that is all a Windows named pipe needs from Java and it is in
 * `java.base`, so the linked-down runtime the installer ships already has it. Reads block; that is
 * acceptable only because every call comes from [DiscordPresence]'s own daemon thread, never from
 * the window's.
 */
internal class WindowsIpcPipe private constructor(private val file: RandomAccessFile) : IpcPipe {
    override fun write(bytes: ByteArray) = file.write(bytes)
    override fun readFully(into: ByteArray) = file.readFully(into)
    override fun close() = file.close()

    companion object {
        /** Null when nothing listens there - Discord closed, or this slot belongs to no client. */
        fun open(slot: Int): IpcPipe? = runCatching {
            WindowsIpcPipe(RandomAccessFile("""\\.\pipe\discord-ipc-$slot""", "rw"))
        }.getOrNull()
    }
}

internal data class IpcFrame(val opcode: Int, val payload: String)

/** What [PresenceSession] needs of a connection, so its decisions can be tested without a pipe. */
internal interface PresenceConnection : Closeable {
    /** True when shown, false when Discord refused it; [IOException] when it is gone. */
    fun setActivity(activity: PresenceActivity?, withType: Boolean): Boolean
}

/**
 * Discord's framing: a little-endian opcode and length, then that many bytes of JSON.
 */
internal object DiscordFrames {
    const val HANDSHAKE = 0
    const val FRAME = 1
    const val CLOSE = 2
    const val PING = 3
    const val PONG = 4

    /**
     * The largest frame this will read. Discord's answers are a few hundred bytes; a length beyond
     * this is a broken pipe or something that is not Discord, and allocating it would be the bug.
     */
    const val MAX_PAYLOAD = 64 * 1024

    fun encode(opcode: Int, payload: String): ByteArray {
        val body = payload.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(HEADER + body.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(opcode)
            .putInt(body.size)
            .put(body)
            .array()
    }

    fun read(pipe: IpcPipe): IpcFrame {
        val header = ByteArray(HEADER)
        pipe.readFully(header)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val opcode = buffer.int
        val length = buffer.int
        if (length < 0 || length > MAX_PAYLOAD) throw IOException("Unexpected frame length")
        val body = ByteArray(length)
        pipe.readFully(body)
        return IpcFrame(opcode, String(body, Charsets.UTF_8))
    }

    private const val HEADER = 8
}

/**
 * One handshaken connection to the Discord desktop app.
 *
 * Throws [IOException] whenever the pipe is gone, which is how Discord quitting shows up; the
 * caller treats that as "not running" and tries again later.
 */
internal class DiscordConnection private constructor(
    private val pipe: IpcPipe,
    private val pid: Long,
) : PresenceConnection {

    /**
     * Shows [activity], or clears it with null.
     *
     * False when Discord answered with an error - an activity it would not take - rather than when
     * it could not be reached. [withType] asks for *Watching* rather than *Playing*; it is a separate
     * switch because older Discord builds refuse the field, and the caller retries without it.
     */
    override fun setActivity(activity: PresenceActivity?, withType: Boolean): Boolean {
        val nonce = UUID.randomUUID().toString()
        send(DiscordFrames.FRAME, setActivityCommand(activity, pid, nonce, withType).toString())
        // Bounded: Discord interleaves pings and the odd event, but an answer that never comes is a
        // broken connection, not a reason to read for ever.
        repeat(MAX_FRAMES_PER_ANSWER) {
            val frame = DiscordFrames.read(pipe)
            when (frame.opcode) {
                DiscordFrames.PING -> send(DiscordFrames.PONG, frame.payload)
                DiscordFrames.CLOSE -> throw IOException("Discord closed the connection")
                DiscordFrames.FRAME -> {
                    val answer = parse(frame.payload) ?: return@repeat
                    if (answer.string("nonce") != nonce) return@repeat
                    return answer.string("evt") != "ERROR"
                }
            }
        }
        throw IOException("No answer from Discord")
    }

    override fun close() {
        runCatching { send(DiscordFrames.CLOSE, "{}") }
        runCatching { pipe.close() }
    }

    private fun send(opcode: Int, payload: String) = pipe.write(DiscordFrames.encode(opcode, payload))

    companion object {
        /** Discord numbers its pipes from 0; a second client (PTB, Canary) takes the next one. */
        const val SLOTS = 10
        private const val MAX_FRAMES_PER_ANSWER = 16

        /**
         * The first Discord that answers the handshake, or null when none does.
         *
         * A pipe that opens but refuses the handshake - an unknown application id is the usual
         * reason - is closed and the next slot tried, rather than kept half-open.
         */
        fun open(
            applicationId: String,
            pid: Long,
            openPipe: (Int) -> IpcPipe?,
        ): DiscordConnection? {
            for (slot in 0 until SLOTS) {
                val pipe = openPipe(slot) ?: continue
                val ready = runCatching { handshake(pipe, applicationId) }.getOrDefault(false)
                if (ready) return DiscordConnection(pipe, pid)
                runCatching { pipe.close() }
            }
            return null
        }

        private fun handshake(pipe: IpcPipe, applicationId: String): Boolean {
            val hello = buildJsonObject {
                put("v", 1)
                put("client_id", applicationId)
            }
            pipe.write(DiscordFrames.encode(DiscordFrames.HANDSHAKE, hello.toString()))
            repeat(MAX_FRAMES_PER_ANSWER) {
                val frame = DiscordFrames.read(pipe)
                when (frame.opcode) {
                    DiscordFrames.CLOSE -> return false
                    DiscordFrames.PING ->
                        pipe.write(DiscordFrames.encode(DiscordFrames.PONG, frame.payload))
                    DiscordFrames.FRAME -> {
                        val answer = parse(frame.payload) ?: return@repeat
                        when (answer.string("evt")) {
                            "READY" -> return true
                            "ERROR" -> return false
                        }
                    }
                }
            }
            return false
        }
    }
}

/**
 * The `SET_ACTIVITY` command, as Discord's local RPC takes it.
 *
 * Built from the activity's fields one by one rather than serialised wholesale, so nothing can reach
 * Discord that was not deliberately put here: the image is always the project's own asset, and
 * there is no field for an address to arrive in. Timestamps are in seconds.
 */
internal fun setActivityCommand(
    activity: PresenceActivity?,
    pid: Long,
    nonce: String,
    withType: Boolean,
): JsonObject = buildJsonObject {
    put("cmd", "SET_ACTIVITY")
    putJsonObject("args") {
        put("pid", pid)
        // Omitted rather than null: that is how Discord is told to clear what it shows.
        if (activity != null) {
            putJsonObject("activity") {
                // 3 is "Watching". See DiscordConnection.setActivity for why it can be left out.
                if (withType) put("type", 3)
                put("details", activity.details)
                activity.state?.let { put("state", it) }
                if (activity.startEpochSeconds != null || activity.endEpochSeconds != null) {
                    putJsonObject("timestamps") {
                        activity.startEpochSeconds?.let { put("start", it) }
                        activity.endEpochSeconds?.let { put("end", it) }
                    }
                }
                putJsonObject("assets") {
                    put("large_image", activity.largeImage)
                    put("large_text", activity.largeText)
                }
                put("instance", false)
            }
        }
    }
    put("nonce", nonce)
}

private val lenient = Json { ignoreUnknownKeys = true }

private fun parse(payload: String): JsonObject? =
    runCatching { lenient.parseToJsonElement(payload).jsonObject }.getOrNull()

private fun JsonObject.string(key: String): String? =
    runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()
