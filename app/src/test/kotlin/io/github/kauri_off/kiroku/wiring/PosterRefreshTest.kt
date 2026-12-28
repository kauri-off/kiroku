package io.github.kauri_off.kiroku.wiring

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import coil3.decode.DataSource
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import io.github.kauri_off.kiroku.R
import io.github.kauri_off.kiroku.design.MotionBounds
import io.github.kauri_off.kiroku.design.composeRule
import io.github.kauri_off.kiroku.design.registered
import io.github.kauri_off.kiroku.design.theme.KirokuTheme
import io.github.kauri_off.kiroku.list.FixtureListScreen
import io.github.kauri_off.kiroku.list.ListContent
import io.github.kauri_off.kiroku.list.ListEvent
import io.github.kauri_off.kiroku.list.ListFixtureStates
import io.github.kauri_off.kiroku.list.ListPage
import io.github.kauri_off.kiroku.list.ListState
import io.github.kauri_off.kiroku.manga.MangaTitleContent
import io.github.kauri_off.kiroku.manga.MangaTitleEvent
import io.github.kauri_off.kiroku.manga.MangaTitleScreen
import io.github.kauri_off.kiroku.manga.MangaTitleState
import io.github.kauri_off.kiroku.manga.mangaFixture
import io.github.kauri_off.kiroku.shell.rememberHostShowing
import io.github.kauri_off.kiroku.wiring.Pictures.Companion.BLUE
import io.github.kauri_off.kiroku.wiring.Pictures.Companion.RED
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w411dp-h891dp")
class PosterRefreshTest {
    private val compose = composeRule()

    @get:Rule
    val rule = registered(compose)

    @get:Rule
    val pictures = Pictures()

    @Test
    fun `a successful anime list pull keeps a visible poster after decoded memory eviction`() {
        val url = pictures.picture("/anime.png", RED)
        val base = ListFixtureStates.watching
        val page = base.page!!
        val row = page.rows.first().copy(posterUrl = url)
        var state by mutableStateOf(base.withPage(page.copy(rows = listOf(row))))
        showList({ state }) { state = state.copy(refreshing = true) }

        load(url)
        val initial = viewport()
        val poster = posterPoint(initial)
        pull()
        assertTrue(state.refreshing)
        assertContinuous({ viewport().getPixel(poster.first, poster.second) }) {
            val next = page.copy(rows = listOf(row), ordering = page.ordering + 1)
            state = state.withPage(next).copy(refreshing = false)
        }
        assertEquals(1, requests(url).size)
    }

    @Test
    fun `reordering resets the scroll position and keeps a poster on a row that stays visible`() {
        val url = pictures.picture("/anime.png", RED)
        val base = ListFixtureStates.watching
        val page = base.page!!
        val rows = page.rows.toMutableList().apply { this[2] = this[2].copy(posterUrl = url) }
        val moved = rows[2]
        var state by mutableStateOf(base.withPage(page.copy(rows = rows)))
        showList({ state }) {}

        val scroll =
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
        compose.onNode(scroll and hasAnyDescendant(hasText(rows.first().title))).performScrollToIndex(2)
        load(url)
        val row = compose.onNode(hasText(moved.title) and hasClickAction())
        val poster = posterPoint(row.captureToImage().asAndroidBitmap())
        compose.runOnUiThread { pictures.loader.memoryCache!!.clear() }
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread {
            val reordered = listOf(rows[1], moved, rows[0]) + rows.drop(3)
            val next = page.copy(rows = reordered, ordering = page.ordering + 1)
            state = state.withPage(next)
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeByFrame()
        val list = compose.onNode(scroll and hasAnyDescendant(hasText(rows[1].title))).fetchSemanticsNode()
        assertEquals(0f, list.config[SemanticsProperties.VerticalScrollAxisRange].value())
        assertEquals(RED, row.captureToImage().asAndroidBitmap().getPixel(poster.first, poster.second))
        assertEquals(1, requests(url).size)
    }

    @Test
    fun `an anime list pull retries a failed poster and uses a changed row source`() {
        val path = "/failed.png"
        val failed = pictures.failing(path)
        val prior = pictures.picture("/prior.png", RED)
        val next = pictures.picture("/next.png", BLUE)
        val base = ListFixtureStates.watching
        val page = base.page!!
        val first = page.rows[0].copy(posterUrl = failed)
        val second = page.rows[1].copy(posterUrl = prior)
        var state by mutableStateOf(base.withPage(page.copy(rows = listOf(first, second))))
        showList({ state }) { state = state.copy(refreshing = true) }

        load(prior)
        pictures.await(compose, failed)
        assertTrue(requests(failed).single().second is ErrorResult)
        pictures.picture(path, RED)
        pull()
        assertTrue(state.refreshing)
        compose.runOnIdle {
            val updated = page.copy(rows = listOf(first, second.copy(posterUrl = next)), ordering = page.ordering + 1)
            state = state.withPage(updated).copy(refreshing = false)
        }
        load(next)
        pictures.await(compose) { requests(failed).size == 2 }
        assertTrue(requests(failed).last().second is SuccessResult)
        posterPoint(compose.onNode(hasText(first.title) and hasClickAction()).captureToImage().asAndroidBitmap())
        posterPoint(compose.onNode(hasText(second.title) and hasClickAction()).captureToImage().asAndroidBitmap(), BLUE)
    }

    @Test
    fun `a successful manga title pull keeps its visible cover after decoded memory eviction`() {
        val url = pictures.picture("/manga.png", RED)
        val manga = mangaFixture.copy(posterUrl = null, largePosterUrl = url)
        var content by mutableStateOf(MangaTitleContent.Shown(manga, manga.titles.romaji, detailsRead = true))
        showManga({ content }) { content = content.copy(refreshing = true) }

        load(url)
        pull()
        assertTrue(content.refreshing)
        assertContinuous(::coverCentre) {
            content = content.copy(refreshing = false, coverAttempt = content.coverAttempt + 1)
        }
        assertEquals(1, requests(url).size)
    }

    @Test
    fun `manga pulls retry a failed cover and use a changed source`() {
        val path = "/first.png"
        val url = pictures.failing(path)
        val medium = pictures.failing("/medium.png")
        val manga = mangaFixture.copy(posterUrl = medium, largePosterUrl = url)
        var content by mutableStateOf(MangaTitleContent.Shown(manga, manga.titles.romaji, detailsRead = true))
        showManga({ content }) { content = content.copy(refreshing = true) }

        pictures.await(compose, medium)
        assertTrue(requests(url).single().second is ErrorResult)
        assertTrue(requests(medium).single().second is ErrorResult)
        assertTrue(coverCentre() != RED)

        pictures.picture(path, RED)
        pull()
        assertTrue(content.refreshing)
        compose.runOnIdle { content = content.copy(refreshing = false, coverAttempt = 1) }
        pictures.await(compose) { requests(url).size == 2 }
        assertTrue(requests(url).last().second is SuccessResult)
        assertEquals(RED, coverCentre())

        val changed = pictures.picture("/changed.png", BLUE)
        pull()
        assertTrue(content.refreshing)
        compose.runOnIdle {
            content = content.copy(details = manga.copy(largePosterUrl = changed), refreshing = false, coverAttempt = 2)
        }
        load(changed)
        assertEquals(BLUE, coverCentre())
        assertEquals(2, requests(url).size)
    }

    @Test
    fun `a refresh while the large cover is in flight leaves one retry if it fails`() {
        val large = pictures.failing("/large.png", held = true)
        val manga = mangaFixture.copy(posterUrl = null, largePosterUrl = large)
        var content by mutableStateOf(MangaTitleContent.Shown(manga, manga.titles.romaji, detailsRead = true))
        showManga({ content }) { content = content.copy(refreshing = true) }

        awaitRequest(large, 1)
        pull()
        assertTrue(content.refreshing)
        compose.runOnIdle { content = content.copy(refreshing = false, coverAttempt = 1) }
        compose.waitForIdle()
        assertEquals(1, pictures.asked.count { it.first == large })

        pictures.release()
        pictures.await(compose) { requests(large).size >= 2 }
        compose.waitForIdle()
        assertEquals(2, pictures.asked.count { it.first == large })
        assertEquals(2, requests(large).count { it.second is ErrorResult })
    }

    @Test
    fun `a refresh while the large cover is in flight leaves the successful request alone`() {
        val large = pictures.picture("/large.png", RED, held = true)
        val manga = mangaFixture.copy(posterUrl = null, largePosterUrl = large)
        var content by mutableStateOf(MangaTitleContent.Shown(manga, manga.titles.romaji, detailsRead = true))
        showManga({ content }) { content = content.copy(refreshing = true) }

        awaitRequest(large, 1)
        pull()
        assertTrue(content.refreshing)
        compose.runOnIdle { content = content.copy(refreshing = false, coverAttempt = 1) }
        pictures.release()

        load(large)
        assertEquals(RED, coverCentre())
        assertEquals(1, pictures.asked.count { it.first == large })
    }

    @Test
    fun aMangaCoverRetryKeepsTheFallbackFadingWhileTheLargePictureLoads() {
        val large = pictures.failing("/large.png")
        val medium = pictures.picture("/medium.png", RED)
        val manga = mangaFixture.copy(posterUrl = medium, largePosterUrl = large)
        var content by mutableStateOf(MangaTitleContent.Shown(manga, manga.titles.romaji, detailsRead = true))
        compose.mainClock.autoAdvance = false
        showManga({ content }) {}
        compose.mainClock.advanceTimeByFrame()
        pictures.await(compose, large)
        compose.mainClock.advanceTimeByFrame()
        load(medium)
        val start = Color.green(coverCentre())
        repeat(2) { compose.mainClock.advanceTimeByFrame() }
        val fading = Color.green(coverCentre())
        assertTrue(fading in 1 until start)

        pictures.picture("/large.png", BLUE, held = true)
        compose.runOnUiThread {
            content = content.copy(coverAttempt = 1)
            Snapshot.sendApplyNotifications()
        }
        repeat(2) { compose.mainClock.advanceTimeByFrame() }
        awaitRequest(large, 2)
        val waiting = Color.green(coverCentre())
        assertTrue("green channel $start -> $fading -> $waiting", waiting in 1 until fading)
        compose.mainClock.advanceTimeBy(MotionBounds.CHANGE)
        assertEquals(RED, coverCentre())
        pictures.release()
        pictures.await(compose) { requests(large).size == 2 }
        assertEquals(RED, coverCentre())
        compose.mainClock.advanceTimeBy(MotionBounds.CHANGE)
        assertEquals(BLUE, coverCentre())
    }

    @Test
    fun `a prewarmed fallback stays visible while a refreshed large cover recovers`() = assertLargeRecovery(prewarm = true)

    @Test
    fun `a loaded fallback stays visible while a refreshed large cover recovers`() = assertLargeRecovery(prewarm = false)

    @Test
    fun `a changed medium source updates the cached fallback of the same failing large cover`() {
        val medium = pictures.picture("/medium.png", RED)
        warm(medium)
        val large = pictures.failing("/large.png")
        val manga = mangaFixture.copy(posterUrl = medium, largePosterUrl = large)
        var content by mutableStateOf(MangaTitleContent.Shown(manga, manga.titles.romaji, detailsRead = true))
        showManga({ content }) {}

        pictures.await(compose, large)
        assertEquals(RED, coverCentre())
        val changed = pictures.picture("/new-medium.png", BLUE)
        compose.runOnIdle { content = content.copy(details = manga.copy(posterUrl = changed)) }

        load(changed)
        assertEquals(BLUE, coverCentre())
        assertEquals(1, requests(medium).size)
        assertEquals(2, requests(large).size)
    }

    private fun assertLargeRecovery(prewarm: Boolean) {
        val medium = pictures.picture("/medium.png", RED)
        if (prewarm) warm(medium)
        val path = "/large.png"
        val large = pictures.failing(path)
        val manga = mangaFixture.copy(posterUrl = medium, largePosterUrl = large)
        var content by mutableStateOf(MangaTitleContent.Shown(manga, manga.titles.romaji, detailsRead = true))
        showManga({ content }) { content = content.copy(refreshing = true) }

        pictures.await(compose, large)
        pictures.await(compose, medium)
        assertEquals(RED, coverCentre())
        compose.runOnUiThread { pictures.loader.memoryCache!!.clear() }
        pictures.picture(path, BLUE, held = true)
        pull()
        assertTrue(content.refreshing)
        assertContinuous(::coverCentre) { content = content.copy(refreshing = false, coverAttempt = 1) }
        awaitRequest(large, 2)
        assertEquals(RED, coverCentre())

        pictures.release()
        pictures.await(compose) { requests(large).size == 2 }
        assertEquals(RED, coverCentre())
        compose.mainClock.advanceTimeBy(MotionBounds.CHANGE)
        assertEquals(BLUE, coverCentre())
        assertEquals(1, requests(medium).size)
    }

    private fun warm(url: String) {
        runBlocking { pictures.loader.execute(ImageRequest.Builder(pictures.context).data(url).build()) }
        assertEquals(DataSource.NETWORK, (requests(url).single().second as SuccessResult).dataSource)
    }

    private fun awaitRequest(
        url: String,
        count: Int,
    ) {
        compose.waitUntil(5_000) { pictures.received.count { it.url.toString() == url } >= count }
    }

    private fun ListState.withPage(page: ListPage): ListState {
        val tabs = content as ListContent.Tabs
        return copy(content = tabs.copy(pages = tabs.pages + (tab to page)))
    }

    private fun showList(
        state: () -> ListState,
        refresh: () -> Unit,
    ) {
        compose.setContent {
            KirokuTheme(dark = false, dynamicColor = false) {
                FixtureListScreen(state()) { if (it == ListEvent.Refresh) refresh() }
            }
        }
    }

    private fun showManga(
        content: () -> MangaTitleContent.Shown,
        refresh: () -> Unit,
    ) {
        compose.setContent {
            KirokuTheme(dark = false, dynamicColor = false) {
                MangaTitleScreen(
                    MangaTitleState(content()),
                    { if (it == MangaTitleEvent.Refresh) refresh() },
                    rememberHostShowing(null),
                )
            }
        }
    }

    private fun pull() {
        compose.onRoot().performTouchInput { swipeDown(startY = centerY, endY = bottom) }
        compose.waitForIdle()
    }

    private fun load(url: String) {
        pictures.await(compose, url)
        assertEquals(DataSource.NETWORK, (requests(url).single().second as SuccessResult).dataSource)
    }

    private fun requests(url: String) = pictures.ended.filter { it.first == url }

    private fun assertContinuous(
        pixel: () -> Int,
        completeRefresh: () -> Unit,
    ) {
        compose.runOnUiThread { pictures.loader.memoryCache!!.clear() }
        assertEquals(RED, pixel())
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread {
            completeRefresh()
            Snapshot.sendApplyNotifications()
        }
        val pixels =
            List(5) {
                compose.mainClock.advanceTimeByFrame()
                pixel()
            }
        assertEquals(List(pixels.size) { RED }, pixels)
    }

    private fun viewport() = compose.onRoot().captureToImage().asAndroidBitmap()

    private fun coverCentre(): Int {
        val label = pictures.context.getString(R.string.title_cover_open)
        val cover = compose.onNodeWithContentDescription(label).captureToImage().asAndroidBitmap()
        return cover.getPixel(cover.width / 2, cover.height / 2)
    }

    private fun posterPoint(
        image: Bitmap,
        colour: Int = RED,
    ): Pair<Int, Int> {
        for (y in 2 until image.height - 2) {
            for (x in 2 until image.width - 2) {
                if (image.getPixel(x - 2, y) == colour &&
                    image.getPixel(x + 2, y) == colour &&
                    image.getPixel(x, y - 2) == colour &&
                    image.getPixel(x, y + 2) == colour
                ) {
                    return x to y
                }
            }
        }
        error("No poster of colour ${colour.toUInt().toString(16)} found")
    }
}
