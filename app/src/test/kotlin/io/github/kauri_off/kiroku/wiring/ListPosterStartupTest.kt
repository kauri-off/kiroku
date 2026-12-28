package io.github.kauri_off.kiroku.wiring

import androidx.compose.ui.test.assertIsDisplayed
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
import io.github.kauri_off.kiroku.core.model.MangaListSnapshot
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.repository.ListRepository
import io.github.kauri_off.kiroku.core.repository.MangaListReader
import io.github.kauri_off.kiroku.core.repository.SessionRepository
import io.github.kauri_off.kiroku.design.composeRule
import io.github.kauri_off.kiroku.design.registered
import io.github.kauri_off.kiroku.design.theme.KirokuTheme
import io.github.kauri_off.kiroku.list.ListMode
import io.github.kauri_off.kiroku.manga.mangaEntry
import io.github.kauri_off.kiroku.shell.AppRoute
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w411dp-h891dp-xhdpi")
class ListPosterStartupTest {
    private val compose = composeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val demo = TestGraph.over(scope)
    private val navigator = ShellNavigator.inMemory()
    private val sessionReady = CompletableDeferred<Session>()
    private val title = FixtureAnime.exactToWatch
    private val url = checkNotNull(title.posterUrl)
    private val starts = CopyOnWriteArrayList<Session?>()
    private val successes = CopyOnWriteArrayList<Session?>()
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
    fun aGuestCanOpenAndCloseTheCoverBeforeTheSessionAnswers() {
        navigator.open(TitleKey(title.id.value, TitleSummary(title, null, null, null)))
        show()
        compose.onNodeWithContentDescription("Enlarge cover").performClick()
        compose.onNodeWithContentDescription("Close cover").performClick()
        compose.waitForIdle()
        assertEquals(emptyList<Session?>(), starts)
        compose.runOnIdle { sessionReady.complete(Session.SignedOut) }
        compose.waitForIdle()
        assertEquals(setOf(Session.SignedOut), starts.toSet())
        assertEquals(starts, successes)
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

    private fun show(singleton: Boolean = false) {
        SingletonImageLoader.setUnsafe(loader(null))
        val graph =
            object : AppGraph by demo {
                override val session =
                    object : SessionRepository by demo.session {
                        override fun observeSession() = flow { emit(sessionReady.await()) }
                    }
                override val list =
                    object : ListRepository by demo.list {
                        override fun observeEntries() = flowOf(Fixtures.reference.entries.filter { it.anime.id == title.id })

                        override fun observeSyncedAt() = flowOf(demo.clock.instant())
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
                }
            }
        return imageLoaderBuilder(compose.activity, null, standInPosters, exports = false)
            .memoryCache(null)
            .diskCache(null)
            .eventListener(listener)
            .build()
            .also { loaders.add(it) }
    }
}
