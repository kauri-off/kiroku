package io.github.kauri_off.kiroku.wiring

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.navigation3.runtime.NavKey
import coil3.EventListener
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.fixtures.FixtureAnime
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.model.MangaDetails
import io.github.kauri_off.kiroku.core.model.MangaId
import io.github.kauri_off.kiroku.core.model.MangaListSnapshot
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SessionOwner
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import io.github.kauri_off.kiroku.core.model.owner
import io.github.kauri_off.kiroku.core.repository.BrowseList
import io.github.kauri_off.kiroku.core.repository.BrowseSession
import io.github.kauri_off.kiroku.core.repository.ListRepository
import io.github.kauri_off.kiroku.core.repository.MangaCatalogue
import io.github.kauri_off.kiroku.core.repository.MangaListReader
import io.github.kauri_off.kiroku.core.repository.MangaRepository
import io.github.kauri_off.kiroku.core.repository.NoRecentTitles
import io.github.kauri_off.kiroku.core.repository.OwnedEntries
import io.github.kauri_off.kiroku.core.repository.Page
import io.github.kauri_off.kiroku.core.repository.Ranked
import io.github.kauri_off.kiroku.core.repository.RecentTitleScope
import io.github.kauri_off.kiroku.core.repository.RecentTitles
import io.github.kauri_off.kiroku.core.repository.SearchRepository
import io.github.kauri_off.kiroku.core.repository.SessionRepository
import io.github.kauri_off.kiroku.core.repository.SignInStep
import io.github.kauri_off.kiroku.core.repository.StoredManga
import io.github.kauri_off.kiroku.core.repository.UserRepository
import io.github.kauri_off.kiroku.core.user.NamedListState
import io.github.kauri_off.kiroku.core.user.PublicMangaLists
import io.github.kauri_off.kiroku.core.user.UserListState
import io.github.kauri_off.kiroku.design.composeRule
import io.github.kauri_off.kiroku.design.registered
import io.github.kauri_off.kiroku.design.theme.KirokuTheme
import io.github.kauri_off.kiroku.list.ListMode
import io.github.kauri_off.kiroku.manga.MangaTitleKey
import io.github.kauri_off.kiroku.manga.MangaTitleSummary
import io.github.kauri_off.kiroku.manga.PublicMangaListKey
import io.github.kauri_off.kiroku.manga.mangaEntry
import io.github.kauri_off.kiroku.manga.mangaFixture
import io.github.kauri_off.kiroku.profile.ProfileNotBuilt
import io.github.kauri_off.kiroku.profile.ProfileNotBuiltKey
import io.github.kauri_off.kiroku.search.BrowseKey
import io.github.kauri_off.kiroku.search.MangaRankingKey
import io.github.kauri_off.kiroku.shell.ActivityNavigation
import io.github.kauri_off.kiroku.shell.AppRoute
import io.github.kauri_off.kiroku.shell.Destination
import io.github.kauri_off.kiroku.shell.OpenedPage
import io.github.kauri_off.kiroku.shell.ShellNavigator
import io.github.kauri_off.kiroku.shell.rememberShellNavigator
import io.github.kauri_off.kiroku.signin.FakeSignInGraph
import io.github.kauri_off.kiroku.signin.SignInKey
import io.github.kauri_off.kiroku.title.TitleKey
import io.github.kauri_off.kiroku.title.TitleSummary
import io.github.kauri_off.kiroku.titlesub.RecommendationsKey
import io.github.kauri_off.kiroku.titlesub.RelatedKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w411dp-h891dp-xhdpi")
class ListPosterStartupTest {
    private val compose = composeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val demo = TestGraph.over(scope)
    private var navigator = ShellNavigator(Destination.entries.associateWith { mutableStateListOf(it.root) })
    private val sessionReady = CompletableDeferred<Session>()
    private val mangaListRead = CompletableDeferred<Unit>()
    private val title = FixtureAnime.exactToWatch
    private val rankedAnime = FixtureAnime.exactCaughtUp
    private val url = checkNotNull(title.posterUrl)
    private val requests = CopyOnWriteArrayList<CoverRequest>()
    private val loaded = CopyOnWriteArrayList<CoverRequest>()
    private val starts get() = requests.filter { it.url == url }.map { it.session }
    private val successes get() = loaded.filter { it.url == url }.map { it.session }
    private val viewerLoads get() = loaded.filter { it.viewer }.map { it.session }

    private data class CoverRequest(
        val url: String,
        val session: Session?,
        val viewer: Boolean,
    )

    private val loaders = mutableListOf<ImageLoader>()

    @get:Rule
    val rule =
        registered(compose) {
            scope.cancel()
            SingletonImageLoader.reset()
            loaders.forEach { it.shutdown() }
        }

    @Test
    fun animeStartsOnlyWithTheSessionLoader() = startList(ListMode.Anime)

    @Test
    fun mangaStartsOnlyWithTheSessionLoader() = startList(ListMode.Manga)

    @Test
    fun animeWaitsForADelayedSession() = startList(ListMode.Anime, delayed = true)

    @Test
    fun mangaWaitsForADelayedSession() = startList(ListMode.Manga, delayed = true)

    @Test
    fun demoUsesTheSingletonOnce() = startList(ListMode.Anime, singleton = true)

    private fun startList(
        mode: ListMode,
        delayed: Boolean = false,
        singleton: Boolean = false,
    ) {
        navigator.listMode = mode
        if (!delayed) sessionReady.complete(Fixtures.reference.session)
        show(singleton)
        if (delayed) {
            compose.onNodeWithText("Manga").assertIsDisplayed()
            assertEquals(emptyList<Session?>(), starts)
            compose.runOnIdle { sessionReady.complete(Fixtures.reference.session) }
        }
        assertLoadedOnce(if (singleton) null else Fixtures.reference.session)
    }

    @Test
    fun animeRowsCanArriveBeforeTheShellSession() = earlyRows(ListMode.Anime)

    @Test
    fun mangaRowsCanArriveBeforeTheShellSession() = earlyRows(ListMode.Manga)

    private fun earlyRows(mode: ListMode) {
        navigator.listMode = mode
        show(earlyRows = true)
        val name = if (mode == ListMode.Anime) title.titles.romaji else mangaEntry.titles.romaji
        compose.onNodeWithText(name).assertIsDisplayed()
        assertNull(navigator.hadSession)
        assertEquals(emptyList<Session?>(), starts)
        compose.runOnIdle { sessionReady.complete(Fixtures.reference.session) }
        assertLoadedOnce(Fixtures.reference.session)
    }

    @Test
    fun retainedAnimeRowsWaitForTheReplacementAccount() = retainedRows(ListMode.Anime)

    @Test
    fun retainedMangaRowsWaitForTheReplacementAccount() = retainedRows(ListMode.Manga)

    private fun retainedRows(mode: ListMode) {
        val expired = Session.Expired(Fixtures.reference.session.signIn)
        val replacement = Session.SignedIn(SignInId("replacement"))
        val shell = MutableStateFlow<Session>(expired)
        val local = MutableStateFlow<Session>(expired)
        val first = AtomicBoolean(true)
        val base = graph()
        val active =
            object : AppGraph by base {
                override val session =
                    object : SessionRepository by base.session {
                        override fun observeSession() = flow { emitAll(if (first.getAndSet(false)) shell else local) }
                    }
                override val list =
                    object : ListRepository by base.list {
                        private val rows = Fixtures.reference.entries.filter { it.anime.id == title.id }

                        override fun observeOwnedEntries() = local.map { OwnedEntries(it.owner, rows) }
                    }
            }
        val app = FakeSignInGraph(active)
        navigator.listMode = mode
        compose.setContent { KirokuTheme(dark = false, dynamicColor = false) { AppRoute(app, navigator) } }
        val name = if (mode == ListMode.Anime) title.titles.romaji else mangaEntry.titles.romaji
        val row = compose.onNodeWithText(name)
        row.assertIsDisplayed()
        assertLoadedOnce(expired)
        compose.runOnIdle { app.signIn.step.value = SignInStep.Completing }
        compose.mainClock.advanceTimeBy(6_000)
        assertEquals(SignInKey, navigator.stack.last())
        compose.runOnIdle {
            shell.value = replacement
            app.signIn.step.value = SignInStep.SignedIn
        }
        compose.waitForIdle()
        assertEquals(replacement.signIn, navigator.sessionOwner)
        row.assertDoesNotExist()
        assertEquals(listOf(expired), starts)
        compose.runOnIdle { local.value = replacement }
        row.assertIsDisplayed()
        assertEquals(listOf(expired, replacement), starts)
    }

    @Test
    fun openingAPersonalTitleBeforeTheShellSessionKeepsTheCoverScoped() {
        show(earlyRows = true)
        compose.onNodeWithText(title.titles.romaji).performClick()
        compose.onNodeWithText("Watched 12\u00A0of\u00A024", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Add to list").assertDoesNotExist()
        compose.onNodeWithText("Watching").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Enlarge cover").performClick()
        compose.onNodeWithContentDescription("Close cover").assertIsDisplayed()
        assertNull(navigator.hadSession)
        assertEquals(emptyList<Session?>(), starts)
        compose.runOnIdle { sessionReady.complete(Fixtures.reference.session) }
        awaitViewer(Fixtures.reference.session)
        compose.onNodeWithContentDescription("Cover of ${title.titles.romaji}").assertIsDisplayed()
        assertEquals(setOf(Fixtures.reference.session), starts.toSet())
    }

    @Test
    fun aRetainedTitleWaitsForProofWithoutOfferingAdd() =
        retainedPage(TitleKey(title.id.value), title.titles.romaji, "Watched 12\u00A0of\u00A024")

    @Test
    fun retainedRelatedKeepsPublicRowsWhileWaitingForProof() =
        retainedPage(RelatedKey(title.id.value), FixtureAnime.prequel.titles.romaji, "Completed")

    @Test
    fun retainedRecommendationsKeepsPublicRowsWhileWaitingForProof() =
        retainedPage(RecommendationsKey(title.id.value), rankedAnime.titles.romaji, "Watching\u00A0· 8\u00A0/\u00A012")

    private fun retainedPage(
        key: NavKey,
        name: String,
        progress: String,
    ) {
        val account = Fixtures.reference.session
        val graph = graph()
        sessionReady.complete(account)
        attach(graph, OpenedPage(Destination.Search, key))
        val status = compose.onNodeWithText(progress, substring = true, useUnmergedTree = true)
        status.assertIsDisplayed()
        val shell = CompletableDeferred<Session>()
        val local = CompletableDeferred<Session>()
        val first = AtomicBoolean(true)
        val delayed =
            object : AppGraph by graph {
                override val session =
                    object : SessionRepository by graph.session {
                        override fun observeSession() = flow { emit(if (first.getAndSet(false)) shell.await() else local.await()) }
                    }
            }
        requests.clear()
        recreate(delayed)
        compose.onNodeWithText(name).assertIsDisplayed()
        status.assertDoesNotExist()
        compose.onNodeWithText("Add to list").assertDoesNotExist()
        compose.runOnIdle { local.complete(account) }
        status.assertIsDisplayed()
        assertTrue(requests.isEmpty())
        compose.runOnIdle { shell.complete(account) }
        status.assertIsDisplayed()
        assertTrue(requests.isNotEmpty())
        assertTrue(requests.all { it.session == account })
    }

    @Test
    fun aPublicAnimeSummaryCanShowItsCoverWithoutASessionAnswer() {
        navigator.select(Destination.Search)
        navigator.open(TitleKey(title.id.value, TitleSummary(title, null, null, null, TitleLanguage.Romaji)))
        show()
        compose.onNodeWithContentDescription("Enlarge cover").performClick()
        compose.onNodeWithContentDescription("Cover of ${title.titles.romaji}").assertIsDisplayed()
        assertEquals(listOf(null), viewerLoads)
        assertNull(navigator.hadSession)
    }

    @Test
    fun aPublicRankingAndCoverWorkWithoutAnySessionAnswer() {
        openRankedCover()
        compose.onNodeWithContentDescription("Close cover").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText(rankedTitle).assertIsDisplayed()
        assertNull(navigator.hadSession)
    }

    @Test
    fun anOpenCoverEnablesExportsAfterTheGuestLoaderTakesOver() {
        openRankedCover()
        compose.runOnIdle { sessionReady.complete(Session.SignedOut) }
        awaitViewer(Session.SignedOut)
        compose.onNodeWithContentDescription("Cover of ${mangaFixture.titles.romaji}").assertIsDisplayed()
        compose.onNodeWithContentDescription("Download image").assertIsEnabled()
        compose.onNodeWithContentDescription("Share image").assertIsEnabled()
        assertEquals(listOf(null, Session.SignedOut), viewerLoads)
        val authority = "${compose.activity.packageName}.cover-shares"
        checkNotNull(ShadowContentResolver.getProvider(Uri.parse("content://$authority")))
        compose.onNodeWithContentDescription("Share image").performClick()
        val activity = shadowOf(compose.activity)
        compose.waitUntil(5_000) { compose.runOnIdle { activity.peekNextStartedActivity() != null } }
        assertEquals(Intent.ACTION_CHOOSER, activity.nextStartedActivity.action)
    }

    private val rankedTitle = "1.\u00a0${mangaFixture.titles.romaji}"

    private fun openRankedCover() {
        navigator.select(Destination.Search)
        navigator.open(MangaRankingKey)
        show()
        compose.onNodeWithText(rankedTitle).assertIsDisplayed()
        assertLoadedOnce(null)
        compose.onNodeWithText(rankedTitle).performClick()
        compose.onNodeWithContentDescription("Enlarge cover").performClick()
        compose.onNodeWithContentDescription("Cover of ${mangaFixture.titles.romaji}").assertIsDisplayed()
        compose.onNodeWithContentDescription("Download image").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Share image").assertIsNotEnabled()
        assertNull(navigator.hadSession)
    }

    @Test
    fun aDepartingTitleKeepsItsPosterWhileReturningToTheList() {
        openPersonalTitle(MutableStateFlow(Fixtures.reference.session))
        compose.onNodeWithContentDescription("Back").performClick()
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        val cover = compose.onNodeWithContentDescription("Enlarge cover", useUnmergedTree = true).assertIsDisplayed()
        val art = cover.captureToImage().asAndroidBitmap()
        assertTrue(art.getPixel(art.width / 2, art.height / 4) != art.getPixel(art.width / 2, 3 * art.height / 4))
        compose.mainClock.autoAdvance = true
        cover.assertDoesNotExist()
        compose.onNodeWithText(rankedAnime.titles.romaji).assertIsDisplayed()
        assertEquals(listOf(Fixtures.reference.session), starts)
    }

    @Test
    fun aDepartingTitleNeverRequestsItsPosterFromTheNextAccount() = departingTitle(redirect = false)

    @Test
    fun aDepartingTitleDuringSignInNeverRequestsItsPosterFromTheNextAccount() = departingTitle(redirect = true)

    private fun openPersonalTitle(sessions: MutableStateFlow<Session>): FakeSignInGraph {
        val base = graph()
        val active =
            object : AppGraph by base {
                override val session =
                    object : SessionRepository by base.session {
                        override fun observeSession() = sessions
                    }
                override val anime = TestGraph.over(scope).apply { readsHeld = true }.anime
                override val list =
                    object : ListRepository by base.list {
                        private val rows = Fixtures.reference.entries.filter { it.anime.id == rankedAnime.id }

                        override fun observeEntries() = flowOf(rows)

                        override fun observeOwnedEntries() = sessions.map { OwnedEntries(it.owner, rows) }
                    }
            }
        val entry = Fixtures.reference.entries.single { it.anime.id == title.id }
        val summary = TitleSummary(title.copy(largePosterUrl = null), entry, null, sessions.value, TitleLanguage.Romaji)
        navigator.open(TitleKey(title.id.value, summary))
        val app = FakeSignInGraph(active)
        compose.setContent { KirokuTheme(dark = false, dynamicColor = false) { AppRoute(app, navigator) } }
        compose.onNodeWithContentDescription("Enlarge cover").assertIsDisplayed()
        assertLoadedOnce(sessions.value)
        compose.mainClock.autoAdvance = false
        return app
    }

    private fun departingTitle(redirect: Boolean) {
        val expired = Session.Expired(Fixtures.reference.session.signIn)
        val replacement = Session.SignedIn(SignInId("replacement"))
        val sessions = MutableStateFlow<Session>(expired)
        val app = openPersonalTitle(sessions)
        if (redirect) {
            compose.runOnIdle { app.signIn.step.value = SignInStep.Completing }
            repeat(3) { compose.mainClock.advanceTimeByFrame() }
            assertEquals(SignInKey, navigator.stack.last())
        } else {
            compose.onNodeWithContentDescription("Back").performClick()
            compose.mainClock.advanceTimeByFrame()
        }
        compose.runOnIdle {
            sessions.value = replacement
            if (redirect) app.signIn.step.value = SignInStep.SignedIn
        }
        repeat(4) { compose.mainClock.advanceTimeByFrame() }
        compose.onNodeWithContentDescription("Enlarge cover", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(0, navigator.restarts)
        assertEquals(replacement.signIn, navigator.sessionOwner)
        assertEquals(listOf(expired), starts)
        compose.mainClock.autoAdvance = true
        compose.onNodeWithContentDescription("Enlarge cover", useUnmergedTree = true).assertDoesNotExist()
        assertTrue(requests.any { it.session == replacement && it.url == rankedAnime.posterUrl })
        assertEquals(listOf(expired), starts)
    }

    @Test
    fun aRestoredTitleClosedBySignOutNeverLoadsItsPoster() {
        navigator.hadSession = true
        navigator.sessionOwner = Fixtures.reference.session.signIn
        navigator.restoredNavigation = true
        navigator.open(TitleKey(title.id.value))
        show()
        compose.runOnIdle { sessionReady.complete(Session.SignedOut) }
        compose.waitForIdle()
        assertEquals(1, navigator.restarts)
        assertEquals(emptyList<Session?>(), starts)
    }

    @Test
    fun replacingARestoredSessionLoadsOnlyTheNewListPoster() {
        navigator.hadSession = true
        navigator.sessionOwner = SignInId("previous")
        navigator.restoredNavigation = true
        navigator.listMode = ListMode.Manga
        show()
        compose.runOnIdle { sessionReady.complete(Fixtures.reference.session) }
        assertLoadedOnce(Fixtures.reference.session)
        assertEquals(1, navigator.restarts)
        assertEquals(ListMode.Anime, navigator.listMode)
    }

    @Test
    fun aSessionResolvedWhileStoppedLoadsOnceOnResume() {
        show()
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        sessionReady.complete(Fixtures.reference.session)
        compose.waitForIdle()
        assertEquals(emptyList<Session?>(), starts)
        scenario.moveToState(Lifecycle.State.RESUMED)
        assertLoadedOnce(Fixtures.reference.session)
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        assertLoadedOnce(Fixtures.reference.session)
    }

    @Test
    fun aPublicAnimeGallerySurvivesRecreationWithoutASessionAnswer() = recreateRanking(ListMode.Anime)

    @Test
    fun aPublicMangaGallerySurvivesRecreationWithoutASessionAnswer() = recreateRanking(ListMode.Manga)

    private fun recreateRanking(mode: ListMode) {
        val graph = graph()
        val ranking = if (mode == ListMode.Anime) BrowseKey(BrowseList.TopRated) else MangaRankingKey
        val name = if (mode == ListMode.Anime) rankedAnime.titles.romaji else mangaFixture.titles.romaji
        attach(graph, OpenedPage(Destination.Search, ranking))
        compose.onNodeWithText("1.\u00a0$name").performClick()
        compose.onNodeWithContentDescription("Enlarge cover").performClick()
        compose.onNodeWithContentDescription("Cover of $name").assertIsDisplayed()

        recreate(graph)
        if (mode == ListMode.Anime) {
            assertNull((navigator.stack.last() as TitleKey).opened)
        } else {
            assertNull((navigator.stack.last() as MangaTitleKey).opened)
        }
        compose.onNodeWithContentDescription("Close cover").assertIsDisplayed()
        compose.onNodeWithContentDescription("Cover of $name").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close cover").performClick()
        compose.onNodeWithContentDescription("Enlarge cover").performClick()
        compose.onNodeWithContentDescription("Cover of $name").assertIsDisplayed()
        assertEquals(listOf(null, null, null), viewerLoads)
        assertNull(navigator.hadSession)
    }

    @Test
    fun anAnimeReadBeforeShellValidationCannotExposeTheStoredCover() = accountCover(ListMode.Anime, restore = false)

    @Test
    fun aMangaReadBeforeShellValidationCannotExposeTheStoredCover() = accountCover(ListMode.Manga, restore = false)

    @Test
    fun aPublicAnimeOpeningCannotExposeTheStoredCoverAfterRecreation() = accountCover(ListMode.Anime, restore = true)

    @Test
    fun aPublicMangaOpeningCannotExposeTheStoredCoverAfterRecreation() = accountCover(ListMode.Manga, restore = true)

    private fun accountCover(
        mode: ListMode,
        restore: Boolean,
    ) {
        val graph = graph()
        val shellReady = CompletableDeferred<Session>()
        val firstCollector = AtomicBoolean(true)
        val delayed =
            object : AppGraph by graph {
                override val session =
                    object : SessionRepository by graph.session {
                        override fun observeSession() =
                            flow {
                                if (firstCollector.getAndSet(false)) emit(shellReady.await()) else emitAll(graph.session.observeSession())
                            }
                    }
            }
        val publicUrl = checkNotNull(rankedAnime.posterUrl)
        val key =
            when (mode) {
                ListMode.Anime -> {
                    val summary = title.copy(posterUrl = publicUrl, titles = rankedAnime.titles)
                    TitleKey(title.id.value, TitleSummary(summary, null, null, null, TitleLanguage.Romaji))
                }
                ListMode.Manga -> {
                    val summary = mangaFixture.copy(posterUrl = publicUrl, titles = rankedAnime.titles)
                    MangaTitleKey(MangaTitleSummary(summary, TitleLanguage.Romaji))
                }
            }
        val name = if (mode == ListMode.Anime) title.titles.romaji else mangaFixture.titles.romaji
        attach(if (restore) graph else delayed, OpenedPage(Destination.Search, key))
        compose.onNodeWithContentDescription("Enlarge cover").performClick()
        compose.onNodeWithContentDescription("Cover of ${rankedAnime.titles.romaji}").assertIsDisplayed()
        assertTrue(CoverRequest(publicUrl, null, viewer = false) in loaded)
        assertTrue(CoverRequest(publicUrl, null, viewer = true) in loaded)
        val account = Fixtures.reference.session
        compose.runOnIdle { sessionReady.complete(account) }
        if (restore) {
            awaitViewer(account)
            compose.onNodeWithContentDescription("Cover of $name").assertIsDisplayed()
            assertTrue(CoverRequest(url, account, viewer = true) in loaded)
            requests.clear()
            loaded.clear()
            recreate(delayed)
        }
        compose.onNode(hasText(name) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        assertEquals(emptyList<CoverRequest>(), requests.filter { it.url == url })
        if (restore) assertEquals(emptyList<CoverRequest>(), requests.filter { it.url == publicUrl })
        compose.runOnIdle { shellReady.complete(account) }
        awaitViewer(account)
        compose.onNodeWithContentDescription("Cover of $name").assertIsDisplayed()
        assertTrue(CoverRequest(url, account, viewer = false) in loaded)
        assertTrue(CoverRequest(url, account, viewer = true) in loaded)
        assertTrue(requests.none { it.url == url && it.session == null })
    }

    @Test
    fun aRestoredKeyWithoutItsViewModelsCannotUseThePreviousPublicOpening() {
        val summary = TitleSummary(title, null, null, null, TitleLanguage.Romaji)
        attach(graph(), OpenedPage(Destination.Search, TitleKey(title.id.value, summary)))
        assertLoadedOnce(null)
        compose.runOnIdle { compose.activity.viewModelStore.clear() }
        recreate(graph(earlyRows = true))
        assertNull((navigator.stack.last() as TitleKey).opened)
        compose.onNodeWithContentDescription("Enlarge cover").assertIsDisplayed()
        assertNull(navigator.hadSession)
        assertEquals(listOf(null), starts)
        compose.runOnIdle { sessionReady.complete(Fixtures.reference.session) }
        compose.waitForIdle()
        assertEquals(Fixtures.reference.session, successes.last())
    }

    @Test
    fun aTitleOpenedFromSuggestionsCannotUsePublicImages() {
        val graph = graph()
        val suggestions = BrowseKey(BrowseList.Suggestions, Fixtures.reference.session.signIn.value)
        attach(graph, OpenedPage(Destination.Search, suggestions))
        compose.runOnIdle { navigator.open(TitleKey(title.id.value, TitleSummary(title, null, null, null, TitleLanguage.Romaji))) }
        checkProtectedTitle(graph)
    }

    @Test
    fun aRecentTitleCannotUsePublicImages() {
        val scope = RecentTitleScope(null, "history")
        val graph =
            object : AppGraph by graph() {
                override val recentTitles =
                    object : RecentTitles by NoRecentTitles {
                        override fun observeScope() = flowOf(scope)
                    }
            }
        val key = TitleKey(title.id.value, TitleSummary(title, null, null, null, TitleLanguage.Romaji), recentOwner = scope.key)
        attach(graph, OpenedPage(Destination.Search, key))
        checkProtectedTitle(graph)
    }

    private fun checkProtectedTitle(graph: AppGraph) {
        compose.onNodeWithContentDescription("Enlarge cover").performClick()
        compose.onNodeWithContentDescription("Close cover").assertIsDisplayed()
        recreate(graph)
        compose.onNodeWithContentDescription("Close cover").assertIsDisplayed()
        assertEquals(emptyList<Session?>(), starts)
    }

    @Test
    fun aPersonalGalleryStillWaitsAfterRecreationAndClosesOnSignOut() {
        val graph = graph()
        val entry = Fixtures.reference.entries.first()
        val summary = TitleSummary(entry.anime, entry, null, Fixtures.reference.session, TitleLanguage.Romaji)
        attach(graph, OpenedPage(Destination.List, TitleKey(entry.anime.id.value, summary)))
        navigator.hadSession = true
        navigator.sessionOwner = Fixtures.reference.session.signIn
        compose.onNodeWithContentDescription("Enlarge cover").performClick()
        recreate(graph)
        assertNull((navigator.stack.last() as TitleKey).opened)
        compose.onNodeWithContentDescription("Close cover").assertIsDisplayed()
        assertEquals(emptyList<Session?>(), starts)
        compose.runOnIdle { sessionReady.complete(Session.SignedOut) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Close cover").assertDoesNotExist()
        assertEquals(1, navigator.restarts)
        assertEquals(emptyList<Session?>(), starts)
    }

    @Test
    fun aRetainedPersonalMangaGalleryWaitsForTheRestoredSessionBeforeReplacement() {
        val graph = graph()
        sessionReady.complete(Fixtures.reference.session)
        attach(graph)
        compose.onNodeWithText("Manga").performClick()
        compose.onNodeWithText(mangaEntry.titles.romaji).performClick()
        compose.onNodeWithContentDescription("Enlarge cover").performClick()
        compose.onNodeWithContentDescription("Close cover").assertIsDisplayed()
        awaitViewer(Fixtures.reference.session)
        val next = CompletableDeferred<Session>()
        val restored =
            object : AppGraph by graph {
                override val session =
                    object : SessionRepository by graph.session {
                        override fun observeSession() = flow { emit(next.await()) }
                    }
                override val list =
                    object : ListRepository by graph.list {
                        override fun observeOwnedEntries() = observeEntries().map { OwnedEntries(next.await().owner, it) }
                    }
            }
        requests.clear()
        recreate(restored)
        assertNull((navigator.stack.last() as MangaTitleKey).opened)
        compose.onNodeWithContentDescription("Close cover").assertIsDisplayed()
        assertEquals(emptyList<Session?>(), starts)
        val replacement = Session.SignedIn(SignInId("replacement"))
        compose.runOnIdle { next.complete(replacement) }
        compose.waitForIdle()
        assertEquals(1, navigator.restarts)
        compose.onNodeWithContentDescription("Close cover").assertDoesNotExist()
        assertEquals(listOf(replacement), starts)
        assertEquals(listOf(Fixtures.reference.session), viewerLoads)
    }

    @Test
    fun anotherUsersAnimeListShowsPostersBeforeAndAfterRecreationWithoutASessionAnswer() {
        val graph = graph()
        val page = ProfileNotBuiltKey(ProfileNotBuilt.UserList, Fixtures.reference.otherUserName)
        attach(graph, OpenedPage(Destination.Profile, page))
        compose.onNodeWithText(title.titles.romaji).assertIsDisplayed()
        assertLoadedOnce(null)
        recreate(graph)
        compose.onNodeWithText(title.titles.romaji).assertIsDisplayed()
        assertEquals(listOf(null, null), successes)
        assertNull(navigator.hadSession)
    }

    @Test
    fun anotherUsersMangaListWaitsForItsOwnSessionRead() {
        val graph = graph()
        attach(graph, OpenedPage(Destination.Profile, PublicMangaListKey(Fixtures.reference.otherUserName)))
        assertTrue(mangaListRead.isCompleted)
        compose.onNodeWithText(mangaEntry.titles.romaji).assertDoesNotExist()
        assertEquals(emptyList<Session?>(), starts)
        compose.runOnIdle { sessionReady.complete(Session.SignedOut) }
        compose.onNodeWithText(mangaEntry.titles.romaji).assertIsDisplayed()
        assertLoadedOnce(Session.SignedOut)
    }

    private fun attach(
        graph: AppGraph,
        start: OpenedPage? = null,
    ) {
        compose.activityRule.scenario.onActivity { activity ->
            val navigation = ActivityNavigation(activity.savedStateRegistry)
            activity.setContent {
                navigator = rememberShellNavigator(start, navigation)
                KirokuTheme(dark = false, dynamicColor = false) { AppRoute(graph, navigator) }
            }
        }
        compose.waitForIdle()
    }

    private fun recreate(graph: AppGraph) {
        compose.activityRule.scenario.recreate()
        attach(graph)
        assertTrue(navigator.restoredNavigation)
    }

    private fun awaitViewer(session: Session) {
        compose.waitUntil(5_000) { compose.runOnIdle { CoverRequest(url, session, viewer = true) in loaded } }
    }

    private fun assertLoadedOnce(expected: Session?) {
        compose.waitForIdle()
        assertEquals(listOf(expected), starts)
        assertEquals(listOf(expected), successes)
    }

    private fun show(
        singleton: Boolean = false,
        earlyRows: Boolean = false,
    ) {
        val graph = graph(singleton, earlyRows)
        compose.setContent { KirokuTheme(dark = false, dynamicColor = false) { AppRoute(graph, navigator) } }
        compose.waitForIdle()
    }

    private fun graph(
        singleton: Boolean = false,
        earlyRows: Boolean = false,
    ): AppGraph {
        val firstCollector = AtomicBoolean(true)
        SingletonImageLoader.setUnsafe(loader(null))
        return object : AppGraph by demo {
            override val session =
                object : SessionRepository by demo.session {
                    override fun observeSession() =
                        flow {
                            val wait = !earlyRows || firstCollector.getAndSet(false)
                            emit(if (wait) sessionReady.await() else Fixtures.reference.session)
                        }
                }
            override val list =
                object : ListRepository by demo.list {
                    override fun observeEntries() = flowOf(Fixtures.reference.entries.filter { it.anime.id == title.id })

                    override fun observeOwnedEntries() = observeEntries().map { OwnedEntries(Fixtures.reference.session.signIn, it) }

                    override fun observeSyncedAt() = flowOf(demo.clock.instant())
                }
            override val search =
                object : SearchRepository by demo.search {
                    override fun openBrowse(list: BrowseList) =
                        BrowseSession { _, _ -> Outcome.Success(Page(listOf(Ranked(1, rankedAnime)), null)) }
                }
            override val user =
                object : UserRepository by demo.user {
                    override fun observeList(name: String) = flowOf(UserListState.Whole(Fixtures.reference.entries.take(1), null))
                }
            override val publicMangaLists =
                object : PublicMangaLists {
                    override fun observeList(name: String) =
                        flow {
                            emit(NamedListState.Whole(listOf(mangaEntry), null))
                            mangaListRead.complete(Unit)
                        }

                    override suspend fun refreshList(name: String): Outcome<Unit> = error("Fresh public list")
                }
            override val manga =
                object : MangaRepository {
                    override fun observeOwner() = flow { emit(SessionOwner(sessionReady.await().owner)) }

                    override suspend fun stored(
                        id: MangaId,
                        owner: SessionOwner,
                    ) = Outcome.Success(StoredManga(mangaFixture, demo.clock.instant()))

                    override suspend fun refresh(
                        id: MangaId,
                        owner: SessionOwner,
                        canDispatch: () -> Boolean,
                    ): Outcome<StoredManga>? = error("Fresh manga")
                }
            override val mangaCatalogue =
                object : MangaCatalogue {
                    override suspend fun search(
                        query: String,
                        offset: Int,
                        includeAdult: Boolean,
                    ): Outcome<Page<MangaDetails>> = error("Unexpected search")

                    override suspend fun ranking(
                        offset: Int,
                        includeAdult: Boolean,
                        canDispatch: () -> Boolean,
                    ) = Outcome.Success(Page(listOf(Ranked(1, mangaFixture)), null))
                }
            override val mangaList =
                object : MangaListReader {
                    override suspend fun stored(owner: SignInId) =
                        Outcome.Success(MangaListSnapshot(owner, listOf(mangaEntry.copy(posterUrl = url)), demo.clock.instant()))

                    override suspend fun refresh(
                        owner: SignInId,
                        canDispatch: () -> Boolean,
                    ): Outcome<MangaListSnapshot>? = error("Fresh list")
                }

            override fun imageLoaderFor(session: Session) = if (singleton) null else loader(session)
        }
    }

    private fun loader(session: Session?): ImageLoader {
        val listener =
            object : EventListener() {
                private fun ImageRequest.cover() = CoverRequest(data.toString(), session, extras[captureCoverIdentity] == true)

                override fun onStart(request: ImageRequest) {
                    requests.add(request.cover())
                }

                override fun onSuccess(
                    request: ImageRequest,
                    result: SuccessResult,
                ) {
                    loaded.add(request.cover())
                }
            }
        return imageLoaderBuilder(compose.activity, null, standInPosters, exports = session != null)
            .memoryCache(null)
            .diskCache(null)
            .eventListener(listener)
            .build()
            .also { loaders.add(it) }
    }
}
