package dev.killua.iptv.core.database

import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.domain.playlist.AddSourceResult
import dev.killua.iptv.domain.playlist.PlaylistSource
import dev.killua.iptv.domain.playlist.PlaylistSources
import org.junit.Test

/**
 * The trip a source makes between the domain and a row, which is the only thing slice 2 adds.
 *
 * Whether the trip is *taken* - who writes, when, and what a refresh does with the result - is a
 * later slice. What these fix is that nothing is quietly lost on the way there and back, because a
 * field dropped in a mapper looks exactly like a field the viewer never set.
 */
class PlaylistSourceMapperTest {

    @Test
    fun `every field survives the round trip`() {
        val source = sourceOf(url = "http://lists.example/one.m3u", name = "Kitchen")

        val returned = source.toEntity().toDomain()

        assertThat(returned).isEqualTo(source)
    }

    @Test
    fun `a source with no name keeps having no name rather than becoming null`() {
        val unnamed = sourceOf(url = "https://lists.example/one.m3u", name = "")

        val entity = unnamed.toEntity()

        assertThat(entity.name).isEqualTo("")
        assertThat(entity.toDomain().name).isEmpty()
        assertThat(entity.toDomain().label).isEqualTo("lists.example")
    }

    @Test
    fun `a disabled source stays disabled, which is the flag a refresh reads`() {
        val disabled = sourceOf(url = "https://lists.example/one.m3u", name = "").copy(
            isEnabled = false,
        )

        assertThat(disabled.toEntity().isEnabled).isFalse()
        assertThat(disabled.toEntity().toDomain().isEnabled).isFalse()
    }

    @Test
    fun `cleartext survives, so a screen does not have to re-parse the address to warn`() {
        val cleartext = sourceOf(url = "http://lists.example/one.m3u", name = "")
        val encrypted = sourceOf(url = "https://lists.example/one.m3u", name = "")

        assertThat(cleartext.toEntity().isCleartext).isTrue()
        assertThat(encrypted.toEntity().isCleartext).isFalse()
    }

    @Test
    fun `the row id is the domain id, so cached channels keep finding their source`() {
        val source = sourceOf(url = "https://lists.example/one.m3u", name = "")

        assertThat(source.toEntity().sourceId)
            .isEqualTo(PlaylistSources.identityOf("https://lists.example/one.m3u"))
    }

    @Test
    fun `a whole list survives storage in the order it will be read back in`() {
        var sources = PlaylistSources.EMPTY
        listOf("https://lists.example/b.m3u", "https://lists.example/a.m3u")
            .forEachIndexed { index, url ->
                sources = added(sources.add(url, "List $index", NOW + index))
            }

        // What the DAO's ORDER BY hands back, mapped the way a reader would map it.
        val stored = sources.all.map { it.toEntity() }
            .sortedWith(compareBy({ it.addedAtEpochMillis }, { it.sourceId }))
            .map { it.toDomain() }

        assertThat(PlaylistSources.restore(stored)).isEqualTo(sources)
    }

    @Test
    fun `a row whose address is no longer allowed does not come back as a source`() {
        // Nothing writes such a row today. It is what a tightened address rule, or a hand-edited
        // database, leaves behind - and `restore` is the check that stands between it and a reader.
        val router = PlaylistSourceEntity(
            sourceId = "whatever-it-was-written-as",
            url = "http://10.0.0.7/list.m3u",
            name = "Router",
            isEnabled = true,
            isCleartext = true,
            addedAtEpochMillis = NOW,
        )
        val kept = sourceOf(url = "https://lists.example/one.m3u", name = "Kept").toEntity()

        val restored = PlaylistSources.restore(listOf(router, kept).map { it.toDomain() })

        assertThat(restored.all.map { it.name }).containsExactly("Kept")
    }

    private fun sourceOf(url: String, name: String): PlaylistSource =
        added(PlaylistSources.EMPTY.add(url, name, NOW)).all.single()

    private fun added(result: AddSourceResult): PlaylistSources {
        assertThat(result).isInstanceOf(AddSourceResult.Added::class.java)
        return (result as AddSourceResult.Added).sources
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
