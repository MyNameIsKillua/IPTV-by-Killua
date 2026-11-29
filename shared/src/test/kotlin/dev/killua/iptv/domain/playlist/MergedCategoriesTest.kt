package dev.killua.iptv.domain.playlist

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class MergedCategoriesTest {

    @Test
    fun `one playlist keeps its groups in the order they were met`() {
        val merged = MergedCategories()

        merged.observe("News", KITCHEN)
        merged.observe("Sport", KITCHEN)
        merged.observe("Film", KITCHEN)

        assertThat(merged.result().map { it.name }).containsExactly("News", "Sport", "Film").inOrder()
        assertThat(merged.result().map { it.sortOrder }).containsExactly(0, 1, 2).inOrder()
    }

    @Test
    fun `the same group named on four hundred channels is still one category`() {
        val merged = MergedCategories()

        repeat(400) { merged.observe("News", KITCHEN) }

        assertThat(merged.result()).hasSize(1)
    }

    @Test
    fun `two playlists both carrying News become one News`() {
        val merged = MergedCategories()

        merged.observe("News", KITCHEN)
        merged.observe("News", BEDROOM)

        assertThat(merged.result().map { it.name }).containsExactly("News")
    }

    @Test
    fun `a category from one playlist is attributed to it`() {
        val merged = MergedCategories()

        merged.observe("Sport", KITCHEN)

        assertThat(merged.result().single().playlistSourceId).isEqualTo(KITCHEN)
    }

    @Test
    fun `a category carried by several is attributed to none of them`() {
        val merged = MergedCategories()

        merged.observe("News", KITCHEN)
        merged.observe("News", BEDROOM)

        // Null here reads as "several", never as "unknown". Showing one playlist's name on a
        // category holding another's channels would be worse than showing no name at all.
        assertThat(merged.result().single().playlistSourceId).isNull()
    }

    @Test
    fun `sharing is not forgotten when the first playlist names it again`() {
        val merged = MergedCategories()

        merged.observe("News", KITCHEN)
        merged.observe("News", BEDROOM)
        merged.observe("News", KITCHEN)

        assertThat(merged.result().single().playlistSourceId).isNull()
    }

    @Test
    fun `a group name is trimmed, so spacing does not split a category in two`() {
        val merged = MergedCategories()

        merged.observe("News", KITCHEN)
        merged.observe("  News  ", BEDROOM)

        assertThat(merged.result()).hasSize(1)
        assertThat(merged.result().single().playlistSourceId).isNull()
    }

    @Test
    fun `an entry with no group has no category rather than an unnamed one`() {
        val merged = MergedCategories()

        merged.observe("", KITCHEN)
        merged.observe("   ", KITCHEN)

        assertThat(merged.result()).isEmpty()
    }

    @Test
    fun `a playlist cannot name an unbounded number of groups`() {
        val merged = MergedCategories()

        repeat(MergedCategories.MAX_CATEGORIES + 50) { merged.observe("Group $it", KITCHEN) }

        assertThat(merged.result()).hasSize(MergedCategories.MAX_CATEGORIES)
    }

    @Test
    fun `past the limit a known category still records that it is shared`() {
        val merged = MergedCategories(limit = 2)
        merged.observe("News", KITCHEN)
        merged.observe("Sport", KITCHEN)

        // Full, so this new one is dropped - but the one already there is still learning.
        merged.observe("Film", BEDROOM)
        merged.observe("News", BEDROOM)

        assertThat(merged.result().map { it.name }).containsExactly("News", "Sport").inOrder()
        assertThat(merged.result().first { it.name == "News" }.playlistSourceId).isNull()
    }

    @Test
    fun `order follows the playlists, so a second one appends rather than interleaves`() {
        val merged = MergedCategories()

        merged.observe("News", KITCHEN)
        merged.observe("Sport", KITCHEN)
        merged.observe("News", BEDROOM)
        merged.observe("Doku", BEDROOM)

        assertThat(merged.result().map { it.name })
            .containsExactly("News", "Sport", "Doku").inOrder()
    }

    @Test
    fun `the id is the name, which is what makes the merge free in the table`() {
        val merged = MergedCategories()

        merged.observe("News", KITCHEN)

        val category = merged.result().single()
        assertThat(category.id).isEqualTo(category.name)
    }

    private companion object {
        const val KITCHEN = "a1b2c3"
        const val BEDROOM = "d4e5f6"
    }
}
