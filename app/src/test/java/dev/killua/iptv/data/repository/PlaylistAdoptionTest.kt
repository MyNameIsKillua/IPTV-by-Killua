package dev.killua.iptv.data.repository

import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.domain.model.Account
import dev.killua.iptv.domain.model.AccountStatus
import dev.killua.iptv.domain.model.LibrarySource
import dev.killua.iptv.domain.model.SessionState
import dev.killua.iptv.domain.playlist.PlaylistSource
import dev.killua.iptv.domain.playlist.PlaylistSources
import dev.killua.iptv.domain.repository.AddSourceOutcome
import dev.killua.iptv.domain.repository.PlaylistSourceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistAdoptionTest {
    private val dispatcher = StandardTestDispatcher()

    /**
     * The application scope, as this collector is really given one: something that outlives every
     * screen and is cancelled only when the process is. Cancelled in [tearDown] so a forever
     * collect does not outlive the test that started it.
     */
    private val applicationScope = CoroutineScope(dispatcher)

    @After
    fun tearDown() {
        applicationScope.cancel()
    }

    @Test
    fun `a playlist someone is signed in to joins the list`() = runTest(dispatcher) {
        val sources = RecordingRepository()
        val session = MutableStateFlow<SessionState>(SessionState.Booting)
        PlaylistAdoption(applicationScope, session, sources)

        session.value = SessionState.Authenticated(playlistAccount(name = "Kitchen"))
        advanceUntilIdle()

        assertThat(sources.adopted).containsExactly(PLAYLIST_URL to "Kitchen")
    }

    @Test
    fun `an Xtream account is not a playlist and is left alone`() = runTest(dispatcher) {
        val sources = RecordingRepository()
        val session = MutableStateFlow<SessionState>(SessionState.Booting)
        PlaylistAdoption(applicationScope, session, sources)

        session.value = SessionState.Authenticated(xtreamAccount())
        advanceUntilIdle()

        assertThat(sources.adopted).isEmpty()
    }

    @Test
    fun `signing out never removes a playlist, because those are different lifetimes`() =
        runTest(dispatcher) {
            val sources = RecordingRepository()
            val session = MutableStateFlow<SessionState>(SessionState.Booting)
            PlaylistAdoption(applicationScope, session, sources)

            session.value = SessionState.Authenticated(playlistAccount(name = "Kitchen"))
            advanceUntilIdle()
            session.value = SessionState.SignedOut
            advanceUntilIdle()

            assertThat(sources.adopted).hasSize(1)
            assertThat(sources.removed).isEmpty()
        }

    @Test
    fun `a session that re-emits does not adopt again`() = runTest(dispatcher) {
        val sources = RecordingRepository()
        val session = MutableStateFlow<SessionState>(SessionState.Booting)
        PlaylistAdoption(applicationScope, session, sources)

        // What a launch actually looks like: authenticated, then authenticated again once the
        // account has been re-validated. A genuinely different value, or the flow would conflate
        // it away and this would prove nothing.
        session.value = SessionState.Authenticated(playlistAccount(name = "Kitchen"))
        advanceUntilIdle()
        session.value = SessionState.Authenticated(
            playlistAccount(name = "Kitchen").copy(lastValidatedAtEpochMillis = 5_000L),
        )
        advanceUntilIdle()

        assertThat(sources.adopted).hasSize(1)
    }

    @Test
    fun `a failure is swallowed and retried rather than breaking a launch`() = runTest(dispatcher) {
        val sources = RecordingRepository(failTimes = 1)
        val session = MutableStateFlow<SessionState>(SessionState.Booting)
        PlaylistAdoption(applicationScope, session, sources)

        session.value = SessionState.Authenticated(playlistAccount(name = "Kitchen"))
        advanceUntilIdle()
        // The first attempt threw, so the address was never recorded as taken and the next
        // emission tries it again.
        session.value = SessionState.Authenticated(playlistAccount(name = "Kitchen  "))
        advanceUntilIdle()

        assertThat(sources.adopted).hasSize(1)
    }

    private fun playlistAccount(name: String) = Account(
        id = "account-1",
        username = "",
        displayName = name,
        serverUrl = PLAYLIST_URL,
        status = AccountStatus.Active,
        expiresAtEpochSeconds = null,
        activeConnections = null,
        maximumConnections = null,
        serverTimezone = null,
        allowedOutputFormats = emptySet(),
        lastValidatedAtEpochMillis = 0L,
        source = LibrarySource.Playlist,
    )

    private fun xtreamAccount() = playlistAccount(name = "Provider").copy(
        username = "someone",
        serverUrl = "https://panel.example",
        source = LibrarySource.Xtream,
    )

    private class RecordingRepository(private var failTimes: Int = 0) : PlaylistSourceRepository {
        val adopted = mutableListOf<Pair<String, String>>()
        val removed = mutableListOf<String>()

        override val sources: Flow<PlaylistSources> = MutableStateFlow(PlaylistSources.EMPTY)

        override suspend fun current(): PlaylistSources = PlaylistSources.EMPTY

        override suspend fun add(url: String, name: String): AddSourceOutcome =
            AddSourceOutcome.Unreachable

        override suspend fun adopt(url: String, name: String): PlaylistSource? {
            if (failTimes > 0) {
                failTimes--
                throw IllegalStateException("the table was busy")
            }
            adopted += url to name
            return null
        }

        override suspend fun remove(id: String) {
            removed += id
        }

        override suspend fun rename(id: String, name: String) = Unit

        override suspend fun setEnabled(id: String, isEnabled: Boolean) = Unit
    }

    private companion object {
        const val PLAYLIST_URL = "https://lists.example/one.m3u"
    }
}
