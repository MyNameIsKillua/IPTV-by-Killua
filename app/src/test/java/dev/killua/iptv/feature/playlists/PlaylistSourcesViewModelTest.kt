package dev.killua.iptv.feature.playlists

import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.core.network.StreamUrlRefusal
import dev.killua.iptv.domain.playlist.PlaylistSource
import dev.killua.iptv.domain.playlist.PlaylistSources
import dev.killua.iptv.domain.repository.AddSourceOutcome
import dev.killua.iptv.domain.repository.PlaylistSourceRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistSourcesViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `the screen shows what the repository holds, without keeping a copy`() = runTest {
        val repository = FakeRepository()
        val viewModel = PlaylistSourcesViewModel(repository)
        advanceUntilIdle()

        // Distinct times, because the order is by when it was added and only then by id - and an
        // id is a hash, so equal times would make this assert on hash order rather than on order.
        repository.emit(sourceOf("Kitchen", addedAt = 1L), sourceOf("Bedroom", addedAt = 2L))
        advanceUntilIdle()

        assertThat(viewModel.state.value.sources.map { it.name })
            .containsExactly("Kitchen", "Bedroom").inOrder()
    }

    @Test
    fun `a full list is reported before the viewer presses anything`() = runTest {
        val repository = FakeRepository()
        val viewModel = PlaylistSourcesViewModel(repository)
        advanceUntilIdle()

        repository.emit(
            *Array(PlaylistSources.MAX_SOURCES) { sourceOf("List $it", addedAt = it.toLong()) },
        )
        advanceUntilIdle()

        assertThat(viewModel.state.value.isFull).isTrue()
    }

    @Test
    fun `adding reports success where a success belongs`() = runTest {
        val added = sourceOf("Kitchen")
        val viewModel = PlaylistSourcesViewModel(
            FakeRepository(answer = AddSourceOutcome.Added(added)),
        )

        viewModel.add("https://lists.example/one.m3u", "Kitchen")
        advanceUntilIdle()

        assertThat(viewModel.state.value.message).isEqualTo("Added Kitchen.")
        assertThat(viewModel.state.value.errorMessage).isNull()
        assertThat(viewModel.state.value.isAdding).isFalse()
    }

    @Test
    fun `adding reports a refusal as an error, and stops saying it is working`() = runTest {
        val viewModel = PlaylistSourcesViewModel(
            FakeRepository(answer = AddSourceOutcome.NotAPlaylist),
        )

        viewModel.add("https://kodi-repo.example/repo/", "")
        advanceUntilIdle()

        assertThat(viewModel.state.value.errorMessage).contains("not a playlist")
        assertThat(viewModel.state.value.message).isNull()
        assertThat(viewModel.state.value.isAdding).isFalse()
    }

    @Test
    fun `a second press while one is in flight is ignored rather than queued`() = runTest {
        val repository = FakeRepository(answer = AddSourceOutcome.Added(sourceOf("Kitchen")))
        val viewModel = PlaylistSourcesViewModel(repository)

        viewModel.add("https://lists.example/one.m3u", "Kitchen")
        viewModel.add("https://lists.example/one.m3u", "Kitchen")
        advanceUntilIdle()

        assertThat(repository.addCalls).isEqualTo(1)
    }

    @Test
    fun `a thrown failure becomes a sentence, never an exception the viewer sees`() = runTest {
        val repository = FakeRepository(
            // Carries the address, which is exactly what must not reach the screen.
            throwing = IllegalStateException("failed opening https://secret.example/list.m3u"),
        )
        val viewModel = PlaylistSourcesViewModel(repository)

        viewModel.add("https://secret.example/list.m3u", "")
        advanceUntilIdle()

        val error = viewModel.state.value.errorMessage
        assertThat(error).isNotNull()
        assertThat(error).doesNotContain("secret.example")
        assertThat(error).doesNotContain("IllegalStateException")
        assertThat(viewModel.state.value.isAdding).isFalse()
    }

    @Test
    fun `dismissing clears both kinds of message`() = runTest {
        val viewModel = PlaylistSourcesViewModel(
            FakeRepository(answer = AddSourceOutcome.Unreachable),
        )
        viewModel.add("https://lists.example/one.m3u", "")
        advanceUntilIdle()

        viewModel.dismissMessage()

        assertThat(viewModel.state.value.errorMessage).isNull()
        assertThat(viewModel.state.value.message).isNull()
    }

    @Test
    fun `removing, renaming and switching reach the repository`() = runTest {
        val repository = FakeRepository()
        val viewModel = PlaylistSourcesViewModel(repository)

        viewModel.remove("id-1")
        viewModel.rename("id-2", "New name")
        viewModel.setEnabled("id-3", false)
        advanceUntilIdle()

        assertThat(repository.removed).containsExactly("id-1")
        assertThat(repository.renamed).containsExactly("id-2" to "New name")
        assertThat(repository.enabled).containsExactly("id-3" to false)
    }

    @Test
    fun `no message ever carries the address, because one can contain credentials`() {
        val outcomes = listOf(
            AddSourceOutcome.NotAPlaylist,
            AddSourceOutcome.Unreachable,
            AddSourceOutcome.Full,
        ) + StreamUrlRefusal.entries.map { AddSourceOutcome.Refused(it) }

        outcomes.forEach { outcome ->
            val explained = outcome.explain()
            assertThat(explained).isNotEmpty()
            assertThat(explained).doesNotContain("http://")
            assertThat(explained).doesNotContain("secret")
        }
    }

    @Test
    fun `every refusal the address rule can give has words of its own`() {
        val explanations = StreamUrlRefusal.entries
            .map { AddSourceOutcome.Refused(it).explain() }

        // Two pairs share a sentence on purpose - loopback with private, and malformed with a
        // missing host - because each pair is one thing as far as the person typing is concerned.
        // Everything else is worded for itself, so nobody is told something true but unrelated to
        // what they typed.
        assertThat(explanations.toSet()).hasSize(StreamUrlRefusal.entries.size - 2)
    }

    @Test
    fun `the private-address refusal says what it prevented, not that something is invalid`() {
        val explained = AddSourceOutcome.Refused(StreamUrlRefusal.PrivateAddress).explain()

        assertThat(explained).contains("your own network")
        assertThat(explained).contains("router")
    }

    private fun sourceOf(name: String, addedAt: Long = 1L) = PlaylistSource(
        id = PlaylistSources.identityOf("https://lists.example/$name.m3u"),
        url = "https://lists.example/$name.m3u",
        name = name,
        isEnabled = true,
        isCleartext = false,
        addedAtEpochMillis = addedAt,
    )

    private class FakeRepository(
        private val answer: AddSourceOutcome = AddSourceOutcome.Unreachable,
        private val throwing: Throwable? = null,
    ) : PlaylistSourceRepository {
        private val state = MutableStateFlow(PlaylistSources.EMPTY)
        var addCalls = 0
        val removed = mutableListOf<String>()
        val renamed = mutableListOf<Pair<String, String>>()
        val enabled = mutableListOf<Pair<String, Boolean>>()

        fun emit(vararg sources: PlaylistSource) {
            state.value = PlaylistSources.restore(sources.toList())
        }

        override val sources: Flow<PlaylistSources> = state

        override suspend fun current(): PlaylistSources = state.value

        override suspend fun add(url: String, name: String): AddSourceOutcome {
            addCalls++
            throwing?.let { throw it }
            return answer
        }

        override suspend fun adopt(url: String, name: String): PlaylistSource? = null

        override suspend fun remove(id: String) {
            removed += id
        }

        override suspend fun rename(id: String, name: String) {
            renamed += id to name
        }

        override suspend fun setEnabled(id: String, isEnabled: Boolean) {
            enabled += id to isEnabled
        }
    }
}
