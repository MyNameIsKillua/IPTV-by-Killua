package dev.killua.iptv.domain.playlist

import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.core.network.StreamUrlRefusal
import org.junit.Test

class PlaylistSourcesTest {

    @Test
    fun `an added source is enabled, canonicalised and named`() {
        val added = assertAdded(PlaylistSources.EMPTY.add(RAW_SPELLING, "  Kitchen  ", NOW))

        assertThat(added.source.url).isEqualTo("https://lists.example/one.m3u")
        assertThat(added.source.name).isEqualTo("Kitchen")
        assertThat(added.source.isEnabled).isTrue()
        assertThat(added.source.isCleartext).isFalse()
        assertThat(added.sources.all).hasSize(1)
    }

    @Test
    fun `two different playlists live side by side, which is the whole point`() {
        val sources = sourcesOf("https://lists.example/one.m3u", "https://lists.example/two.m3u")

        assertThat(sources.all).hasSize(2)
        assertThat(sources.enabled).hasSize(2)
    }

    @Test
    fun `identity is the address, so the same file added twice is the same source`() {
        val first = assertAdded(PlaylistSources.EMPTY.add(FIRST, "One", NOW))
        val again = first.sources.add(RAW_SPELLING, "Another name", NOW + 5_000)

        assertThat(again).isInstanceOf(AddSourceResult.AlreadyPresent::class.java)
        assertThat((again as AddSourceResult.AlreadyPresent).existing.id).isEqualTo(first.source.id)
    }

    @Test
    fun `removing a source and adding it back keeps its id, so its data survives`() {
        val first = assertAdded(PlaylistSources.EMPTY.add(FIRST, "One", NOW))
        val emptied = first.sources.remove(first.source.id)
        val restored = assertAdded(emptied.add(FIRST, "One", NOW + 60_000))

        assertThat(emptied.all).isEmpty()
        assertThat(restored.source.id).isEqualTo(first.source.id)
    }

    @Test
    fun `an address the policy refuses never becomes a source`() {
        val router = PlaylistSources.EMPTY.add("http://192.168.1.1/list.m3u", "Router", NOW)
        val local = PlaylistSources.EMPTY.add("file:///C:/list.m3u", "Disk", NOW)

        assertThat((router as AddSourceResult.Refused).reason)
            .isEqualTo(StreamUrlRefusal.PrivateAddress)
        assertThat((local as AddSourceResult.Refused).reason)
            .isEqualTo(StreamUrlRefusal.UnsupportedScheme)
    }

    @Test
    fun `cleartext is carried rather than refused, so a screen can say so`() {
        val added = assertAdded(PlaylistSources.EMPTY.add("http://lists.example/one.m3u", "", NOW))

        assertThat(added.source.isCleartext).isTrue()
    }

    @Test
    fun `the list is full at the limit, and says so rather than growing`() {
        var sources = PlaylistSources.EMPTY
        repeat(PlaylistSources.MAX_SOURCES) { index ->
            sources = assertAdded(sources.add("https://lists.example/$index.m3u", "", NOW)).sources
        }

        assertThat(sources.isFull).isTrue()
        assertThat(sources.add("https://lists.example/one-too-many.m3u", "", NOW))
            .isEqualTo(AddSourceResult.Full)
    }

    @Test
    fun `a refused address is refused even when the list is already full`() {
        var sources = PlaylistSources.EMPTY
        repeat(PlaylistSources.MAX_SOURCES) { index ->
            sources = assertAdded(sources.add("https://lists.example/$index.m3u", "", NOW)).sources
        }

        assertThat(sources.add("http://127.0.0.1/list.m3u", "", NOW))
            .isInstanceOf(AddSourceResult.Refused::class.java)
    }

    @Test
    fun `disabling keeps the source and only takes it out of the library`() {
        val sources = sourcesOf(FIRST, SECOND)
        val first = sources.all.first()

        val disabled = sources.setEnabled(first.id, false)

        assertThat(disabled.all).hasSize(2)
        assertThat(disabled.enabled.map { it.id }).containsExactly(sources.all[1].id)
        assertThat(disabled.setEnabled(first.id, true).enabled).hasSize(2)
    }

    @Test
    fun `every source disabled is a state, not a failure`() {
        var sources = sourcesOf(FIRST, SECOND)
        sources.all.forEach { sources = sources.setEnabled(it.id, false) }

        assertThat(sources.all).hasSize(2)
        assertThat(sources.enabled).isEmpty()
        assertThat(sources.isEmpty).isFalse()
    }

    @Test
    fun `renaming trims, bounds and strips a name the viewer typed`() {
        val sources = sourcesOf(FIRST)
        val id = sources.all.first().id

        val renamed = sources.rename(id, "  Living\u0007 room  ")
        val overlong = sources.rename(id, "n".repeat(PlaylistSources.MAX_NAME_CHARACTERS + 40))

        assertThat(renamed[id]?.name).isEqualTo("Living room")
        assertThat(overlong[id]?.name).hasLength(PlaylistSources.MAX_NAME_CHARACTERS)
    }

    @Test
    fun `a blank name falls back to the host rather than to empty space`() {
        val named = assertAdded(PlaylistSources.EMPTY.add(FIRST, "Kitchen", NOW)).source
        val unnamed = assertAdded(PlaylistSources.EMPTY.add(FIRST, "   ", NOW)).source

        assertThat(named.label).isEqualTo("Kitchen")
        assertThat(unnamed.label).isEqualTo("lists.example")
    }

    @Test
    fun `the host is the only part of an address safe to put on a screen`() {
        // The ordinary shape of a provider's playlist address: the account is in the query, so the
        // whole address is a credential. A screen shows `host` and never `url`.
        val withAccount = assertAdded(
            PlaylistSources.EMPTY.add(
                "https://panel.example/get.php?username=someone&password=hunter2&type=m3u",
                "",
                NOW,
            ),
        ).source

        assertThat(withAccount.host).isEqualTo("panel.example")
        assertThat(withAccount.host).doesNotContain("hunter2")
        assertThat(withAccount.host).doesNotContain("someone")
        // And with no name of its own, what a screen shows falls back to exactly that much.
        assertThat(withAccount.label).isEqualTo("panel.example")
    }

    @Test
    fun `changing an id that is not there leaves the list alone`() {
        val sources = sourcesOf(FIRST)

        assertThat(sources.rename("nope", "x")).isEqualTo(sources)
        assertThat(sources.setEnabled("nope", false)).isEqualTo(sources)
        assertThat(sources.remove("nope")).isEqualTo(sources)
    }

    @Test
    fun `order is by when it was added, so nothing moves on its own`() {
        val first = assertAdded(PlaylistSources.EMPTY.add(SECOND, "Second", 2_000))
        val second = assertAdded(first.sources.add(FIRST, "First", 1_000))

        assertThat(second.sources.all.map { it.name }).containsExactly("First", "Second").inOrder()
        assertThat(second.sources.rename(first.source.id, "Renamed").all.map { it.url })
            .containsExactly(FIRST, SECOND).inOrder()
    }

    @Test
    fun `a stored list is re-checked on the way back in`() {
        val stored = listOf(
            storedSource(url = "https://lists.example/kept.m3u"),
            // Written by a version whose rule was looser, or by hand. Never reachable again.
            storedSource(url = "http://192.168.0.5/router.m3u"),
        )

        val restored = PlaylistSources.restore(stored)

        assertThat(restored.all.map { it.url }).containsExactly("https://lists.example/kept.m3u")
    }

    @Test
    fun `a stored list cannot smuggle in duplicates or exceed the limit`() {
        val duplicated = List(3) { storedSource(url = RAW_SPELLING) }
        val overlong = List(PlaylistSources.MAX_SOURCES + 6) {
            storedSource(url = "https://lists.example/$it.m3u")
        }

        assertThat(PlaylistSources.restore(duplicated).all).hasSize(1)
        assertThat(PlaylistSources.restore(overlong).all).hasSize(PlaylistSources.MAX_SOURCES)
    }

    @Test
    fun `restoring repairs an id that does not match its address`() {
        val stored = storedSource(url = "https://lists.example/one.m3u").copy(id = "not-a-hash")

        val restored = PlaylistSources.restore(listOf(stored)).all.single()

        assertThat(restored.id).isEqualTo(PlaylistSources.identityOf(stored.url))
    }

    @Test
    fun `an id carries none of the address it was derived from`() {
        val id = PlaylistSources.identityOf("https://user-visible.example/secret-path/list.m3u")

        assertThat(id).hasLength(32)
        assertThat(id).matches("[0-9a-f]{32}")
        assertThat(id).doesNotContain("example")
        assertThat(id).doesNotContain("secret")
    }

    private fun sourcesOf(vararg urls: String): PlaylistSources {
        var sources = PlaylistSources.EMPTY
        urls.forEachIndexed { index, url ->
            sources = assertAdded(sources.add(url, "", NOW + index)).sources
        }
        return sources
    }

    private fun storedSource(url: String) = PlaylistSource(
        id = PlaylistSources.identityOf(url),
        url = url,
        name = "",
        isEnabled = true,
        isCleartext = false,
        addedAtEpochMillis = NOW,
    )

    private fun assertAdded(result: AddSourceResult): AddSourceResult.Added {
        assertThat(result).isInstanceOf(AddSourceResult.Added::class.java)
        return result as AddSourceResult.Added
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val FIRST = "https://lists.example/one.m3u"
        const val SECOND = "https://lists.example/two.m3u"

        /** The same address as [FIRST], spelled the way a person pastes it. */
        const val RAW_SPELLING = "HTTPS://Lists.Example:443/two/../one.m3u"
    }
}
