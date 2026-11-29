package dev.killua.iptv.data.repository

import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.core.network.NetworkFailureMapper
import dev.killua.iptv.core.network.NetworkStatus
import dev.killua.iptv.data.xtream.XtreamRemoteDataSource
import dev.killua.iptv.domain.model.Account
import dev.killua.iptv.domain.model.AppFailure
import dev.killua.iptv.domain.model.AppFailureException
import dev.killua.iptv.domain.model.FailureKind
import dev.killua.iptv.domain.model.SessionState
import dev.killua.iptv.domain.model.XtreamCredentials
import dev.killua.iptv.domain.repository.ConnectionTestResult
import dev.killua.iptv.domain.repository.SessionRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import dev.killua.iptv.domain.model.LiveChannel
import dev.killua.iptv.domain.model.StreamHeaders
import dev.killua.iptv.domain.model.LiveCategory
import dev.killua.iptv.domain.model.LibrarySource
import dev.killua.iptv.domain.playlist.PlaylistSource
import dev.killua.iptv.domain.playlist.PlaylistSources

/**
 * Covers the account-scoped write path of the live library. Provider traffic is served by
 * MockWebServer with fictitious data; no real account is ever contacted.
 */
class DefaultLiveRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var repository: DefaultLiveRepository
    private val playlistSource = FakePlaylistSource()

    private val transactions = RecordingTransactionRunner()
    private val liveDao = FakeLiveDao()
    private val accountDao = FakeAccountDao()
    private val vault = FakeCredentialVault(accountId = ACCOUNT)
    private lateinit var session: FakeSessionRepository
    private lateinit var coordinator: AccountDataCoordinator

    /** Set to make every provider call fail, simulating a temporary outage. */
    private var failEveryRequestWith: Int? = null

    /** Movable so the guide cache can be aged past its lifetime. */
    private var clockMillis = 1_000L
    private var epgRequests = 0

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        // Categories and channels are fetched concurrently, so responses are routed by action
        // rather than taken from a fixed queue.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                failEveryRequestWith?.let { return MockResponse().setResponseCode(it) }
                return when (request.requestUrl?.queryParameter("action")) {
                    "get_live_categories" -> jsonResponse(CATEGORIES_JSON)
                    "get_live_streams" -> jsonResponse(CHANNELS_JSON)
                    "get_short_epg" -> {
                        epgRequests++
                        jsonResponse(EPG_JSON)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        vault.serverUrl = server.url("/").toString()
        session = FakeSessionRepository(vault)
        coordinator = AccountDataCoordinator(
            transactions = transactions,
            accountDao = accountDao,
            credentialVault = vault,
            cleaners = { listOf(repository) },
        )
        repository = DefaultLiveRepository(
            liveDao = liveDao,
            accountDao = accountDao,
            accountData = coordinator,
            sessionRepositoryProvider = { session },
            remote = XtreamRemoteDataSource(
                retrofit = Retrofit.Builder().baseUrl(server.url("/")).build(),
                failureMapper = NetworkFailureMapper(
                    object : NetworkStatus {
                        override fun hasActiveNetwork(): Boolean = true
                    },
                ),
            ),
            playlistSource = playlistSource,
            enabledPlaylists = { enabledPlaylists },
            nowMillis = { clockMillis },
        )
    }

    /**
     * What the playlists screen would say is switched on.
     *
     * Empty by default, which is how every test written before playlists were a list behaves: the
     * refresh falls back to reading the one the viewer signed in with.
     */
    private var enabledPlaylists: List<PlaylistSource> = emptyList()

    /**
     * Stands in for a playlist file, so these tests never open a socket for one.
     *
     * It refuses until a test gives it channels, which keeps the Xtream tests honest: if one of
     * them ever reached this, it would say so rather than quietly passing.
     */
    private class FakePlaylistSource : LiveListingSource {
        var channels: List<LiveChannel>? = null

        /** Per address, for the tests that read more than one playlist. Falls back to [channels]. */
        val byUrl = mutableMapOf<String, List<LiveChannel>>()

        /** Every address opened, in order, so a test can prove they were read one at a time. */
        val opened = mutableListOf<String>()

        /** Addresses that should throw when read, for the half-way failure case. */
        val failing = mutableSetOf<String>()

        override suspend fun liveCategories(credentials: XtreamCredentials): List<LiveCategory> {
            check(channels != null || byUrl.isNotEmpty()) {
                "This test did not mean to read a playlist"
            }
            // A playlist lists none up front; the groups are inside the entries.
            return emptyList()
        }

        override suspend fun <T> withLiveChannels(
            credentials: XtreamCredentials,
            block: suspend (Sequence<LiveChannel>) -> T,
        ): T {
            opened += credentials.serverUrl
            if (credentials.serverUrl in failing) error("that playlist could not be read")
            val listing = byUrl[credentials.serverUrl]
                ?: checkNotNull(channels) { "This test did not mean to read a playlist" }
            return block(listing.asSequence())
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `a playlist refresh derives its categories from the groups on the entries`() = runTest {
        vault.source = LibrarySource.Playlist
        playlistSource.channels = listOf(
            playlistChannel(id = "a1", name = "Erstes", group = "News"),
            playlistChannel(id = "a2", name = "Zweites", group = "Sport"),
            playlistChannel(id = "a3", name = "Drittes", group = "News"),
            playlistChannel(id = "a4", name = "Viertes", group = null),
        )

        val result = repository.refresh(ACCOUNT)

        // Two categories from three grouped entries, in the order they first appeared. The
        // ungrouped one is a channel without a category, not a category called nothing.
        assertThat(result.categoryCount).isEqualTo(2)
        assertThat(result.channelCount).isEqualTo(4)
        assertThat(liveDao.categories.map { it.name }).containsExactly("News", "Sport").inOrder()
        // A playlist has no category ids of its own, so the group title is both.
        assertThat(liveDao.categories.map { it.remoteCategoryId })
            .containsExactly("News", "Sport").inOrder()
    }

    @Test
    fun `a playlist refresh records which playlist every row came from`() = runTest {
        vault.source = LibrarySource.Playlist
        vault.serverUrl = "https://lists.example/one.m3u"
        playlistSource.channels = listOf(
            playlistChannel(id = "a1", name = "Erstes", group = "News"),
            playlistChannel(id = "a2", name = "Zweites", group = null),
        )

        repository.refresh(ACCOUNT)

        // Derived from the address rather than looked up anywhere: a source's identity is its
        // address, hashed, so the credentials the refresh already holds are the whole answer.
        val expected = PlaylistSources.identityOf("https://lists.example/one.m3u")
        assertThat(liveDao.channels.map { it.playlistSourceId })
            .containsExactly(expected, expected)
        // With one playlist a category is always that playlist's; null would mean "several".
        assertThat(liveDao.categories.single().playlistSourceId).isEqualTo(expected)
    }

    @Test
    fun `two switched-on playlists become one library`() = runTest {
        vault.source = LibrarySource.Playlist
        vault.serverUrl = KITCHEN_URL
        playlistSource.byUrl[KITCHEN_URL] = listOf(
            playlistChannel(id = "k1", name = "Küche eins", group = "News"),
            playlistChannel(id = "k2", name = "Küche zwei", group = "Sport"),
        )
        playlistSource.byUrl[BEDROOM_URL] = listOf(
            playlistChannel(id = "b1", name = "Schlaf eins", group = "News"),
            playlistChannel(id = "b2", name = "Schlaf zwei", group = "Doku"),
        )
        enabledPlaylists = listOf(playlist(KITCHEN_URL), playlist(BEDROOM_URL))

        val result = repository.refresh(ACCOUNT)

        assertThat(result.channelCount).isEqualTo(4)
        assertThat(liveDao.channels.map { it.name })
            .containsExactly("Küche eins", "Küche zwei", "Schlaf eins", "Schlaf zwei")
        // Read one after another, never composed: holding an open response per playlist while the
        // first drains is what the read timeout would kill.
        assertThat(playlistSource.opened).containsExactly(KITCHEN_URL, BEDROOM_URL).inOrder()
    }

    @Test
    fun `each channel remembers which playlist it came from`() = runTest {
        vault.source = LibrarySource.Playlist
        vault.serverUrl = KITCHEN_URL
        playlistSource.byUrl[KITCHEN_URL] =
            listOf(playlistChannel(id = "k1", name = "Küche eins", group = "News"))
        playlistSource.byUrl[BEDROOM_URL] =
            listOf(playlistChannel(id = "b1", name = "Schlaf eins", group = "News"))
        enabledPlaylists = listOf(playlist(KITCHEN_URL), playlist(BEDROOM_URL))

        repository.refresh(ACCOUNT)

        assertThat(liveDao.channels.associate { it.name to it.playlistSourceId }).containsExactly(
            "Küche eins", PlaylistSources.identityOf(KITCHEN_URL),
            "Schlaf eins", PlaylistSources.identityOf(BEDROOM_URL),
        )
    }

    @Test
    fun `a group both playlists use becomes one category belonging to neither`() = runTest {
        vault.source = LibrarySource.Playlist
        vault.serverUrl = KITCHEN_URL
        playlistSource.byUrl[KITCHEN_URL] = listOf(
            playlistChannel(id = "k1", name = "Küche eins", group = "News"),
            playlistChannel(id = "k2", name = "Küche zwei", group = "Sport"),
        )
        playlistSource.byUrl[BEDROOM_URL] =
            listOf(playlistChannel(id = "b1", name = "Schlaf eins", group = "News"))
        enabledPlaylists = listOf(playlist(KITCHEN_URL), playlist(BEDROOM_URL))

        repository.refresh(ACCOUNT)

        assertThat(liveDao.categories.map { it.name }).containsExactly("News", "Sport").inOrder()
        val byName = liveDao.categories.associateBy { it.name }
        assertThat(byName.getValue("News").playlistSourceId).isNull()
        assertThat(byName.getValue("Sport").playlistSourceId)
            .isEqualTo(PlaylistSources.identityOf(KITCHEN_URL))
    }

    @Test
    fun `a switched-off playlist is not read at all`() = runTest {
        vault.source = LibrarySource.Playlist
        vault.serverUrl = KITCHEN_URL
        playlistSource.byUrl[KITCHEN_URL] =
            listOf(playlistChannel(id = "k1", name = "Küche eins", group = "News"))
        playlistSource.byUrl[BEDROOM_URL] =
            listOf(playlistChannel(id = "b1", name = "Schlaf eins", group = "News"))
        // The viewer switched the kitchen one off, even though it is the one they signed in with.
        enabledPlaylists = listOf(playlist(BEDROOM_URL))

        repository.refresh(ACCOUNT)

        assertThat(playlistSource.opened).containsExactly(BEDROOM_URL)
        assertThat(liveDao.channels.map { it.name }).containsExactly("Schlaf eins")
    }

    @Test
    fun `one playlist failing leaves the previous library whole rather than half replaced`() =
        runTest {
            vault.source = LibrarySource.Playlist
            vault.serverUrl = KITCHEN_URL
            playlistSource.byUrl[KITCHEN_URL] =
                listOf(playlistChannel(id = "k1", name = "Küche eins", group = "News"))
            enabledPlaylists = listOf(playlist(KITCHEN_URL))
            repository.refresh(ACCOUNT)
            val before = liveDao.channels.map { it.remoteStreamId }

            // Now a second playlist is added and it cannot be read. The first still can.
            playlistSource.byUrl[BEDROOM_URL] = emptyList()
            playlistSource.failing += BEDROOM_URL
            enabledPlaylists = listOf(playlist(KITCHEN_URL), playlist(BEDROOM_URL))

            runCatching { repository.refresh(ACCOUNT) }

            // The transaction wrapped both reads, so nothing of this attempt landed. A library
            // half old and half new would be worse than one that is simply not newer.
            assertThat(liveDao.channels.map { it.remoteStreamId }).isEqualTo(before)
        }

    @Test
    fun `an empty list of playlists still reads the one signed in with`() = runTest {
        vault.source = LibrarySource.Playlist
        vault.serverUrl = KITCHEN_URL
        playlistSource.byUrl[KITCHEN_URL] =
            listOf(playlistChannel(id = "k1", name = "Küche eins", group = "News"))
        // Nothing adopted yet. Indistinguishable from "all switched off" here, and guessing this
        // way costs one playlist while guessing the other way empties the library.
        enabledPlaylists = emptyList()

        repository.refresh(ACCOUNT)

        assertThat(liveDao.channels.map { it.name }).containsExactly("Küche eins")
    }

    @Test
    fun `dropping a playlist takes its channels out without waiting for a refresh`() = runTest {
        vault.source = LibrarySource.Playlist
        vault.serverUrl = KITCHEN_URL
        playlistSource.byUrl[KITCHEN_URL] = listOf(
            playlistChannel(id = "k1", name = "Küche eins", group = "Küchengruppe"),
        )
        playlistSource.byUrl[BEDROOM_URL] = listOf(
            playlistChannel(id = "b1", name = "Schlaf eins", group = "Schlafgruppe"),
        )
        enabledPlaylists = listOf(playlist(KITCHEN_URL), playlist(BEDROOM_URL))
        repository.refresh(ACCOUNT)

        repository.dropPlaylist(ACCOUNT, PlaylistSources.identityOf(BEDROOM_URL))

        assertThat(liveDao.channels.map { it.name }).containsExactly("Küche eins")
        assertThat(liveDao.categories.map { it.name }).containsExactly("Küchengruppe")
    }

    @Test
    fun `dropping a playlist leaves a category the other one also fills`() = runTest {
        vault.source = LibrarySource.Playlist
        vault.serverUrl = KITCHEN_URL
        playlistSource.byUrl[KITCHEN_URL] =
            listOf(playlistChannel(id = "k1", name = "Küche eins", group = "News"))
        playlistSource.byUrl[BEDROOM_URL] =
            listOf(playlistChannel(id = "b1", name = "Schlaf eins", group = "News"))
        enabledPlaylists = listOf(playlist(KITCHEN_URL), playlist(BEDROOM_URL))
        repository.refresh(ACCOUNT)

        repository.dropPlaylist(ACCOUNT, PlaylistSources.identityOf(BEDROOM_URL))

        // News belonged to neither alone, so it stays - the kitchen's channel is still in it.
        // Emptying it would have shown a category with nothing behind it.
        assertThat(liveDao.categories.map { it.name }).containsExactly("News")
        assertThat(liveDao.channels.map { it.name }).containsExactly("Küche eins")
    }

    @Test
    fun `dropping a playlist after logout is rejected like every other account write`() = runTest {
        vault.source = LibrarySource.Playlist
        vault.serverUrl = KITCHEN_URL
        playlistSource.byUrl[KITCHEN_URL] =
            listOf(playlistChannel(id = "k1", name = "Küche eins", group = "News"))
        enabledPlaylists = listOf(playlist(KITCHEN_URL))
        repository.refresh(ACCOUNT)
        vault.accountId = "somebody-else"

        val failure = runCatching {
            repository.dropPlaylist(ACCOUNT, PlaylistSources.identityOf(KITCHEN_URL))
        }.exceptionOrNull()

        assertThat(failure).isInstanceOf(AppFailureException::class.java)
        assertThat(liveDao.channels.map { it.name }).containsExactly("Küche eins")
    }

    @Test
    fun `an Xtream refresh records no playlist, because the question does not apply`() = runTest {
        // The default fixtures are an Xtream listing; see setUp.
        repository.refresh(ACCOUNT)

        assertThat(liveDao.channels).isNotEmpty()
        assertThat(liveDao.channels.mapNotNull { it.playlistSourceId }).isEmpty()
        assertThat(liveDao.categories.mapNotNull { it.playlistSourceId }).isEmpty()
    }

    @Test
    fun `a playlist channel keeps the address and headers it can only be played with`() = runTest {
        vault.source = LibrarySource.Playlist
        playlistSource.channels = listOf(
            playlistChannel(
                id = "a1",
                name = "Erstes",
                group = "News",
                directSource = "https://stream.example/a.m3u8",
                headers = StreamHeaders(userAgent = "Mozilla/5.0", referrer = "https://portal.example/"),
            ),
        )

        repository.refresh(ACCOUNT)

        val row = liveDao.channels.single()
        assertThat(row.directSource).isEqualTo("https://stream.example/a.m3u8")
        assertThat(row.streamUserAgent).isEqualTo("Mozilla/5.0")
        assertThat(row.streamReferrer).isEqualTo("https://portal.example/")
    }

    private fun playlistChannel(
        id: String,
        name: String,
        group: String?,
        directSource: String = "https://stream.example/$id.m3u8",
        headers: StreamHeaders? = null,
    ) = LiveChannel(
        id = id,
        categoryId = group,
        name = name,
        logoUrl = null,
        epgChannelId = null,
        containerExtension = "m3u8",
        directSource = directSource,
        providerOrder = 0,
        streamHeaders = headers,
    )

    @Test
    fun `a successful refresh commits categories and channels in one transaction`() = runTest {
        val result = repository.refresh(ACCOUNT)

        assertThat(result.categoryCount).isEqualTo(1)
        assertThat(result.channelCount).isEqualTo(2)
        assertThat(liveDao.categories.map { it.remoteCategoryId }).containsExactly("7")
        assertThat(liveDao.channels.map { it.remoteStreamId }).containsExactly("41", "42")
        assertThat(liveDao.channels.map { it.accountId }.toSet()).containsExactly(ACCOUNT)
        assertThat(transactions.started).isEqualTo(1)
        assertThat(transactions.maximumDepth).isEqualTo(1)
        assertThat(accountDao.lastLiveSyncWrites).containsExactly(ACCOUNT to 1_000L)
        assertThat(session.cachedAccountRefreshes).isEqualTo(1)
    }

    @Test
    fun `a refresh labels channels from their category and falls back to the channel name`() =
        runTest {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.requestUrl?.queryParameter("action")) {
                        "get_live_categories" -> jsonResponse(TAGGED_CATEGORIES_JSON)
                        "get_live_streams" -> jsonResponse(TAGGED_CHANNELS_JSON)
                        else -> MockResponse().setResponseCode(404)
                    }
            }

            repository.refresh(ACCOUNT)

            val languages = liveDao.channels.associate { it.remoteStreamId to it.languageTag }
            // The category carries the tag.
            assertThat(languages["41"]).isEqualTo("de")
            // The category says nothing, so the channel's own leading tag decides.
            assertThat(languages["42"]).isEqualTo("fr")
            // Neither says anything, and a guess would be worse than no label.
            assertThat(languages["43"]).isNull()

            // Unlike a movie title, the sort key keeps the tag: it is part of the channel label.
            // Only the bar itself is folded away, like every other punctuation mark.
            val sortNames = liveDao.channels.associate { it.remoteStreamId to it.sortName }
            assertThat(sortNames["42"]).isEqualTo("fr zweiter kanal")
        }

    @Test
    fun `a refresh whose account was logged out mid-download writes nothing`() = runTest {
        // The vault no longer holds this account by the time the download finishes.
        session.onCredentialsIssued = { vault.accountId = null }

        val failure = assertFailure { repository.refresh(ACCOUNT) }

        assertThat(failure.failure.kind).isEqualTo(FailureKind.AuthenticationFailed)
        assertThat(liveDao.categories).isEmpty()
        assertThat(liveDao.channels).isEmpty()
        assertThat(accountDao.lastLiveSyncWrites).isEmpty()
        assertThat(transactions.started).isEqualTo(0)
        assertThat(session.cachedAccountRefreshes).isEqualTo(0)
    }

    @Test
    fun `a refresh whose account was replaced mid-download writes nothing`() = runTest {
        session.onCredentialsIssued = { vault.accountId = "another-account" }

        val failure = assertFailure { repository.refresh(ACCOUNT) }

        assertThat(failure.failure.kind).isEqualTo(FailureKind.AuthenticationFailed)
        assertThat(liveDao.channels).isEmpty()
        assertThat(transactions.started).isEqualTo(0)
    }

    @Test
    fun `a failed download preserves the previously cached library`() = runTest {
        repository.refresh(ACCOUNT)
        val cachedChannels = liveDao.channels.toList()
        val cachedCategories = liveDao.categories.toList()

        failEveryRequestWith = 503
        val failure = assertFailure { repository.refresh(ACCOUNT) }

        assertThat(failure.failure.kind).isEqualTo(FailureKind.TemporaryServerFailure)
        assertThat(liveDao.channels).isEqualTo(cachedChannels)
        assertThat(liveDao.categories).isEqualTo(cachedCategories)
        assertThat(transactions.started).isEqualTo(1)
    }

    @Test
    fun `marking a channel recent after logout is rejected`() = runTest {
        vault.accountId = null

        val failure = assertFailure { repository.markRecent(ACCOUNT, "42") }

        assertThat(failure.failure.kind).isEqualTo(FailureKind.AuthenticationFailed)
        assertThat(liveDao.recents).isEmpty()
    }

    @Test
    fun `marking a channel recent for the active account is stored account-scoped`() = runTest {
        repository.markRecent(ACCOUNT, "42")

        assertThat(liveDao.recents).hasSize(1)
        assertThat(liveDao.recents.single().accountId).isEqualTo(ACCOUNT)
        assertThat(liveDao.recents.single().remoteStreamId).isEqualTo("42")
        assertThat(liveDao.recents.single().lastWatchedAtEpochMillis).isEqualTo(1_000L)
    }

    @Test
    fun `logout clears the live library through the shared coordinator`() = runTest {
        repository.refresh(ACCOUNT)

        coordinator.clearAllAccountData()

        assertThat(liveDao.channels).isEmpty()
        assertThat(liveDao.categories).isEmpty()
        assertThat(liveDao.recents).isEmpty()
        assertThat(accountDao.deletedAll).isEqualTo(1)
    }

    private fun jsonResponse(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private suspend fun assertFailure(block: suspend () -> Unit): AppFailureException {
        try {
            block()
            throw AssertionError("Expected AppFailureException")
        } catch (failure: AppFailureException) {
            return failure
        }
    }

    private class FakeSessionRepository(
        private val vault: FakeCredentialVault,
    ) : SessionRepository {
        override val state: StateFlow<SessionState> = MutableStateFlow(SessionState.Booting)
        var cachedAccountRefreshes = 0
            private set

        /** Simulates a logout or account replacement landing while the download is in flight. */
        var onCredentialsIssued: (() -> Unit)? = null

        override suspend fun credentialsFor(accountId: String): XtreamCredentials {
            val credentials = vault.load()
            if (credentials == null || credentials.accountId != accountId) {
                throw AppFailureException(AppFailure(FailureKind.AuthenticationFailed))
            }
            onCredentialsIssued?.invoke()
            return credentials
        }

        override suspend fun renameAccount(displayName: String) = Unit


        override suspend fun refreshCachedAccount() {
            cachedAccountRefreshes++
        }

        override fun start() = Unit

        override suspend fun testConnection(
            server: String,
            username: String,
            password: String,
        ): ConnectionTestResult = throw UnsupportedOperationException()

        override suspend fun login(
            server: String,
            username: String,
            password: String,
            displayName: String,
        ): Account = throw UnsupportedOperationException()

        override suspend fun loginWithPlaylist(url: String, displayName: String): Account =
            error("Playlists are not part of these tests")

        override suspend fun reconnect(): Account = throw UnsupportedOperationException()

        override suspend fun logout() = Unit
    }

    @Test
    fun `a guide is fetched once and reused while it is fresh`() = runTest {
        val first = repository.epg(ACCOUNT, "41")
        val second = repository.epg(ACCOUNT, "41")

        assertThat(first.map { it.title }).containsExactly("Tagesschau", "Tatort").inOrder()
        assertThat(second).isEqualTo(first)
        assertThat(epgRequests).isEqualTo(1)
    }

    @Test
    fun `a guide is fetched again once it has aged out`() = runTest {
        repository.epg(ACCOUNT, "41")

        clockMillis += 6 * 60 * 1_000L
        repository.epg(ACCOUNT, "41")

        assertThat(epgRequests).isEqualTo(2)
    }

    @Test
    fun `each channel is cached separately`() = runTest {
        repository.epg(ACCOUNT, "41")
        repository.epg(ACCOUNT, "42")

        assertThat(epgRequests).isEqualTo(2)
    }

    @Test
    fun `a provider that cannot answer yields an empty guide rather than a failure`() = runTest {
        failEveryRequestWith = 503

        val entries = repository.epg(ACCOUNT, "41")

        // A missing guide must never stop a channel from playing.
        assertThat(entries).isEmpty()
    }

    @Test
    fun `a failed guide is not cached, so the next attempt tries again`() = runTest {
        failEveryRequestWith = 503
        repository.epg(ACCOUNT, "41")
        val afterFailure = epgRequests

        failEveryRequestWith = null
        val entries = repository.epg(ACCOUNT, "41")

        assertThat(epgRequests).isGreaterThan(afterFailure)
        assertThat(entries).isNotEmpty()
    }

    @Test
    fun `logout drops the cached guide with the rest of the account data`() = runTest {
        repository.epg(ACCOUNT, "41")

        coordinator.clearAllAccountData()
        repository.epg(ACCOUNT, "41")

        // Nothing belonging to a signed-out account may survive in memory either.
        assertThat(epgRequests).isEqualTo(2)
    }

    /** A source as the playlists screen would hold it. Only id and url reach the refresh. */
    private fun playlist(url: String) = PlaylistSource(
        id = PlaylistSources.identityOf(url),
        url = url,
        name = "",
        isEnabled = true,
        isCleartext = false,
        addedAtEpochMillis = 0L,
    )

    private companion object {
        const val ACCOUNT = "account-under-test"
        const val KITCHEN_URL = "https://lists.example/kitchen.m3u"
        const val BEDROOM_URL = "https://lists.example/bedroom.m3u"

        const val EPG_JSON = """
            {"epg_listings":[
              {"title":"VGFnZXNzY2hhdQ==","start_timestamp":"1700000000",
               "stop_timestamp":"1700001800"},
              {"title":"VGF0b3J0","start_timestamp":"1700001800","stop_timestamp":"1700007200"}
            ]}
        """

        const val CATEGORIES_JSON = """[{"category_id":"7","category_name":"Nachrichten"}]"""
        const val CHANNELS_JSON = """
            [
              {"stream_id":"41","category_id":"7","name":"Kanal Ü","container_extension":"ts"},
              {"stream_id":"42","category_id":"7","name":"News HD","container_extension":"m3u8"}
            ]
        """

        const val TAGGED_CATEGORIES_JSON = """
            [
              {"category_id":"7","category_name":"DE | Nachrichten"},
              {"category_id":"8","category_name":"Sport"}
            ]
        """
        const val TAGGED_CHANNELS_JSON = """
            [
              {"stream_id":"41","category_id":"7","name":"Erster Kanal","container_extension":"ts"},
              {"stream_id":"42","category_id":"8","name":"FR | Zweiter Kanal","container_extension":"ts"},
              {"stream_id":"43","category_id":"8","name":"Dritter Kanal","container_extension":"ts"}
            ]
        """
    }
}
