package dev.killua.iptv.desktop

import dev.killua.iptv.domain.sync.SyncStatus
import dev.killua.iptv.domain.sync.SyncLogin
import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.domain.sync.SyncChanges
import dev.killua.iptv.domain.sync.SyncFailure
import dev.killua.iptv.domain.sync.SyncFolder
import dev.killua.iptv.domain.sync.applying
import dev.killua.iptv.domain.userdata.MarkRecord
import dev.killua.iptv.domain.userdata.UserDataExport
import dev.killua.iptv.domain.userdata.UserDataExportCodec
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Sync on the desktop: the sealed login, the remembered state, a run, and the WebDAV calls.
 *
 * Nothing here reaches a real server. The WebDAV half talks to a local MockWebServer over plain
 * HTTP, which is why it is tested below the address rule — the rule itself, https only, is tested in
 * `:shared` — and the runs use a folder held in memory.
 */
class DesktopSyncTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val server = MockWebServer().apply { start() }

    @After
    fun stop() {
        server.close()
    }

    private val account = "ab".repeat(32)
    private val login = SyncLogin("https://pi.tailnet.ts.net/", "killua", "s3cret-pass")

    /** Not encryption — a stand-in that makes "the file is not the plain text" checkable. */
    private object ReversingCipher : SecretCipher {
        override val isAvailable = true
        override fun protect(plain: ByteArray) = plain.reversedArray()
        override fun unprotect(sealed: ByteArray) = sealed.reversedArray()
    }

    private object NoCipher : SecretCipher {
        override val isAvailable = false
        override fun protect(plain: ByteArray): ByteArray? = null
        override fun unprotect(sealed: ByteArray): ByteArray? = null
    }

    private class MemoryFolder(val files: MutableMap<String, String> = mutableMapOf()) : SyncFolder {
        var refuse = false
        override suspend fun list(): List<String> {
            if (refuse) throw SyncFailure.Unauthorized()
            return files.keys.toList()
        }
        override suspend fun read(name: String) = files[name]
        override suspend fun write(name: String, content: String) {
            files[name] = content
        }
    }

    private fun sync(dir: File, memory: MemoryFolder, now: Long = 1_000) =
        DesktopSync(dir, ReversingCipher, folderFor = { _, _, _ -> memory }, now = { now })

    private fun state(vararg films: MarkRecord) =
        UserDataExport(exportedAtEpochMillis = 1, accountFingerprint = account, movieFavorites = films.toList())

    @Test
    fun `the login is sealed, never written in the clear, and gone when forgotten`() {
        val vault = SyncLoginVault(folder.root, ReversingCipher)
        assertThat(vault.save(login)).isTrue()
        val onDisk = File(folder.root, "sync-login.bin").readText()
        assertThat(onDisk).doesNotContain("s3cret-pass")
        assertThat(vault.load()).isEqualTo(login)
        vault.forget()
        assertThat(vault.load()).isNull()
    }

    @Test
    fun `without a way to seal it, the login is not kept at all`() {
        val vault = SyncLoginVault(folder.root, NoCipher)
        assertThat(vault.save(login)).isFalse()
        assertThat(File(folder.root, "sync-login.bin").exists()).isFalse()
    }

    @Test
    fun `the device id is made once and kept, and a damaged state file is replaced`() {
        val store = SyncStateStore(folder.root)
        val first = store.load()
        store.save(first)
        assertThat(store.load().deviceId).isEqualTo(first.deviceId)
        File(folder.root, "sync-state.json").writeText("{ not json")
        assertThat(store.load().deviceId).isNotEqualTo(first.deviceId)
    }

    @Test
    fun `connecting keeps a login only when the server accepted it`() = runTest {
        val memory = MemoryFolder()
        val desktop = sync(folder.root, memory)
        assertThat(desktop.connect(login, account)).isNull()
        assertThat(desktop.isOn).isTrue()

        val refused = MemoryFolder().apply { refuse = true }
        val other = DesktopSync(folder.newFolder(), ReversingCipher, folderFor = { _, _, _ -> refused })
        assertThat(other.connect(login, account)).isNotNull()
        assertThat(other.isOn).isFalse()
    }

    @Test
    fun `plain http is refused before anything is sent`() = runTest {
        var asked = false
        val desktop = DesktopSync(folder.root, ReversingCipher, folderFor = { _, _, _ -> asked = true; MemoryFolder() })
        assertThat(desktop.connect(login.copy(address = "http://pi/"), account)).contains("https://")
        assertThat(asked).isFalse()
    }

    @Test
    fun `a run brings in the other device's marks, then publishes this one's file`() = runTest {
        val memory = MemoryFolder(
            mutableMapOf(
                "device-laptop-0001.json" to UserDataExportCodec.encode(
                    state(MarkRecord("7", 500)).copy(deviceId = "device-laptop-0001"),
                ),
            ),
        )
        val desktop = sync(folder.root, memory)
        desktop.connect(login, account)
        var here = state(MarkRecord("1", 100))
        val status = desktop.syncNow(account, current = { here }, apply = { changes -> here = here.applying(changes) })

        assertThat(status).isInstanceOf(SyncStatus.Done::class.java)
        assertThat((status as SyncStatus.Done).otherDevices).isEqualTo(1)
        assertThat(here.movieFavorites.map { it.contentId }).containsExactly("1", "7")
        val mine = memory.files.keys.single { it != "device-laptop-0001.json" }
        assertThat(memory.files.getValue(mine)).contains("\"7\"")
    }

    @Test
    fun `a removal here reaches the server on the next run`() = runTest {
        val memory = MemoryFolder()
        val desktop = sync(folder.root, memory)
        desktop.connect(login, account)
        var here = state(MarkRecord("1", 100), MarkRecord("2", 100))
        val apply: suspend (SyncChanges) -> Unit = { here = here.applying(it) }
        desktop.syncNow(account, { here }, apply)
        here = state(MarkRecord("2", 100))
        desktop.syncNow(account, { here }, apply)

        val written = memory.files.values.single()
        assertThat(written).contains("\"removed\"")
        assertThat(written).contains("movieFavorite")
    }

    @Test
    fun `a refused login is forgotten rather than retried for ever`() = runTest {
        val memory = MemoryFolder()
        val desktop = sync(folder.root, memory)
        desktop.connect(login, account)
        memory.refuse = true
        val status = desktop.syncNow(account, { state() }, {})
        assertThat(status).isInstanceOf(SyncStatus.Failed::class.java)
        assertThat(desktop.isOn).isFalse()
        assertThat(File(folder.root, "sync-login.bin").exists()).isFalse()
    }

    @Test
    fun `turning sync off forgets the login and the state`() = runTest {
        val desktop = sync(folder.root, MemoryFolder())
        desktop.connect(login, account)
        desktop.syncNow(account, { state(MarkRecord("1", 1)) }, {})
        desktop.turnOff()
        assertThat(File(folder.root, "sync-login.bin").exists()).isFalse()
        assertThat(File(folder.root, "sync-state.json").exists()).isFalse()
        assertThat(desktop.status.value).isEqualTo(SyncStatus.Off)
    }

    // --- The WebDAV calls, against a local server -------------------------------------------------

    private fun webDav(): WebDavSyncFolder {
        val base: HttpUrl = server.url("/dav/")
        return WebDavSyncFolder(DesktopSync.defaultClient(), base, account, login)
    }

    @Test
    fun `a missing folder is created, with the login on every request`() = runTest {
        server.enqueue(MockResponse(code = 404))
        server.enqueue(MockResponse(code = 201))
        server.enqueue(MockResponse(code = 405))
        assertThat(webDav().list()).isEmpty()

        val propfind = server.takeRequest()
        assertThat(propfind.method).isEqualTo("PROPFIND")
        assertThat(propfind.headers["Depth"]).isEqualTo("1")
        assertThat(propfind.headers["Authorization"]).startsWith("Basic ")
        assertThat(propfind.url.encodedPath).isEqualTo("/dav/killua-iptv/$account/")
        val root = server.takeRequest()
        assertThat(root.method).isEqualTo("MKCOL")
        assertThat(root.url.encodedPath).isEqualTo("/dav/killua-iptv/")
        assertThat(server.takeRequest().url.encodedPath).isEqualTo("/dav/killua-iptv/$account/")
    }

    @Test
    fun `a listing, a read and a write`() = runTest {
        server.enqueue(
            MockResponse(
                code = 207,
                body = "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/dav/killua-iptv/$account/device-a-000001.json</d:href></d:response></d:multistatus>",
            ),
        )
        server.enqueue(MockResponse(body = "{}"))
        server.enqueue(MockResponse(code = 404))
        server.enqueue(MockResponse(code = 201))
        val dav = webDav()
        assertThat(dav.list()).containsExactly("device-a-000001.json")
        assertThat(dav.read("device-a-000001.json")).isEqualTo("{}")
        assertThat(dav.read("device-b-000002.json")).isNull()
        dav.write("device-a-000001.json", "{\"x\":1}")

        repeat(3) { server.takeRequest() }
        val put = server.takeRequest()
        assertThat(put.method).isEqualTo("PUT")
        assertThat(put.url.encodedPath).isEqualTo("/dav/killua-iptv/$account/device-a-000001.json")
    }

    @Test(expected = SyncFailure.Unauthorized::class)
    fun `a refused login is reported as such`() = runTest {
        server.enqueue(MockResponse(code = 401))
        webDav().list()
    }

    @Test(expected = SyncFailure.Server::class)
    fun `a redirect is not followed, so the login never goes elsewhere`() = runTest {
        server.enqueue(MockResponse(code = 302, headers = okhttp3.Headers.headersOf("Location", "https://elsewhere.example/")))
        webDav().list()
    }

    @Test(expected = SyncFailure.Unreachable::class)
    fun `a server that is not there is unreachable, not a crash`() = runTest {
        val dav = webDav()
        server.close()
        dav.list()
    }
}
