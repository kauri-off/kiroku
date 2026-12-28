package io.github.kauri_off.kiroku.list

import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Dp
import io.github.kauri_off.kiroku.core.demo.Demo
import io.github.kauri_off.kiroku.core.fixtures.FixtureTime
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.ListStatus
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.design.composeRule
import io.github.kauri_off.kiroku.design.registered
import io.github.kauri_off.kiroku.design.theme.KirokuTheme
import io.github.kauri_off.kiroku.shell.AppRoute
import io.github.kauri_off.kiroku.text.label
import io.github.kauri_off.kiroku.wiring.AppGraph
import io.github.kauri_off.kiroku.wiring.MainDispatcherRule
import io.github.kauri_off.kiroku.wiring.MovingClock
import io.github.kauri_off.kiroku.wiring.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.Duration

// A swipe or a tap moves the pager and the tab row only, though the view model hears of the new tab mid-slide.
@OptIn(ExperimentalCoroutinesApi::class, InternalComposeTracingApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w411dp-h891dp")
class ListFrameWorkTest {
    private val main = StandardTestDispatcher()
    private val compose = composeRule()

    @get:Rule
    val rule: TestRule = RuleChain.outerRule(MainDispatcherRule(main)).around(registered(compose))

    private val scope = CoroutineScope(SupervisorJob() + main)

    // Read anew for every build, so pages built again would show a new moment and be composed again.
    private val clock = MovingClock(Fixtures.reference.now, FixtureTime.zone, step = Duration.ofMillis(1))
    private val graph = TestGraph(Demo(Fixtures.reference, scope, clock = clock))

    private val counts = mutableMapOf<String, Int>()
    private var counting = false

    private var pagesComposed = 0

    // Pages composed inside a scroll of the pager, which remeasures it at once: the crash's precondition on main.
    private var composedInScroll = 0

    private val tracer =
        object : CompositionTracer {
            override fun isTraceInProgress() = true

            override fun traceEventStart(
                key: Int,
                dirty1: Int,
                dirty2: Int,
                info: String,
            ) {
                val name = info.substringBefore(" (")
                if (counting) counts.merge(name, 1, Int::plus)
                if (pageComposables.none { name == it }) return
                if (name == PAGE) pagesComposed++
                if (Throwable().stackTrace.any { it.methodName == "forceRemeasure" }) composedInScroll++
            }

            override fun traceEventEnd() = Unit
        }

    @After
    fun stop() {
        Composer.setTracer(null)
        scope.cancel()
    }

    private fun settle() =
        repeat(SETTLE_ROUNDS) {
            main.scheduler.advanceUntilIdle()
            compose.waitForIdle()
        }

    private fun frame(): Map<String, Int> {
        counts.clear()
        counting = true
        advanceFrame()
        counting = false
        return counts.toMap()
    }

    private fun advanceFrame() {
        main.scheduler.runCurrent()
        compose.mainClock.advanceTimeByFrame()
        main.scheduler.runCurrent()
    }

    // The composables a frame composed that belong to a page: its rows or the page itself.
    private fun Map<String, Int>.pageWork() = filterKeys { name -> pageComposables.any { name == it || name.startsWith("$it.") } }

    private fun assertNoPageWork(
        phase: String,
        frames: List<Map<String, Int>>,
    ) = frames.forEachIndexed { index, frame -> assertEquals("$phase, frame $index", emptyMap<String, Int>(), frame.pageWork()) }

    private fun app() {
        Composer.setTracer(tracer)
        compose.setContent { KirokuTheme(dark = false, dynamicColor = false) { AppRoute(graph) } }
        settle()
        compose.mainClock.autoAdvance = false
    }

    // The frames from the first that composes a page until every page is composed, as the pages each composed.
    private fun firstFrames(graph: AppGraph = this.graph): List<Int> {
        Composer.setTracer(tracer)
        compose.mainClock.autoAdvance = false
        compose.setContent { KirokuTheme(dark = false, dynamicColor = false) { AppRoute(graph) } }
        val pages = mutableListOf<Int>()
        repeat(FIRST_FRAMES) {
            val composed = frame()[PAGE] ?: 0
            if (pages.isNotEmpty() || composed > 0) pages += composed
        }
        return pages.dropLastWhile { it == 0 }
    }

    @Test
    fun `a drag and its settle compose no page and no row, and only the selection flip composes the tab row`() {
        app()
        compose.onRoot().performTouchInput {
            down(center)
            moveBy(Offset(-width * 0.05f, 0f))
        }
        val drag =
            (1..DRAG_FRAMES).map {
                compose.onRoot().performTouchInput { moveBy(Offset(-width * DRAG_STEP, 0f)) }
                frame()
            }
        assertNoPageWork("drag", drag)
        assertEquals("only the frame the selection flips in composes: $drag", 1, drag.count { it.isNotEmpty() })
        compose.onRoot().performTouchInput { up() }
        val settle = (1..SETTLE_FRAMES).map { frame() }
        assertNoPageWork("settle", settle)
        compose.mainClock.advanceTimeBy(SETTLED)
        settle()
        compose.onNode(hasText("Planned") and isSelectable()).assertIsSelected()
    }

    @Test
    fun `a tap on a tab composes no page and no row while its page slides in`() {
        app()
        for (tab in listOf("Planned", "Dropped", "Completed", "Watching")) {
            compose.onNode(hasText(tab) and isSelectable()).performClick()
            assertNoPageWork("tap on $tab", (1..SETTLE_FRAMES).map { frame() })
            compose.onNode(hasText(tab) and isSelectable()).assertIsSelected()
        }
    }

    // The pages a user action composes until everything is idle again.
    private fun pagesComposedBy(action: () -> Unit): Int {
        counts.clear()
        counting = true
        action()
        settle()
        counting = false
        return counts[PAGE] ?: 0
    }

    @Test
    fun `a new sort or direction composes only its own page`() {
        app()
        compose.mainClock.autoAdvance = true
        compose.onNode(hasText("Completed") and isSelectable()).performClick()
        settle()
        val sort =
            pagesComposedBy {
                compose.onNodeWithContentDescription("Sort").performClick()
                settle()
                compose.onNodeWithText("Score").performClick()
            }
        assertEquals("pages composed by a new sort", 1, sort)
        val direction =
            pagesComposedBy {
                compose.onNodeWithContentDescription("Sort").performClick()
                settle()
                compose.onNodeWithText("Lowest first").performClick()
            }
        assertEquals("pages composed by a new direction", 1, direction)
    }

    @Test
    fun `a PlusOne composes its own row and its own page alone`() {
        app()
        compose.mainClock.autoAdvance = true
        settle()
        counts.clear()
        counting = true
        compose.onAllNodesWithContentDescription("Plus one episode")[0].performClick()
        settle()
        counting = false
        compose.onNodeWithText("Undo").assertExists()
        assertEquals("rows composed", 1, counts[ROW] ?: 0)
        assertEquals("pages composed", 1, counts[PAGE] ?: 0)
    }

    @Test
    fun `the List's first frame composes only the shown page, and each later frame one more page`() {
        val pages = firstFrames()
        assertEquals("pages composed per frame: $pages", listOf(1, 1, 1, 1, 1), pages.filter { it > 0 })
        assertEquals("pages composed per frame: $pages", 1, pages.first())
    }

    @Test
    fun `installing the session loader does not recompose pages at startup`() {
        val loader = graph.newImageLoader(compose.activity)
        val sessions = mutableListOf<Session>()
        val scoped =
            object : AppGraph by graph {
                override fun imageLoaderFor(session: Session) = loader.also { sessions.add(session) }
            }
        try {
            val pages = firstFrames(scoped)
            assertEquals(listOf(Fixtures.reference.session), sessions)
            assertEquals("pages composed per frame: $pages", listOf(1, 1, 1, 1, 1), pages.filter { it > 0 })
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun `a tap before every page is composed composes them before its page moves`() {
        Composer.setTracer(tracer)
        compose.mainClock.autoAdvance = false
        compose.setContent { KirokuTheme(dark = false, dynamicColor = false) { AppRoute(graph) } }
        while (pagesComposed == 0) frame()
        compose.onNode(hasText("Dropped") and isSelectable()).performClick()
        repeat(SETTLE_FRAMES) { frame() }
        assertEquals("pages composed", ListStatus.entries.size, pagesComposed)
        assertEquals("pages composed inside the pager's scroll", 0, composedInScroll)
        compose.onNode(hasText("Dropped") and isSelectable()).assertIsSelected()
    }

    // A drag made before every page is composed composes none inside the pager's scroll, and turns the page.
    @Test
    fun `a drag before every page is composed composes no page inside the pager's scroll and still turns the page`() {
        Composer.setTracer(tracer)
        compose.mainClock.autoAdvance = false
        compose.setContent { KirokuTheme(dark = false, dynamicColor = false) { AppRoute(graph) } }
        while (pagesComposed == 0) frame()
        val start = indicatorLeft()
        // The down and its first moves are handled in one go, before a layout, so the gate holds them.
        compose.onRoot().performTouchInput {
            down(center)
            repeat(2) { moveBy(Offset(-width * DRAG_STEP, 0f), delayMillis = 0) }
        }
        var held = 0
        var moved = false
        repeat(DRAG_FRAMES - 2) {
            compose.onRoot().performTouchInput { moveBy(Offset(-width * DRAG_STEP, 0f)) }
            frame()
            moved = moved || indicatorLeft() != start
            if (!moved) held++
        }
        compose.onRoot().performTouchInput { up() }
        repeat(SETTLE_FRAMES) { frame() }
        assertEquals("pages composed inside the pager's scroll", 0, composedInScroll)
        assertEquals("pages composed", ListStatus.entries.size, pagesComposed)
        assertTrue("the drag was held for $held frames", held <= 1)
        compose.mainClock.advanceTimeBy(SETTLED)
        settle()
        compose.onNode(hasText("Planned") and isSelectable()).assertIsSelected()
    }

    // Down, six moves and up handled in one go, in the frame that composes the first page.
    @Test
    fun `a quick swipe handled in one go before the rows are composed composes nothing inside the scroll and rests on a page`() {
        startApp()
        compose.onRoot().performTouchInput {
            down(center)
            repeat(QUICK_MOVES) { moveBy(Offset(-width * QUICK_STEP, 0f), delayMillis = 0) }
            up()
        }
        assertSettledOnAPage()
    }

    // The held movement is given back once, before the fling: the page is where the same swipe puts it when nothing is held.
    @Test
    fun `a quick swipe handled in one go before the rows are composed moves the page as the same swipe does later`() {
        startApp()
        val start = indicatorLeft()
        val held = quickSwipe()
        assertSettledOnAPage()
        assertEquals(start, indicatorLeft())
        val free = quickSwipe()
        assertEquals("the page's place after the held swipe and after the same swipe later", free.value, held.value, 1f)
        assertTrue("the swipe moved the page: $start, $free", free > start)
    }

    // A fifth of a page, down to up in one go; the indicator's place in the frame after it.
    private fun quickSwipe(): Dp {
        compose.onRoot().performTouchInput {
            down(center)
            repeat(QUICK_MOVES - 2) { moveBy(Offset(-width * QUICK_STEP, 0f), delayMillis = 0) }
            up()
        }
        frame()
        return indicatorLeft()
    }

    // An accessibility service turning the page as the List appears.
    @Test
    fun `an accessibility page turn before the rows are composed composes nothing inside the scroll`() {
        val accessibility = compose.activity.getSystemService(AccessibilityManager::class.java)
        Shadows.shadowOf(accessibility).setEnabled(true)
        startApp()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.PageRight)).performSemanticsAction(SemanticsActions.PageRight)
        assertSettledOnAPage()
        compose.onNode(hasText("Planned") and isSelectable()).assertIsSelected()
    }

    // A tab set elsewhere than on the screen, as the view model restores one, as the List appears.
    @Test
    fun `a tab set from outside before the rows are composed composes nothing inside the scroll`() {
        var state by mutableStateOf(ListFixtureStates.watching)
        Composer.setTracer(tracer)
        compose.mainClock.autoAdvance = false
        compose.setContent { KirokuTheme(dark = false, dynamicColor = false) { FixtureListScreen(state) } }
        while (pagesComposed == 0) frame()
        compose.runOnUiThread { state = ListFixtureStates.dropped }
        assertSettledOnAPage()
        compose.onNode(hasText("Dropped") and isSelectable()).assertIsSelected()
    }

    @Test
    fun `a reverse fling on a long tab bounds row composition and composes no rows at landing`() {
        val completed = ListFixtureStates.completed
        val page = checkNotNull(completed.page)
        val row = page.rows.first()
        val rows = List(400) { index -> row.copy(id = AnimeId(1_000_000L + index), title = "Completed row $index", posterUrl = null) }
        val tabs = completed.content as ListContent.Tabs
        val state = completed.copy(content = ListContent.Tabs(tabs.pages + (completed.tab to page.copy(rows = rows))))
        val events = mutableListOf<ListEvent>()
        Composer.setTracer(tracer)
        compose.setContent {
            KirokuTheme(dark = false, dynamicColor = false) {
                FixtureListScreen(state, onEvent = events::add)
            }
        }
        settle()
        compose.mainClock.autoAdvance = false

        val rootWidth =
            compose
                .onRoot()
                .fetchSemanticsNode()
                .size.width
                .toFloat()

        fun position(): Float =
            compose
                .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .fetchSemanticsNodes()
                .single { it.boundsInRoot.left == 0f && it.boundsInRoot.right == rootWidth }
                .config[SemanticsProperties.VerticalScrollAxisRange]
                .value()

        assertEquals(0f, position(), 0f)
        compose.onRoot().performTouchInput { swipeUp(startY = height * 0.8f, endY = height * 0.27f, durationMillis = 650) }
        repeat(SETTLE_FRAMES) { frame() }
        val start = position()

        counts.clear()
        counting = true
        compose.onRoot().performTouchInput {
            down(Offset(center.x, height * 0.45f))
            repeat(5) { moveBy(Offset(0f, height * 0.024f), delayMillis = 10) }
        }
        val beforeRelease = position()
        assertTrue(
            "drag must move toward the top without reaching it: $start to $beforeRelease",
            beforeRelease > 0f && beforeRelease < start,
        )
        compose.onRoot().performTouchInput { up() }
        val input = counts.toMap()
        counting = false

        val samples =
            List(FIRST_FRAMES) {
                counts.clear()
                counting = true
                advanceFrame()
                val offset = position()
                counting = false
                counts.toMap() to offset
            }
        val offsets = samples.map { it.second }
        assertEquals("the fling settles at the top", 0f, offsets.last(), 0f)
        val landing = offsets.indexOf(0f)
        assertTrue("the released fling must travel before landing: $offsets", offsets.take(landing).any { it > 0f && it < beforeRelease })
        val pageScopes =
            setOf(
                PAGE,
                "io.github.kauri_off.kiroku.list.Rows",
                "io.github.kauri_off.kiroku.list.Pages",
                "io.github.kauri_off.kiroku.list.ListScreen",
            )
        val work = listOf(input) + samples.map { it.first }
        work.forEachIndexed { index, sample ->
            assertEquals("page work in sample $index", emptyMap<String, Int>(), sample.filterKeys { it in pageScopes })
        }
        val rowCounts = work.map { it[ROW] ?: 0 }
        assertTrue("row compositions by sample: $rowCounts", rowCounts.max() <= 2 && rowCounts.sum() in 1..8)
        assertEquals("row work from landing onward: $rowCounts", 0, rowCounts.drop(landing + 1).sum())
        assertTrue("no pull to refresh: $events", ListEvent.Refresh !in events)
    }

    private fun startApp() {
        Composer.setTracer(tracer)
        compose.mainClock.autoAdvance = false
        compose.setContent { KirokuTheme(dark = false, dynamicColor = false) { AppRoute(graph) } }
        while (pagesComposed == 0) frame()
    }

    // Nothing of a page was composed inside the pager's scroll, every page exists, and the indicator rests on a tab.
    private fun assertSettledOnAPage() {
        repeat(SETTLE_FRAMES) { frame() }
        compose.mainClock.advanceTimeBy(SETTLED)
        settle()
        assertEquals("page work composed inside the pager's scroll", 0, composedInScroll)
        assertEquals("pages composed", ListStatus.entries.size, pagesComposed)
        val label =
            ListStatus.entries
                .map { compose.activity.getString(it.label()) }
                .single { compose.onAllNodes(hasText(it) and isSelectable() and isSelected()).fetchSemanticsNodes().isNotEmpty() }
        val labelLeft = compose.onAllNodesWithText(label, useUnmergedTree = true)[0].getUnclippedBoundsInRoot().left
        assertEquals("the indicator rests under $label", labelLeft.value, indicatorLeft().value, 1f)
    }

    private fun indicatorLeft() = compose.onNodeWithTag(INDICATOR, useUnmergedTree = true).getUnclippedBoundsInRoot().left

    private companion object {
        const val DRAG_FRAMES = 10
        const val DRAG_STEP = 0.06f
        const val SETTLE_FRAMES = 30
        const val SETTLED = 2_000L
        const val SETTLE_ROUNDS = 5
        const val FIRST_FRAMES = 60
        const val QUICK_MOVES = 6
        const val QUICK_STEP = 0.05f
        const val PAGE = "io.github.kauri_off.kiroku.list.Page"
        const val ROW = "io.github.kauri_off.kiroku.design.component.AnimeRow"

        val pageComposables =
            listOf(
                "io.github.kauri_off.kiroku.design.component.AnimeRow",
                "io.github.kauri_off.kiroku.list.Page",
                "io.github.kauri_off.kiroku.list.Rows",
            )
    }
}
