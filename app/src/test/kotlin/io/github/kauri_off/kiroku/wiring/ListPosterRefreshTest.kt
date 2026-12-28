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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import coil3.ImageLoader
import coil3.request.ErrorResult
import coil3.request.SuccessResult
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.MangaId
import io.github.kauri_off.kiroku.core.model.MangaListSnapshot
import io.github.kauri_off.kiroku.core.model.MangaReadingStatus
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.Titles
import io.github.kauri_off.kiroku.core.repository.ListRepository
import io.github.kauri_off.kiroku.core.repository.MangaListReader
import io.github.kauri_off.kiroku.core.repository.OwnedEntries
import io.github.kauri_off.kiroku.design.MotionBounds
import io.github.kauri_off.kiroku.design.component.routeImages
import io.github.kauri_off.kiroku.design.composeRule
import io.github.kauri_off.kiroku.design.registered
import io.github.kauri_off.kiroku.design.theme.KirokuTheme
import io.github.kauri_off.kiroku.list.ListContent
import io.github.kauri_off.kiroku.list.ListFixtureStates
import io.github.kauri_off.kiroku.list.ListMode
import io.github.kauri_off.kiroku.list.ListOwner
import io.github.kauri_off.kiroku.list.ListPane
import io.github.kauri_off.kiroku.list.ListRoute
import io.github.kauri_off.kiroku.list.ListScreen
import io.github.kauri_off.kiroku.list.ListState
import io.github.kauri_off.kiroku.manga.MangaListEvent
import io.github.kauri_off.kiroku.manga.MangaListState
import io.github.kauri_off.kiroku.manga.mangaEntry
import io.github.kauri_off.kiroku.manga.mangaListFixture
import io.github.kauri_off.kiroku.shell.ShellMessages
import io.github.kauri_off.kiroku.shell.rememberHostShowing
import io.github.kauri_off.kiroku.wiring.Pictures.Companion.BLUE
import io.github.kauri_off.kiroku.wiring.Pictures.Companion.RED
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @get:Rule
    val rule = registered(compose) { scope.cancel() }

    @get:Rule
    val pictures = Pictures()

    private data class Row(
        val mode: ListMode,
        val url: String?,
        val loader: ImageLoader,
        val id: Long = 1,
        val otherOwner: Boolean = false,
        val rereading: Boolean = false,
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
                    val entries =
                        buildList {
                            add(entry)
                            if (rereading) {
                                add(mangaEntry.copy(id = MangaId(99), status = MangaReadingStatus("rereading"), posterUrl = null))
                            }
                        }
                    val content = mangaListFixture(entries).copy(refreshing = refreshing, canEdit = pass > 0, posterAttempt = pass)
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

    @Test
    fun addingAnUnfamiliarMangaTabKeepsTheVisiblePoster() = changeTabs(adding = true)

    @Test
    fun removingAnUnfamiliarMangaTabKeepsTheVisiblePoster() = changeTabs(adding = false)

    @Test
    fun unrelatedMangaTabsDoNotRestartAnUnchangedPoster() {
        val current = show(ListMode.Manga)
        val pixels = update(current.copy(rereading = true)) + update(current)
        assertEquals(List(pixels.size) { RED }, pixels)
        assertEquals(1, attempts(checkNotNull(current.url)))
    }

    private fun changeTabs(adding: Boolean) {
        val next = pictures.picture("/cover.webp", BLUE, held = true)
        val current = show(ListMode.Manga, rereading = !adding)
        val waiting = update(current.copy(url = next, rereading = adding, pass = 1))
        awaitRequest(next)
        assertFalse(pictures.hasEnded(next))
        pictures.release()
        pictures.await(compose, next)
        assertEquals(List(waiting.size) { RED }, waiting)
        assertEquals(RED, pixel())
        compose.mainClock.advanceTimeBy(MotionBounds.CHANGE)
        assertEquals(BLUE, pixel())
        assertEquals(1, attempts(next))
    }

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
    fun expiringDuringAMangaPullKeepsVisiblePostersAndScroll() = expireManga(filtered = false)

    @Test
    fun expiringDuringAFilteredMangaPullKeepsVisiblePostersAndScroll() = expireManga(filtered = true)

    private fun expireManga(filtered: Boolean) {
        val old = pictures.picture("/old.png", RED)
        val stable = pictures.picture("/stable.png", BLUE)
        val failed = pictures.failing("/next.png")
        val events = mutableListOf<MangaListEvent>()
        val books = (1L..16L).map { mangaEntry.copy(id = MangaId(it), titles = Titles("Paper $it"), posterUrl = null) }

        fun screen(
            url: String,
            refreshing: Boolean = false,
            expired: Boolean = false,
        ): MangaListState {
            val entries = books.toMutableList()
            entries[1] = entries[1].copy(titles = Titles(TITLE), posterUrl = url)
            entries[2] = entries[2].copy(posterUrl = stable)
            return MangaListState(
                SignInId("first"),
                mangaListFixture(entries).copy(refreshing = refreshing, canEdit = !expired),
                sessionExpired = expired,
                filter = ListState.Typed("Paper".takeIf { filtered }),
                matches = entries.takeIf { filtered },
            )
        }

        var state by mutableStateOf(screen(old))
        compose.setContent {
            KirokuTheme(dark = false, dynamicColor = false) {
                ListScreen(ListPane.Manga(state, { events += it }), rememberHostShowing(null), onMode = {})
            }
        }
        pictures.await(compose, old)
        pictures.await(compose, stable)
        locatePoster()
        compose.runOnIdle { state = screen(failed) }
        pictures.await(compose, failed)
        assertTrue(pictures.result(failed) is ErrorResult)
        assertEquals(RED, pixel())
        pull()
        assertEquals(listOf(MangaListEvent.Refresh), events)
        compose.runOnIdle { state = screen(failed, refreshing = true) }
        val scroll = SemanticsProperties.VerticalScrollAxisRange
        val list = compose.onNode(SemanticsMatcher.keyIsDefined(scroll) and hasAnyDescendant(hasText(TITLE)))
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 20f) }
        val position = list.fetchSemanticsNode().config[scroll].value()
        assertTrue(position > 0)
        assertEquals(RED, pixel())
        assertEquals(BLUE, pixel("Paper 3"))

        compose.mainClock.autoAdvance = false
        compose.runOnUiThread {
            pictures.loader.memoryCache!!.clear()
            state = screen(failed, refreshing = true, expired = true)
            Snapshot.sendApplyNotifications()
        }
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            assertEquals(RED, pixel())
            assertEquals(BLUE, pixel("Paper 3"))
        }
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertDoesNotExist()
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { state = screen(failed, expired = true) }
        compose.onNodeWithText("Session expired").assertExists()
        assertEquals(RED, pixel())
        assertEquals(BLUE, pixel("Paper 3"))
        assertEquals(position, list.fetchSemanticsNode().config[scroll].value())
        assertEquals(1, attempts(old))
        assertEquals(1, attempts(failed))
        assertEquals(1, attempts(stable))
        pull()
        assertEquals(listOf(MangaListEvent.Refresh), events)
        val book = compose.onNodeWithText(TITLE)
        assertFalse(SemanticsActions.OnLongClick in book.fetchSemanticsNode().config)
        book.performClick()
        assertEquals(MangaId(2), (events.last() as MangaListEvent.Open).entry.id)
    }

    @Test
    fun aFilteredAnimeListRetriesAFailedReplacementOnlyAfterASuccessfulPull() {
        val demo = TestGraph.over(scope)
        val entry = Fixtures.reference.entries.first()

        fun rows(url: String?) = listOf(entry.copy(anime = entry.anime.copy(titles = Titles(TITLE), posterUrl = url)))

        val entries = MutableStateFlow(rows(null))
        var answer = CompletableDeferred<Outcome<Unit>>()
        var fetches = 0
        val graph =
            object : AppGraph by demo {
                override val list =
                    object : ListRepository by demo.list {
                        override fun observeEntries() = entries

                        override fun observeOwnedEntries() = entries.map { OwnedEntries(Fixtures.reference.session.signIn, it) }

                        override fun observeSyncedAt() = flowOf(demo.clock.instant())

                        override suspend fun sync(expectedOwner: SignInId?): Outcome<Unit> {
                            fetches++
                            return answer.await()
                        }
                    }
            }
        showRoute(graph, ListMode.Anime)
        compose.onNodeWithContentDescription("Filter by title").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("Paper")
        val old = pictures.picture("/old.png", RED)
        compose.runOnIdle { entries.value = rows(old) }
        pictures.await(compose, old)
        locatePoster()
        val next = pictures.failing("/next.png")
        compose.runOnIdle { entries.value = rows(next) }
        pictures.await(compose, next)
        assertTrue(pictures.result(next) is ErrorResult)
        assertEquals(RED, pixel())

        pull()
        assertEquals(1, fetches)
        compose.runOnIdle { answer.complete(Outcome.Failure(DataError.Refused)) }
        compose.waitForIdle()
        assertEquals(1, attempts(next))
        answer = CompletableDeferred()
        pictures.picture("/next.png", BLUE, held = true)
        pull()
        assertEquals(2, fetches)
        assertEquals(1, attempts(next))
        compose.runOnIdle { answer.complete(Outcome.Success(Unit)) }
        compose.waitForIdle()
        assertEquals(2, attempts(next))
        assertEquals(RED, pixel())
        pictures.release()
        pictures.await(compose) { pictures.ended.any { it.first == next && it.second is SuccessResult } }
        assertEquals(BLUE, pixel())
        pull()
        assertEquals(3, fetches)
        assertEquals(2, attempts(next))
    }

    @Test
    fun aPullJoiningMangaStartupRetriesOnlyFailedPostersWithoutReordering() = mangaStartup(join = true)

    @Test
    fun mangaStartupAloneDoesNotRetryFailedPosters() = mangaStartup(join = false)

    @Test
    fun aFailedMangaStartupWithAPullDoesNotRetryPosters() = mangaStartup(join = true, success = false)

    private fun mangaStartup(
        join: Boolean,
        success: Boolean = true,
    ) {
        val demo = TestGraph.over(scope)
        val now = demo.clock.instant()
        val failed = pictures.failing("/failed.png")
        val loaded = pictures.picture("/loaded.png", RED)
        val first = mangaEntry.copy(id = MangaId(1), titles = Titles(TITLE), posterUrl = failed, updatedAt = now.minusSeconds(1))
        val second = mangaEntry.copy(id = MangaId(2), titles = Titles("Other"), posterUrl = loaded, updatedAt = now.minusSeconds(2))
        val rest =
            (3L..16L).map { id ->
                mangaEntry.copy(id = MangaId(id), titles = Titles("Book $id"), posterUrl = null, updatedAt = now.minusSeconds(id))
            }
        val answer = CompletableDeferred<Unit>()
        var fetches = 0
        val graph =
            object : AppGraph by demo {
                override val mangaList =
                    object : MangaListReader {
                        override suspend fun stored(owner: SignInId) =
                            Outcome.Success(MangaListSnapshot(owner, listOf(first, second) + rest, now.minusSeconds(3600)))

                        override suspend fun refresh(
                            owner: SignInId,
                            canDispatch: () -> Boolean,
                        ): Outcome<MangaListSnapshot>? {
                            if (!canDispatch()) return null
                            fetches++
                            answer.await()
                            if (!success) return Outcome.Failure(DataError.Refused)
                            val updated = listOf(first, second.copy(updatedAt = now)) + rest
                            return Outcome.Success(MangaListSnapshot(owner, updated, now))
                        }
                    }
            }
        showRoute(graph, ListMode.Manga)
        pictures.await(compose, failed)
        pictures.await(compose, loaded)
        assertTrue(pictures.result(failed) is ErrorResult)
        assertEquals(1, fetches)
        val row = compose.onNode(hasText(TITLE) and hasClickAction())
        val initial = row.getUnclippedBoundsInRoot().top
        pictures.picture("/failed.png", BLUE)
        if (join) pull()
        val scroll = SemanticsProperties.VerticalScrollAxisRange
        val list = compose.onNode(SemanticsMatcher.keyIsDefined(scroll) and hasAnyDescendant(hasText(TITLE)))
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 20f) }
        val top = row.getUnclippedBoundsInRoot().top
        val position = list.fetchSemanticsNode().config[scroll].value()
        assertTrue(top < initial)
        assertEquals(1, attempts(failed))
        compose.runOnIdle { answer.complete(Unit) }
        compose.waitForIdle()
        assertEquals(1, fetches)
        assertEquals(top, row.getUnclippedBoundsInRoot().top)
        assertEquals(position, list.fetchSemanticsNode().config[scroll].value())
        if (join && success) {
            pictures.await(compose) { pictures.ended.any { it.first == failed && it.second is SuccessResult } }
            val image = capture()
            assertTrue((0 until image.width).any { image.getPixel(it, image.height / 2) == BLUE })
        }
        assertEquals(if (join && success) 2 else 1, attempts(failed))
        assertEquals(1, attempts(loaded))
    }

    private fun showRoute(
        graph: AppGraph,
        mode: ListMode,
    ) {
        val messages = ShellMessages(scope, graph.list)
        compose.setContent {
            KirokuTheme(dark = false, dynamicColor = false) {
                ListRoute(graph, messages, rememberHostShowing(null), { _, _ -> }, {}, {}, mode, {}, {})
            }
        }
        compose.waitForIdle()
    }

    private fun pull() {
        compose.onRoot().performTouchInput { swipeDown(startY = centerY, endY = bottom) }
        compose.waitForIdle()
    }

    private fun attempts(url: String) = pictures.asked.count { it.first == url }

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

    private fun show(
        mode: ListMode,
        rereading: Boolean = false,
    ): Row {
        val url = pictures.picture("/cover.jpg", RED)
        val current = Row(mode, url, pictures.loader, rereading = rereading)
        row = current
        compose.setContent {
            val shown = checkNotNull(row)
            CompositionLocalProvider(routeImages(shown.loader)) {
                KirokuTheme(dark = false, dynamicColor = false) {
                    placeholder = MaterialTheme.colorScheme.surfaceContainerHighest.toArgb()
                    ListScreen(shown.pane(), rememberHostShowing(null), onMode = {})
                }
            }
        }
        pictures.await(compose, url)
        locatePoster()
        compose.runOnUiThread { pictures.loader.memoryCache!!.clear() }
        compose.mainClock.autoAdvance = false
        assertEquals(RED, pixel())
        return current
    }

    private fun locatePoster() {
        val image = capture()
        val red = (0 until image.width).filter { image.getPixel(it, image.height / 2) == RED }
        x = (red.first() + red.last()) / 2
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

    private fun pixel(title: String = TITLE) = capture(title).let { it.getPixel(x, it.height / 2) }

    private fun capture(title: String = TITLE) = compose.onNode(hasText(title) and hasClickAction()).captureToImage().asAndroidBitmap()

    private companion object {
        const val TITLE = "Paper Gardens"
    }
}
