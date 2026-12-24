package dev.killua.iptv.feature

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.swipeUp
import androidx.paging.LoadState
import androidx.paging.LoadStates
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.killua.iptv.domain.model.ThemeMode
import dev.killua.iptv.domain.model.ContinueWatchingEntry
import dev.killua.iptv.domain.model.MovieSummary
import dev.killua.iptv.domain.model.ResumableKind
import dev.killua.iptv.domain.model.SeriesSummary
import dev.killua.iptv.feature.movies.MoviesScreen
import dev.killua.iptv.feature.movies.MoviesUiState
import dev.killua.iptv.feature.series.SeriesScreen
import dev.killua.iptv.feature.series.SeriesUiState
import dev.killua.iptv.ui.theme.KilluasIptvTheme
import kotlinx.coroutines.flow.flowOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Continue Watching row belongs to the posters under it, not to the header above them.
 *
 * It was pinned: a third of a phone's screen for as long as anyone scrolled, and never a whole
 * poster below it. Where a thing scrolls is decided by layout, so this needs a device.
 *
 * All titles are made up.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ContinueWatchingScrollTest {

    @get:Rule
    val compose = createComposeRule()

    private var entries by mutableStateOf(listOf(entry("Half-watched")))

    @Test
    fun inSeries_theRowScrollsAwayAndComesBack() {
        showSeries()
        scrollsAwayAndComesBack()
    }

    @Test
    fun inMovies_theRowScrollsAwayAndComesBack() {
        showMovies()
        scrollsAwayAndComesBack()
    }

    @Test
    fun aRowThatArrivesAfterThePostersIsSeen() {
        entries = emptyList()
        showSeries()
        compose.onNodeWithText("Title 1").assertIsDisplayed()

        entries = listOf(entry("Half-watched"))

        compose.onNodeWithText(ROW).assertIsDisplayed()
    }

    @Test
    fun aRowThatArrivesLateDoesNotPullAnybodyBackUp() {
        entries = emptyList()
        showSeries()
        grid().performScrollToKey("id-60")
        compose.onNodeWithText("Title 60").assertIsDisplayed()

        entries = listOf(entry("Half-watched"))

        compose.onNodeWithText("Title 60").assertIsDisplayed()
        compose.onNodeWithText(ROW).assertDoesNotExist()
    }

    @Test
    fun aRemoteReachesTheRowFromThePostersAndBack() {
        // A television has no swipe: whatever scrolls away has to be reachable by going up.
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        showSeries()
        grid().performScrollToKey("id-40")
        compose.onNodeWithText("Title 40").requestFocus()

        var presses = 0
        while (!isFocused("Half-watched") && presses++ < 60) press(Key.DirectionUp)
        compose.onNodeWithText("Half-watched").assertIsFocused().assertIsDisplayed()

        press(Key.DirectionDown)
        compose.onNodeWithText("Title 1").assertIsFocused()
    }

    private fun press(key: Key) {
        compose.onRoot().performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }

    private fun isFocused(text: String) =
        compose.onAllNodes(hasText(text) and isFocused()).fetchSemanticsNodes().isNotEmpty()

    private fun scrollsAwayAndComesBack() {
        compose.onNodeWithText(ROW).assertIsDisplayed()

        grid().performTouchInput { swipeUp() }
        compose.waitForIdle()

        compose.onNodeWithText(ROW).assertIsNotDisplayed()
        // What stays is what a viewer needs at any depth.
        compose.onNodeWithText("Provider order").assertIsDisplayed()

        grid().performScrollToKey("header")
        compose.onNodeWithText(ROW).assertIsDisplayed()
    }

    private fun grid() = compose.onNode(
        hasScrollToKeyAction() and hasScrollToIndexAction() and
            (hasAnyDescendant(hasText("Title", substring = true))),
    )

    private fun showSeries() = compose.setContent {
        val pages = remember { flowOf(PagingData.from(series, LOADED)) }
        KilluasIptvTheme(ThemeMode.Dark) {
            SeriesScreen(
                state = SeriesUiState(continueWatching = entries, hasLoadedOnce = true),
                series = pages.collectAsLazyPagingItems(),
                onSearchInput = {}, onClearSearch = {}, onSelectCategory = {},
                onSelectLanguage = {}, onSetSortOrder = {}, onToggleFavorites = {},
                onToggleInProgress = {}, onClearFilters = {}, onRefresh = {}, onOpenSeries = {},
            )
        }
    }

    private fun showMovies() = compose.setContent {
        val pages = remember { flowOf(PagingData.from(movies, LOADED)) }
        KilluasIptvTheme(ThemeMode.Dark) {
            MoviesScreen(
                state = MoviesUiState(continueWatching = entries, hasLoadedOnce = true),
                movies = pages.collectAsLazyPagingItems(),
                onSearchInput = {}, onClearSearch = {}, onSelectCategory = {},
                onSelectLanguage = {}, onSetSortOrder = {}, onToggleFavorites = {},
                onToggleInProgress = {}, onClearFilters = {}, onRefresh = {}, onOpenMovie = {},
            )
        }
    }

    private companion object {
        const val ROW = "Continue watching"
        val DONE = LoadState.NotLoading(endOfPaginationReached = true)
        val LOADED = LoadStates(refresh = DONE, prepend = DONE, append = DONE)

        fun entry(title: String) =
            ContinueWatchingEntry("id-900", ResumableKind.Series, title, null, 1L)

        val series = (1..120).map {
            SeriesSummary("id-$it", null, "Title $it", null, null, null, null, it)
        }
        val movies = (1..120).map {
            MovieSummary("id-$it", null, "Title $it", null, null, null, null, null, it)
        }
    }
}
