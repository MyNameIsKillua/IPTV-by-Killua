package dev.killua.iptv.data.sync

import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.domain.sync.SyncChanges
import dev.killua.iptv.domain.sync.SyncFailure
import dev.killua.iptv.domain.sync.SyncFolder
import dev.killua.iptv.domain.sync.SyncKind
import dev.killua.iptv.domain.sync.SyncLogin
import dev.killua.iptv.domain.sync.SyncStatus
import dev.killua.iptv.domain.sync.applying
import dev.killua.iptv.domain.userdata.MarkRecord
import dev.killua.iptv.domain.userdata.ProgressRecord
import dev.killua.iptv.domain.userdata.RemovedRecord
import dev.killua.iptv.domain.userdata.UserDataExport
import dev.killua.iptv.domain.userdata.UserDataExportCodec
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Sync on Android, below the keystore: the rows a change becomes, the order of a run, the state file
 * and the WebDAV calls. Nothing here reaches a real server; the WebDAV half talks to a local
 * MockWebServer over plain HTTP, below the https-only address rule that `:shared` tests.
 */
class AndroidSyncTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val server = MockWebServer().apply { start() }

    @After
    fun stop() {
        server.close()
    }

    private val account = "ab".repeat(32)
    private val login = SyncLogin("https://pi.tailnet.ts.net/", "killua", "s3cret-pass")

    private fun data(
        films: List<MarkRecord> = emptyList(),
        progress: List<ProgressRecord> = emptyList(),
    ) = UserDataExport(exportedAtEpochMillis = 1, accountFingerprint = account, movieFavorites = films, watchProgress = progress)

    private class MemoryLogins : SyncLoginStore {
        var stored: SyncLogin? = null
        override suspend fun load() = stored
        override suspend fun save(login: SyncLogin): Boolean {
            stored = login
            return true
        }
        override suspend fun forget() {
            stored = null
        }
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

    @Test
    fun `the writes are exactly the difference the shared rule asks for`() {
        val current = data(
            films = listOf(MarkRecord("1", 100), MarkRecord("2", 500)),
            progress = listOf(ProgressRecord("movie", "5", 10, 100, false, 100)),
        )
        val changes = SyncChanges(
            movieFavorites = listOf(MarkRecord("3", 300), MarkRecord("2", 300)),
            progress = listOf(ProgressRecord("movie", "5", 90, 100, false, 400, seriesId = null)),
            removed = listOf(RemovedRecord(SyncKind.MOVIE_FAVORITE, "1", 200), RemovedRecord(SyncKind.MOVIE_FAVORITE, "2", 200)),
        )
        val writes = SyncWrites.between(current, changes)
        // Film 2 was marked again at 500, after both the incoming copy and the removal: it stays.
        assertThat(writes.movieFavorites).containsExactly(MarkRecord("3", 300))
        assertThat(writes.deletedMovieFavorites).containsExactly(MarkRecord("1", 100))
        assertThat(writes.progress.single().positionMs).isEqualTo(90)
        assertThat(writes.deletedProgress).isEmpty()
        // And it agrees with what the desktop's own rule produces from the same inputs.
        assertThat(current.applying(changes).movieFavorites.map { it.contentId }).containsExactly("2", "3")
    }

    @Test
    fun `a series id the database cannot keep is not a write`() {
        val current = data(progress = listOf(ProgressRecord("episode", "e1", 10, 100, false, 100)))
        val changes = SyncChanges(progress = listOf(ProgressRecord("episode", "e1", 10, 100, false, 100, seriesId = "s9")))
        assertThat(SyncWrites.between(current, changes).progress).isEmpty()
    }

    @Test
    fun `the state file keeps one device id, and replaces a damaged file`() {
        val file = File(folder.root, "sync-state.json")
        val store = SyncStateFile(file)
        val first = store.load()
        store.save(first.copy(lastUploads = mapOf("local-account" to data())))
        assertThat(store.load().deviceId).isEqualTo(first.deviceId)
        assertThat(store.load().lastUploads.keys).containsExactly("local-account")
        file.writeText("not json")
        assertThat(store.load().deviceId).isNotEqualTo(first.deviceId)
    }

    private fun sync(
        memory: MemoryFolder,
        logins: MemoryLogins,
        here: () -> UserDataExport,
        applied: MutableList<SyncChanges>,
        accountId: () -> String? = { "local-account" },
    ) = AndroidSync(
        loginStore = logins,
        stateFile = SyncStateFile(File(folder.root, "state.json")),
        activeAccountId = accountId,
        exportOf = { here() },
        applier = { _, _, changes -> applied += changes },
        folderFor = { _, _, _ -> memory },
        now = { 1_000 },
    )

    @Test
    fun `a run applies what the other device has, then publishes this one's file`() = runTest {
        val memory = MemoryFolder(
            mutableMapOf(
                "device-laptop-0001.json" to UserDataExportCodec.encode(
                    data(films = listOf(MarkRecord("7", 500))).copy(deviceId = "device-laptop-0001"),
                ),
            ),
        )
        val logins = MemoryLogins()
        val applied = mutableListOf<SyncChanges>()
        val android = sync(memory, logins, { data(films = listOf(MarkRecord("1", 100))) }, applied)
        assertThat(android.connect(login)).isNull()
        assertThat(logins.stored).isEqualTo(login)

        val status = android.syncNow()
        assertThat(status).isInstanceOf(SyncStatus.Done::class.java)
        assertThat(applied.single().movieFavorites).containsExactly(MarkRecord("7", 500))
        assertThat(memory.files).hasSize(2)
    }

    @Test
    fun `nobody signed in means nothing is sent`() = runTest {
        val memory = MemoryFolder()
        val logins = MemoryLogins().apply { stored = login }
        val android = sync(memory, logins, { data() }, mutableListOf(), accountId = { null })
        android.syncNow()
        assertThat(memory.files).isEmpty()
    }

    @Test
    fun `a refused login is forgotten, and http is refused before anything is sent`() = runTest {
        val memory = MemoryFolder()
        val logins = MemoryLogins().apply { stored = login }
        val android = sync(memory, logins, { data() }, mutableListOf())
        memory.refuse = true
        assertThat(android.syncNow()).isInstanceOf(SyncStatus.Failed::class.java)
        assertThat(logins.stored).isNull()
        assertThat(android.isOn.value).isFalse()
        assertThat(android.connect(login.copy(address = "http://pi/"))).contains("https://")
    }

    @Test
    fun `turning off forgets the login`() = runTest {
        val logins = MemoryLogins().apply { stored = login }
        val android = sync(MemoryFolder(), logins, { data() }, mutableListOf())
        android.refresh()
        assertThat(android.isOn.value).isTrue()
        android.turnOff()
        assertThat(logins.stored).isNull()
        assertThat(android.status.value).isEqualTo(SyncStatus.Off)
    }

    @Test
    fun `the WebDAV calls create the folder, list, read and write with the login on each`() = runTest {
        server.enqueue(MockResponse(code = 404))
        server.enqueue(MockResponse(code = 201))
        server.enqueue(MockResponse(code = 201))
        server.enqueue(MockResponse(code = 404))
        server.enqueue(MockResponse(code = 204))
        val dav = OkHttpSyncFolder(AndroidSync.defaultClient(), server.url("/dav/"), account, login)
        assertThat(dav.list()).isEmpty()
        assertThat(dav.read("device-a-000001.json")).isNull()
        dav.write("device-a-000001.json", "{}")

        val requests = List(5) { server.takeRequest() }
        assertThat(requests.map { it.method }).containsExactly("PROPFIND", "MKCOL", "MKCOL", "GET", "PUT").inOrder()
        assertThat(requests.all { it.headers["Authorization"].orEmpty().startsWith("Basic ") }).isTrue()
        assertThat(requests.last().url.encodedPath).isEqualTo("/dav/killua-iptv/$account/device-a-000001.json")
    }

    @Test(expected = SyncFailure.Server::class)
    fun `a redirect is not followed`() = runTest {
        server.enqueue(MockResponse(code = 301, headers = okhttp3.Headers.headersOf("Location", "https://elsewhere.example/")))
        OkHttpSyncFolder(AndroidSync.defaultClient(), server.url("/dav/"), account, login).list()
    }
}
