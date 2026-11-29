package dev.killua.iptv.domain.sync

import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.domain.userdata.MarkRecord
import dev.killua.iptv.domain.userdata.UserDataExport
import dev.killua.iptv.domain.userdata.UserDataExportCodec
import dev.killua.iptv.domain.userdata.UserDataImportResult
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Test

class SyncProtocolTest {

    private val account = "cd".repeat(32)
    private val me = "device-me-000001"
    private val other = "device-other-0002"

    @Test
    fun `an https address is kept as a folder`() {
        val parsed = SyncAddress.parse(" https://pi.tailnet.ts.net/sync ") as SyncAddress.Parsed.Ok
        assertThat(parsed.base.toString()).isEqualTo("https://pi.tailnet.ts.net/sync/")
    }

    @Test
    fun `a bare host gets https in front`() {
        val parsed = SyncAddress.parse("pi.tailnet.ts.net") as SyncAddress.Parsed.Ok
        assertThat(parsed.base.toString()).isEqualTo("https://pi.tailnet.ts.net/")
    }

    @Test
    fun `plain http is refused, and nonsense is invalid`() {
        assertThat(SyncAddress.parse("http://pi.tailnet.ts.net/")).isEqualTo(SyncAddress.Parsed.NotHttps)
        assertThat(SyncAddress.parse("HTTP://pi/")).isEqualTo(SyncAddress.Parsed.NotHttps)
        assertThat(SyncAddress.parse("")).isEqualTo(SyncAddress.Parsed.Invalid)
        assertThat(SyncAddress.parse("ftp://pi/")).isEqualTo(SyncAddress.Parsed.Invalid)
    }

    @Test
    fun `query and fragment never reach the requests`() {
        val parsed = SyncAddress.parse("https://pi/dav?token=x#y") as SyncAddress.Parsed.Ok
        assertThat(parsed.base.toString()).isEqualTo("https://pi/dav/")
    }

    @Test
    fun `files land inside the folder, one per device per account`() {
        val base = "https://pi.tailnet.ts.net/dav/".toHttpUrl()
        assertThat(SyncAddress.accountFolder(base, account).toString())
            .isEqualTo("https://pi.tailnet.ts.net/dav/killua-iptv/$account/")
        assertThat(SyncAddress.deviceFile(base, account, me).toString())
            .isEqualTo("https://pi.tailnet.ts.net/dav/killua-iptv/$account/$me.json")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a device id cannot walk out of the folder`() {
        SyncAddress.deviceFile("https://pi/".toHttpUrl(), account, "../../etc")
    }

    @Test
    fun `a listing yields device files whatever the server's prefixes`() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <D:multistatus xmlns:D="DAV:">
              <D:response><D:href>/killua-iptv/$account/</D:href></D:response>
              <D:response><D:href>/killua-iptv/$account/$me.json</D:href></D:response>
              <d:response><d:href>https://pi/killua-iptv/$account/$other.json</d:href></d:response>
              <response><href>/killua-iptv/$account/notes.txt</href></response>
              <response><href>/killua-iptv/$account/bad name.json</href></response>
              <lp1:response><lp1:href>/killua-iptv/$account/$me.json</lp1:href></lp1:response>
            </D:multistatus>
        """.trimIndent()
        assertThat(WebDavListing.deviceFileNames(xml)).containsExactly("$me.json", "$other.json").inOrder()
    }

    private class FakeFolder(val files: MutableMap<String, String> = mutableMapOf()) : SyncFolder {
        var writes = 0
        override suspend fun list() = files.keys.toList()
        override suspend fun read(name: String) = files[name]
        override suspend fun write(name: String, content: String) {
            writes++
            files[name] = content
        }
    }

    private fun export(vararg films: MarkRecord, device: String? = null, fingerprint: String = account) =
        UserDataExport(exportedAtEpochMillis = 1, accountFingerprint = fingerprint, movieFavorites = films.toList(), deviceId = device)

    @Test
    fun `a session reads the other devices, passes over another account, and counts what it could not read`() = runTest {
        val folder = FakeFolder(
            mutableMapOf(
                "$other.json" to UserDataExportCodec.encode(export(MarkRecord("1", 100), device = other)),
                "device-stranger-01.json" to UserDataExportCodec.encode(export(MarkRecord("2", 100), device = "device-stranger-01", fingerprint = "ef".repeat(32))),
                "device-newer-0001.json" to """{"formatVersion":99,"exportedAtEpochMillis":1,"accountFingerprint":"$account"}""",
            ),
        )
        val plan = SyncSession(folder, me).prepare(export(), previous = export(device = me), nowEpochMillis = 1_000)
        assertThat(plan.result.changes.movieFavorites).containsExactly(MarkRecord("1", 100))
        assertThat(plan.otherDevices).isEqualTo(1)
        assertThat(plan.skippedFiles).isEqualTo(1)
    }

    @Test
    fun `publishing writes this device's file, and skips an unchanged one`() = runTest {
        val folder = FakeFolder()
        val session = SyncSession(folder, me)
        val first = session.prepare(export(MarkRecord("1", 100)), previous = null, nowEpochMillis = 1_000)
        assertThat(session.publish(first, previous = null)).isTrue()
        val written = UserDataExportCodec.decode(folder.files.getValue("$me.json")) as UserDataImportResult.Ok
        assertThat(written.export.deviceId).isEqualTo(me)

        val second = session.prepare(export(MarkRecord("1", 100)), previous = first.result.upload, nowEpochMillis = 2_000)
        assertThat(session.publish(second, previous = first.result.upload)).isFalse()
        assertThat(folder.writes).isEqualTo(1)
    }

    @Test
    fun `after losing its own record, a device reads its own file back`() = runTest {
        val folder = FakeFolder(mutableMapOf("$me.json" to UserDataExportCodec.encode(export(MarkRecord("5", 100), device = me))))
        val plan = SyncSession(folder, me).prepare(export(), previous = null, nowEpochMillis = 1_000)
        assertThat(plan.result.changes.movieFavorites).containsExactly(MarkRecord("5", 100))
        assertThat(plan.otherDevices).isEqualTo(0)
    }

    @Test
    fun `a removal survives the trip through the file format`() {
        val withRemoval = export(device = me).copy(
            removed = listOf(dev.killua.iptv.domain.userdata.RemovedRecord(SyncKind.WATCHLIST, "3", 50, "movie")),
        )
        val back = UserDataExportCodec.decode(UserDataExportCodec.encode(withRemoval)) as UserDataImportResult.Ok
        assertThat(back.export).isEqualTo(withRemoval)
    }
}
