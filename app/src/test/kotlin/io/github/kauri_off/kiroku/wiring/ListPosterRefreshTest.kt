package io.github.kauri_off.kiroku.wiring

import android.graphics.Color
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import coil3.ImageLoader
import coil3.request.ErrorResult
import coil3.request.SuccessResult
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.MangaId
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.Titles
import io.github.kauri_off.kiroku.design.MotionBounds
import io.github.kauri_off.kiroku.design.component.LocalRouteImages
import io.github.kauri_off.kiroku.design.composeRule
import io.github.kauri_off.kiroku.design.registered
import io.github.kauri_off.kiroku.design.theme.KirokuTheme
import io.github.kauri_off.kiroku.list.ListContent
import io.github.kauri_off.kiroku.list.ListFixtureStates
import io.github.kauri_off.kiroku.list.ListMode
import io.github.kauri_off.kiroku.list.ListOwner
import io.github.kauri_off.kiroku.list.ListPane
import io.github.kauri_off.kiroku.list.ListScreen
import io.github.kauri_off.kiroku.manga.MangaListState
import io.github.kauri_off.kiroku.manga.mangaEntry
import io.github.kauri_off.kiroku.manga.mangaListFixture
import io.github.kauri_off.kiroku.shell.rememberHostShowing
import io.github.kauri_off.kiroku.wiring.Pictures.Companion.BLUE
import io.github.kauri_off.kiroku.wiring.Pictures.Companion.RED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class ListPosterRefreshTest {
    private val compose = composeRule()

    @get:Rule
    val rule = registered(compose)

    @get:Rule
    val pictures = Pictures()

    private data class Row(
        val mode: ListMode,
        val url: String?,
        val loader: ImageLoader,
        val id: Long = 1,
        val otherOwner: Boolean = false,
        val refreshing: Boolean = false,
        val pass: Int = 0,
    ) {
        fun pane(): ListPane =
            when (mode) {
                ListMode.Anime -> {
                    val base = ListFixtureStates.watching
                    val tabs = base.content as ListContent.Tabs
                    val page = base.page!!
                    val row = page.rows.first().copy(id = AnimeId(id), title = TITLE, posterUrl = url, plusOne = pass == 0)
                    val updated = page.copy(rows = listOf(row), ordering = pass)
                    val state =
                        base.copy(
                            owner = if (otherOwner) ListOwner.Other("someone") else ListOwner.Me,
                            content = tabs.copy(pages = tabs.pages + (base.tab to updated)),
                            refreshing = refreshing,
                        )
                    ListPane.Anime(state, {})
                }
                ListMode.Manga -> {
                    val entry = mangaEntry.copy(id = MangaId(id), titles = Titles(TITLE), posterUrl = url)
                    val content = mangaListFixture(listOf(entry)).copy(refreshing = refreshing, canEdit = pass > 0, posterAttempt = pass)
                    val owner = SignInId(if (otherOwner) "second" else "first")
                    ListPane.Manga(MangaListState(owner, content), {})
                }
            }
    }

    private var row by mutableStateOf<Row?>(null)
    private var x = 0
    private var placeholder = 0

    @Test
    fun animeReplacesTheCachedPosterWithoutAPlaceholder() = replace(ListMode.Anime)

    @Test
    fun mangaReplacesTheCachedPosterWithoutAPlaceholder() = replace(ListMode.Manga)

    @Test
    fun animeKeepsTheSameArtWhenOnlyTheExtensionChanges() = replace(ListMode.Anime, RED)

    @Test
    fun mangaKeepsTheSameArtWhenOnlyTheExtensionChanges() = replace(ListMode.Manga, RED)

    private fun replace(
        mode: ListMode,
        colour: Int = BLUE,
    ) {
        val next = pictures.picture(if (colour == RED) "/cover.webp" else "/new.png", colour, held = true)
        val current = show(mode)
        val waiting = update(current.copy(url = next))
        awaitRequest(next)
        assertFalse(pictures.hasEnded(next))
        pictures.release()
        pictures.await(compose, next)
        val fade = listOf(pixel()) + frames((MotionBounds.CHANGE / 16).toInt() + 1)
        assertEquals(List(waiting.size) { RED }, waiting)
        assertTrue(fade.toString(), fade.all { Color.green(it) == 0 && Color.red(it) + Color.blue(it) >= 254 })
        if (colour == RED) {
            assertEquals(List(fade.size) { RED }, fade)
        } else {
            assertTrue(fade.any { Color.red(it) in 1..254 && Color.blue(it) in 1..254 })
        }
        assertEquals(colour, fade.last())
    }

    @Test
    fun animeKeepsThePosterThroughFailureAndRetriesOnPull() = retry(ListMode.Anime)

    @Test
    fun mangaKeepsThePosterThroughFailureAndRetriesOnPull() = retry(ListMode.Manga)

    private fun retry(mode: ListMode) {
        val failed = pictures.failing("/new.png")
        val current = show(mode).copy(url = failed)
        update(current)
        pictures.await(compose, failed)
        assertTrue(pictures.result(failed) is ErrorResult)
        assertEquals(RED, pixel())
        pictures.picture("/new.png", BLUE, held = true)
        assertEquals(RED, update(current.copy(refreshing = true)).last())
        assertEquals(RED, update(current.copy(pass = 1)).last())
        pictures.release()
        pictures.await(compose) { pictures.ended.any { it.first == failed && it.second is SuccessResult } }
        compose.mainClock.advanceTimeBy(MotionBounds.CHANGE)
        assertEquals(BLUE, pixel())
        assertEquals(2, pictures.asked.count { it.first == failed })
    }

    @Test
    fun animeKeepsAnUnchangedPosterAcrossRefresh() = unchanged(ListMode.Anime)

    @Test
    fun mangaKeepsAnUnchangedPosterAcrossRefresh() = unchanged(ListMode.Manga)

    private fun unchanged(mode: ListMode) {
        val current = show(mode)
        val pixels = update(current.copy(refreshing = true)) + update(current.copy(pass = 1))
        assertEquals(List(pixels.size) { RED }, pixels)
        assertEquals(1, pictures.asked.count { it.first == current.url })
    }

    @Test
    fun animeFinishesAnInFlightReplacementOnceAcrossRefresh() = inFlight(ListMode.Anime)

    @Test
    fun mangaFinishesAnInFlightReplacementOnceAcrossRefresh() = inFlight(ListMode.Manga)

    private fun inFlight(mode: ListMode) {
        val next = pictures.picture("/new.png", BLUE, held = true)
        val current = show(mode).copy(url = next)
        update(current.copy(refreshing = true))
        awaitRequest(next)
        update(current.copy(pass = 1)).forEach { assertEquals(RED, it) }
        pictures.release()
        pictures.await(compose, next)
        compose.mainClock.advanceTimeBy(MotionBounds.CHANGE)
        assertEquals(BLUE, pixel())
        assertEquals(1, pictures.asked.count { it.first == next })
        assertEquals(placeholder, update(current.copy(url = null, pass = 1)).last())
    }

    @Test
    fun anotherAnimeDoesNotInheritThePoster() = forget(ListMode.Anime) { copy(id = 2, pass = 1) }

    @Test
    fun anotherMangaDoesNotInheritThePoster() = forget(ListMode.Manga) { copy(id = 2, pass = 1) }

    @Test
    fun anotherAnimeListDoesNotInheritThePoster() = forget(ListMode.Anime) { copy(otherOwner = true) }

    @Test
    fun anotherMangaListDoesNotInheritThePoster() = forget(ListMode.Manga) { copy(otherOwner = true) }

    @Test
    fun switchingListsDoesNotCarryThePosterAcrossMatchingIds() = forget(ListMode.Anime) { copy(mode = ListMode.Manga) }

    @Test
    fun changingLoadersForTheSameItemDropsTheOldPoster() = forget(ListMode.Manga) { copy(loader = pictures.installed(pictures.calls)) }

    private fun forget(
        mode: ListMode,
        change: Row.() -> Row,
    ) {
        val next = pictures.picture("/new.png", BLUE, held = true)
        val current = show(mode)
        update(current.change().copy(url = next))
        awaitRequest(next)
        frames(4).forEach { assertEquals(placeholder, it) }
        pictures.release()
        pictures.await(compose, next)
        compose.mainClock.advanceTimeBy(MotionBounds.CHANGE)
        assertEquals(BLUE, pixel())
    }

    private fun show(mode: ListMode): Row {
        val url = pictures.picture("/cover.jpg", RED)
        val current = Row(mode, url, pictures.loader)
        row = current
        compose.setContent {
            val shown = checkNotNull(row)
            CompositionLocalProvider(LocalRouteImages provides shown.loader) {
                KirokuTheme(dark = false, dynamicColor = false) {
                    placeholder = MaterialTheme.colorScheme.surfaceContainerHighest.toArgb()
                    ListScreen(shown.pane(), rememberHostShowing(null), onMode = {})
                }
            }
        }
        pictures.await(compose, url)
        val image = capture()
        val red = (0 until image.width).filter { image.getPixel(it, image.height / 2) == RED }
        x = (red.first() + red.last()) / 2
        compose.runOnUiThread { pictures.loader.memoryCache!!.clear() }
        compose.mainClock.autoAdvance = false
        assertEquals(RED, pixel())
        return current
    }

    private fun update(next: Row): List<Int> {
        compose.runOnUiThread {
            row = next
            Snapshot.sendApplyNotifications()
        }
        return frames(4)
    }

    private fun frames(count: Int) =
        List(count) {
            compose.mainClock.advanceTimeByFrame()
            pixel()
        }

    private fun awaitRequest(url: String) = compose.waitUntil(5_000) { pictures.received.any { it.url.toString() == url } }

    private fun pixel() = capture().let { it.getPixel(x, it.height / 2) }

    private fun capture() = compose.onNode(hasText(TITLE) and hasClickAction()).captureToImage().asAndroidBitmap()

    private companion object {
        const val TITLE = "Paper Gardens"
    }
}
