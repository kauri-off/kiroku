package io.github.kauri_off.kiroku.routes

import android.view.View
import androidx.activity.BackEventCompat
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.navigation3.runtime.NavKey
import io.github.kauri_off.kiroku.core.demo.Demo
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.fixtures.FixtureAnime
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.list.RemoteList
import io.github.kauri_off.kiroku.core.list.SentValues
import io.github.kauri_off.kiroku.core.list.StoredEntry
import io.github.kauri_off.kiroku.core.list.record
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.ListField
import io.github.kauri_off.kiroku.core.model.ListStatus
import io.github.kauri_off.kiroku.core.model.ListValues
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.repository.BrowseList
import io.github.kauri_off.kiroku.core.repository.ListWrite
import io.github.kauri_off.kiroku.core.repository.RecentTitles
import io.github.kauri_off.kiroku.core.repository.SessionRepository
import io.github.kauri_off.kiroku.design.component.LocalSnackbarUptime
import io.github.kauri_off.kiroku.design.composeRule
import io.github.kauri_off.kiroku.design.registered
import io.github.kauri_off.kiroku.design.theme.KirokuTheme
import io.github.kauri_off.kiroku.list.ListMode
import io.github.kauri_off.kiroku.profile.OtherProfileKey
import io.github.kauri_off.kiroku.profile.ProfileTags
import io.github.kauri_off.kiroku.search.BrowseKey
import io.github.kauri_off.kiroku.search.SearchFixtureStates
import io.github.kauri_off.kiroku.shell.AppRoute
import io.github.kauri_off.kiroku.shell.Destination
import io.github.kauri_off.kiroku.shell.OpenedPage
import io.github.kauri_off.kiroku.shell.ShellMessage
import io.github.kauri_off.kiroku.shell.ShellNavigator
import io.github.kauri_off.kiroku.shell.ShellViewModel
import io.github.kauri_off.kiroku.shell.rememberShellNavigator
import io.github.kauri_off.kiroku.title.TitleKey
import io.github.kauri_off.kiroku.title.TitleTags
import io.github.kauri_off.kiroku.titlesub.DetailsKey
import io.github.kauri_off.kiroku.titlesub.RecommendationsKey
import io.github.kauri_off.kiroku.wiring.AppGraph
import io.github.kauri_off.kiroku.wiring.DemoRecentTitles
import io.github.kauri_off.kiroku.wiring.TestGraph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowViewRootImpl

// The app's real entries over demo mode: what the owner does first on the device.
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w411dp-h891dp-xhdpi")
class AppRouteTest {
    private val compose = composeRule()

    @get:Rule
    val rule: TestRule = registered(compose) { scope.cancel() }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val graph = TestGraph(Demo(Fixtures.reference, scope))
    private val snackbars = SnackbarHostState()
    private lateinit var navigator: ShellNavigator

    private val kagerou = FixtureAnime.exactToWatch

    private fun app(graph: AppGraph = this.graph) {
        compose.setContent {
            KirokuTheme(dark = false, dynamicColor = false) {
                navigator = rememberShellNavigator()
                CompositionLocalProvider(LocalSnackbarUptime provides { compose.mainClock.currentTime }) {
                    AppRoute(graph, navigator, snackbars)
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `a stopped app resets its old routes when a new session replaces a retired one`() {
        val old = Session.SignedIn(SignInId("first"))
        val sessions = MutableStateFlow<Session>(old)
        val source =
            object : AppGraph by graph {
                override val session =
                    object : SessionRepository by graph.session {
                        override fun observeSession() = sessions
                    }

                override fun imagesRetired(session: Session) = session == old && sessions.value != old
            }
        app(source)
        compose.runOnUiThread { navigator.select(Destination.Profile) }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        sessions.value = Session.SignedIn(SignInId("second"))
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(5_000) { navigator.restarts == 1 }
        assertEquals(Destination.List, navigator.current)
    }

    private fun shows(text: String) = compose.onNodeWithText(text).assertExists()

    private fun showsSubstring(text: String) = compose.onNodeWithText(text, substring = true).assertExists()

    private fun hides(text: String) = assertTrue("$text is shown", displayed(text).isEmpty())

    // Every tab's page is composed, so a row of another tab exists off screen; these are the ones on it.
    private fun displayed(text: String) =
        compose.onAllNodesWithText(text).let { nodes ->
            nodes
                .fetchSemanticsNodes()
                .indices
                .filter { runCatching { nodes[it].assertIsDisplayed() }.isSuccess }
                .map { nodes[it] }
        }

    // A row of the title page's watch order can show a status too; these clicks are of the page's own controls.
    private fun click(text: String) = compose.onNode(hasText(text) and hasClickAction() and !hasTestTag(TitleTags.chainCard)).performClick()

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun values(anime: Anime): ListValues? =
        runBlocking {
            graph.list
                .observeEntry(anime.id)
                .first()
                ?.values
        }

    // The scrolling list of the screen on top; the one with [text] among its items.
    private fun scrollTo(text: String) =
        compose
            .onAllNodes(hasScrollAction() and hasScrollToNode())
            .filter(hasAnyDescendant(hasTestTag(TitleTags.list)) or hasAnyDescendant(hasText("Related")))[0]
            .performScrollToNode(hasText(text))

    private val titleProgress get() = hasText("Watched ", substring = true) and hasAnyAncestor(hasTestTag(TitleTags.list))

    private fun hasScrollToNode() = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)

    private fun openKagerou() {
        compose.onNodeWithText(kagerou.titles.romaji).performClick()
        compose.waitForIdle()
    }

    // What the system does to the app's window when the notification shade or Recents takes the focus.
    private fun windowFocus(focused: Boolean) {
        compose.runOnUiThread {
            val decor = compose.activity.window.decorView
            val root = View::class.java.getMethod("getViewRootImpl").invoke(decor)
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(focused)
        }
        compose.waitForIdle()
    }

    // The edit sheet's drag handle offers to dismiss it, as a swipe down does.
    private fun dismissSheet() {
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)).performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitForIdle()
    }

    private fun top(title: String) = displayed(title).single().getUnclippedBoundsInRoot().top

    private fun plusOnFirstRow() = compose.onAllNodesWithContentDescription("Plus one episode")[0].performClick()

    @Test
    fun `the list opens on Watching with the demo titles`() {
        app()
        shows("My list")
        shows(kagerou.titles.romaji)
        shows("Watched 12\u00A0of\u00A024")
    }

    @Test
    fun `a row opens its title page and Back returns to the list`() {
        app()
        openKagerou()
        compose.onNode(titleProgress).assertExists()
        hides("My list")
        back()
        shows("My list")
    }

    // Section 6.2: opened from a row, the page has the summary on its first frame, however late the store answers.
    @Test
    fun `a title page opened from a row shows its summary on its first frame, before the store answers`() {
        app()
        graph.readsHeld = true
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText(kagerou.titles.romaji).performClick()
        val page = {
            compose
                .onAllNodes(
                    titleProgress or hasContentDescription("Loading"),
                ).fetchSemanticsNodes()
                .isNotEmpty()
        }
        repeat(FRAMES) { if (!page()) compose.mainClock.advanceTimeByFrame() }
        compose.onAllNodesWithContentDescription("Loading").assertCountEquals(0)
        compose.onNode(titleProgress).assertExists()
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNode(titleProgress).assertExists()
        graph.readsHeld = false
    }

    @Test
    fun `Related and Details opened from a title page show what the page showed, before the store answers`() {
        app()
        openKagerou()
        scrollTo("See all")
        graph.readsHeld = true
        click("See all")
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("Loading").assertCountEquals(0)
        shows("Prequel")
        back()
        scrollTo("Details")
        click("Details")
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("Loading").assertCountEquals(0)
        showsSubstring("Studio Hanamizuki")
        graph.readsHeld = false
    }

    @Test
    fun `a quickly typed filter reaches the List keystroke by keystroke`() {
        app()
        shows(FixtureAnime.exactCaughtUp.titles.romaji)
        compose.onNodeWithContentDescription("Filter by title").performClick()
        compose.waitForIdle()
        val field = compose.onNode(hasSetTextAction())
        field.performClick()
        field.performKeyInput {
            pressKey(Key.K)
            pressKey(Key.A)
            pressKey(Key.G)
        }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and hasText("kag")).assertExists()
        shows(kagerou.titles.romaji)
        compose.onNodeWithText(FixtureAnime.exactCaughtUp.titles.romaji).assertDoesNotExist()
    }

    @Test
    fun `plus one writes, says so and Undo puts the count back`() {
        app()
        plusOnFirstRow()
        compose.waitForIdle()
        shows("Watched 13\u00A0of\u00A024")
        shows("Episode\u00A013 watched")
        assertEquals(13, values(kagerou)?.watchedEpisodes)
        click("Undo")
        compose.waitForIdle()
        shows("Watched 12\u00A0of\u00A024")
        assertEquals(12, values(kagerou)?.watchedEpisodes)
    }

    @Test
    fun `a sort or a direction chosen in the sort sheet reorders the list behind it, and the sheet stays until dismissed`() {
        app()
        val titles =
            Fixtures.reference.entries
                .filter { it.status == ListStatus.Watching }
                .map { it.anime.titles.romaji }
                .sortedWith(String.CASE_INSENSITIVE_ORDER)
        compose.onNodeWithContentDescription("Sort").performClick()
        compose.waitForIdle()
        click("Title")
        compose.waitForIdle()
        shows("Sort by")
        assertTrue(top(titles[0]) < top(titles[1]))
        click("Z to A")
        compose.waitForIdle()
        shows("Sort by")
        assertTrue(top(titles.last()) < top(titles[titles.lastIndex - 1]))
        dismissSheet()
        compose.onNodeWithText("Sort by").assertDoesNotExist()
    }

    @Test
    fun `a quickly typed count reaches the edit sheet keystroke by keystroke, and Save writes it`() {
        app()
        compose.onNodeWithText(kagerou.titles.romaji).performTouchInput { longClick() }
        compose.waitForIdle()
        shows("Save")
        val field = compose.onNode(hasSetTextAction() and hasContentDescription("Episodes watched"))
        field.performClick()
        field.performTextClearance()
        field.performKeyInput {
            pressKey(Key.Two)
            pressKey(Key.Four)
        }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and hasText("24")).assertExists()
        back()
        click("Save")
        compose.waitForIdle()
        assertEquals(24, values(kagerou)?.watchedEpisodes)
        assertEquals(ListStatus.Completed, values(kagerou)?.status)
        hides(kagerou.titles.romaji)
    }

    @Test
    fun `the title status editor saves episodes and score and refreshes the summary`() {
        app()
        openKagerou()
        click("Watching")
        shows("Save")
        compose.onNode(hasSetTextAction() and hasContentDescription("Episodes watched")).assertExists()
        compose.onNodeWithContentDescription("Plus one episode").performClick()
        compose.onNodeWithContentDescription("Score").performSemanticsAction(SemanticsActions.SetProgress) { it(9f) }
        click("Save")
        compose.waitForIdle()
        compose.onNode(titleProgress and hasText("Watched 13\u00A0of\u00A024\u00A0· Your score:\u00A09")).assertIsDisplayed()
        assertEquals(13, values(kagerou)?.watchedEpisodes)
        assertEquals(9, values(kagerou)?.score)
        assertEquals(ListStatus.Watching, values(kagerou)?.status)
        hides("Save")
    }

    @Test
    fun `adding a title says Added to Planned, and Change opens its edit sheet`() {
        app()
        compose.runOnUiThread { navigator.open(TitleKey(FixtureAnime.notOnListAiring.id.value)) }
        compose.waitForIdle()
        click("Add to list")
        compose.waitForIdle()
        shows("Added to Planned")
        click("Change")
        compose.waitForIdle()
        shows("Save")
        assertEquals(ListStatus.Planned, values(FixtureAnime.notOnListAiring)?.status)
    }

    @Test
    fun `the add confirmation expires on time across repeated tab switches`() {
        app()
        val added = FixtureAnime.notOnListAiring
        compose.runOnUiThread { navigator.open(TitleKey(added.id.value)) }
        compose.waitForIdle()
        click("Add to list")
        compose.waitForIdle()
        val posted = compose.runOnIdle { snackbars.currentSnackbarData }
        assertNotNull(posted)
        assertEquals(ListStatus.Planned, values(added)?.status)

        compose.mainClock.advanceTimeBy(2_000)
        back()
        for (destination in listOf("Search", "Profile", "List")) {
            compose.mainClock.advanceTimeBy(1_500)
            click(destination)
            compose.onNodeWithText("Added to Planned").assertIsDisplayed()
            compose.onNodeWithText("Change").assertIsDisplayed()
            compose.runOnIdle { assertSame(posted, snackbars.currentSnackbarData) }
        }

        compose.mainClock.advanceTimeBy(4_000)
        compose.runOnIdle { assertNull(snackbars.currentSnackbarData) }
        click("Search")
        compose.onNodeWithText("Added to Planned").assertDoesNotExist()
        compose.onNodeWithText("Change").assertDoesNotExist()
    }

    @Test
    fun `the title page asks the scores of nobody, and its row opens them, asked then and gone back from`() {
        app()
        openKagerou()
        scrollTo("Details")
        compose.waitForIdle()
        assertEquals(emptyList<AnimeId>(), graph.demo.scoreSource.requests)

        click("MAL scores")
        compose.waitForIdle()
        showsSubstring("\u00A0votes")
        assertEquals(listOf(kagerou.id), graph.demo.scoreSource.requests)
        back()
        shows("Details")
    }

    @Test
    fun `See all opens every related title, which opens its own page, and Details opens the details`() {
        app()
        openKagerou()
        scrollTo("See all")
        click("See all")
        compose.waitForIdle()
        shows("Related")
        shows("Prequel")
        compose.onNodeWithText(FixtureAnime.prequel.titles.romaji).performClick()
        compose.waitForIdle()
        compose.onNode(titleProgress).assertExists()
        back()
        back()
        scrollTo("Details")
        click("Details")
        compose.waitForIdle()
        shows("Details")
        showsSubstring("Studio Hanamizuki")
        back()
        back()
        shows("My list")
    }

    @Test
    fun `Recommendations opens for the current title and a result returns to its list`() {
        app()
        openKagerou()
        val recommended = FixtureAnime.notOnListAiring
        val before = graph.requested
        scrollTo("Recommendations")
        click("Recommendations")
        compose.waitForIdle()
        shows("Recommendations")
        shows(FixtureAnime.exactCaughtUp.titles.romaji)
        val opened = navigator.stack.last() as RecommendationsKey
        assertEquals(kagerou.id.value, opened.id)
        assertEquals(Fixtures.reference.details.getValue(kagerou.id), opened.opened?.page?.details)
        assertEquals(before, graph.requested)

        compose.onNodeWithText(recommended.titles.romaji).performClick()
        compose.waitForIdle()
        val selected = navigator.stack.last() as TitleKey
        assertEquals(recommended.id.value, selected.id)
        assertEquals(recommended, selected.opened?.anime)
        assertEquals(1, graph.requested.drop(before.size).count { it == recommended.id })

        back()
        shows("Recommendations")
        shows(recommended.titles.romaji)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        assertEquals(TitleKey(kagerou.id.value), navigator.stack.last())
        shows("Recommendations")
        back()
        shows("My list")
    }

    @Test
    fun `Search shows the fixture titles' search`() {
        app()
        click("Search")
        shows("Recent searches")
        back()
        shows("My list")
    }

    @Test
    fun `Profile opens another user by name, and their list`() {
        app()
        click("Profile")
        shows("kiroku_demo")
        compose.onNodeWithTag(ProfileTags.page).performScrollToNode(hasText("Open another profile"))
        compose.onNodeWithText("Open another profile").performClick()
        compose.onNodeWithTag(ProfileTags.nameField).performTextInput("sample_viewer")
        click("Open")
        shows("sample_viewer")
        compose.onNodeWithText("View list").performClick()
        shows("sample_viewer's list")
        shows(FixtureAnime.longTitle.titles.romaji)
        back()
        back()
        shows("kiroku_demo")
        back()
        shows("My list")
    }

    private fun openProfile(name: String) {
        compose.onNodeWithTag(ProfileTags.page).performScrollToNode(hasText("Open another profile"))
        compose.onNodeWithText("Open another profile").performClick()
        compose.onNodeWithTag(ProfileTags.nameField).performTextInput(name)
        click("Open")
    }

    private fun stacks() = Destination.entries.map { navigator.stackOf(it).toList() }

    // Where a start without a session leaves the app: the List shown, alone on its stack, and every other stack at its root.
    private fun atStart() {
        assertEquals(Destination.List, navigator.current)
        assertEquals(Destination.entries.map { listOf(it.root) }, stacks())
        shows("Sign in with MyAnimeList to see your list here")
    }

    // Which profiles were opened is the signed-in user's: the next user to sign in does not see them.
    @Test
    fun `a sign-out forgets the names opened earlier`() {
        app()
        click("Profile")
        openProfile("sample_viewer")
        shows("Completed")
        back()
        compose.onNodeWithTag(ProfileTags.page).performScrollToNode(hasText("Open another profile"))
        compose.onNodeWithText("Open another profile").performClick()
        shows("Recent")
        click("Cancel")
        runBlocking { graph.session.signOut() }
        compose.waitForIdle()
        click("Profile")
        click("Open another profile")
        compose.onNodeWithText("Recent").assertDoesNotExist()
    }

    // Signing out closes every screen, another user's profile included, and keeps no screen's state.
    @Test
    fun `a sign-out closes every screen and leaves the app where a start without a session does`() {
        app()
        click("Profile")
        openProfile("sample_viewer")
        compose.onNodeWithText("View list").performClick()
        shows("sample_viewer's list")
        click("Search")
        val searched = SearchFixtureStates.recent[3]
        compose.onNodeWithText(searched).performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction() and hasText(searched)).assertExists()
        compose.runOnUiThread {
            navigator.open(BrowseKey(BrowseList.ThisSeason))
            navigator.select(Destination.List)
        }
        compose.waitForIdle()
        openKagerou()
        stepEpisodesInTitleEditor(12)
        shows("Moved to Completed")
        runBlocking { graph.session.signOut() }
        compose.waitForIdle()
        atStart()
        hides("Moved to Completed")
        hides("sample_viewer's list")
        click("Search")
        shows("Recent searches")
        compose.onNode(hasSetTextAction() and hasText(searched)).assertDoesNotExist()
        click("Profile")
        shows("Sign in with MyAnimeList to see your profile here")
    }

    // A start without a session is not a sign-out: a title a link opened stays.
    @Test
    fun `a start signed out keeps the page it opened on`() {
        runBlocking { graph.session.signOut() }
        val page = TitleKey(kagerou.id.value)
        compose.setContent {
            KirokuTheme(dark = false, dynamicColor = false) {
                navigator = rememberShellNavigator(OpenedPage(Destination.List, page))
                AppRoute(graph, navigator, snackbars)
            }
        }
        compose.waitForIdle()
        assertEquals(listOf(Destination.List.root, page), navigator.stackOf(Destination.List))
        assertTrue(displayed(kagerou.titles.romaji).isNotEmpty())
        click("Add to list")
        compose.waitForIdle()
        shows("Demo data has no MyAnimeList account to sign in to")
        assertEquals(0, graph.demo.server.requests.size)
    }

    // S6: a session that ends is not a sign-out; a sign-out from the expired session is one.
    @Test
    fun `an expired session keeps every screen open with the banner, and signing out of it closes them`() {
        app()
        openKagerou()
        compose.runOnUiThread { navigator.select(Destination.Profile) }
        compose.waitForIdle()
        openProfile("sample_viewer")
        shows("sample_viewer")
        val open = stacks()
        graph.demo.server.sessionExpired.value = true
        compose.waitForIdle()
        shows("Session expired")
        shows("sample_viewer")
        assertEquals(Destination.Profile, navigator.current)
        assertEquals(open, stacks())
        runBlocking { graph.session.signOut() }
        compose.waitForIdle()
        atStart()
    }

    // A sign-out made in another window, as the debug menu's, is found when the app comes back.
    @Test
    fun `a sign-out made while the app is stopped leaves it at its start when it returns`() {
        app()
        click("Profile")
        openProfile("sample_viewer")
        shows("sample_viewer")
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        runBlocking { graph.session.signOut() }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        atStart()
    }

    // The own name, typed in any letter case or opened as another user's page, is the own Profile at its root.
    @Test
    fun `opening the own name shows the own profile`() {
        app()
        click("Profile")
        compose.onNodeWithTag(ProfileTags.page).performScrollToNode(hasText("Open another profile"))
        compose.onNodeWithText("Open another profile").performClick()
        compose.onNodeWithTag(ProfileTags.nameField).performTextInput("KIROKU_DEMO")
        click("Open")
        assertEquals(listOf<NavKey>(Destination.Profile.root), navigator.stackOf(Destination.Profile))
        compose.runOnUiThread { navigator.open(OtherProfileKey("Kiroku_Demo")) }
        compose.waitForIdle()
        assertEquals(listOf<NavKey>(Destination.Profile.root), navigator.stackOf(Destination.Profile))
        shows("kiroku_demo")
        back()
        shows("My list")
    }

    // S6 on the real screens: the List, Search, Profile, the title page and its sub-screens.
    @Test
    fun `every screen shows the session banner while the session is expired, and Sign in says demo data cannot sign in`() {
        graph.demo.server.sessionExpired.value = true
        app()
        shows("Session expired")
        openKagerou()
        shows("Session expired")
        scrollTo("Details")
        click("Details")
        compose.waitForIdle()
        shows("Session expired")
        back()
        scrollTo("See all")
        click("See all")
        compose.waitForIdle()
        shows("Session expired")
        click("Sign in")
        compose.waitForIdle()
        shows("Demo data has no MyAnimeList account to sign in to")
        back()
        back()
        back()
        listOf("Search", "Profile").forEach {
            click(it)
            shows("Session expired")
        }
    }

    @Test
    fun `no screen shows the banner while signed in`() {
        app()
        hides("Session expired")
        openKagerou()
        hides("Session expired")
        listOf("Search", "Profile").forEach {
            click(it)
            hides("Session expired")
        }
    }

    // W2 on the shell's host: the message outlives the screen that made the edit.
    @Test
    fun `a failed write says Could not save, and Retry writes the values shown before the failure`() {
        app()
        graph.demo.server.failingWrites.value = true
        plusOnFirstRow()
        compose.waitForIdle()
        openKagerou()
        shows("Could not save")
        assertEquals(12, values(kagerou)?.watchedEpisodes)
        graph.demo.server.failingWrites.value = false
        click("Retry")
        compose.waitForIdle()
        assertEquals(13, values(kagerou)?.watchedEpisodes)
    }

    // Section 6.2: Home, or a window over the app, stops the activity; the failed save's Retry is still there on return.
    @Test
    fun `a failed save's Retry survives the app being stopped longer than the message shows, and Retry writes`() {
        app()
        graph.demo.server.failingWrites.value = true
        plusOnFirstRow()
        compose.waitForIdle()
        shows("Could not save")
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.mainClock.advanceTimeBy(AWAY_MILLIS)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        shows("Could not save")
        graph.demo.server.failingWrites.value = false
        click("Retry")
        compose.waitForIdle()
        assertEquals(13, values(kagerou)?.watchedEpisodes)
    }

    // Section 7.2: a pulled notification shade or a Recents tile takes the window's focus, and the Retry waits.
    @Test
    fun `a failed save's Retry waits while the window has no focus, and Retry writes`() {
        app()
        graph.demo.server.failingWrites.value = true
        plusOnFirstRow()
        compose.waitForIdle()
        shows("Could not save")
        compose.mainClock.advanceTimeBy(5_000)
        windowFocus(false)
        compose.mainClock.advanceTimeBy(AWAY_MILLIS)
        windowFocus(true)
        compose.mainClock.advanceTimeBy(8_000)
        shows("Could not save")
        graph.demo.server.failingWrites.value = false
        click("Retry")
        compose.waitForIdle()
        assertEquals(13, values(kagerou)?.watchedEpisodes)
    }

    // Section 7.2: an ordinary message runs on whether it can be seen or not.
    @Test
    fun `the plus one message runs out while the window has no focus`() {
        app()
        plusOnFirstRow()
        compose.waitForIdle()
        shows("Episode\u00A013 watched")
        windowFocus(false)
        compose.mainClock.advanceTimeBy(AWAY_MILLIS)
        windowFocus(true)
        hides("Episode\u00A013 watched")
    }

    @Test
    fun `a failed save's Retry waits under an edit sheet opened over it, and Retry writes`() {
        app()
        graph.demo.server.failingWrites.value = true
        plusOnFirstRow()
        compose.waitForIdle()
        openKagerou()
        shows("Could not save")
        click("Watching")
        shows("Save")
        compose.mainClock.advanceTimeBy(AWAY_MILLIS)
        dismissSheet()
        hides("Save")
        shows("Could not save")
        graph.demo.server.failingWrites.value = false
        click("Retry")
        compose.waitForIdle()
        assertEquals(13, values(kagerou)?.watchedEpisodes)
    }

    @Test
    fun `a completion's Undo waits under an edit sheet opened over it and restores the last saved progress`() {
        app()
        openKagerou()
        stepEpisodesInTitleEditor(12)
        shows("Moved to Completed")
        click("Completed")
        shows("Save")
        compose.mainClock.advanceTimeBy(AWAY_MILLIS)
        dismissSheet()
        hides("Save")
        shows("Moved to Completed")
        click("Undo")
        compose.waitForIdle()
        assertEquals(12, values(kagerou)?.watchedEpisodes)
        assertEquals(ListStatus.Watching, values(kagerou)?.status)
    }

    @Test
    fun `Undo in the title editor keeps the notification's concurrent completion`() {
        app()
        val anime = FixtureAnime.oneShortOfTotal
        compose.runOnUiThread { navigator.open(TitleKey(anime.id.value)) }
        compose.waitForIdle()
        val confirm = pendingMark(anime, 12)
        stepEpisodesInTitleEditor()
        shows("Moved to Completed")
        click("Undo")
        compose.waitForIdle()
        assertEquals(11, values(anime)?.watchedEpisodes)
        compose.runOnUiThread { confirm.complete(Unit) }
        compose.waitForIdle()
        compose.waitUntil(5_000) { !graph.demo.store.unconfirmed.value }
        val completed = checkNotNull(values(anime))
        assertEquals(ListStatus.Completed, completed.status)
        assertEquals(12, completed.watchedEpisodes)
        assertNotNull(completed.finishDate)
        val requests = graph.demo.server.requests
        assertEquals(listOf(12), requests.map { it.values?.watchedEpisodes })
        hides("Undo")
    }

    @Test
    fun `a plus one that completes after a notification updates the snackbar and Undo keeps the marked episode`() {
        app()
        val server = graph.demo.server
        val before = checkNotNull(values(kagerou)).copy(watchedEpisodes = 22)
        server.editOnWebsite(kagerou, before)
        val confirm = pendingMark(kagerou, 23)
        plusOnFirstRow()
        shows("Episode\u00A013 watched")
        compose.runOnUiThread { confirm.complete(Unit) }
        compose.waitForIdle()
        shows("Moved to Completed")
        hides("Episode\u00A013 watched")
        click("Undo")
        compose.waitForIdle()
        assertEquals(before.copy(watchedEpisodes = 23), values(kagerou))
        assertEquals(listOf(23, 24, 23), server.requests.map { it.values?.watchedEpisodes })
        hides("Undo")
    }

    @Test
    fun `Undo after two quick taps keeps the notification's episode when the last tap was capped`() {
        app()
        val server = graph.demo.server
        val before = checkNotNull(values(kagerou)).copy(watchedEpisodes = 22)
        server.editOnWebsite(kagerou, before)
        compose.runOnIdle { scope.launch { graph.list.sync() } }
        compose.waitForIdle()
        assertEquals(before, values(kagerou))
        val confirm = pendingMark(kagerou, 23)
        plusOnFirstRow()
        plusOnFirstRow()
        shows("Moved to Completed")
        compose.runOnUiThread { confirm.complete(Unit) }
        compose.waitForIdle()
        shows("Moved to Completed")
        click("Undo")
        compose.waitForIdle()
        assertEquals(before.copy(watchedEpisodes = 23), values(kagerou))
        assertEquals(listOf(23, 24, 25, 23), server.requests.map { it.values?.watchedEpisodes })
        hides("Undo")
    }

    private fun interceptWrites(
        beforeFetch: suspend () -> Unit = {},
        answer: suspend (Anime, SentValues?) -> Outcome<ListEntry?>,
    ) {
        val server = graph.demo.server
        server.reachedThrough =
            object : RemoteList by server {
                override suspend fun fetch(expectedOwner: SignInId?): Outcome<List<ListEntry>> {
                    beforeFetch()
                    return Outcome.Success(server.entries())
                }

                override suspend fun fetchEntry(
                    id: AnimeId,
                    expectedOwner: SignInId?,
                ) = Outcome.Success(server.entry(id))

                override suspend fun put(
                    anime: Anime,
                    values: SentValues?,
                    expectedOwner: SignInId?,
                ) = answer(anime, values)
            }
    }

    private fun pendingMark(
        title: Anime,
        episode: Int,
    ): CompletableDeferred<Unit> {
        val server = graph.demo.server
        val confirm = CompletableDeferred<Unit>()
        interceptWrites { anime, values ->
            confirm.await()
            val total = anime.malEpisodes
            val count = values?.watchedEpisodes
            val capped =
                if (total != null && count != null && count > total) {
                    SentValues(values.values.copy(watchedEpisodes = total), values.fields)
                } else {
                    values
                }
            server.applied(anime.id, capped)
        }
        compose.runOnIdle { scope.launch { graph.list.send(ListWrite.MarkWatched(title, episode)) } }
        compose.waitForIdle()
        assertEquals(1, server.writing.value)
        return confirm
    }

    @Test
    fun `Undo restores progress after MAL caps a completing episode edit`() {
        val confirm = openCappedCompletion()
        compose.runOnUiThread { confirm.complete(Unit) }
        awaitConfirmedProgress(24)
        click("Undo")
        assertCompletionUndone()
    }

    @Test
    fun `Undo before a capped completion is confirmed still restores progress`() {
        val confirm = openCappedCompletion()
        click("Undo")
        compose.onNode(titleProgress and hasText("Watched 23", substring = true)).assertExists()
        compose.runOnUiThread { confirm.complete(Unit) }
        assertCompletionUndone()
    }

    @Test
    fun `Undo keeps an independent count equal to the cap saved while confirmation is pending`() {
        val confirm = openCappedCompletion()
        editIndependently(ListField.WatchedEpisodes) { copy(watchedEpisodes = 24) }
        compose.onNode(titleProgress and hasText("Watched 24", substring = true)).assertExists()
        compose.runOnUiThread { confirm.complete(Unit) }
        awaitConfirmedProgress(24)
        click("Undo")
        compose.waitForIdle()
        assertEquals(24, values(kagerou)?.watchedEpisodes)
    }

    @Test
    fun `Undo of a capped completion restores progress and keeps a queued score edit`() {
        val confirm = openCappedCompletion()
        editIndependently(ListField.Score) { copy(score = 9) }
        compose.runOnUiThread { confirm.complete(Unit) }
        awaitConfirmedProgress(24)
        click("Undo")
        assertCompletionUndone()
        assertEquals(9, values(kagerou)?.score)
    }

    @Test
    fun `Undo after a capped completion keeps a later status`() {
        val confirm = openCappedCompletion()
        compose.runOnUiThread { confirm.complete(Unit) }
        awaitConfirmedProgress(24)
        editIndependently(ListField.Status) { copy(status = ListStatus.OnHold) }
        awaitConfirmedProgress(24)
        click("Undo")
        compose.waitForIdle()
        assertEquals(ListStatus.OnHold, values(kagerou)?.status)
        assertEquals(24, values(kagerou)?.watchedEpisodes)
    }

    @Test
    fun `Undo keeps progress independently changed away from the cap and back after confirmation`() {
        val confirm = openCappedCompletion()
        compose.runOnUiThread { confirm.complete(Unit) }
        awaitConfirmedProgress(24)
        editIndependently(ListField.WatchedEpisodes) { copy(watchedEpisodes = 22) }
        awaitConfirmedProgress(22)
        editIndependently(ListField.WatchedEpisodes) { copy(watchedEpisodes = 24) }
        awaitConfirmedProgress(24)
        click("Undo")
        assertCompletionUndone(watched = 24)
    }

    @Test
    fun `Undo keeps progress changed away and back while the cap is in flight`() {
        val confirm = openCappedCompletion()
        editIndependently(ListField.WatchedEpisodes) { copy(watchedEpisodes = 22) }
        editIndependently(ListField.WatchedEpisodes) { copy(watchedEpisodes = 25) }
        click("Undo")
        compose.onNode(titleProgress and hasText("Watched 25", substring = true)).assertExists()
        compose.runOnUiThread { confirm.complete(Unit) }
        assertCompletionUndone(watched = 24)
    }

    @Test
    fun `Undo keeps progress changed away from the cap and back by sync`() {
        val confirm = openCappedCompletion()
        compose.runOnUiThread { confirm.complete(Unit) }
        awaitConfirmedProgress(24)
        val completed = checkNotNull(values(kagerou))
        for (watched in listOf(22, 24)) {
            graph.demo.server.editOnWebsite(kagerou, completed.copy(watchedEpisodes = watched))
            compose.runOnIdle { scope.launch { graph.list.sync() } }
            awaitConfirmedProgress(watched)
        }
        click("Undo")
        assertCompletionUndone(watched = 24)
    }

    @Test
    fun `Undo keeps the cap count when an independent send rebases over changed remote progress`() {
        val confirm = openCappedCompletion()
        compose.runOnUiThread { confirm.complete(Unit) }
        awaitConfirmedProgress(24)
        val completed = checkNotNull(values(kagerou))
        graph.demo.server.editOnWebsite(kagerou, completed.copy(watchedEpisodes = 22))
        val sent = CompletableDeferred<Outcome<Unit>>()
        compose.runOnIdle {
            scope.launch { sent.complete(graph.list.send(ListWrite.Save(kagerou, completed, setOf(ListField.WatchedEpisodes)))) }
        }
        compose.waitForIdle()
        assertTrue(sent.isCompleted)
        assertEquals(Outcome.Success(Unit), runBlocking { sent.await() })
        awaitConfirmedProgress(24)
        click("Undo")
        assertCompletionUndone(watched = 24)
    }

    @Test
    fun `Undo restores progress when a later progress save is rejected`() {
        val confirm = openCappedCompletion(reject = { it.watchedEpisodes == 22 })
        compose.runOnUiThread { confirm.complete(Unit) }
        awaitConfirmedProgress(24)
        editIndependently(ListField.WatchedEpisodes) { copy(watchedEpisodes = 22) }
        awaitConfirmedProgress(24)
        val server = graph.demo.server
        val rejected = server.requests.last()
        assertEquals(22, rejected.values?.watchedEpisodes)
        click("Undo")
        assertCompletionUndone()
    }

    @Test
    fun `Undo restores progress when a save queued before the cap is confirmed is rejected`() {
        val confirm = openCappedCompletion(reject = { it.watchedEpisodes == 22 })
        editIndependently(ListField.WatchedEpisodes) { copy(watchedEpisodes = 22) }
        compose.onNode(titleProgress and hasText("Watched 22", substring = true)).assertExists()
        compose.runOnUiThread { confirm.complete(Unit) }
        awaitConfirmedProgress(24)
        click("Undo")
        assertCompletionUndone()
    }

    @Test
    fun `Undo restores progress when a queued progress save is discarded after a rejected write`() {
        val rejectScore = CompletableDeferred<Unit>()
        val confirm =
            openCappedCompletion(reject = {
                if (ListField.Score in it.fields) {
                    rejectScore.await()
                    true
                } else {
                    false
                }
            })
        compose.runOnUiThread { confirm.complete(Unit) }
        awaitConfirmedProgress(24)
        editIndependently(ListField.Score) { copy(score = 9) }
        editIndependently(ListField.WatchedEpisodes) { copy(watchedEpisodes = 22) }
        compose.onNode(titleProgress and hasText("Watched 22", substring = true)).assertExists()
        compose.runOnUiThread { rejectScore.complete(Unit) }
        awaitConfirmedProgress(24)
        val server = graph.demo.server
        assertTrue(server.requests.none { it.values?.watchedEpisodes == 22 })
        click("Undo")
        assertCompletionUndone()
    }

    @Test
    fun `Undo restores progress before reconciliation of an ambiguous score write that discarded queued progress`() =
        undoBeforeReconciliation(progressSent = false)

    @Test
    fun `Undo keeps possibly applied progress until reconciliation confirms what was written`() =
        undoBeforeReconciliation(progressSent = true)

    @Test
    fun `Undo keeps possibly applied progress from a direct write before reconciliation`() =
        undoBeforeReconciliation(progressSent = true, direct = true)

    @Test
    fun `Undo restores progress when verification finds the capped completion unchanged`() =
        undoBeforeReconciliation(progressSent = true, applied = false)

    private fun undoBeforeReconciliation(
        progressSent: Boolean,
        applied: Boolean = progressSent,
        direct: Boolean = false,
    ) {
        val server = graph.demo.server
        val fail = CompletableDeferred<Unit>()
        val failed = CompletableDeferred<Unit>()
        val reconciling = CompletableDeferred<Unit>()
        val reconcile = CompletableDeferred<Unit>()
        val confirm =
            openCappedCompletion(
                ambiguousFailure = { values ->
                    val target = if (progressSent) values.watchedEpisodes == 22 else ListField.Score in values.fields
                    if (target) {
                        fail.await()
                        if (applied) server.applied(kagerou.id, values)
                        failed.complete(Unit)
                    }
                    target
                },
                beforeFetch = {
                    if (failed.isCompleted) {
                        reconciling.complete(Unit)
                        reconcile.await()
                    }
                },
            )
        compose.runOnUiThread { confirm.complete(Unit) }
        awaitConfirmedProgress(24)
        if (direct) {
            val current = checkNotNull(values(kagerou))
            val write = ListWrite.Save(kagerou, current.copy(watchedEpisodes = 22), setOf(ListField.WatchedEpisodes))
            compose.runOnIdle { scope.launch { graph.list.send(write) } }
            compose.waitForIdle()
            assertEquals(1, server.writing.value)
        } else {
            if (!progressSent) editIndependently(ListField.Score) { copy(score = 9) }
            editIndependently(ListField.WatchedEpisodes) { copy(watchedEpisodes = 22) }
            compose.onNode(titleProgress and hasText("Watched 22", substring = true)).assertExists()
        }
        compose.runOnUiThread { fail.complete(Unit) }
        compose.waitForIdle()
        compose.waitUntil(5_000) { reconciling.isCompleted && !graph.demo.store.unconfirmed.value }
        assertEquals(24, values(kagerou)?.watchedEpisodes)
        val failedWrite = server.requests.last()
        assertEquals(setOf(if (progressSent) ListField.WatchedEpisodes else ListField.Score), failedWrite.values?.fields)
        click("Undo")
        assertCompletionUndone(watched = if (applied) 22 else 23)
        val undo = server.requests.last()
        assertEquals(if (applied) null else 23, undo.values?.watchedEpisodes)
        compose.runOnUiThread { reconcile.complete(Unit) }
        compose.waitForIdle()
    }

    @Test
    fun `a queued Undo stays available when MAL caps a completing edit`() {
        val other = FixtureAnime.oneShortOfTotal
        val confirm =
            openCappedCompletion {
                compose.runOnUiThread { navigator.open(TitleKey(other.id.value)) }
                compose.waitForIdle()
                stepEpisodesInTitleEditor()
                back()
            }
        compose.runOnUiThread { confirm.complete(Unit) }
        awaitConfirmedProgress(24)
        click("Undo")
        compose.waitForIdle()
        assertEquals(ListStatus.Watching, values(other)?.status)
        click("Undo")
        assertCompletionUndone()
    }

    private fun assertCompletionUndone(watched: Int = 23) {
        awaitConfirmedProgress(watched)
        val restored = checkNotNull(values(kagerou))
        assertEquals(ListStatus.Watching, restored.status)
        assertNull(restored.finishDate)
    }

    private fun openCappedCompletion(
        reject: suspend (SentValues) -> Boolean = { false },
        ambiguousFailure: suspend (SentValues) -> Boolean = { false },
        beforeFetch: suspend () -> Unit = {},
        beforeOpening: () -> Unit = {},
    ): CompletableDeferred<Unit> {
        val server = graph.demo.server
        val entry = checkNotNull(Fixtures.reference.entryFor(kagerou.id))
        val watching = entry.copy(values = entry.values.copy(watchedEpisodes = 23, finishDate = null))
        runBlocking { graph.demo.store.write(mapOf(kagerou.id to StoredEntry.settled(watching.record))) }
        server.editOnWebsite(kagerou, watching.values)
        val confirm = CompletableDeferred<Unit>()
        interceptWrites(beforeFetch) { anime, values ->
            when {
                values != null && values.watchedEpisodes == 25 -> {
                    confirm.await()
                    val capped = values.over(server.entry(anime.id)?.values).copy(watchedEpisodes = 24)
                    server.applied(anime.id, SentValues(capped, values.fields))
                }
                values != null && reject(values) -> Outcome.Failure(DataError.InvalidRequest)
                values != null && ambiguousFailure(values) -> Outcome.Failure(DataError.ServerError)
                else -> server.applied(anime.id, values)
            }
        }
        app()
        beforeOpening()
        compose.runOnUiThread { navigator.open(TitleKey(kagerou.id.value)) }
        compose.waitForIdle()
        stepEpisodesInTitleEditor(2)
        compose.onNode(titleProgress and hasText("Watched 25", substring = true)).assertExists()
        shows("Moved to Completed")
        val request = server.requests.single { it.id == kagerou.id }
        val saved = server.entry(kagerou.id)?.values
        assertEquals(25, request.values?.watchedEpisodes)
        assertEquals(23, saved?.watchedEpisodes)
        assertNotNull(values(kagerou)?.finishDate)
        return confirm
    }

    private fun awaitConfirmedProgress(watched: Int) {
        compose.waitForIdle()
        compose.waitUntil(5_000) { !graph.demo.store.unconfirmed.value }
        val server = graph.demo.server
        val saved = server.entry(kagerou.id)?.values
        assertEquals(watched, saved?.watchedEpisodes)
        assertEquals(saved, values(kagerou))
        compose.onNode(titleProgress and hasText("Watched $watched", substring = true)).assertExists()
    }

    private fun editIndependently(
        field: ListField,
        edit: ListValues.() -> ListValues,
    ) {
        val current = checkNotNull(values(kagerou))
        compose.runOnIdle { scope.launch { graph.list.write(ListWrite.Save(kagerou, current.edit(), setOf(field))) } }
        compose.waitForIdle()
    }

    // Section 7.2 offline: the failure is said by a message on the first screen and stays where the details would be.
    @Test
    fun `a title page whose details could not load says why and loads them once the connection is back`() {
        app()
        graph.demo.server.offline.value = true
        openKagerou()
        compose.onNode(titleProgress).assertExists()
        compose.onAllNodesWithText("No connection").assertCountEquals(2)
        compose.mainClock.advanceTimeBy(AWAY_MILLIS)
        compose.onAllNodesWithText("No connection").assertCountEquals(1)
        graph.demo.server.offline.value = false
        compose.waitForIdle()
        hides("No connection")
        scrollTo("Details")
        shows("Details")
    }

    @Test
    fun `the same title opened twice in one stack keeps two separate states`() {
        app()
        openKagerou()
        scrollTo("More")
        click("More")
        shows("Less")
        compose.runOnUiThread { navigator.open(TitleKey(kagerou.id.value)) }
        compose.waitForIdle()
        scrollTo("More")
        hides("Less")
        back()
        scrollTo("Less")
        shows("Less")
    }

    @Test
    fun `the page keeps the snackbar under a back gesture, and through Back's transition one screen shows it`() {
        app()
        openKagerou()
        scope.launch { snackbars.showSnackbar("Message", duration = SnackbarDuration.Indefinite) }
        compose.waitForIdle()
        val messages = { compose.onAllNodes(hasText("Message")).fetchSemanticsNodes().size }
        val dispatcher = compose.activity.onBackPressedDispatcher
        compose.runOnUiThread {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.5f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        assertEquals("the List is drawn under the gesture", 0, compose.onAllNodes(hasText("My list")).fetchSemanticsNodes().size)
        assertEquals(1, messages())
        compose.runOnUiThread { dispatcher.dispatchOnBackCancelled() }
        compose.waitForIdle()
        assertEquals(1, messages())
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { dispatcher.onBackPressed() }
        repeat(MID_TRANSITION_FRAMES) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        shows("My list")
        assertEquals(1, messages())
        compose.mainClock.autoAdvance = true
    }

    private fun stepEpisodesInTitleEditor(steps: Int = 1) {
        click("Watching")
        compose.waitForIdle()
        repeat(steps) { compose.onNodeWithContentDescription("Plus one episode").performClick() }
        click("Save")
        compose.waitForIdle()
    }

    // ARCHITECTURE 6.2: the message outlives the List, and its Undo works from the title page.
    @Test
    fun `the plus one message stays when the title opens or the tab changes, and Undo works from there`() {
        app()
        plusOnFirstRow()
        compose.waitForIdle()
        shows("Episode\u00A013 watched")
        openKagerou()
        compose.onNode(titleProgress).assertExists()
        shows("Episode\u00A013 watched")
        click("Search")
        compose.waitForIdle()
        shows("Episode\u00A013 watched")
        click("Undo")
        compose.waitForIdle()
        assertEquals(12, values(kagerou)?.watchedEpisodes)
    }

    // W3: Undo takes back its own episode only, preserving progress saved from the title editor.
    @Test
    fun `the plus one Undo tapped after a title editor save takes back one episode`() {
        app()
        plusOnFirstRow()
        compose.waitForIdle()
        openKagerou()
        stepEpisodesInTitleEditor(2)
        assertEquals(15, values(kagerou)?.watchedEpisodes)
        click("Undo")
        compose.waitForIdle()
        assertEquals(14, values(kagerou)?.watchedEpisodes)
    }

    @Test
    fun `Moved to Completed stays on Back and after a sub-screen, and Undo works from the List`() {
        app()
        openKagerou()
        stepEpisodesInTitleEditor(12)
        shows("Moved to Completed")
        scrollTo("Details")
        click("Details")
        compose.waitForIdle()
        shows("Moved to Completed")
        back()
        shows("Moved to Completed")
        back()
        shows("My list")
        shows("Moved to Completed")
        click("Undo")
        compose.waitForIdle()
        assertEquals(12, values(kagerou)?.watchedEpisodes)
        assertEquals(ListStatus.Watching, values(kagerou)?.status)
    }

    @Test
    fun `a retired Change cannot navigate or leave a recent title for the replacement sign-in`() = retiredChange(delayed = false)

    @Test
    fun `a retired Change waiting for the recent scope cannot navigate after replacement`() = retiredChange(delayed = true)

    private fun retiredChange(delayed: Boolean) {
        val original = Session.SignedIn(SignInId("retired"))
        val replacement = Fixtures.reference.session
        val sessions = MutableStateFlow<Session>(if (delayed) original else replacement)
        val session =
            object : SessionRepository by graph.session {
                override fun observeSession() = sessions
            }
        val history = DemoRecentTitles(session)
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var hold = false
        val source =
            object : AppGraph by graph {
                override val session = session
                override val recentTitles =
                    object : RecentTitles by history {
                        override fun observeScope() =
                            history.observeScope().onStart {
                                if (hold) {
                                    reading.complete(Unit)
                                    release.await()
                                }
                            }
                    }
            }
        app(source)
        compose.runOnIdle { navigator.select(Destination.Profile) }
        val messages = compose.runOnIdle { ViewModelProvider(compose.activity)[ShellViewModel::class.java].messages }
        val action = ShellMessage.Action.Change(kagerou.id, madeIn = original.signIn)
        compose.runOnIdle {
            hold = delayed
            messages.post(ShellMessage(ShellMessage.Text.AddedToPlanned, action))
            messages.ended(checkNotNull(messages.current.value), actionPerformed = true)
        }
        if (delayed) {
            compose.waitForIdle()
            assertTrue(reading.isCompleted)
            sessions.value = replacement
            release.complete(Unit)
        }
        compose.waitForIdle()
        val recent = runBlocking { history.observe(history.observeScope().first()).first() }
        assertTrue(recent.isEmpty())
        assertEquals(listOf(Destination.Profile.root), navigator.stack)
        assertNull(messages.editRequest.value)
    }

    @Test
    fun `Change tapped on the List after Back opens the added title's edit sheet there`() {
        changeOnList(ListMode.Anime)
    }

    @Test
    fun `Change opens in Anime when the restored Manga mode is unavailable`() {
        changeOnList(ListMode.Manga)
    }

    private fun changeOnList(mode: ListMode) {
        app()
        compose.runOnUiThread { navigator.listMode = mode }
        val added = FixtureAnime.notOnListAiring
        compose.runOnUiThread { navigator.open(TitleKey(added.id.value)) }
        compose.waitForIdle()
        click("Add to list")
        compose.waitForIdle()
        back()
        shows("My list")
        click("Change")
        compose.waitForIdle()
        shows("Save")
        shows(added.titles.romaji)
        assertEquals(listOf(Destination.List.root), navigator.stack)
    }

    private fun addAndThen(open: (ShellNavigator) -> Unit) {
        app()
        compose.runOnUiThread { navigator.open(TitleKey(FixtureAnime.notOnListAiring.id.value)) }
        compose.waitForIdle()
        click("Add to list")
        compose.waitForIdle()
        compose.runOnUiThread { open(navigator) }
        compose.waitForIdle()
        click("Change")
        compose.waitForIdle()
    }

    @Test
    fun `Change tapped on another title's page opens the added title's page with its sheet`() {
        val added = FixtureAnime.notOnListAiring
        addAndThen { it.open(TitleKey(kagerou.id.value)) }
        assertEquals(listOf(TitleKey(added.id.value), TitleKey(kagerou.id.value), TitleKey(added.id.value)), navigator.stack.drop(1))
        shows("Save")
    }

    @Test
    fun `Change tapped on a sub-screen of the added title goes back to its page and opens the sheet there`() {
        val added = FixtureAnime.notOnListAiring
        addAndThen { it.open(DetailsKey(added.id.value)) }
        assertEquals(listOf(TitleKey(added.id.value)), navigator.stack.drop(1))
        shows("Save")
    }

    private fun watchingTitles(): List<String> =
        runBlocking { graph.list.observeEntries().first() }
            .filter { it.status == ListStatus.Watching }
            .map { it.anime.titles.romaji }

    // The rows of the List on screen, top to bottom, with their tops.
    private fun shownRows(titles: List<String>): List<Pair<String, Float>> =
        titles
            .mapNotNull { title -> displayed(title).firstOrNull()?.let { title to it.getUnclippedBoundsInRoot().top.value } }
            .filter {
                it.second >=
                    0f
            }.sortedBy { it.second }

    // Section 6.2: coming back from a title page keeps the order and the scroll position, even after an edit there.
    @Test
    fun `back from a title page edited there keeps the List's order and scroll position`() {
        app()
        val titles = watchingTitles()
        compose.onNodeWithText(kagerou.titles.romaji).performTouchInput { swipeUp() }
        compose.waitForIdle()
        val before = shownRows(titles)
        val opened =
            before
                .drop(1)
                .first { (title, _) ->
                    val entry = runBlocking { graph.list.observeEntries().first() }.single { it.anime.titles.romaji == title }
                    entry.anime.malEpisodes.let { it == null || entry.values.watchedEpisodes + 1 < it }
                }.first
        compose.onNodeWithText(opened).performClick()
        compose.waitForIdle()
        stepEpisodesInTitleEditor()
        back()
        assertEquals(before, shownRows(titles))
    }

    // Tall enough for every Watching row, so the rows above the one that leaves cannot move.
    @Test
    @Config(qualifiers = "en-w411dp-h2000dp-xhdpi")
    fun `back from a title page that completed the title keeps the other rows in their order`() {
        app()
        val titles = watchingTitles()
        val completed = FixtureAnime.oneShortOfTotal.titles.romaji
        val before = shownRows(titles)
        compose.onNodeWithText(completed).performClick()
        compose.waitForIdle()
        stepEpisodesInTitleEditor()
        back()
        val after = shownRows(titles)
        hides(completed)
        val kept = before.map { it.first } - completed
        val shown = after.map { it.first }
        assertEquals(kept.filter { it in shown }, shown.filter { it in kept })
        val above = before.takeWhile { it.first != completed }
        assertEquals(above, after.take(above.size))
    }

    private companion object {
        const val FRAMES = 10
        const val MID_TRANSITION_FRAMES = 5

        // Longer than a message with an action is shown.
        const val AWAY_MILLIS = 20_000L
    }
}
