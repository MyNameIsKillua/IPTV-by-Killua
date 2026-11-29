package dev.killua.iptv.data.repository

import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.core.database.PlaylistSourceDao
import dev.killua.iptv.core.database.PlaylistSourceEntity
import dev.killua.iptv.core.network.StreamUrlRefusal
import dev.killua.iptv.data.playlist.PlaylistProbe
import dev.killua.iptv.data.playlist.PlaylistProbeResult
import dev.killua.iptv.domain.playlist.PlaylistSources
import dev.killua.iptv.domain.repository.AddSourceOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Test

class DefaultPlaylistSourceRepositoryTest {

    @Test
    fun `adding a playlist checks the address, then the list, then the network`() = runTest {
        val dao = FakeDao()
        val probe = FakeProbe()
        val repository = repositoryOf(dao, probe)

        val outcome = repository.add(FIRST, "Kitchen")

        assertThat(outcome).isInstanceOf(AddSourceOutcome.Added::class.java)
        assertThat((outcome as AddSourceOutcome.Added).source.name).isEqualTo("Kitchen")
        assertThat(dao.rows).hasSize(1)
        assertThat(probe.asked).containsExactly(FIRST)
    }

    @Test
    fun `two playlists live side by side, which is the whole point`() = runTest {
        val dao = FakeDao()
        val repository = repositoryOf(dao)

        repository.add(FIRST, "Kitchen")
        repository.add(SECOND, "Bedroom")

        assertThat(repository.current().all.map { it.name })
            .containsExactly("Kitchen", "Bedroom").inOrder()
    }

    @Test
    fun `an address already in the list costs no connection`() = runTest {
        val probe = FakeProbe()
        val repository = repositoryOf(FakeDao(), probe)
        repository.add(FIRST, "Kitchen")

        val again = repository.add(RAW_SPELLING_OF_FIRST, "Kitchen again")

        assertThat(again).isInstanceOf(AddSourceOutcome.AlreadyPresent::class.java)
        // Asked once, for the first add, and not again for an address we already had.
        assertThat(probe.asked).hasSize(1)
    }

    @Test
    fun `a refused address costs no connection either`() = runTest {
        val probe = FakeProbe()
        val repository = repositoryOf(FakeDao(), probe)

        val outcome = repository.add("http://192.168.1.1/list.m3u", "Router")

        assertThat((outcome as AddSourceOutcome.Refused).reason)
            .isEqualTo(StreamUrlRefusal.PrivateAddress)
        assertThat(probe.asked).isEmpty()
    }

    @Test
    fun `an address that is not a playlist is not stored`() = runTest {
        val dao = FakeDao()
        val repository = repositoryOf(dao, FakeProbe(PlaylistProbeResult.NotAPlaylist))

        val outcome = repository.add("https://kodi-repo.example/repo/", "Repo")

        assertThat(outcome).isEqualTo(AddSourceOutcome.NotAPlaylist)
        assertThat(dao.rows).isEmpty()
    }

    @Test
    fun `an address nothing answers is not stored`() = runTest {
        val dao = FakeDao()
        val repository = repositoryOf(dao, FakeProbe(PlaylistProbeResult.Unreachable))

        assertThat(repository.add(FIRST, "")).isEqualTo(AddSourceOutcome.Unreachable)
        assertThat(dao.rows).isEmpty()
    }

    @Test
    fun `a probe refusal the current rule cannot name does not become a stored source`() = runTest {
        val dao = FakeDao()
        val probe = FakeProbe(PlaylistProbeResult.Refused("SomethingAnOlderVersionCalledIt"))
        val repository = repositoryOf(dao, probe)

        assertThat(repository.add(FIRST, "")).isEqualTo(AddSourceOutcome.Unreachable)
        assertThat(dao.rows).isEmpty()
    }

    @Test
    fun `the list fills up and says so instead of growing`() = runTest {
        val dao = FakeDao()
        val repository = repositoryOf(dao)
        repeat(PlaylistSources.MAX_SOURCES) { repository.add("https://lists.example/$it.m3u", "") }

        val outcome = repository.add("https://lists.example/one-too-many.m3u", "")

        assertThat(outcome).isEqualTo(AddSourceOutcome.Full)
        assertThat(dao.rows).hasSize(PlaylistSources.MAX_SOURCES)
    }

    @Test
    fun `adopting a playlist already signed in to opens no connection`() = runTest {
        val dao = FakeDao()
        val probe = FakeProbe()
        val repository = repositoryOf(dao, probe)

        val adopted = repository.adopt(FIRST, "Kitchen")

        assertThat(adopted?.name).isEqualTo("Kitchen")
        assertThat(dao.rows).hasSize(1)
        // The address is serving the library right now. Asking it again at every launch would
        // be a request that can only confirm what the sign-in already established.
        assertThat(probe.asked).isEmpty()
    }

    @Test
    fun `adopting twice finds the first one rather than making a second`() = runTest {
        val repository = repositoryOf(FakeDao())
        val first = repository.adopt(FIRST, "Kitchen")

        val second = repository.adopt(RAW_SPELLING_OF_FIRST, "Kitchen")

        assertThat(second?.id).isEqualTo(first?.id)
        assertThat(repository.current().all).hasSize(1)
    }

    @Test
    fun `adopting does not write over a name the viewer chose here`() = runTest {
        val repository = repositoryOf(FakeDao())
        repository.adopt(FIRST, "Kitchen")
        val id = repository.current().all.single().id
        repository.rename(id, "Living room")

        // A later launch carries the sign-in's name again. The viewer's own wins.
        repository.adopt(FIRST, "Kitchen")

        assertThat(repository.current()[id]?.name).isEqualTo("Living room")
    }

    @Test
    fun `adopting an address the rule refuses stores nothing and says so`() = runTest {
        val dao = FakeDao()
        val repository = repositoryOf(dao)

        assertThat(repository.adopt("http://192.168.1.1/list.m3u", "Router")).isNull()
        assertThat(dao.rows).isEmpty()
    }

    @Test
    fun `adopting into a full list is refused rather than making an eleventh`() = runTest {
        val dao = FakeDao()
        val repository = repositoryOf(dao)
        repeat(PlaylistSources.MAX_SOURCES) { repository.add("https://lists.example/$it.m3u", "") }

        assertThat(repository.adopt("https://lists.example/signed-in.m3u", "Signed in")).isNull()
        assertThat(dao.rows).hasSize(PlaylistSources.MAX_SOURCES)
    }

    @Test
    fun `removing one leaves the others alone, which signing out never did`() = runTest {
        val dao = FakeDao()
        val repository = repositoryOf(dao)
        repository.add(FIRST, "Kitchen")
        repository.add(SECOND, "Bedroom")
        val kitchen = repository.current().all.first { it.name == "Kitchen" }

        repository.remove(kitchen.id)

        assertThat(repository.current().all.map { it.name }).containsExactly("Bedroom")
    }

    @Test
    fun `removing and adding back gets the same id, so nothing keyed to it is orphaned`() =
        runTest {
            val repository = repositoryOf(FakeDao())
            repository.add(FIRST, "Kitchen")
            val before = repository.current().all.single()

            repository.remove(before.id)
            repository.add(FIRST, "Kitchen")

            assertThat(repository.current().all.single().id).isEqualTo(before.id)
        }

    @Test
    fun `disabling keeps the source and only takes it out of the library`() = runTest {
        val repository = repositoryOf(FakeDao())
        repository.add(FIRST, "Kitchen")
        val kitchen = repository.current().all.single()

        repository.setEnabled(kitchen.id, false)

        assertThat(repository.current().all).hasSize(1)
        assertThat(repository.current().enabled).isEmpty()
    }

    @Test
    fun `renaming goes through the domain, so the bounds apply here too`() = runTest {
        val repository = repositoryOf(FakeDao())
        repository.add(FIRST, "Kitchen")
        val id = repository.current().all.single().id

        repository.rename(id, "  Living room  ")

        assertThat(repository.current()[id]?.name).isEqualTo("Living room")
    }

    @Test
    fun `renaming an id that is not there writes nothing`() = runTest {
        val dao = FakeDao()
        val repository = repositoryOf(dao)
        repository.add(FIRST, "Kitchen")

        repository.rename("not-an-id", "New name")

        assertThat(dao.namesWritten).isEmpty()
        assertThat(repository.current().all.single().name).isEqualTo("Kitchen")
    }

    @Test
    fun `the flow re-checks every emission, so a row the rule now refuses never reaches a screen`() =
        runTest {
            val dao = FakeDao()
            val repository = repositoryOf(dao)
            repository.add(FIRST, "Kept")
            // What a tightened address rule, or a hand-edited database, leaves behind.
            dao.insertDirectly(
                PlaylistSourceEntity(
                    sourceId = "written-by-something-else",
                    url = "http://10.0.0.7/list.m3u",
                    name = "Router",
                    isEnabled = true,
                    isCleartext = true,
                    addedAtEpochMillis = 1L,
                ),
            )

            assertThat(repository.sources.first().all.map { it.name }).containsExactly("Kept")
        }

    private fun repositoryOf(
        dao: PlaylistSourceDao,
        probe: PlaylistProbe = FakeProbe(),
    ): DefaultPlaylistSourceRepository {
        var tick = 0L
        return DefaultPlaylistSourceRepository(dao, probe) { NOW + tick++ }
    }

    private class FakeProbe(
        private val answer: PlaylistProbeResult? = null,
    ) : PlaylistProbe {
        val asked = mutableListOf<String>()

        override suspend fun probe(url: String): PlaylistProbeResult {
            asked += url
            return answer ?: PlaylistProbeResult.Ok(url)
        }
    }

    /**
     * Room's contract, in memory. Stores whatever it is given, exactly as the real table would -
     * including a row nothing in the domain would have produced, which is the point of the last
     * test above.
     */
    private class FakeDao : PlaylistSourceDao {
        private val state = MutableStateFlow<List<PlaylistSourceEntity>>(emptyList())
        val namesWritten = mutableListOf<Pair<String, String>>()

        val rows: List<PlaylistSourceEntity> get() = ordered(state.value)

        fun insertDirectly(row: PlaylistSourceEntity) {
            state.value = state.value + row
        }

        override suspend fun upsert(source: PlaylistSourceEntity) {
            state.value = state.value.filterNot { it.sourceId == source.sourceId } + source
        }

        override suspend fun all(): List<PlaylistSourceEntity> = ordered(state.value)

        override fun observe(): Flow<List<PlaylistSourceEntity>> = state.map(::ordered)

        override suspend fun get(sourceId: String): PlaylistSourceEntity? =
            state.value.firstOrNull { it.sourceId == sourceId }

        override suspend fun count(): Int = state.value.size

        override suspend fun setName(sourceId: String, name: String) {
            namesWritten += sourceId to name
            state.value = state.value.map {
                if (it.sourceId == sourceId) it.copy(name = name) else it
            }
        }

        override suspend fun setEnabled(sourceId: String, isEnabled: Boolean) {
            state.value = state.value.map {
                if (it.sourceId == sourceId) it.copy(isEnabled = isEnabled) else it
            }
        }

        override suspend fun delete(sourceId: String) {
            state.value = state.value.filterNot { it.sourceId == sourceId }
        }

        /** The DAO's own `ORDER BY`, so the fake cannot be kinder than the query. */
        private fun ordered(rows: List<PlaylistSourceEntity>) =
            rows.sortedWith(compareBy({ it.addedAtEpochMillis }, { it.sourceId }))
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val FIRST = "https://lists.example/one.m3u"
        const val SECOND = "https://lists.example/two.m3u"
        const val RAW_SPELLING_OF_FIRST = "HTTPS://Lists.Example:443/two/../one.m3u"
    }
}
