package io.github.kauri_off.kiroku.wiring

import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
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
import io.github.kauri_off.kiroku.core.model.owner
import io.github.kauri_off.kiroku.core.repository.ListRepository
import io.github.kauri_off.kiroku.core.repository.MangaCatalogue
import io.github.kauri_off.kiroku.core.repository.MangaListReader
import io.github.kauri_off.kiroku.core.repository.MangaRepository
import io.github.kauri_off.kiroku.core.repository.Page
import io.github.kauri_off.kiroku.core.repository.Ranked
import io.github.kauri_off.kiroku.core.repository.SessionRepository
import io.github.kauri_off.kiroku.core.repository.StoredManga
import io.github.kauri_off.kiroku.design.composeRule
import io.github.kauri_off.kiroku.design.registered
import io.github.kauri_off.kiroku.design.theme.KirokuTheme
import io.github.kauri_off.kiroku.list.ListMode
import io.github.kauri_off.kiroku.manga.mangaEntry
import io.github.kauri_off.kiroku.manga.mangaFixture
import io.github.kauri_off.kiroku.search.MangaRankingKey
import io.github.kauri_off.kiroku.shell.AppRoute
import io.github.kauri_off.kiroku.shell.Destination
import io.github.kauri_off.kiroku.shell.ShellNavigator
import io.github.kauri_off.kiroku.title.TitleKey
import io.github.kauri_off.kiroku.title.TitleSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    private val navigator = ShellNavigator(Destination.entries.associateWith { mutableStateListOf(it.root) })
    private val sessionReady = CompletableDeferred<Session>()
    private val title = FixtureAnime.exactToWatch
    private val url = checkNotNull(title.posterUrl)
    private val starts = CopyOnWriteArrayList<Session?>()
    private val successes = CopyOnWriteArrayList<Session?>()
    private val viewerLoads = CopyOnWriteArrayList<Session?>()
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
    fun openingAPersonalTitleBeforeTheShellSessionKeepsTheCoverScoped() {
        show(earlyRows = true)
        compose.onNodeWithText(title.titles.romaji).performClick()
        compose.onNodeWithContentDescription("Enlarge cover").performClick()
        compose.onNodeWithContentDescription("Close cover").assertIsDisplayed()
        assertNull(navigator.hadSession)
        assertEquals(emptyList<Session?>(), starts)
        compose.runOnIdle { sessionReady.complete(Fixtures.reference.session) }
        compose.waitUntil(5_000) { Fixtures.reference.session in viewerLoads }
        compose.onNodeWithContentDescription("Cover of ${title.titles.romaji}").assertIsDisplayed()
        assertEquals(setOf(Fixtures.reference.session), starts.toSet())
    }

    @Test
    fun aPublicAnimeSummaryCanShowItsCoverWithoutASessionAnswer() {
        navigator.select(Destination.Search)
        navigator.open(TitleKey(title.id.value, TitleSummary(title, null, null, null)))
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
        compose.waitUntil(5_000) { Session.SignedOut in viewerLoads }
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

    private fun assertLoadedOnce(expected: Session?) {
        compose.waitForIdle()
        assertEquals(listOf(expected), starts)
        assertEquals(listOf(expected), successes)
    }

    private fun show(
        singleton: Boolean = false,
        earlyRows: Boolean = false,
    ) {
        val firstCollector = AtomicBoolean(true)
        SingletonImageLoader.setUnsafe(loader(null))
        val graph =
            object : AppGraph by demo {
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

                        override fun observeSyncedAt() = flowOf(demo.clock.instant())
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
        compose.setContent { KirokuTheme(dark = false, dynamicColor = false) { AppRoute(graph, navigator) } }
        compose.waitForIdle()
    }

    private fun loader(session: Session?): ImageLoader {
        val listener =
            object : EventListener() {
                override fun onStart(request: ImageRequest) {
                    if (request.data == url) starts.add(session)
                }

                override fun onSuccess(
                    request: ImageRequest,
                    result: SuccessResult,
                ) {
                    if (request.data == url) successes.add(session)
                    if (request.extras[captureCoverIdentity] == true) viewerLoads.add(session)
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
