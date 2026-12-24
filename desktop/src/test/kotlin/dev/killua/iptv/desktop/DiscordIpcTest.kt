package dev.killua.iptv.desktop

import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.domain.presence.PresenceActivity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DiscordIpcTest {

    /**
     * A Discord in memory: it answers the handshake and every command the way the real one does,
     * and records everything it was sent.
     */
    private class FakeDiscord(
        private val acceptHandshake: Boolean = true,
        private val refuseType: Boolean = false,
        private val pingFirst: Boolean = false,
    ) : IpcPipe {
        val received = mutableListOf<IpcFrame>()
        private val pending = ArrayDeque<Byte>()
        private var partial = ByteArray(0)
        var closed = false

        override fun write(bytes: ByteArray) {
            partial += bytes
            while (partial.size >= 8) {
                val header = ByteBuffer.wrap(partial, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
                val opcode = header.int
                val length = header.int
                if (partial.size < 8 + length) return
                val frame = IpcFrame(opcode, String(partial, 8, length, Charsets.UTF_8))
                partial = partial.copyOfRange(8 + length, partial.size)
                received += frame
                answer(frame)
            }
        }

        private fun answer(frame: IpcFrame) {
            when (frame.opcode) {
                DiscordFrames.HANDSHAKE -> if (acceptHandshake) {
                    queue(DiscordFrames.FRAME, """{"cmd":"DISPATCH","evt":"READY","data":{"v":1}}""")
                } else {
                    queue(DiscordFrames.CLOSE, """{"code":4000,"message":"Invalid Client ID"}""")
                }

                DiscordFrames.FRAME -> {
                    val command = Json.parseToJsonElement(frame.payload).jsonObject
                    val nonce = command["nonce"]!!.jsonPrimitive.content
                    val hasType = command["args"]!!.jsonObject["activity"]?.jsonObject?.containsKey("type") == true
                    if (pingFirst) queue(DiscordFrames.PING, "{}")
                    // Something else Discord might say first, which must not be taken for the answer.
                    queue(DiscordFrames.FRAME, """{"cmd":"DISPATCH","evt":"SOMETHING","nonce":null}""")
                    val evt = if (refuseType && hasType) "\"ERROR\"" else "null"
                    queue(DiscordFrames.FRAME, """{"cmd":"SET_ACTIVITY","evt":$evt,"nonce":"$nonce"}""")
                }
            }
        }

        private fun queue(opcode: Int, payload: String) {
            DiscordFrames.encode(opcode, payload).forEach { pending.addLast(it) }
        }

        override fun readFully(into: ByteArray) {
            if (pending.size < into.size) throw EOFException("nothing more to read")
            for (i in into.indices) into[i] = pending.removeFirst()
        }

        override fun close() {
            closed = true
        }

        fun commands(): List<JsonObject> = received
            .filter { it.opcode == DiscordFrames.FRAME }
            .map { Json.parseToJsonElement(it.payload).jsonObject }
    }

    private val film = PresenceActivity(
        details = "Watching a film",
        state = null,
        endEpochSeconds = 1_800_003_600L,
    )

    @Test
    fun `a frame is a little-endian opcode and length, then the JSON`() {
        val bytes = DiscordFrames.encode(DiscordFrames.FRAME, "{}")
        assertThat(bytes.toList()).containsExactly(
            1.toByte(), 0.toByte(), 0.toByte(), 0.toByte(),
            2.toByte(), 0.toByte(), 0.toByte(), 0.toByte(),
            '{'.code.toByte(), '}'.code.toByte(),
        ).inOrder()
    }

    @Test
    fun `an absurd frame length is refused rather than allocated`() {
        val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putInt(Int.MAX_VALUE).array()
        val pipe = object : IpcPipe {
            override fun write(bytes: ByteArray) = Unit
            override fun readFully(into: ByteArray) {
                header.copyInto(into)
            }
            override fun close() = Unit
        }
        assertThrows(IOException::class.java) { DiscordFrames.read(pipe) }
    }

    @Test
    fun `the handshake names the project's application and nothing else`() {
        val discord = FakeDiscord()
        val connection = DiscordConnection.open("1234", pid = 42, openPipe = { discord })
        assertThat(connection).isNotNull()
        val hello = discord.received.first()
        assertThat(hello.opcode).isEqualTo(DiscordFrames.HANDSHAKE)
        assertThat(Json.parseToJsonElement(hello.payload)).isEqualTo(
            buildJsonObject {
                put("v", 1)
                put("client_id", "1234")
            },
        )
    }

    @Test
    fun `empty slots are skipped and the first Discord that answers is used`() {
        val discord = FakeDiscord()
        val tried = mutableListOf<Int>()
        val connection = DiscordConnection.open("1234", pid = 42) { slot ->
            tried += slot
            if (slot == 2) discord else null
        }
        assertThat(connection).isNotNull()
        assertThat(tried).containsExactly(0, 1, 2).inOrder()
    }

    @Test
    fun `a refused handshake is closed, and no Discord at all is null`() {
        val refusing = FakeDiscord(acceptHandshake = false)
        assertThat(DiscordConnection.open("bad", pid = 42) { if (it == 0) refusing else null }).isNull()
        assertThat(refusing.closed).isTrue()
        assertThat(DiscordConnection.open("1234", pid = 42) { null }).isNull()
    }

    @Test
    fun `an activity carries the pid, the text, the clock in seconds, and the project's own image`() {
        val discord = FakeDiscord(pingFirst = true)
        val connection = DiscordConnection.open("1234", pid = 42, openPipe = { discord })!!

        assertThat(connection.setActivity(film, withType = true)).isTrue()

        val command = discord.commands().single()
        assertThat(command["cmd"]!!.jsonPrimitive.content).isEqualTo("SET_ACTIVITY")
        val args = command["args"]!!.jsonObject
        assertThat(args["pid"]!!.jsonPrimitive.long).isEqualTo(42L)
        val activity = args["activity"]!!.jsonObject
        assertThat(activity.keys).containsExactly("type", "details", "timestamps", "assets", "instance")
        assertThat(activity["type"]!!.jsonPrimitive.int).isEqualTo(3)
        assertThat(activity["details"]!!.jsonPrimitive.content).isEqualTo("Watching a film")
        assertThat(activity["timestamps"]!!.jsonObject["end"]!!.jsonPrimitive.long).isEqualTo(1_800_003_600L)
        val assets = activity["assets"]!!.jsonObject
        assertThat(assets["large_image"]!!.jsonPrimitive.content).isEqualTo("logo")
        assertThat(assets["large_text"]!!.jsonPrimitive.content).isEqualTo("Killua IPTV")
        // The ping that came first was answered rather than mistaken for the reply.
        assertThat(discord.received.map { it.opcode }).contains(DiscordFrames.PONG)
    }

    @Test
    fun `clearing sends the command with no activity at all`() {
        val discord = FakeDiscord()
        val connection = DiscordConnection.open("1234", pid = 42, openPipe = { discord })!!
        assertThat(connection.setActivity(null, withType = false)).isTrue()
        assertThat(discord.commands().single()["args"]!!.jsonObject.keys).containsExactly("pid")
    }

    @Test
    fun `an error answer is a refusal, not a failure`() {
        val discord = FakeDiscord(refuseType = true)
        val connection = DiscordConnection.open("1234", pid = 42, openPipe = { discord })!!
        assertThat(connection.setActivity(film, withType = true)).isFalse()
        assertThat(connection.setActivity(film, withType = false)).isTrue()
    }

    @Test
    fun `a pipe that goes quiet is an IOException, which is how Discord quitting shows up`() {
        val discord = FakeDiscord()
        var quiet = false
        val pipe = object : IpcPipe {
            override fun write(bytes: ByteArray) {
                if (!quiet) discord.write(bytes)
            }

            override fun readFully(into: ByteArray) {
                if (quiet) throw EOFException() else discord.readFully(into)
            }

            override fun close() = discord.close()
        }
        val connection = DiscordConnection.open("1234", pid = 42) { if (it == 0) pipe else null }!!
        quiet = true
        assertThrows(IOException::class.java) { connection.setActivity(film, withType = false) }
    }

    @Test
    fun `a pipe that never answers the handshake is no connection`() {
        val quiet = object : IpcPipe {
            override fun write(bytes: ByteArray) = Unit
            override fun readFully(into: ByteArray) = throw EOFException()
            override fun close() = Unit
        }
        assertThat(DiscordConnection.open("1234", pid = 42) { if (it == 0) quiet else null }).isNull()
    }

    @Test
    fun `a state line and a start time go out when the activity has them`() {
        val command = setActivityCommand(
            PresenceActivity("Testkanal", state = "Live TV", startEpochSeconds = 1_799_998_800L),
            pid = 7,
            nonce = "n",
            withType = false,
        )
        val activity = command["args"]!!.jsonObject["activity"]!!.jsonObject
        assertThat(activity.containsKey("type")).isFalse()
        assertThat(activity["state"]!!.jsonPrimitive.content).isEqualTo("Live TV")
        assertThat(activity["timestamps"]!!.jsonObject.keys).containsExactly("start")
    }
}
