package io.github.kauri_off.kiroku.title

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import io.github.kauri_off.kiroku.core.airing.AiredCount
import io.github.kauri_off.kiroku.core.airing.Airing
import io.github.kauri_off.kiroku.core.airing.AiringPhase
import io.github.kauri_off.kiroku.core.airing.titleAiring
import io.github.kauri_off.kiroku.core.demo.Demo
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.DataException
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.fixtures.FixtureAnime
import io.github.kauri_off.kiroku.core.fixtures.FixtureDetails
import io.github.kauri_off.kiroku.core.fixtures.FixtureTime
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.ListStatus
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import io.github.kauri_off.kiroku.core.repository.AiringRepository
import io.github.kauri_off.kiroku.core.repository.AnimeRepository
import io.github.kauri_off.kiroku.core.repository.ListSource
import io.github.kauri_off.kiroku.core.repository.ListWrite
import io.github.kauri_off.kiroku.core.repository.OwnedEntries
import io.github.kauri_off.kiroku.core.repository.SessionRepository
import io.github.kauri_off.kiroku.list.ListContent
import io.github.kauri_off.kiroku.list.ListViewModel
import io.github.kauri_off.kiroku.list.UserListViewModel
import io.github.kauri_off.kiroku.shell.ShellMessage
import io.github.kauri_off.kiroku.shell.ShellMessages
import io.github.kauri_off.kiroku.shell.ShellViewModel
import io.github.kauri_off.kiroku.titlesub.DetailsState
import io.github.kauri_off.kiroku.titlesub.DetailsViewModel
import io.github.kauri_off.kiroku.titlesub.Fact
import io.github.kauri_off.kiroku.titlesub.RecommendationsContent
import io.github.kauri_off.kiroku.titlesub.RecommendationsViewModel
import io.github.kauri_off.kiroku.titlesub.RelatedState
import io.github.kauri_off.kiroku.titlesub.RelatedViewModel
import io.github.kauri_off.kiroku.wiring.MainDispatcherRule
import io.github.kauri_off.kiroku.wiring.MovingClock
import io.github.kauri_off.kiroku.wiring.TestGraph
import io.github.kauri_off.kiroku.wiring.foregroundScope
import io.github.kauri_off.kiroku.wiring.showing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class TitleViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @get:Rule
    val main = MainDispatcherRule(dispatcher)

    private class Subject(
        val graph: TestGraph,
        val messages: ShellMessages,
        val title: TitleViewModel,
        private val test: TestScope,
    ) {
        var screen: Job = test.showing(title.state, title.shown)

        // What the page shows once the events so far have been handled.
        val state: TitleState get() = test.runCurrent().let { title.state.value }
        val message: ShellMessage? get() = messages.current.value?.message

        fun tapAction() = messages.ended(messages.current.value!!, actionPerformed = true)

        val shown: TitleState.Shown get() = state as TitleState.Shown

        fun watched() = shown.page.entry?.watchedEpisodes

        suspend fun values() =
            graph.list
                .observeEntry(shown.page.anime.id)
                .first()
                ?.values
    }

    private fun test(
        id: AnimeId = FixtureAnime.exactToWatch.id,
        saved: SavedStateHandle = SavedStateHandle(),
        before: TestGraph.() -> Unit = {},
        settle: Boolean = true,
        lateObservers: Boolean = false,
        slowWrites: Boolean = false,
        body: suspend TestScope.(Subject) -> Unit,
    ) = runTest(dispatcher) {
        val scope = foregroundScope()
        val graph = TestGraph(Demo(Fixtures.reference, scope), lateObservers, slowWrites).apply(before)
        val messages = ShellMessages(scope, graph.list)
        val subject = Subject(graph, messages, title(graph, id, saved, messages), this)
        if (settle) advanceUntilIdle()
        body(subject)
        scope.cancel()
    }

    @Test
    fun `the page shows the stored title at once and the details when they arrive`() =
        test(settle = false) { s ->
            runCurrent()
            assertEquals(FixtureAnime.exactToWatch, s.shown.page.anime)
            advanceUntilIdle()
            assertEquals(FixtureDetails.full, s.shown.page.details)
            assertEquals(
                12,
                s.shown.page.entry
                    ?.watchedEpisodes,
            )
            assertTrue(
                s.shown.page.related
                    .isNotEmpty(),
            )
        }

    @Test
    fun `the open title relabels itself and related titles without a network refresh`() =
        test { s ->
            val before = s.shown.page
            val asked = s.graph.requested.toList()
            s.graph.preferences.setTitleLanguage(TitleLanguage.English)
            advanceUntilIdle()
            assertEquals(before.anime.titles.preferred(TitleLanguage.English), s.shown.page.title)
            assertEquals(before.details, s.shown.page.details)
            assertEquals(TitleLanguage.English, s.title.summaryOf(before.anime.id)?.language)
            val related = before.related.first().related
            assertEquals(TitleLanguage.English, s.title.summaryOf(related.anime.id)?.language)
            assertEquals(
                before.related.map {
                    it.related.anime.titles
                        .preferred(TitleLanguage.English)
                },
                s.shown.page.related
                    .map { it.title },
            )
            assertEquals(asked, s.graph.requested)
        }

    @Test
    fun `a related title missing the translation falls back without losing the language for the next screen`() =
        test { s ->
            val anime = FixtureAnime.relatedFullStory
            s.graph.preferences.setTitleLanguage(TitleLanguage.Japanese)
            advanceUntilIdle()
            val opened = checkNotNull(s.title.summaryOf(anime.id))
            s.graph.readsHeld = true
            val child = title(s.graph, anime.id, SavedStateHandle(), s.messages, opened)
            assertNull(anime.titles.japanese)
            assertEquals(anime.titles.romaji, (child.state.value as TitleState.Shown).page.title)
            assertEquals(TitleLanguage.Japanese, child.summaryOf(anime.id)?.language)
        }

    @Test
    fun `the adult filter revalidates recommendations on the open title while the title and related titles stay visible`() =
        test { s ->
            val before = s.shown.page
            val asked = s.graph.requested.size
            val airing =
                s.graph.demo.airingSource.requests
                    .toList()
            s.graph.demo.server.latency = 100.milliseconds
            s.graph.preferences.setAdultInSearch(true)
            runCurrent()
            assertEquals(before.title, s.shown.page.title)
            assertEquals(before.related, s.shown.page.related)
            assertTrue(
                s.shown.page.details!!
                    .recommendations
                    .isEmpty(),
            )
            advanceUntilIdle()
            assertEquals(
                before.details!!.recommendations,
                s.shown.page.details!!
                    .recommendations,
            )
            assertEquals(asked + 1, s.graph.requested.size)
            assertEquals(airing, s.graph.demo.airingSource.requests)
        }

    @Test
    fun `returning to an open title replaces a held refresh from the former recommendation mode`() =
        test { s ->
            s.graph.preferences.setAdultInSearch(true)
            advanceUntilIdle()
            val before = s.shown.page
            val requests = s.graph.requested.size
            s.graph.demo.server.latency = 100.milliseconds
            s.title.onEvent(TitleEvent.Refresh)
            runCurrent()
            s.screen.cancel()
            runCurrent()
            s.graph.preferences.setAdultInSearch(false)
            runCurrent()
            s.screen = showing(s.title.state, s.title.shown)
            runCurrent()
            assertTrue(
                s.shown.page.details!!
                    .recommendations
                    .isEmpty(),
            )
            assertEquals(before.related, s.shown.page.related)
            advanceTimeBy(101)
            assertEquals(requests + 2, s.graph.requested.size)
            advanceUntilIdle()
            assertEquals(
                before.details!!.recommendations,
                s.shown.page.details!!
                    .recommendations,
            )
            assertEquals(
                false,
                s.shown.page.details!!
                    .recommendationsIncludeAdult,
            )
        }

    @Test
    fun `a hidden filter change during a title completion read leaves a replacement owed on return`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val id = FixtureAnime.exactToWatch.id
            graph.preferences.setAdultInSearch(true)
            graph.anime.refresh(id)
            val messages = ShellMessages(scope, graph.list)
            val blocked = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val modes = mutableListOf<Boolean>()
            var holdRead = false
            val repository =
                object : AnimeRepository by graph.anime {
                    override fun observeDetails(id: AnimeId) =
                        flow {
                            if (holdRead) {
                                holdRead = false
                                blocked.complete(Unit)
                                release.await()
                            }
                            emitAll(graph.anime.observeDetails(id))
                        }

                    override suspend fun refresh(id: AnimeId): Outcome<Unit> {
                        if (id != FixtureAnime.exactToWatch.id) return graph.anime.refresh(id)
                        val adult = graph.showAdultInSearch.first()
                        modes += adult
                        if (adult) {
                            holdRead = true
                            return Outcome.Failure(DataError.Refused)
                        }
                        return graph.anime.refresh(id)
                    }
                }
            val model = title(graph, id, SavedStateHandle(), messages, repository = repository)
            showing(model.state)
            val screen = showing(model.shown)
            runCurrent()
            assertTrue(modes.isEmpty())
            model.onEvent(TitleEvent.Refresh)
            runCurrent()
            assertTrue(blocked.isCompleted)
            screen.cancel()
            runCurrent()
            graph.preferences.setAdultInSearch(false)
            runCurrent()
            showing(model.shown)
            runCurrent()
            assertEquals(listOf(true), modes)
            val pending = (model.state.value as TitleState.Shown).page
            assertTrue(pending.details!!.recommendations.isEmpty())
            assertTrue(pending.related.isNotEmpty())

            release.complete(Unit)
            runCurrent()
            assertEquals(listOf(true, false), modes)
            assertNull(messages.current.value)
            val current = (model.state.value as TitleState.Shown).page
            assertTrue(
                current.details!!
                    .recommendationsFor(false)
                    .orEmpty()
                    .isNotEmpty(),
            )
            assertEquals(pending.related, current.related)
            scope.cancel()
        }

    @Test
    fun `SetWatched writes the count at once and shows no snackbar below the total`() =
        test { s ->
            s.title.onEvent(TitleEvent.SetWatched(13))
            advanceUntilIdle()
            assertEquals(13, s.values()?.watchedEpisodes)
            assertEquals(
                13,
                s.shown.page.entry
                    ?.watchedEpisodes,
            )
            assertNull(s.message)
        }

    // Three quick taps on the stepper's plus before the page shows the first: each counts (W3, section 7.3).
    private fun stepperBurst(lateObservers: Boolean) =
        test(lateObservers = lateObservers) { s ->
            repeat(3) { s.title.onEvent(TitleEvent.StepWatched(1)) }
            advanceUntilIdle()
            assertEquals(15, s.values()?.watchedEpisodes)
            s.title.onEvent(TitleEvent.StepWatched(-1))
            s.title.onEvent(TitleEvent.StepWatched(-1))
            advanceUntilIdle()
            assertEquals(13, s.values()?.watchedEpisodes)
        }

    @Test
    fun `three quick stepper taps all count`() = stepperBurst(lateObservers = false)

    @Test
    fun `three quick stepper taps all count, with late observers`() = stepperBurst(lateObservers = true)

    @Test
    fun `W3 stepping up to the total completes the title and Undo takes back only the completing step`() =
        test(lateObservers = true) { s ->
            s.title.onEvent(TitleEvent.SetWatched(22))
            advanceUntilIdle()
            val before = s.values()
            s.title.onEvent(TitleEvent.StepWatched(1))
            s.title.onEvent(TitleEvent.StepWatched(1))
            advanceUntilIdle()
            assertEquals(ListStatus.Completed, s.values()?.status)
            assertEquals(ShellMessage.Text.MovedToCompleted, s.message?.text)
            s.tapAction()
            advanceUntilIdle()
            assertEquals(before?.copy(watchedEpisodes = 23), s.values())
        }

    @Test
    fun `a typed count keeps a score set since the page last showed the entry`() =
        test(lateObservers = true) { s ->
            val anime = FixtureAnime.exactToWatch
            s.graph.list.write(ListWrite.Save(anime, s.values()!!.copy(score = 3)))
            s.title.onEvent(TitleEvent.SetWatched(14))
            advanceUntilIdle()
            assertEquals(3, s.values()?.score)
            assertEquals(14, s.values()?.watchedEpisodes)
        }

    @Test
    fun `SetWatched to the total completes the title, and the snackbar's Undo restores every value`() =
        test { s ->
            val before = s.values()
            s.title.onEvent(TitleEvent.SetWatched(24))
            advanceUntilIdle()
            assertEquals(ListStatus.Completed, s.values()?.status)
            assertEquals(ShellMessage.Text.MovedToCompleted, s.message?.text)
            s.tapAction()
            advanceUntilIdle()
            assertEquals(before, s.values())
            assertNull(s.message)
        }

    @Test
    fun `W9 SetWatched above the total is accepted and completes the title`() =
        test { s ->
            s.title.onEvent(TitleEvent.SetWatched(30))
            advanceUntilIdle()
            assertEquals(30, s.values()?.watchedEpisodes)
            assertEquals(ListStatus.Completed, s.values()?.status)
        }

    @Test
    fun `the Undo outlives the page`() =
        test { s ->
            val before = s.values()
            s.title.onEvent(TitleEvent.SetWatched(24))
            advanceUntilIdle()
            s.title.viewModelScope.cancel()
            s.tapAction()
            advanceUntilIdle()
            assertEquals(before, s.values())
        }

    @Test
    fun `a completing step is written and says so although its page is closed before the write is applied`() =
        test(slowWrites = true) { s ->
            s.title.onEvent(TitleEvent.SetWatched(24))
            s.title.viewModelScope.cancel()
            advanceUntilIdle()
            assertEquals(ListStatus.Completed, s.values()?.status)
            assertEquals(ShellMessage.Text.MovedToCompleted, s.message?.text)
        }

    @Test
    fun `a recent title with no entry in its summary cannot replace the entry in the owned list`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val anime = FixtureAnime.exactToWatch
            val entry = checkNotNull(Fixtures.reference.entryFor(anime.id))
            val opened = TitleSummary(anime, null, null, Fixtures.reference.session, TitleLanguage.Romaji)
            val messages = ShellMessages(scope, graph.list)
            val title = title(graph, anime.id, SavedStateHandle(), messages, opened)
            val first = title.state.value as TitleState.Shown
            title.onEvent(TitleEvent.AddToList, first)
            showing(title.state)
            advanceUntilIdle()
            title.onEvent(TitleEvent.AddToList, first)
            advanceUntilIdle()
            assertEquals(entry.values, (title.state.value as TitleState.Shown).page.entry)
            assertNull(first.listOwner)
            assertEquals(0, graph.demo.server.requests.size)
            assertNull(messages.current.value)
            scope.cancel()
        }

    @Test
    fun `a row from the old list paired with a new session cannot authorize an episode edit`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val row = summary(graph)
            graph.session.signOut()
            assertEquals(Outcome.Success(Unit), graph.demo.reset())
            val replacement = graph.session.observeSession().first() as Session.SignedIn
            val mixed = TitleSummary(row.anime, row.entry, row.airing, replacement, row.language)
            val title = title(graph, row.anime.id, SavedStateHandle(), ShellMessages(scope, graph.list), mixed)
            val first = title.state.value as TitleState.Shown
            title.onEvent(TitleEvent.StepWatched(1), first)
            showing(title.state)
            advanceUntilIdle()
            title.onEvent(TitleEvent.SetWatched(17), first)
            advanceUntilIdle()
            assertEquals(0, graph.demo.server.requests.size)
            assertNull(first.listOwner)
            assertEquals(replacement.signIn, (title.state.value as TitleState.Shown).listOwner)
            scope.cancel()
        }

    @Test
    fun `a list title switching language never hands old progress to a new session before its list arrives`() = changeViewer(hidden = false)

    @Test
    fun `a retained title stops handing on progress as soon as its new session arrives before the store`() = changeViewer(hidden = true)

    private fun changeViewer(hidden: Boolean) =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val row = summary(graph)
            val active = MutableStateFlow(checkNotNull(row.session))
            val session =
                object : SessionRepository by graph.session {
                    override fun observeSession() = active
                }
            val title =
                TitleViewModel(
                    row.anime.id,
                    graph.anime,
                    graph.list,
                    graph.airing,
                    session,
                    graph.connection,
                    graph.clock,
                    graph.titleLanguage,
                    SavedStateHandle(),
                    ShellMessages(scope, graph.list),
                    row,
                )
            val screen = showing(title.state)
            advanceUntilIdle()
            val first = title.state.value as TitleState.Shown
            assertEquals(row.entry!!.values, first.page.entry)
            if (hidden) {
                screen.cancel()
                advanceTimeBy(STOPPED_AFTER_MILLIS)
                graph.readsHeld = true
            }
            active.value = Session.SignedIn(SignInId("replacement"))
            if (hidden) showing(title.state)
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            runCurrent()
            val next = title.state.value as TitleState.Shown
            assertEquals(active.value, next.session)
            assertEquals(row.anime.titles.english, next.page.title)
            assertNull(next.listOwner)
            assertNull(next.page.entry)
            assertNull(checkNotNull(title.summaryOf(row.anime.id)).entry)
            title.onEvent(TitleEvent.StepWatched(1), first)
            advanceUntilIdle()
            assertEquals(0, graph.demo.server.requests.size)
            scope.cancel()
        }

    @Test
    fun `a confirmed search title follows the replacement list across a hidden route and equal refresh`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val original = checkNotNull(Fixtures.reference.entryFor(FixtureAnime.exactToWatch.id))
            val old = original.anime.copy(malEpisodes = 12, posterUrl = "old", largePosterUrl = "old-large")
            val first = original.copy(anime = old, values = original.values.copy(watchedEpisodes = 11))
            val next = original.copy(values = original.values.copy(watchedEpisodes = 13))
            val active = MutableStateFlow(Fixtures.reference.session)
            val owned = MutableStateFlow(OwnedEntries(active.value.signIn, listOf(first)))
            val refreshed = MutableStateFlow<Instant?>(graph.clock.instant())
            val session =
                object : SessionRepository by graph.session {
                    override fun observeSession() = active
                }
            val list =
                object : ListSource by graph.list {
                    override fun observeOwnedEntriesOf(ids: Set<AnimeId>) = owned
                }
            val repository =
                object : AnimeRepository by graph.anime {
                    override fun observeAnime(id: AnimeId) = owned.map { it.entries.single().anime }

                    override fun observeRefreshedAt(id: AnimeId) = refreshed

                    override suspend fun refresh(id: AnimeId): Outcome<Unit> {
                        refreshed.value = graph.clock.instant()
                        return Outcome.Success(Unit)
                    }
                }
            val opened = TitleSummary(old.copy(posterUrl = "search"), first, null, active.value, TitleLanguage.Romaji)
            val child =
                TitleViewModel(
                    old.id,
                    repository,
                    list,
                    graph.airing,
                    session,
                    graph.connection,
                    graph.clock,
                    graph.titleLanguage,
                    SavedStateHandle(),
                    ShellMessages(scope, graph.list),
                    opened,
                )

            fun shown() = child.state.value as TitleState.Shown
            val screen = showing(child.state, child.shown)
            advanceUntilIdle()
            assertEquals(old.posterUrl, shown().page.anime.posterUrl)
            screen.cancel()
            advanceTimeBy(STOPPED_AFTER_MILLIS)
            active.value = Session.SignedIn(SignInId("replacement"))
            owned.value = OwnedEntries(active.value.signIn, listOf(next))
            refreshed.value = null
            assertNull((child.forSession(shown(), active.value) as TitleState.Shown).page.entry)
            showing(child.state, child.shown)
            runCurrent()
            child.onEvent(TitleEvent.Refresh)
            advanceUntilIdle()
            assertEquals(graph.clock.instant(), refreshed.value)
            assertEquals(active.value.signIn, shown().listOwner)
            val page = shown().page
            assertEquals(next.values, page.entry)
            assertEquals(24 to next.anime.posterUrl, page.total to page.anime.posterUrl)
            assertEquals(next.anime, child.summaryOf(old.id)?.anime)
            scope.cancel()
        }

    @Test
    fun `A1 A3 a stale search total cannot contradict the listed title and its exact airing after failure`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val listed = summary(graph)
            val full = listed.anime
            val row = full.copy(titles = full.titles.copy(english = null), malEpisodes = 12, posterUrl = "tapped")
            val entry = checkNotNull(listed.entry)
            val opened = TitleSummary(row, entry, null, listed.session, TitleLanguage.English)
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            graph.demo.server.offline.value = true
            val stored = MutableStateFlow(full)
            val repository =
                object : AnimeRepository by graph.anime {
                    override fun observeAnime(id: AnimeId) = stored
                }
            val child = title(graph, row.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened, repository)

            fun page() = (child.state.value as TitleState.Shown).page
            assertEquals(12, page().total)
            assertEquals(row.titles.romaji, page().title)
            assertEquals(row.posterUrl, page().anime.posterUrl)
            showing(child.state, child.shown)
            advanceUntilIdle()
            assertEquals(DetailsWait.Failed(DataError.NoConnection), (child.state.value as TitleState.Shown).detailsWait)
            val actual = page()
            val expected = titleAiring(full, entry.values, listed.airing, graph.clock.instant())
            assertEquals(row.titles.romaji, actual.title)
            assertEquals(row.posterUrl, actual.anime.posterUrl)
            assertEquals(expected.phase, actual.airing)
            assertEquals(expected.total, actual.total)
            assertEquals(expected.total, child.summaryOf(row.id)?.anime?.malEpisodes)
            stored.value = full.copy(titles = full.titles.copy(english = "Synced"))
            runCurrent()
            assertEquals("Synced", page().title)
            assertEquals(expected.phase, page().airing)
            assertEquals(expected.total, page().total)
            scope.cancel()
        }

    @Test
    fun `a direct link can retry Add after a failed first download without replacing Watching`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val anime = FixtureAnime.exactToWatch
            val demo = graph.demo
            val server = demo.server
            demo.store.clear(Fixtures.reference.session.signIn)
            server.failingLoads.value = true
            assertEquals(Outcome.Failure(DataError.ServerError), graph.list.sync())
            server.failingLoads.value = false
            val shell = ShellViewModel(graph.list)
            val page = title(graph, anime.id, SavedStateHandle(), shell.messages)
            val s = Subject(graph, shell.messages, page, this)
            advanceUntilIdle()
            assertNull(s.shown.page.entry)
            server.offline.value = true
            page.onEvent(TitleEvent.AddToList)
            advanceUntilIdle()
            assertEquals(ShellMessage.Text.CouldNotSave, s.message?.text)
            assertTrue(s.message?.action is ShellMessage.Action.Retry)
            server.offline.value = false
            s.tapAction()
            advanceUntilIdle()
            assertEquals(server.entry(anime.id)?.values, s.shown.page.entry)
            assertEquals(12, s.watched())
            assertTrue(server.requests.isEmpty())
            assertEquals(0, server.listDownloads)
            assertNull(s.message)
            shell.viewModelScope.cancel()
            scope.cancel()
        }

    @Test
    fun `an entry added after the tap but before admission survives Add unchanged`() =
        test(id = FixtureAnime.notOnListAiring.id, slowWrites = true) { s ->
            val anime = s.shown.page.anime
            val demo = s.graph.demo
            val values = checkNotNull(Fixtures.reference.entryFor(FixtureAnime.exactToWatch.id)).values
            s.title.onEvent(TitleEvent.AddToList)
            runCurrent()
            demo.list.write(ListWrite.Save(anime, values))
            advanceUntilIdle()
            assertEquals(values, s.values())
            assertEquals(values, demo.server.entry(anime.id)?.values)
            assertEquals(1, demo.server.requests.size)
            assertNull(s.message)
        }

    @Test
    fun `an Add from a retained title cannot add to a replacement list but a fresh Add can`() =
        test(id = FixtureAnime.notOnListAiring.id) { s ->
            s.screen.cancel()
            advanceTimeBy(STOPPED_AFTER_MILLIS)
            s.graph.session.signOut()
            assertEquals(Outcome.Success(Unit), s.graph.demo.reset())
            assertEquals(Fixtures.reference.session, s.shown.session)

            s.title.onEvent(TitleEvent.AddToList)
            advanceUntilIdle()
            assertEquals(0, s.graph.demo.server.requests.size)
            assertNull(s.values())

            val sessions = s.graph.session.observeSession()
            val replacement = sessions.first() as Session.SignedIn
            s.screen = showing(s.title.state)
            s.title.state.first { it is TitleState.Shown && it.listOwner == replacement.signIn }
            s.title.onEvent(TitleEvent.AddToList)
            advanceUntilIdle()
            assertEquals(ListStatus.Planned, s.values()?.status)
        }

    @Test
    fun `episode edits from the former sign-in cannot change a replacement list`() =
        test { s ->
            s.screen.cancel()
            advanceTimeBy(STOPPED_AFTER_MILLIS)
            s.graph.session.signOut()
            assertEquals(Outcome.Success(Unit), s.graph.demo.reset())
            assertEquals(12, s.watched())
            s.title.onEvent(TitleEvent.SetWatched(15))
            s.title.onEvent(TitleEvent.StepWatched(1))
            advanceUntilIdle()
            assertEquals(0, s.graph.demo.server.requests.size)
            assertEquals(12, s.values()?.watchedEpisodes)
        }

    @Test
    fun `AddToList adds the title as Planned and says so`() =
        test(id = FixtureAnime.notOnListAiring.id) { s ->
            assertNull(s.shown.page.entry)
            s.title.onEvent(TitleEvent.AddToList)
            advanceUntilIdle()
            assertEquals(ListStatus.Planned, s.values()?.status)
            assertEquals(
                ListStatus.Planned,
                s.shown.page.entry
                    ?.status,
            )
            val change = ShellMessage.Action.Change(FixtureAnime.notOnListAiring.id, madeIn = Fixtures.reference.session.signIn)
            assertEquals(ShellMessage(ShellMessage.Text.AddedToPlanned, change), s.message)
            s.tapAction()
            assertEquals(change, s.messages.editRequest.value)
            assertEquals(ListStatus.Planned, s.values()?.status)
        }

    @Test
    fun `the synopsis expands and collapses, and survives a rebuilt page and process death`() {
        val saved = SavedStateHandle()
        test(saved = saved) { s ->
            s.title.onEvent(TitleEvent.ExpandSynopsis)
            assertTrue(s.shown.moment.synopsisExpanded)
            s.title.onEvent(TitleEvent.SetWatched(13))
            advanceUntilIdle()
            assertTrue(s.shown.moment.synopsisExpanded)
        }
        test(saved = SavedStateHandle(mapOf("synopsisExpanded" to saved.get<Boolean>("synopsisExpanded")))) { s ->
            assertTrue(s.shown.moment.synopsisExpanded)
            s.title.onEvent(TitleEvent.CollapseSynopsis)
            assertEquals(false, s.shown.moment.synopsisExpanded)
        }
    }

    // Section 7.2: the failure stands where the details would be, and is also said by a message on the first screen.
    @Test
    fun `details that could not load show the failure under the page until Retry loads them, and say so once`() =
        test(before = { demo.server.failingLoads.value = true }) { s ->
            assertEquals(FixtureAnime.exactToWatch, s.shown.page.anime)
            assertEquals(DetailsWait.Failed(DataError.ServerError), s.shown.detailsWait)
            assertEquals(ShellMessage(ShellMessage.Text.RefreshFailed(DataError.ServerError)), s.message)
            s.messages.ended(s.messages.current.value!!, actionPerformed = false)
            s.graph.demo.server.failingLoads.value = false
            advanceTimeBy(STOPPED_AFTER_MILLIS)
            assertEquals(DetailsWait.Failed(DataError.ServerError), s.shown.detailsWait)
            s.title.onEvent(TitleEvent.Retry)
            advanceUntilIdle()
            assertEquals(FixtureDetails.full, s.shown.page.details)
            assertNull(s.message)
        }

    @Test
    fun `a failure stays while the list changes under it`() =
        test(before = { demo.server.failingLoads.value = true }) { s ->
            val failed = DetailsWait.Failed(DataError.ServerError)
            assertEquals(failed, s.shown.detailsWait)
            s.graph.demo.server.failingLoads.value = false
            s.graph.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            advanceUntilIdle()
            assertEquals(13, s.watched())
            assertEquals(failed, s.shown.detailsWait)
            s.graph.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactCaughtUp))
            advanceUntilIdle()
            assertEquals(failed, s.shown.detailsWait)
        }

    // The connection's return repeats a failure shown in place as a Retry would: the wait at once, and no message.
    @Test
    fun `details that failed in place are repeated as a Retry when the connection returns`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            graph.demo.server.offline.value = true
            val messages = ShellMessages(scope, graph.list)
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), messages)
            showing(title.state, title.shown)
            val wait = { (title.state.value as TitleState.Shown).detailsWait }
            advanceUntilIdle()
            val failed = DetailsWait.Failed(DataError.NoConnection)
            assertEquals(failed, wait())
            messages.ended(messages.current.value!!, actionPerformed = false)
            graph.connectionSays.value = true
            runCurrent()
            assertEquals(DetailsWait.Loading, wait())
            advanceTimeBy(DETAILS_LATENCY + 1.seconds)
            runCurrent()
            assertEquals(failed, wait())
            assertNull(messages.current.value)
            title.viewModelScope.cancel()
            scope.cancel()
        }

    // With the details shown, the repeat runs as one the page started: no wait shown at once, a failure said by a message.
    @Test
    fun `a failed refresh of details shown is repeated as the page's own when the connection returns`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val clock = MovingClock(Fixtures.reference.now, FixtureTime.zone)
            val graph = TestGraph(Demo(Fixtures.reference, scope, DETAILS_LATENCY, clock))
            val messages = ShellMessages(scope, graph.list)
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), messages)
            var screen = showing(title.state, title.shown)
            val wait = { (title.state.value as TitleState.Shown).detailsWait }
            advanceUntilIdle()
            screen.cancel()
            advanceTimeBy(STOPPED_AFTER_MILLIS)
            clock.instant += Duration.ofDays(1)
            graph.demo.server.offline.value = true
            screen = showing(title.state, title.shown)
            runCurrent()
            advanceTimeBy(DETAILS_LATENCY + 1.seconds)
            runCurrent()
            val noConnection = ShellMessage(ShellMessage.Text.RefreshFailed(DataError.NoConnection))
            assertEquals(noConnection, messages.current.value?.message)
            assertEquals(FixtureDetails.full, (title.state.value as TitleState.Shown).page.details)
            messages.ended(messages.current.value!!, actionPerformed = false)
            graph.connectionSays.value = true
            runCurrent()
            assertEquals(DetailsWait.Brief, wait())
            assertEquals(3, graph.requested.count { it == FixtureAnime.exactToWatch.id })
            advanceTimeBy(DETAILS_LATENCY + 1.seconds)
            runCurrent()
            assertEquals(noConnection, messages.current.value?.message)
            screen.cancel()
            title.viewModelScope.cancel()
            scope.cancel()
        }

    // A wait the person started needs no second's grace; a Retry that fails says so in place, with no message.
    @Test
    fun `a Retry shows the indicator at once, and one that fails again shows the failure again`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            graph.demo.server.offline.value = true
            val messages = ShellMessages(scope, graph.list)
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), messages)
            showing(title.state, title.shown)
            val wait = { (title.state.value as TitleState.Shown).detailsWait }
            advanceUntilIdle()
            val failed = DetailsWait.Failed(DataError.NoConnection)
            assertEquals(failed, wait())
            messages.ended(messages.current.value!!, actionPerformed = false)
            title.onEvent(TitleEvent.Retry)
            runCurrent()
            assertEquals(DetailsWait.Loading, wait())
            advanceUntilIdle()
            assertEquals(failed, wait())
            assertNull(messages.current.value)
            scope.cancel()
        }

    @Test
    fun `a pulled refresh shows that it runs, and loads the details of a page whose load failed`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            graph.demo.server.failingLoads.value = true
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            showing(title.state, title.shown)
            val shown = { title.state.value as TitleState.Shown }
            advanceUntilIdle()
            graph.demo.server.failingLoads.value = false
            title.onEvent(TitleEvent.Refresh)
            runCurrent()
            assertTrue(shown().refreshing)
            assertEquals(DetailsWait.Brief, shown().detailsWait)
            advanceTimeBy(PATIENCE_MILLIS)
            runCurrent()
            assertEquals(DetailsWait.Brief, shown().detailsWait)
            advanceUntilIdle()
            assertEquals(false, shown().refreshing)
            assertEquals(FixtureDetails.full, shown().page.details)
            scope.cancel()
        }

    @Test
    fun `a title that cannot be loaded at all fails the whole page, and Retry shows its loading state at once`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            val title = title(graph, AnimeId(999_999_999), SavedStateHandle(), ShellMessages(scope, graph.list))
            showing(title.state, title.shown)
            advanceUntilIdle()
            assertEquals(DataError.NotFound, (title.state.value as TitleState.Failed).error)
            title.onEvent(TitleEvent.Retry)
            runCurrent()
            assertTrue(title.state.value is TitleState.Loading)
            scope.cancel()
        }

    @Test
    fun `a list that cannot be read fails the page, and Retry shows it and follows the list again`() =
        test(before = { listUnreadable = true }) { s ->
            assertEquals(DataError.StorageError, (s.state as TitleState.Failed).error)

            s.graph.listUnreadable = false
            s.title.onEvent(TitleEvent.Retry)
            advanceUntilIdle()
            assertEquals(12, s.watched())
            s.graph.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            advanceUntilIdle()
            assertEquals(13, s.watched())
        }

    @Test
    fun `a title store that cannot be read fails the page, and Retry reads it again`() =
        test(before = { titlesUnreadable.value = true }) { s ->
            assertEquals(DataError.StorageError, (s.state as TitleState.Failed).error)

            s.graph.titlesUnreadable.value = false
            s.title.onEvent(TitleEvent.Retry)
            advanceUntilIdle()
            assertEquals(FixtureDetails.full, s.shown.page.details)

            s.graph.titlesUnreadable.value = true
            advanceUntilIdle()
            assertEquals(DataError.StorageError, (s.state as TitleState.Failed).error)
        }

    // The refresh after a store that cannot be read reads the stored details again, which fails too.
    @Test
    fun `a title store that cannot be read and a refresh that fails show the error state, not a crash`() =
        test(before = {
            titlesUnreadable.value = true
            demo.server.offline.value = true
        }) { s ->
            assertEquals(DataError.StorageError, (s.state as TitleState.Failed).error)
            s.title.onEvent(TitleEvent.Retry)
            advanceUntilIdle()
            assertEquals(DataError.StorageError, (s.state as TitleState.Failed).error)
            assertEquals(2, s.graph.refreshes)
        }

    // Each build of the page reads the clock once for its moment, so the clock's reads count the builds.
    @Test
    fun `an airing change of a title the page does not show builds nothing, and one of a title it shows builds it`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val changed = MutableStateFlow(emptyMap<AnimeId, Airing>())
            val airing =
                object : AiringRepository by graph.airing {
                    override fun observeAiring() = combine(graph.airing.observeAiring(), changed) { stored, changed -> stored + changed }

                    override fun observePageAiring(page: Anime) =
                        combine(graph.airing.observePageAiring(page), changed) { stored, changed -> stored + changed }
                }
            val clock = CountedClock(graph.clock)
            val title =
                TitleViewModel(
                    FixtureAnime.exactToWatch.id,
                    graph.anime,
                    graph.list,
                    airing,
                    graph.session,
                    graph.connection,
                    clock,
                    graph.titleLanguage,
                    SavedStateHandle(),
                    ShellMessages(scope, graph.list),
                )
            showing(title.state, title.shown)
            advanceUntilIdle()
            val shown = shownTitles(FixtureAnime.exactToWatch.id, FixtureDetails.full)
            val other =
                Fixtures.reference.entries
                    .first { it.anime.id !in shown }
                    .anime.id
            val someAiring = Fixtures.reference.airing.getValue(FixtureAnime.estimatedToWatch.id)

            var reads = clock.reads
            changed.value = mapOf(other to someAiring)
            advanceUntilIdle()
            assertEquals("builds for another title's airing", 0, clock.reads - reads)

            reads = clock.reads
            changed.value = mapOf(FixtureAnime.exactToWatch.id to someAiring)
            advanceUntilIdle()
            assertTrue("builds for the page's own airing", clock.reads > reads)
            scope.cancel()
        }

    // Every state the page passes through, also those a later one replaces at once.
    @Test
    fun `a related card shows its list status in the first state that shows it`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            val states = mutableListOf<TitleState>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { title.state.collect { states += it } }
            showing(title.state, title.shown)
            advanceUntilIdle()
            val onList = Fixtures.reference.entries.associate { it.anime.id to it.status }
            val withDetails = states.filterIsInstance<TitleState.Shown>().filter { it.page.details != null }
            assertTrue(withDetails.isNotEmpty())
            for (state in withDetails) {
                for (card in state.page.related) {
                    assertEquals(card.title, onList[card.related.anime.id], card.status)
                }
                for (card in state.page.chain) {
                    assertEquals(card.title, onList[card.anime.id], card.status)
                }
            }
            assertTrue(
                withDetails
                    .last()
                    .page.chain
                    .any { !it.current && it.status != null },
            )
            scope.cancel()
        }

    // A title on the list that MAL gives no score: the List hands on whether its page was read.
    @Test
    fun `a list title MAL gives no score shows its dash in the first frame once its page was read`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val id = FixtureAnime.premiereTimeLater.id
            val messages = ShellMessages(scope, graph.list)
            val list =
                ListViewModel(
                    graph.list,
                    graph.anime,
                    graph.airing,
                    graph.session,
                    graph.connection,
                    graph.preferences,
                    graph.clock,
                    graph.titleLanguage,
                    SavedStateHandle(),
                    messages,
                    graph.background,
                )
            showing(list.state, list.shown)
            advanceUntilIdle()

            fun firstFrame(): MalScore {
                graph.readsHeld = true
                val title = title(graph, id, SavedStateHandle(), messages, checkNotNull(list.summaryOf(id)))
                return (title.state.value as TitleState.Shown).page.score.also { graph.readsHeld = false }
            }
            assertEquals("never read", MalScore.NotKnownYet, firstFrame())
            assertEquals(Outcome.Success(Unit), graph.anime.refresh(id))
            advanceUntilIdle()
            assertEquals("read before", MalScore.None, firstFrame())
            scope.cancel()
        }

    // The page reads the entries of the titles it shows in one read: itself, its related titles and its watch order.
    @Test
    fun `the page reads the list entries of the titles it shows in one read, not one per title and not the list`() =
        test { s ->
            val shown = setOf(FixtureAnime.exactToWatch.id) + FixtureDetails.full.related.map { it.anime.id } + chain
            assertEquals(shown, s.graph.entryQueries.last())
            assertEquals(emptySet<AnimeId>(), s.graph.entriesRead)
            assertEquals(0, s.graph.wholeListReads)
        }

    @Test
    fun `a failed pulled refresh with the details shown keeps the page and says so`() =
        test { s ->
            s.graph.demo.server.offline.value = true
            s.title.onEvent(TitleEvent.Refresh)
            advanceUntilIdle()
            assertEquals(FixtureDetails.full, s.shown.page.details)
            assertEquals(DetailsWait.Brief, s.shown.detailsWait)
            assertEquals(false, s.shown.refreshing)
            assertEquals(ShellMessage(ShellMessage.Text.RefreshFailed(DataError.NoConnection)), s.message)
        }

    @Test
    fun `A12 a title outside the list shows exact airing once shown, and a pull asks for it again however fresh`() =
        test(id = FixtureAnime.notOnListAiring.id) { s ->
            val anime = FixtureAnime.notOnListAiring
            val source = s.graph.demo.airingSource
            val now = s.graph.clock.instant()
            assertEquals(listOf(setOf(anime.id)), source.requests)
            assertEquals(titleAiring(anime, null, Fixtures.reference.airing[anime.id], now).phase, s.shown.page.airing)
            assertEquals(AiredCount.Exact(7), (s.shown.page.airing as AiringPhase.Aired).aired)

            val schedule = Fixtures.reference.schedules.getValue(anime.id)
            val moved =
                schedule.copy(
                    episodes =
                        schedule.episodes.map {
                            if (it.number ==
                                8
                            ) {
                                it.copy(airsAt = now.minusSeconds(HOUR))
                            } else {
                                it
                            }
                        },
                )
            source.schedules += anime.id to moved
            s.title.onEvent(TitleEvent.Refresh)
            advanceUntilIdle()
            assertEquals(2, source.requests.size)
            assertEquals(AiredCount.Exact(8), (s.shown.page.airing as AiringPhase.Aired).aired)
            assertEquals(false, s.shown.refreshing)
            assertNull(s.message)
        }

    @Test
    fun `a page opened with its title known asks for its airing beside its details, not after them`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            graph.titlesUnstored.value = true
            val anime = FixtureAnime.notOnListAiring
            val summary = TitleSummary(anime, null, null, graph.session.observeSession().first(), TitleLanguage.Romaji)
            val title = title(graph, anime.id, SavedStateHandle(), ShellMessages(scope, graph.list), summary)
            showing(title.state, title.shown)
            runCurrent()
            assertEquals(listOf(setOf(anime.id)), graph.demo.airingSource.requests)
            assertEquals(emptyList<AnimeId>(), graph.refreshed)
            advanceUntilIdle()
            scope.cancel()
        }

    @Test
    fun `a tracked title's page shows the List's own result, as its row does`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val messages = ShellMessages(scope, graph.list)
            val list =
                ListViewModel(
                    graph.list,
                    graph.anime,
                    graph.airing,
                    graph.session,
                    graph.connection,
                    graph.preferences,
                    graph.clock,
                    graph.titleLanguage,
                    SavedStateHandle(),
                    messages,
                    graph.background,
                )
            showing(list.state, list.shown)
            advanceUntilIdle()
            for (anime in listOf(FixtureAnime.exactToWatch, FixtureAnime.estimatedToWatch, FixtureAnime.premiereTimeSoon)) {
                val title = title(graph, anime.id, SavedStateHandle(), messages)
                val screen = showing(title.state, title.shown)
                advanceUntilIdle()
                val row = checkNotNull(list.summaryOf(anime.id))
                assertSame(anime.titles.romaji, row.airing, title.summaryOf(anime.id)?.airing)
                val page = (title.state.value as TitleState.Shown).page
                assertEquals(
                    anime.titles.romaji,
                    titleAiring(anime, row.entry?.values, row.airing, graph.clock.instant()).phase,
                    page.airing,
                )
                screen.cancel()
            }
            scope.cancel()
        }

    @Test
    fun `with AniList failing a page shows the estimate and no message, also after a pull`() =
        test(id = FixtureAnime.notOnListAiring.id, before = { demo.airingSource.failure = DataError.ServerError }) { s ->
            assertEquals(AiredCount.Estimated(7), (s.shown.page.airing as AiringPhase.Aired).aired)
            assertNull(s.message)
            s.title.onEvent(TitleEvent.Refresh)
            advanceUntilIdle()
            assertEquals(2, s.graph.demo.airingSource.requests.size)
            assertEquals(AiredCount.Estimated(7), (s.shown.page.airing as AiringPhase.Aired).aired)
            assertNull(s.message)
        }

    // Section 6.2: the airing is a part of the page, read again at its next pull.
    @Test
    fun `a failed airing read shows the page without its airing and no message, and a Retry or a pull reads it again`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val failing = MutableStateFlow(true)
            val airing =
                object : AiringRepository by graph.airing {
                    override fun observePageAiring(page: Anime) =
                        combine(graph.airing.observePageAiring(page), failing) { airing, failing ->
                            if (failing) throw DataException(DataError.StorageError)
                            airing
                        }
                }
            val messages = ShellMessages(scope, graph.list)
            val anime = FixtureAnime.exactToWatch
            val title =
                TitleViewModel(
                    anime.id,
                    graph.anime,
                    graph.list,
                    airing,
                    graph.session,
                    graph.connection,
                    graph.clock,
                    graph.titleLanguage,
                    SavedStateHandle(),
                    messages,
                )
            showing(title.state, title.shown)
            advanceUntilIdle()
            val entry = Fixtures.reference.entries.single { it.anime.id == anime.id }
            val shown = { title.state.value as TitleState.Shown }
            val unread = titleAiring(anime, entry.values, null as Airing?, graph.clock.instant()).phase
            assertEquals(unread, shown().page.airing)
            assertEquals(FixtureDetails.full, shown().page.details)
            assertNull(messages.current.value)

            val expected = titleAiring(anime, entry.values, Fixtures.reference.airing.getValue(anime.id), graph.clock.instant()).phase
            for (again in listOf(TitleEvent.Retry, TitleEvent.Refresh)) {
                failing.value = false
                advanceUntilIdle()
                assertEquals("$again", unread, shown().page.airing)
                title.onEvent(again)
                advanceUntilIdle()
                assertEquals("$again", expected, shown().page.airing)
                assertNull(messages.current.value)
                failing.value = true
                advanceUntilIdle()
                assertEquals("$again", unread, shown().page.airing)
            }
            scope.cancel()
        }

    @Test
    fun `a pull's indicator ends with the details while AniList does not answer, and the answer updates the page when it lands`() =
        test(id = FixtureAnime.notOnListAiring.id) { s ->
            val anime = FixtureAnime.notOnListAiring
            val source = s.graph.demo.airingSource
            val schedule = Fixtures.reference.schedules.getValue(anime.id)
            val now = s.graph.clock.instant()
            source.schedules +=
                anime.id to
                schedule.copy(episodes = schedule.episodes.map { if (it.number == 8) it.copy(airsAt = now.minusSeconds(HOUR)) else it })
            val answer = CompletableDeferred<Unit>()
            source.holding = answer
            s.title.onEvent(TitleEvent.Refresh)
            advanceUntilIdle()
            assertEquals(2, source.requests.size)
            assertEquals(false, s.shown.refreshing)
            assertEquals(DetailsWait.Brief, s.shown.detailsWait)
            assertEquals(AiredCount.Exact(7), (s.shown.page.airing as AiringPhase.Aired).aired)
            assertNull(s.message)
            answer.complete(Unit)
            advanceUntilIdle()
            assertEquals(AiredCount.Exact(8), (s.shown.page.airing as AiringPhase.Aired).aired)
        }

    // The page's own airing ask, which AniList never answers, does not hold a walk a short hide cut.
    @Test
    fun `a page shown again within its stop timeout mid-walk finishes its chain while AniList does not answer`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY, airingStored = false))
            graph.demo.airingSource.holding = CompletableDeferred()
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            var screen = showing(title.state, title.shown)
            advanceTimeBy(DETAILS_LATENCY.inWholeMilliseconds + 1)
            runCurrent()
            assertEquals(listOf(setOf(FixtureAnime.exactToWatch.id)), graph.demo.airingSource.requests)
            screen.cancel()
            runCurrent()
            advanceTimeBy(ROTATION_MILLIS)
            screen = showing(title.state, title.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(ownAndChain, graph.refreshed)
            screen.cancel()
            title.viewModelScope.cancel()
            scope.cancel()
        }

    // A12's common case: a page whose details are still fresh asks for its airing alone, once it is stale, never on a rotation.
    @Test
    fun `a page with fresh details asks for its stale airing when shown, and nothing on a rotation`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val clock = MovingClock(Fixtures.reference.now, FixtureTime.zone)
            val graph = TestGraph(Demo(Fixtures.reference, scope, clock = clock))
            val anime = FixtureAnime.notOnListAiring
            val title = title(graph, anime.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            val requests = { graph.demo.airingSource.requests.size }
            var screen = showing(title.state, title.shown)
            advanceUntilIdle()
            assertEquals(1, requests())
            val loads = graph.refreshes

            screen.cancel()
            runCurrent()
            advanceTimeBy(ROTATION_MILLIS)
            screen = showing(title.state, title.shown)
            advanceUntilIdle()
            assertEquals(1, requests())

            screen.cancel()
            runCurrent()
            advanceTimeBy(STOPPED_AFTER_MILLIS)
            runCurrent()
            clock.instant = Fixtures.reference.now.plus(Duration.ofMinutes(20))
            screen = showing(title.state, title.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(2, requests())
            assertEquals(loads, graph.refreshes)
            screen.cancel()
            scope.cancel()
        }

    // Opened from Search: no title is stored before the details, so the page asks and reads with the opener's.
    @Test
    fun `a page opened with a summary of a title not stored shows the exact airing fetched for it`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope).apply { titlesUnstored.value = true }
            val anime = FixtureAnime.notOnListAiring
            val summary = TitleSummary(anime, null, null, graph.session.observeSession().first(), TitleLanguage.Romaji)
            val title = title(graph, anime.id, SavedStateHandle(), ShellMessages(scope, graph.list), summary)
            showing(title.state, title.shown)
            advanceUntilIdle()
            assertEquals(AiredCount.Exact(7), ((title.state.value as TitleState.Shown).page.airing as AiringPhase.Aired).aired)
            scope.cancel()
        }

    // Signed out, the live graph refuses every airing ask as for a list that ended; the demo has no such gate.
    @Test
    fun `signed out, a pull whose airing ask is refused shows nothing of it and ends with the details`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            graph.session.signOut()
            advanceUntilIdle()
            val ended = Outcome.Failure(DataError.ListEnded)
            val airing =
                object : AiringRepository by graph.airing {
                    override suspend fun refresh(page: Anime) = ended

                    override suspend fun refreshStale(page: Anime) = ended
                }
            val messages = ShellMessages(scope, graph.list)
            val title =
                TitleViewModel(
                    FixtureAnime.notOnListAiring.id,
                    graph.anime,
                    graph.list,
                    airing,
                    graph.session,
                    graph.connection,
                    graph.clock,
                    graph.titleLanguage,
                    SavedStateHandle(),
                    messages,
                )
            showing(title.state, title.shown)
            advanceUntilIdle()
            val loads = graph.refreshes
            title.onEvent(TitleEvent.Refresh)
            advanceUntilIdle()
            assertEquals(loads + 1, graph.refreshes)
            val shown = title.state.value as TitleState.Shown
            assertEquals(false, shown.refreshing)
            assertEquals(DetailsWait.Brief, shown.detailsWait)
            assertNull(messages.current.value)
            scope.cancel()
        }

    @Test
    fun `the session is unknown, not signed out, until it is read`() = test(settle = false) { s -> assertNull(s.title.state.value.session) }

    @Test
    fun `an unknown title is not found`() =
        test(id = AnimeId(999_999_999)) { s ->
            assertEquals(DataError.NotFound, (s.state as TitleState.Failed).error)
        }

    @Test
    fun `the session reaches the page's state`() =
        test { s ->
            assertEquals(Fixtures.reference.session, s.state.session)
            s.graph.demo.server.sessionExpired.value = true
            advanceUntilIdle()
            assertTrue(s.state.sessionExpired)
        }

    @Test
    fun `the events the route handles change nothing here`() =
        test { s ->
            val before = s.state
            listOf(
                TitleEvent.Back,
                TitleEvent.OpenOnMal,
                TitleEvent.Share,
                TitleEvent.Edit,
                TitleEvent.OpenRelated(FixtureAnime.prequel.id),
                TitleEvent.SeeAllRelated,
                TitleEvent.OpenDetails,
                TitleEvent.OpenRecommendations,
                TitleEvent.SignIn,
            ).forEach(s.title::onEvent)
            advanceUntilIdle()
            assertEquals(before, s.state)
        }

    @Test
    fun `a wait for the details shows its indicator only once it has lasted a second`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            showing(title.state, title.shown)
            val shown = { title.state.value as TitleState.Shown }
            runCurrent()
            assertNull(shown().page.details)
            assertEquals(DetailsWait.Brief, shown().detailsWait)
            advanceTimeBy(PATIENCE_MILLIS - 1)
            runCurrent()
            assertEquals(DetailsWait.Brief, shown().detailsWait)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(DetailsWait.Loading, shown().detailsWait)
            assertNull(shown().page.details)
            advanceUntilIdle()
            assertEquals(FixtureDetails.full, shown().page.details)
            scope.cancel()
        }

    @Test
    fun `the page reads its sources only while it is shown, and shows what changed meanwhile when it is shown again`() =
        test { s ->
            assertTrue(s.graph.readers > 0)
            s.screen.cancel()
            advanceTimeBy(STOPPED_AFTER_MILLIS)
            runCurrent()
            assertEquals(0, s.graph.readers)
            s.graph.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            advanceUntilIdle()
            assertEquals(0, s.graph.readers)
            s.screen = showing(s.title.state, s.title.shown)
            assertEquals(13, s.watched())
            assertTrue(s.graph.readers > 0)
        }

    @Test
    fun `a search title shown again during sign-in reads details for the new session once`() {
        for ((retireWhileShown, replaced) in listOf(true to true, true to false, false to true, false to false)) {
            runTest(dispatcher) {
                val scope = foregroundScope()
                val graph = TestGraph.over(scope).apply { titlesUnstored.value = true }
                val sessions = MutableStateFlow<Session>(Session.SignedOut)
                val session =
                    object : SessionRepository by graph.session {
                        override fun observeSession() = sessions
                    }
                val anime = FixtureAnime.exactToWatch
                val retired = CompletableDeferred<Unit>()
                val replacement = CompletableDeferred<Unit>()
                var freshness: CompletableDeferred<Unit>? = null
                val owners = mutableListOf<Session>()
                val repository =
                    object : AnimeRepository by graph.anime {
                        override fun observeRefreshedAt(id: AnimeId) = graph.anime.observeRefreshedAt(id).onStart { freshness?.await() }

                        override suspend fun refresh(id: AnimeId): Outcome<Unit> {
                            if (id != anime.id) return graph.anime.refresh(id)
                            owners += sessions.value
                            if (owners.size == 1) {
                                retired.await()
                                return Outcome.Failure(DataError.ListEnded)
                            }
                            check(owners.size == 2)
                            replacement.await()
                            return if (replaced) {
                                graph.anime.refresh(id).also { graph.titlesUnstored.value = false }
                            } else {
                                Outcome.Failure(DataError.ListEnded)
                            }
                        }
                    }
                val messages = ShellMessages(scope, graph.list)
                val title =
                    TitleViewModel(
                        anime.id,
                        repository,
                        graph.list,
                        graph.airing,
                        session,
                        graph.connection,
                        graph.clock,
                        graph.titleLanguage,
                        SavedStateHandle(),
                        messages,
                        TitleSummary(anime, null, null, Session.SignedOut, TitleLanguage.Romaji),
                    )
                val screen = showing(title.state, title.shown)
                runCurrent()
                assertEquals(listOf(Session.SignedOut), owners)

                screen.cancel()
                runCurrent()
                val signedIn = Session.SignedIn(SignInId("new-sign-in"))
                sessions.value = signedIn
                if (!retireWhileShown) {
                    retired.complete(Unit)
                    runCurrent()
                    assertEquals(listOf(Session.SignedOut), owners)
                    assertNull(messages.current.value)
                }
                if (!retireWhileShown && !replaced) {
                    advanceTimeBy(STOPPED_AFTER_MILLIS)
                    val held = CompletableDeferred<Unit>()
                    freshness = held
                    val reopened = showing(title.state, title.shown)
                    runCurrent()
                    assertEquals(listOf(Session.SignedOut), owners)
                    reopened.cancel()
                    runCurrent()
                    held.complete(Unit)
                    runCurrent()
                    assertEquals(listOf(Session.SignedOut), owners)
                    advanceTimeBy(STOPPED_AFTER_MILLIS)
                }
                showing(title.state, title.shown)
                runCurrent()

                if (retireWhileShown) {
                    assertEquals(listOf(Session.SignedOut), owners)
                    retired.complete(Unit)
                    runCurrent()
                }
                assertEquals(listOf(Session.SignedOut, signedIn), owners)
                assertNull(messages.current.value)
                assertEquals(DetailsWait.Brief, (title.state.value as TitleState.Shown).detailsWait)

                replacement.complete(Unit)
                advanceUntilIdle()
                val shown = title.state.value as TitleState.Shown
                assertEquals(signedIn, shown.session)
                assertEquals(2, owners.size)
                if (replaced) {
                    assertEquals(FixtureDetails.full, shown.page.details)
                    assertNull(messages.current.value)
                } else {
                    assertEquals(DetailsWait.Failed(DataError.ListEnded), shown.detailsWait)
                }
                scope.cancel()
            }
        }
    }

    @Test
    fun `a title hidden during its first freshness check loads once on a short return`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val id = FixtureAnime.exactToWatch.id
            val initial = CompletableDeferred<Unit>()
            val resumed = CompletableDeferred<Unit>()
            var freshnessReads = 0
            val repository =
                object : AnimeRepository by graph.anime {
                    override fun observeRefreshedAt(id: AnimeId) =
                        graph.anime.observeRefreshedAt(id).onStart {
                            when (++freshnessReads) {
                                1 -> initial.await()
                                2 -> resumed.await()
                                else -> Unit
                            }
                        }
                }
            val title = title(graph, id, SavedStateHandle(), ShellMessages(scope, graph.list), repository = repository)
            val first = showing(title.state, title.shown)
            runCurrent()
            assertEquals(1, freshnessReads)
            first.cancel()
            runCurrent()
            initial.complete(Unit)
            runCurrent()
            assertEquals(0, graph.refreshes)

            val second = showing(title.state, title.shown)
            runCurrent()
            assertEquals(2, freshnessReads)
            second.cancel()
            runCurrent()
            showing(title.state, title.shown)
            runCurrent()
            assertEquals(2, freshnessReads)
            resumed.complete(Unit)
            advanceUntilIdle()
            assertEquals(1, graph.refreshed.count { it == id })
            assertEquals(FixtureDetails.full, (title.state.value as TitleState.Shown).page.details)
            scope.cancel()
        }

    @Test
    fun `the details are refreshed once, not again when the page is shown again while they are fresh`() =
        test { s ->
            assertEquals(FixtureDetails.full, s.shown.page.details)
            assertEquals(1, s.graph.refreshed.count { it == FixtureAnime.exactToWatch.id })
            s.screen.cancel()
            advanceTimeBy(STOPPED_AFTER_MILLIS)
            runCurrent()
            assertEquals(0, s.graph.readers)
            s.screen = showing(s.title.state, s.title.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(1, s.graph.refreshed.count { it == FixtureAnime.exactToWatch.id })
            assertEquals(FixtureDetails.full, s.shown.page.details)
        }

    private val chain = listOf(FixtureAnime.prequel, FixtureAnime.exactToWatch, FixtureAnime.premiereYear).map { it.id }

    private fun TitleState.chain() = (this as TitleState.Shown).page.chain.map { it.anime.id }

    // One request per title of the chain, the nearest first and a sequel before a prequel, after the page's own.
    @Test
    fun `a chain is walked once, one request per title, and read from the store afterwards`() =
        test { s ->
            val walked = listOf(FixtureAnime.exactToWatch, FixtureAnime.premiereYear, FixtureAnime.prequel).map { it.id }
            assertEquals(walked, s.graph.refreshed)
            assertEquals(chain, s.state.chain())
            assertEquals(chain.toSet(), s.graph.detailQueries.last())
            s.screen.cancel()
            advanceTimeBy(STOPPED_AFTER_MILLIS)
            runCurrent()
            s.screen = showing(s.title.state, s.title.shown)
            runCurrent()
            advanceUntilIdle()
            val again = title(s.graph, FixtureAnime.premiereYear.id, SavedStateHandle(), s.messages)
            showing(again.state, again.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(walked, s.graph.refreshed)
            assertEquals(chain, s.state.chain())
            assertEquals(chain, again.state.value.chain())
        }

    @Test
    fun `nothing is fetched for a title that has no sequel or prequel`() =
        test(id = FixtureAnime.exactCaughtUp.id) { s ->
            assertEquals(listOf(FixtureAnime.exactCaughtUp.id), s.graph.refreshed)
            assertEquals(emptyList<AnimeId>(), s.state.chain())
        }

    // The walk stops at the failed title and the page keeps what the store tells, with no message; the next refresh
    // goes on from there, asking again only for what is not stored or is stale.
    @Test
    fun `a failure in the chain leaves the page as it was`() =
        test(before = { refreshFails.value = setOf(FixtureAnime.premiereYear.id) }) { s ->
            assertEquals(listOf(FixtureAnime.exactToWatch.id, FixtureAnime.premiereYear.id), s.graph.refreshed)
            assertEquals(chain, s.state.chain())
            assertEquals(FixtureDetails.full, s.shown.page.details)
            assertEquals(false, s.shown.chainLoading)
            assertEquals(false, s.shown.refreshing)
            assertNull(s.message)
            s.graph.refreshFails.value = emptySet()
            s.title.onEvent(TitleEvent.Refresh)
            advanceUntilIdle()
            assertEquals(
                listOf(
                    FixtureAnime.exactToWatch,
                    FixtureAnime.premiereYear,
                    FixtureAnime.exactToWatch,
                    FixtureAnime.premiereYear,
                    FixtureAnime.prequel,
                ).map { it.id },
                s.graph.refreshed,
            )
            assertEquals(chain, s.state.chain())
        }

    @Test
    fun `a failed walk is taken up again when the page is shown again, without the page's own fresh title`() =
        test(before = { refreshFails.value = setOf(FixtureAnime.prequel.id) }) { s ->
            s.graph.refreshFails.value = emptySet()
            s.screen.cancel()
            advanceTimeBy(STOPPED_AFTER_MILLIS)
            runCurrent()
            s.screen = showing(s.title.state, s.title.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(
                listOf(FixtureAnime.exactToWatch, FixtureAnime.premiereYear, FixtureAnime.prequel, FixtureAnime.prequel).map { it.id },
                s.graph.refreshed,
            )
        }

    private val ownAndChain = listOf(FixtureAnime.exactToWatch, FixtureAnime.premiereYear, FixtureAnime.prequel).map { it.id }

    // The walk asks for the third season the moment the page's own details arrive; the page is left for that season.
    @Test
    fun `a page left for its sequel stops its walk, so no title is asked twice`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            val messages = ShellMessages(scope, graph.list)
            val first = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), messages)
            val firstShown = showing(first.state, first.shown)
            advanceTimeBy(DETAILS_LATENCY.inWholeMilliseconds + 1)
            runCurrent()
            assertEquals(FixtureDetails.full, (first.state.value as TitleState.Shown).page.details)
            firstShown.cancel()
            val next = title(graph, FixtureAnime.premiereYear.id, SavedStateHandle(), messages)
            showing(next.state, next.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(listOf(FixtureAnime.exactToWatch, FixtureAnime.premiereYear, FixtureAnime.prequel).map { it.id }, graph.refreshed)
            assertEquals(chain, next.state.value.chain())
            scope.cancel()
        }

    @Test
    fun `a page left mid-walk asks nothing more, and its next show goes on without asking again for what is stored`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            var screen = showing(title.state, title.shown)
            advanceTimeBy(2 * DETAILS_LATENCY.inWholeMilliseconds + 1)
            runCurrent()
            assertEquals(ownAndChain.take(2), graph.refreshed)
            screen.cancel()
            advanceTimeBy(1.minutes.inWholeMilliseconds)
            runCurrent()
            assertEquals(ownAndChain.take(2), graph.refreshed)
            screen = showing(title.state, title.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(ownAndChain, graph.refreshed)
            assertEquals(chain, title.state.value.chain())
            screen.cancel()
            scope.cancel()
        }

    // A sign-out in another tab empties the stores while this page is in that tab's stack, no longer shown.
    @Test
    fun `a page that stops being shown mid-walk writes nothing more to the store, as across a sign-out`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            val screen = showing(title.state, title.shown)
            advanceTimeBy(DETAILS_LATENCY.inWholeMilliseconds + 1)
            runCurrent()
            screen.cancel()
            runCurrent()
            graph.session.signOut()
            advanceTimeBy(1.minutes.inWholeMilliseconds)
            runCurrent()
            assertEquals(ownAndChain.take(1), graph.refreshed)
            assertNull(graph.anime.observeDetails(FixtureAnime.premiereYear.id).first())
            assertNull(graph.anime.observeDetails(FixtureAnime.prequel.id).first())
            scope.cancel()
        }

    // A rotation mid-walk: the page is shown again within its stop timeout, so nothing but the walk itself resumes it.
    // The title asked for when the page was hidden is asked again, as the hide cancelled it.
    @Test
    fun `a page shown again within its stop timeout mid-walk finishes its chain`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            var screen = showing(title.state, title.shown)
            advanceTimeBy(DETAILS_LATENCY.inWholeMilliseconds + 1)
            runCurrent()
            screen.cancel()
            runCurrent()
            advanceTimeBy(ROTATION_MILLIS)
            screen = showing(title.state, title.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(ownAndChain, graph.refreshed)
            assertEquals(
                listOf(FixtureAnime.exactToWatch, FixtureAnime.premiereYear, FixtureAnime.premiereYear, FixtureAnime.prequel).map {
                    it.id
                },
                graph.requested,
            )
            screen.cancel()
            scope.cancel()
        }

    @Test
    fun `a page hidden before its own details arrive does not walk while hidden, and walks on its next show`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            var screen = showing(title.state, title.shown)
            advanceTimeBy(1.seconds.inWholeMilliseconds)
            runCurrent()
            screen.cancel()
            advanceTimeBy(1.minutes.inWholeMilliseconds)
            runCurrent()
            assertEquals(ownAndChain.take(1), graph.requested)
            screen = showing(title.state, title.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(ownAndChain, graph.requested)
            screen.cancel()
            scope.cancel()
        }

    // A store emptied while the page was hidden (a sign-out) holds not even the page's own page: a walk resumed then
    // reads no chain, and does not count as done, so the next show walks it.
    @Test
    fun `a walk that finds the page's own page gone is not done, and the next show walks the chain`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            var screen = showing(title.state, title.shown)
            advanceTimeBy(DETAILS_LATENCY.inWholeMilliseconds + 1)
            runCurrent()
            screen.cancel()
            runCurrent()
            graph.titlesUnstored.value = true
            advanceTimeBy(ROTATION_MILLIS)
            screen = showing(title.state, title.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(ownAndChain.take(1), graph.refreshed)
            screen.cancel()
            graph.titlesUnstored.value = false
            advanceTimeBy(1.minutes.inWholeMilliseconds)
            runCurrent()
            screen = showing(title.state, title.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(ownAndChain, graph.refreshed)
            screen.cancel()
            scope.cancel()
        }

    // Shown again after a long absence with a cut walk and a stale page of its own: the page's own refresh, then the
    // walk, never side by side.
    @Test
    fun `a cut walk shown again past its stop timeout over a stale page asks for each title once, after the page's own`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val clock = MovingClock(Fixtures.reference.now, FixtureTime.zone)
            val graph = TestGraph(Demo(Fixtures.reference, scope, DETAILS_LATENCY, clock))
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            var screen = showing(title.state, title.shown)
            advanceTimeBy(DETAILS_LATENCY.inWholeMilliseconds + 1)
            runCurrent()
            screen.cancel()
            advanceTimeBy(1.minutes.inWholeMilliseconds)
            runCurrent()
            clock.instant += Duration.ofHours(7)
            val before = graph.requested.size
            screen = showing(title.state, title.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(ownAndChain, graph.requested.drop(before))
            assertEquals(ownAndChain.take(1) + ownAndChain, graph.refreshed)
            screen.cancel()
            scope.cancel()
        }

    // Freshness as for any page: past six hours only the airing title itself is stale, past a day the chain too.
    @Test
    fun `a stale stored page of the chain is asked for again and a fresh one is not`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val clock = MovingClock(Fixtures.reference.now, FixtureTime.zone)
            val graph = TestGraph(Demo(Fixtures.reference, scope, kotlin.time.Duration.ZERO, clock))
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            showing(title.state, title.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(ownAndChain, graph.refreshed)
            clock.instant += Duration.ofHours(7)
            title.onEvent(TitleEvent.Refresh)
            advanceUntilIdle()
            assertEquals(ownAndChain + FixtureAnime.exactToWatch.id, graph.refreshed)
            clock.instant += Duration.ofHours(18)
            title.onEvent(TitleEvent.Refresh)
            advanceUntilIdle()
            assertEquals(ownAndChain + FixtureAnime.exactToWatch.id + ownAndChain, graph.refreshed)
            scope.cancel()
        }

    @Test
    fun `a walk shows its indicator only once it has lasted a second, and never once it has ended`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference, scope, latency = DETAILS_LATENCY))
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            showing(title.state, title.shown)
            val shown = { title.state.value as TitleState.Shown }
            advanceTimeBy(DETAILS_LATENCY.inWholeMilliseconds)
            runCurrent()
            assertEquals(FixtureDetails.full, shown().page.details)
            assertEquals(false, shown().chainLoading)
            advanceTimeBy(PATIENCE_MILLIS - 1)
            runCurrent()
            assertEquals(false, shown().chainLoading)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(true, shown().chainLoading)
            advanceUntilIdle()
            assertEquals(false, shown().chainLoading)
            assertEquals(chain, title.state.value.chain())
            scope.cancel()
        }

    @Test
    fun `nothing is read or refreshed before the page is first shown`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list))
            advanceUntilIdle()
            assertEquals(0, graph.readers)
            assertEquals(0, graph.refreshes)
            assertEquals(TitleState.Loading(null), title.state.value)
            showing(title.state, title.shown)
            runCurrent()
            assertTrue(graph.readers > 0)
            advanceUntilIdle()
            assertEquals(listOf(FixtureAnime.exactToWatch, FixtureAnime.premiereYear, FixtureAnime.prequel).map { it.id }, graph.refreshed)
            scope.cancel()
        }

    // Section 6.2: opened from a row, the page has the summary before the store answers.
    @Test
    fun `a page opened with a summary shows it at once, before the store answers`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val summary = summary(graph)
            graph.readsHeld = true
            val title = title(graph, FixtureAnime.exactToWatch.id, SavedStateHandle(), ShellMessages(scope, graph.list), summary)
            val first = title.state.value as TitleState.Shown
            assertEquals(FixtureAnime.exactToWatch, first.page.anime)
            assertEquals(12, first.page.entry?.watchedEpisodes)
            assertNull(first.page.details)
            showing(title.state, title.shown)
            advanceTimeBy(PATIENCE_MILLIS - 1)
            runCurrent()
            val held = (title.state.value as TitleState.Shown).page
            assertEquals(first.page.entry, held.entry)
            assertNull(held.details)
            graph.readsHeld = false
            advanceUntilIdle()
            assertEquals(FixtureDetails.full, (title.state.value as TitleState.Shown).page.details)
            scope.cancel()
        }

    // A title from a related row is not stored yet: the page stays, and a failed refresh stands in for its details.
    @Test
    fun `a page opened with a summary keeps it while the store does not hold the title, and after a failed refresh`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope).apply { titlesUnstored.value = true }
            val anime = FixtureAnime.notOnListAiring
            val summary = TitleSummary(anime, null, null, graph.session.observeSession().first(), TitleLanguage.Romaji)
            val messages = ShellMessages(scope, graph.list)
            val title = title(graph, anime.id, SavedStateHandle(), messages, summary)
            showing(title.state, title.shown)
            advanceUntilIdle()
            assertEquals(anime, (title.state.value as TitleState.Shown).page.anime)
            assertNull(messages.current.value)

            graph.demo.server.offline.value = true
            title.onEvent(TitleEvent.Retry)
            advanceUntilIdle()
            val shown = title.state.value as TitleState.Shown
            assertEquals(anime, shown.page.anime)
            assertEquals(DetailsWait.Failed(DataError.NoConnection), shown.detailsWait)
            assertNull(messages.current.value)
            scope.cancel()
        }

    // A related row knows less of a title than the list entry and the store do, which win as soon as they are known.
    @Test
    fun `the list entry's and the store's title win over a related row's, also for the summary the page hands on`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val entries =
                graph.list
                    .observeEntries()
                    .first()
                    .associateBy { it.anime.id }
            val full = FixtureAnime.exactToWatch
            val partial = full.copy(meanScore = null, rank = null, malEpisodes = null)
            val details = FixtureDetails.all.single { it.id == FixtureAnime.premiereYear.id }
            val fromRow =
                details.copy(related = details.related.map { if (it.anime.id == full.id) it.copy(anime = partial) else it })
            val session = graph.session.observeSession().first()
            val page = pageSummary(fromRow, entries, graph.airing.observeAiring().first())
            val anime = FixtureAnime.premiereYear
            val premiere = TitleSummary(anime, entries[anime.id], null, session, TitleLanguage.Romaji, page)
            graph.readsHeld = true
            val parent = title(graph, anime.id, SavedStateHandle(), ShellMessages(scope, graph.list), premiere)
            assertTrue(fromRow.related.any { it.anime == partial })
            assertEquals(full, parent.summaryOf(full.id)?.anime)
            assertEquals(entries[full.id], parent.summaryOf(full.id)?.entry)

            val opened = TitleSummary(partial, entries[full.id], null, session, TitleLanguage.Romaji)
            val title = title(graph, full.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened)
            assertEquals(full, (title.state.value as TitleState.Shown).page.anime)
            graph.readsHeld = false
            graph.titlesUnstored.value = true
            showing(title.state, title.shown)
            advanceUntilIdle()
            assertEquals(full, (title.state.value as TitleState.Shown).page.anime)
            scope.cancel()
        }

    @Test
    fun `a missing list translation falls back to the row until a better stored title arrives`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val full = FixtureAnime.exactToWatch
            val older = full.copy(titles = full.titles.copy(english = null))
            val entry = checkNotNull(Fixtures.reference.entryFor(full.id)).copy(anime = older)
            val graph = TestGraph(Demo(Fixtures.reference.copy(entries = listOf(entry)), scope))
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            val stored = MutableStateFlow(older)
            val repository =
                object : AnimeRepository by graph.anime {
                    override fun observeAnime(id: AnimeId) = stored
                }
            val row = full.copy(titles = full.titles.copy(english = "Library II"), rank = null, malEpisodes = null)
            val summary = TitleSummary(row, entry, null, Fixtures.reference.session, TitleLanguage.English)
            val child = title(graph, full.id, SavedStateHandle(), ShellMessages(scope, graph.list), summary, repository)
            graph.demo.server.offline.value = true
            showing(child.state, child.shown)
            advanceUntilIdle()
            val shown = child.state.value as TitleState.Shown
            assertEquals(DetailsWait.Failed(DataError.NoConnection), shown.detailsWait)
            assertEquals(row.titles.english, shown.page.title)
            assertEquals(full.malEpisodes, shown.page.total)
            assertEquals(entry.values, shown.page.entry)
            stored.value = full
            runCurrent()
            assertEquals(full, (child.state.value as TitleState.Shown).page.anime)
            assertEquals(full, child.summaryOf(full.id)?.anime)
            scope.cancel()
        }

    @Test
    fun `a failed refresh keeps the tapped Japanese name over the unchanged list translation until the store updates it`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val full = FixtureAnime.exactToWatch
            val stored = MutableStateFlow(full)
            val refreshedAt = MutableStateFlow<Instant?>(null)
            val repository =
                object : AnimeRepository by graph.anime {
                    override fun observeAnime(id: AnimeId) = stored

                    override fun observeRefreshedAt(id: AnimeId) = refreshedAt
                }
            val row = full.copy(titles = full.titles.copy(japanese = "陽炎図書館 II", english = "Library II"), rank = null, malEpisodes = null)
            graph.preferences.setTitleLanguage(TitleLanguage.Japanese)
            val entry = graph.list.observeEntry(full.id).first()
            val opened = TitleSummary(row, entry, null, Fixtures.reference.session, TitleLanguage.Japanese)
            val child = title(graph, full.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened, repository)
            graph.refreshFails.value = setOf(full.id)
            graph.connectionSays.value = false
            showing(child.state, child.shown)
            advanceUntilIdle()

            fun page() = (child.state.value as TitleState.Shown).page
            assertEquals(DetailsWait.Failed(DataError.NoConnection), (child.state.value as TitleState.Shown).detailsWait)
            assertEquals(row.titles.japanese, page().title)
            assertEquals(full.malEpisodes, page().total)
            assertEquals(full.rank, page().anime.rank)
            graph.list.write(ListWrite.StepWatched(full, 1))
            advanceUntilIdle()
            assertEquals(13, page().entry?.watchedEpisodes)
            assertEquals(row.titles.japanese, page().title)
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            runCurrent()
            assertEquals(full.titles.english, page().title)
            graph.preferences.setTitleLanguage(TitleLanguage.Japanese)
            runCurrent()
            assertEquals(row.titles.japanese, page().title)
            stored.value = full.copy(titles = full.titles.copy(japanese = "陽炎図書館 第二期"))
            runCurrent()
            assertEquals(stored.value, page().anime)
            assertEquals(stored.value.titles.japanese, page().title)
            assertEquals(stored.value, child.summaryOf(full.id)?.anime)
            assertEquals(0, refreshedAt.subscriptionCount.value)
            stored.value = full
            runCurrent()
            assertEquals(full, page().anime)
            assertEquals(full.titles.japanese, page().title)
            scope.cancel()
        }

    @Test
    fun `a successful refresh can confirm the list translation even when the opening row disagrees`() = confirmedTranslation(fresh = false)

    @Test
    fun `a fresh page can confirm the list translation without a request`() = confirmedTranslation(fresh = true)

    private fun confirmedTranslation(fresh: Boolean) =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val full = FixtureAnime.exactToWatch
            val row = full.copy(titles = full.titles.copy(english = "Library II"), meanScore = 7.0, malEpisodes = 12, posterUrl = "row")
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            if (fresh) assertEquals(Outcome.Success(Unit), graph.anime.refresh(full.id))
            val entry = graph.list.observeEntry(full.id).first()
            val opened = TitleSummary(row, entry, null, Fixtures.reference.session, TitleLanguage.English)
            val child = title(graph, full.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened)
            assertEquals(row.titles.english, (child.state.value as TitleState.Shown).page.title)
            showing(child.state, child.shown)
            advanceUntilIdle()
            val page = (child.state.value as TitleState.Shown).page
            assertEquals(full, page.anime)
            assertEquals(full.titles.english, page.title)
            assertEquals(1, graph.requested.count { it == full.id })
            scope.cancel()
        }

    @Test
    fun `a short return from Details shows the name confirmed by refreshing an unchanged stale page`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val clock = MovingClock(Fixtures.reference.now, FixtureTime.zone)
            val graph = TestGraph(Demo(Fixtures.reference, scope, clock = clock))
            val full = FixtureAnime.exactToWatch
            assertEquals(Outcome.Success(Unit), graph.anime.refresh(full.id))
            clock.instant += Duration.ofHours(7)
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            val entry = graph.list.observeEntry(full.id).first()
            val row = full.copy(titles = full.titles.copy(english = "Library II"))
            val opened = TitleSummary(row, entry, null, Fixtures.reference.session, TitleLanguage.English)
            val parent = title(graph, full.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened)
            graph.refreshFails.value = setOf(full.id)
            graph.connectionSays.value = false
            val screen = showing(parent.state, parent.shown)
            advanceUntilIdle()

            fun page() = (parent.state.value as TitleState.Shown).page
            assertEquals(row.titles.english, page().title)
            assertEquals(page().title, page().chain.single { it.current }.title)
            assertEquals(full, page().anime)
            assertEquals(FixtureDetails.full, page().details)
            screen.cancel()
            runCurrent()
            graph.refreshFails.value = emptySet()
            val summary = checkNotNull(parent.summaryOf(full.id))
            assertEquals(page().title, summary.title)
            val details = DetailsViewModel(full.id, graph.anime, graph.session, graph.connection, graph.titleLanguage, clock, summary)
            val subScreen = showing(details.state, details.shown)
            advanceTimeBy(ROTATION_MILLIS)
            runCurrent()
            assertEquals(clock.instant, graph.anime.observeRefreshedAt(full.id).first())
            subScreen.cancel()
            showing(parent.state, parent.shown)
            runCurrent()
            assertEquals(listOf(full.id, full.id, full.id), graph.requested)
            assertEquals(full.titles.english, page().title)
            assertEquals(page().title, page().chain.single { it.current }.title)
            assertEquals(page().title, parent.summaryOf(full.id)?.title)
            scope.cancel()
        }

    @Test
    fun `Details keeps Romaji among the alternatives when only the opening row knows the English title`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val full = FixtureAnime.exactToWatch
            val stored = MutableStateFlow(full.copy(titles = full.titles.copy(english = null)))
            val repository =
                object : AnimeRepository by graph.anime {
                    override fun observeAnime(id: AnimeId) = stored
                }
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            assertEquals(Outcome.Success(Unit), repository.refresh(full.id))
            val opened = TitleSummary(full, null, null, Fixtures.reference.session, TitleLanguage.English)
            val parent = title(graph, full.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened, repository)
            showing(parent.state, parent.shown)
            advanceUntilIdle()
            val summary = checkNotNull(parent.summaryOf(full.id))
            assertEquals(full.titles.english, summary.anime.titles.english)
            graph.readsHeld = true
            val details = DetailsViewModel(full.id, repository, graph.session, graph.connection, graph.titleLanguage, graph.clock, summary)
            showing(details.state, details.shown)
            runCurrent()

            fun facts() = (details.state.value as DetailsState.Shown).facts
            assertTrue(Fact.RomajiTitle(full.titles.romaji) in facts())
            graph.readsHeld = false
            advanceUntilIdle()
            assertTrue(Fact.RomajiTitle(full.titles.romaji) in facts())
            assertTrue(facts().none { it is Fact.EnglishTitle })
            stored.value = full.copy(titles = full.titles.copy(english = "Library II"))
            graph.preferences.setTitleLanguage(TitleLanguage.Romaji)
            advanceUntilIdle()
            assertTrue(Fact.EnglishTitle("Library II") in facts())
            assertTrue(facts().none { it is Fact.RomajiTitle })
            scope.cancel()
        }

    @Test
    fun `a delayed stale translation cannot replace an unlisted search result after a failed refresh`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val row = FixtureAnime.notOnListAiring.copy(titles = FixtureAnime.notOnListAiring.titles.copy(english = "Search"))
            val cached = MutableStateFlow(row.copy(titles = row.titles.copy(english = "Cached")))
            val release = CompletableDeferred<Unit>()
            val repository =
                object : AnimeRepository by graph.anime {
                    override fun observeAnime(id: AnimeId) = cached.onStart { release.await() }
                }
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            graph.demo.server.offline.value = true
            val opened = TitleSummary(row, null, null, Fixtures.reference.session, TitleLanguage.English)
            val child = title(graph, row.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened, repository)
            showing(child.state, child.shown)
            runCurrent()
            assertEquals("Search", (child.state.value as TitleState.Shown).page.title)
            release.complete(Unit)
            advanceUntilIdle()
            val shown = child.state.value as TitleState.Shown
            assertEquals(DetailsWait.Failed(DataError.NoConnection), shown.detailsWait)
            assertEquals("Search", shown.page.title)
            assertEquals("Search", child.summaryOf(row.id)?.title)
            cached.value = row.copy(titles = row.titles.copy(english = "Updated"))
            runCurrent()
            assertEquals("Updated", (child.state.value as TitleState.Shown).page.title)
            scope.cancel()
        }

    @Test
    fun `A1 a sync inserts a previously absent search title with the list arriving first`() = insertWhileOpen(storeFirst = false)

    @Test
    fun `A1 a sync inserts a previously absent search title with the store arriving first`() = insertWhileOpen(storeFirst = true)

    private fun insertWhileOpen(storeFirst: Boolean) =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val fixtures = Fixtures.reference.copy(entries = emptyList())
            val graph = TestGraph(Demo(fixtures, scope), lateObservers = storeFirst)
            val synced = FixtureAnime.exactToWatch
            val row = synced.copy(titles = synced.titles.copy(english = null), malEpisodes = 12, meanScore = 7.0, posterUrl = "old")
            val opened = TitleSummary(row, null, null, fixtures.session, TitleLanguage.English)
            val release = CompletableDeferred<Unit>()
            val store = graph.demo.store
            val repository =
                object : AnimeRepository by graph.anime {
                    override fun observeAnime(id: AnimeId) =
                        store
                            .observeEntry(id)
                            .map { it?.anime }
                            .onEach { if (!storeFirst && it != null) release.await() }
                }
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            graph.refreshFails.value = setOf(row.id)
            graph.connectionSays.value = false
            val child = title(graph, row.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened, repository)
            showing(child.state, child.shown)
            advanceUntilIdle()

            fun shown() = child.state.value as TitleState.Shown
            assertEquals(DetailsWait.Failed(DataError.NoConnection), shown().detailsWait)
            assertEquals(fixtures.session.signIn, shown().listOwner)
            assertNull(shown().page.entry)
            assertEquals(12, shown().page.total)
            assertEquals(TitleLanguage.Romaji, shown().page.headingLanguage)
            val values = checkNotNull(Fixtures.reference.entryFor(row.id)).values.copy(watchedEpisodes = 13)
            graph.demo.server.editOnWebsite(synced, values)
            assertEquals(Outcome.Success(Unit), graph.list.sync())
            runCurrent()
            val first = shown().page
            assertEquals(if (storeFirst) null else values, first.entry)
            release.complete(Unit)
            advanceUntilIdle()
            assertNull(repository.observeRefreshedAt(row.id).first())
            assertEquals(values, shown().page.entry)
            assertEquals(24 to synced.titles.english, shown().page.total to shown().page.title)
            assertEquals(synced, shown().page.anime)
            assertEquals(TitleLanguage.English, shown().page.headingLanguage)
            assertEquals(shown().page.title, child.summaryOf(row.id)?.title)
            assertEquals(synced, child.summaryOf(row.id)?.anime)
            assertEquals(24, first.total)
            assertEquals(synced.titles.english, first.title)
            scope.cancel()
        }

    @Test
    fun `a failed first store read does not make the stale title returned by Retry new`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(Fixtures.reference.copy(entries = emptyList()), scope))
            val full = FixtureAnime.exactToWatch
            val row = full.copy(titles = full.titles.copy(english = null), malEpisodes = 12)
            val opened = TitleSummary(row, null, null, Fixtures.reference.session, TitleLanguage.English)
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            graph.titlesUnreadable.value = true
            graph.demo.server.offline.value = true
            val child = title(graph, row.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened)
            showing(child.state, child.shown)
            advanceUntilIdle()
            assertEquals(DataError.StorageError, (child.state.value as TitleState.Failed).error)
            graph.titlesUnreadable.value = false
            child.onEvent(TitleEvent.Retry)
            advanceUntilIdle()
            val page = (child.state.value as TitleState.Shown).page
            assertEquals(12, page.total)
            assertEquals(titleAiring(row, null, Fixtures.reference.schedules[row.id], graph.clock.instant()).phase, page.airing)
            assertEquals(row.titles.romaji, page.title)
            assertEquals(TitleLanguage.Romaji, page.headingLanguage)
            scope.cancel()
        }

    @Test
    fun `A1 a sync finishing after a failed title refresh updates the open list row without a Details timestamp`() =
        syncWhileOpen(sharedStore = true)

    @Test
    fun `A1 the synced list row also updates the page while the title observer still has the old values`() =
        syncWhileOpen(sharedStore = false)

    @Test
    fun `A1 a filtered search row follows a sync that finished before the first title read`() =
        syncWhileOpen(sharedStore = true, beforeCollection = true)

    @Test
    fun `an English name synced before collection replaces the list row's Romaji fallback`() =
        syncWhileOpen(sharedStore = true, beforeCollection = true, rename = true)

    private fun syncWhileOpen(
        sharedStore: Boolean,
        beforeCollection: Boolean = false,
        rename: Boolean = false,
    ) = runTest(dispatcher) {
        val scope = foregroundScope()
        val full = FixtureAnime.exactToWatch
        val old =
            full.copy(
                titles = if (rename) full.titles.copy(english = null) else full.titles,
                malEpisodes = 12,
                meanScore = 7.0,
                posterUrl = "old",
                largePosterUrl = "old-large",
                safeForSearch = null,
            )
        val original = checkNotNull(Fixtures.reference.entryFor(full.id))
        val entry = original.copy(anime = old, values = original.values.copy(watchedEpisodes = 11))
        val fixtures = Fixtures.reference.copy(anime = listOf(old), entries = listOf(entry))
        val graph = TestGraph(Demo(fixtures, scope, latency = 1.seconds))
        val updated = full.copy(meanScore = 8.5, posterUrl = "new", largePosterUrl = null)
        graph.demo.server.retitle(updated)
        graph.demo.server.editOnWebsite(updated, entry.values.copy(watchedEpisodes = 13))
        graph.refreshFails.value = setOf(full.id)
        graph.connectionSays.value = false
        val sync = launch { assertEquals(Outcome.Success(Unit), graph.list.sync()) }
        runCurrent()
        val store = graph.demo.store
        val repository =
            object : AnimeRepository by graph.anime {
                override fun observeAnime(id: AnimeId) =
                    if (sharedStore) store.observeEntry(id).map { it?.anime } else graph.anime.observeAnime(id)
            }
        graph.preferences.setTitleLanguage(TitleLanguage.English)
        val summary = summary(graph)
        val opened =
            if (beforeCollection && !rename) {
                TitleSummary(old.copy(safeForSearch = true), summary.entry, summary.airing, summary.session, summary.language)
            } else {
                summary
            }
        val child = title(graph, full.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened, repository)

        fun shown() = child.state.value as TitleState.Shown
        assertTrue(sync.isActive)
        assertEquals(11, shown().page.entry?.watchedEpisodes)
        assertEquals(12, shown().page.total)
        if (rename) assertEquals(TitleLanguage.Romaji, shown().page.headingLanguage)
        if (beforeCollection) sync.join()
        showing(child.state, child.shown)
        runCurrent()
        assertEquals(DetailsWait.Failed(DataError.NoConnection), shown().detailsWait)
        if (!beforeCollection) assertTrue(sync.isActive)
        advanceUntilIdle()
        val synced = checkNotNull(graph.list.observeEntry(full.id).first())
        assertEquals(updated, synced.anime)
        assertEquals(13, synced.values.watchedEpisodes)
        assertNull(repository.observeRefreshedAt(full.id).first())
        assertEquals(synced.values, shown().page.entry)
        assertEquals(synced.anime.malEpisodes, shown().page.total)
        assertEquals(MalScore.Given(8.5), shown().page.score)
        val forwarded = checkNotNull(child.summaryOf(full.id))
        assertEquals(updated.titles.english, shown().page.title)
        assertEquals(TitleLanguage.English, shown().page.headingLanguage)
        assertEquals(shown().page.title, forwarded.title)
        assertEquals(TitleLanguage.English, forwarded.headingLanguage)
        assertEquals(updated.copy(safeForSearch = opened.row.safeForSearch), shown().page.anime)
        assertEquals(shown().page.anime, forwarded.anime)
        scope.cancel()
    }

    @Test
    fun `offline store changes replace only the corresponding row fields across a hidden route`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val full = FixtureAnime.notOnListAiring
            val row =
                full.copy(
                    titles = full.titles.copy(romaji = "Tapped", english = null),
                    meanScore = 8.5,
                    malEpisodes = 24,
                    posterUrl = "row",
                    largePosterUrl = "row-large",
                )
            val cached = full.copy(titles = full.titles.copy(english = "Old"), meanScore = 7.0, malEpisodes = 12, posterUrl = "old")
            val stored = MutableStateFlow(cached)
            val repository =
                object : AnimeRepository by graph.anime {
                    override fun observeAnime(id: AnimeId) = stored
                }
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            graph.demo.server.offline.value = true
            val opened = TitleSummary(row, null, null, Fixtures.reference.session, TitleLanguage.English)
            val child = title(graph, row.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened, repository)
            val screen = showing(child.state, child.shown)
            advanceUntilIdle()

            fun page() = (child.state.value as TitleState.Shown).page
            assertEquals(DetailsWait.Failed(DataError.NoConnection), (child.state.value as TitleState.Shown).detailsWait)
            stored.value = cached.copy(malEpisodes = 26)
            runCurrent()
            assertEquals(26, page().total)
            assertEquals("Tapped", page().title)
            assertEquals(TitleLanguage.Romaji, page().headingLanguage)
            assertEquals(MalScore.Given(8.5), page().score)
            assertEquals("row-large", page().anime.largePosterUrl)
            screen.cancel()
            advanceTimeBy(STOPPED_AFTER_MILLIS)
            runCurrent()
            assertEquals(0, stored.subscriptionCount.value)
            showing(child.state, child.shown)
            advanceUntilIdle()
            assertEquals(26, page().total)
            assertEquals("Tapped", page().title)
            assertEquals(TitleLanguage.Romaji, page().headingLanguage)
            assertEquals(MalScore.Given(8.5), page().score)
            stored.value = stored.value.copy(titles = cached.titles.copy(english = "New"))
            runCurrent()
            assertEquals("New", page().title)
            assertEquals(TitleLanguage.English, page().headingLanguage)
            assertEquals(MalScore.Given(8.5), page().score)
            assertEquals("row", page().anime.posterUrl)
            stored.value = stored.value.copy(meanScore = 9.0, posterUrl = "new", largePosterUrl = null)
            runCurrent()
            assertEquals(MalScore.Given(9.0), page().score)
            assertEquals("new", page().anime.posterUrl)
            assertNull(page().anime.largePosterUrl)
            assertEquals(stored.value, child.summaryOf(row.id)?.anime)
            scope.cancel()
        }

    @Test
    fun `a tapped result keeps displayed metadata over an older entry and cache until a fresh page replaces it`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val full = FixtureAnime.exactToWatch
            val row = full.copy(meanScore = 8.5, rank = null, largePosterUrl = null)
            val older = full.copy(meanScore = 7.5, malEpisodes = 12, posterUrl = "old", largePosterUrl = "old-large")
            val entry = checkNotNull(Fixtures.reference.entryFor(full.id)).copy(anime = older)
            val stored = MutableStateFlow(older)
            val repository =
                object : AnimeRepository by graph.anime {
                    override fun observeAnime(id: AnimeId) = stored
                }
            val opened = TitleSummary(row, entry, null, Fixtures.reference.session, TitleLanguage.Romaji)
            val child = title(graph, full.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened, repository)

            fun page() = (child.state.value as TitleState.Shown).page

            fun checkRow() {
                assertEquals(MalScore.Given(8.5), page().score)
                assertEquals(24, page().total)
                assertEquals(row.posterUrl, page().anime.posterUrl)
                assertNull(page().anime.largePosterUrl)
                assertEquals(older.rank, page().anime.rank)
                assertEquals(entry.values, page().entry)
            }
            checkRow()
            graph.demo.server.offline.value = true
            showing(child.state, child.shown)
            advanceUntilIdle()
            assertEquals(DetailsWait.Failed(DataError.NoConnection), (child.state.value as TitleState.Shown).detailsWait)
            checkRow()
            stored.value = full.copy(meanScore = 9.0, malEpisodes = 26, posterUrl = "new", largePosterUrl = "new-large")
            graph.demo.server.offline.value = false
            advanceUntilIdle()
            assertEquals(stored.value, page().anime)
            assertEquals(26, page().total)
            assertEquals(MalScore.Given(9.0), page().score)
            scope.cancel()
        }

    @Test
    fun `a poster keeps its larger version only for the same medium image`() {
        val full = FixtureAnime.exactToWatch
        val entry = checkNotNull(Fixtures.reference.entryFor(full.id)).copy(anime = full.copy(largePosterUrl = "large"))

        fun opened(row: Anime) = TitleSummary(row, entry, null, Fixtures.reference.session, TitleLanguage.Romaji).anime
        assertEquals("large", opened(full).largePosterUrl)
        assertEquals("large", opened(full.copy(posterUrl = null)).largePosterUrl)
        assertNull(opened(full.copy(posterUrl = "different")).largePosterUrl)
        assertEquals("paired", opened(full.copy(posterUrl = "different", largePosterUrl = "paired")).largePosterUrl)
    }

    @Test
    fun `a fresh timestamp cannot reveal the old heading before the corresponding title arrives`() = delayedTitle(ownRefresh = false)

    @Test
    fun `refresh completion cannot reveal the old heading before the corresponding title arrives`() = delayedTitle(ownRefresh = true)

    private fun delayedTitle(ownRefresh: Boolean) =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val full = FixtureAnime.exactToWatch
            val row = full.copy(titles = full.titles.copy(english = "Tapped"))
            val fresh = full.copy(titles = full.titles.copy(english = "Updated"), meanScore = 9.0, malEpisodes = 26)
            val stored = MutableStateFlow(full)
            val at = MutableStateFlow<Instant?>(null)
            val release = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val repository =
                object : AnimeRepository by graph.anime {
                    override fun observeAnime(id: AnimeId) = stored.onEach { if (it == fresh) release.await() }

                    override fun observeRefreshedAt(id: AnimeId) = at

                    override suspend fun refresh(id: AnimeId): Outcome<Unit> {
                        finish.await()
                        return Outcome.Success(Unit)
                    }
                }
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            val opened = TitleSummary(row, null, null, Fixtures.reference.session, TitleLanguage.English)
            val child = title(graph, row.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened, repository)
            val pages = mutableListOf<TitlePage>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                child.state.collect { if (it is TitleState.Shown) pages += it.page }
            }
            if (ownRefresh) showing(child.shown)
            runCurrent()
            stored.value = fresh
            if (ownRefresh) finish.complete(Unit) else at.value = graph.clock.instant()
            runCurrent()
            assertEquals("Tapped", pages.last().title)
            assertEquals("Tapped", child.summaryOf(row.id)?.title)
            release.complete(Unit)
            runCurrent()
            assertEquals("Updated", pages.last().title)
            assertEquals(fresh, pages.last().anime)
            assertTrue(pages.all { it.title == "Tapped" || it.title == "Updated" && it.anime == fresh })
            scope.cancel()
        }

    @Test
    fun `Details excludes the displayed Romaji fallback until fresh English becomes the heading`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val clock = MovingClock(Fixtures.reference.now, FixtureTime.zone)
            val graph = TestGraph(Demo(Fixtures.reference, scope, clock = clock))
            val full = FixtureAnime.exactToWatch
            graph.anime.refresh(full.id)
            clock.instant += Duration.ofHours(7)
            graph.demo.server.offline.value = true
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            val row = full.copy(titles = full.titles.copy(english = null))
            val opened = TitleSummary(row, null, null, Fixtures.reference.session, TitleLanguage.English)
            val parent = title(graph, row.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened)
            val screen = showing(parent.state, parent.shown)
            advanceUntilIdle()
            val summary = checkNotNull(parent.summaryOf(row.id))
            assertEquals(full.titles.romaji, summary.title)
            screen.cancel()
            val details = DetailsViewModel(full.id, graph.anime, graph.session, graph.connection, graph.titleLanguage, clock, summary)

            fun facts() = (details.state.value as DetailsState.Shown).facts
            val english = Fact.EnglishTitle(checkNotNull(full.titles.english))
            val romaji = Fact.RomajiTitle(full.titles.romaji)
            assertTrue(english in facts())
            assertTrue(romaji !in facts())
            showing(details.state, details.shown)
            advanceUntilIdle()
            assertTrue(english in facts())
            assertTrue(romaji !in facts())
            graph.demo.server.offline.value = false
            advanceUntilIdle()
            assertTrue(romaji in facts())
            assertTrue(english !in facts())
            scope.cancel()
        }

    @Test
    fun `a richer search row keeps its score and total over an incomplete entry and a stale cache`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val row = FixtureAnime.exactToWatch
            val older = row.copy(meanScore = null, malEpisodes = null, posterUrl = null, mediaType = null)
            val entry = checkNotNull(Fixtures.reference.entryFor(row.id)).copy(anime = older)
            val graph = TestGraph(Demo(Fixtures.reference.copy(entries = listOf(entry)), scope))
            val opened = TitleSummary(row, entry, null, Fixtures.reference.session, TitleLanguage.English)
            val child = title(graph, row.id, SavedStateHandle(), ShellMessages(scope, graph.list), opened)
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            graph.demo.server.offline.value = true

            fun checkPage() {
                val page = (child.state.value as TitleState.Shown).page
                assertEquals(MalScore.Given(checkNotNull(row.meanScore)), page.score)
                assertEquals(row.malEpisodes, page.total)
                assertEquals(row.posterUrl, page.anime.posterUrl)
                assertEquals(row.mediaType, page.anime.mediaType)
                assertEquals(entry.values, page.entry)
            }
            checkPage()
            showing(child.state, child.shown)
            advanceUntilIdle()
            checkPage()
            scope.cancel()
        }

    private fun replacementViewer(row: TestScope.(TestGraph, SessionRepository) -> () -> TitleSummary?) =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val active = MutableStateFlow<Session>(Fixtures.reference.session)
            val session =
                object : SessionRepository by graph.session {
                    override fun observeSession() = active
                }
            graph.preferences.setTitleLanguage(TitleLanguage.English)
            val summary = row(graph, session)
            advanceUntilIdle()
            val first = checkNotNull(summary())
            assertEquals(Fixtures.reference.session, first.session)
            checkNotNull(first.entry)
            active.value = Session.SignedIn(SignInId("replacement"))
            advanceUntilIdle()
            val next = checkNotNull(summary())
            assertEquals(active.value, next.session)
            val child = title(graph, next.row.id, SavedStateHandle(), ShellMessages(scope, graph.list), next)
            val page = (child.state.value as TitleState.Shown).page
            assertEquals(first.title, page.title)
            assertNull(page.entry)
            scope.cancel()
        }

    @Test
    fun `Related opens without retired progress for a replacement viewer`() =
        replacementViewer { graph, session ->
            val related =
                RelatedViewModel(
                    FixtureAnime.premiereYear.id,
                    graph.anime,
                    graph.list,
                    graph.airing,
                    session,
                    graph.connection,
                    graph.clock,
                    graph.titleLanguage,
                )
            showing(related.state, related.shown)
            return@replacementViewer { related.summaryOf(FixtureAnime.exactToWatch.id) }
        }

    @Test
    fun `Recommendations opens without retired progress for a replacement viewer`() =
        replacementViewer { graph, session ->
            val recommendations =
                RecommendationsViewModel(
                    FixtureAnime.exactToWatch.id,
                    graph.anime,
                    graph.list,
                    session,
                    graph.connection,
                    graph.clock,
                    graph.titleLanguage,
                    opened = null,
                ) {}
            showing(recommendations.state, recommendations.shown)
            return@replacementViewer { recommendations.summaryOf(FixtureAnime.exactCaughtUp.id) }
        }

    @Test
    fun `a public list opens without retired progress for a replacement viewer`() =
        replacementViewer { graph, session ->
            val list =
                UserListViewModel(
                    Fixtures.reference.otherUserName,
                    graph.user,
                    graph.list.observeOwnedEntries(),
                    session,
                    graph.connection,
                    graph.clock,
                    graph.titleLanguage,
                    SavedStateHandle(),
                    {},
                    graph.background,
                )
            showing(list.state, list.shown)
            return@replacementViewer { list.summaryOf(FixtureAnime.exactToWatch.id) }
        }

    private fun opening(
        anime: Anime = FixtureAnime.exactToWatch,
        language: TitleLanguage = TitleLanguage.English,
        row: suspend TestScope.(TestGraph, ShellMessages) -> Pair<String, TitleSummary?>,
    ) = runTest(dispatcher) {
        val scope = foregroundScope()
        val older = anime.copy(titles = anime.titles.copy(romaji = "Toshokan", english = "Library", japanese = "図書館"), rank = 123)
        val entry = checkNotNull(Fixtures.reference.entryFor(anime.id)).copy(anime = older)
        val graph = TestGraph(Demo(Fixtures.reference.copy(entries = listOf(entry)), scope))
        val messages = ShellMessages(scope, graph.list)
        graph.preferences.setTitleLanguage(language)
        val (name, summary) = row(graph, messages)
        assertEquals(anime.titles.preferred(language), name)
        assertEquals(name, summary?.title)
        assertEquals(entry, summary?.entry)
        graph.readsHeld = true
        val child = title(graph, anime.id, SavedStateHandle(), messages, summary)

        fun page() = (child.state.value as TitleState.Shown).page
        assertEquals(name, page().title)
        assertEquals(anime.id, page().anime.id)
        assertEquals(older.rank, page().anime.rank)
        assertEquals(entry.values, page().entry)
        showing(child.state, child.shown)
        runCurrent()
        assertEquals(name, page().title)
        graph.readsHeld = false
        advanceUntilIdle()
        assertEquals(anime, page().anime)
        assertEquals(entry.values, page().entry)
        scope.cancel()
    }

    @Test
    fun `a title opens from a public list with its English name and the viewer's progress`() =
        opening { graph, _ ->
            val list =
                UserListViewModel(
                    Fixtures.reference.otherUserName,
                    graph.user,
                    graph.list.observeOwnedEntries(),
                    graph.session,
                    graph.connection,
                    graph.clock,
                    graph.titleLanguage,
                    SavedStateHandle(),
                    {},
                    graph.background,
                )
            showing(list.state, list.shown)
            advanceUntilIdle()
            val tabs = list.state.value.content as ListContent.Tabs
            val row =
                tabs.pages.values
                    .flatMap { it.rows }
                    .single { it.id == FixtureAnime.exactToWatch.id }
            row.title to list.summaryOf(row.id)
        }

    @Test
    fun `a title opens from the watch order with the name shown on its card`() =
        opening { graph, messages ->
            val parent = title(graph, FixtureAnime.premiereYear.id, SavedStateHandle(), messages)
            showing(parent.state, parent.shown)
            advanceUntilIdle()
            val page = (parent.state.value as TitleState.Shown).page
            val card = page.chain.single { it.anime.id == FixtureAnime.exactToWatch.id }
            card.title to parent.summaryOf(card.anime.id)
        }

    @Test
    fun `a title opens from Related with the name shown on its row`() =
        opening { graph, _ ->
            val related =
                RelatedViewModel(
                    FixtureAnime.premiereYear.id,
                    graph.anime,
                    graph.list,
                    graph.airing,
                    graph.session,
                    graph.connection,
                    graph.clock,
                    graph.titleLanguage,
                )
            showing(related.state, related.shown)
            advanceUntilIdle()
            val row =
                (related.state.value as RelatedState.Shown)
                    .groups
                    .single()
                    .rows
                    .single()
            row.title to related.summaryOf(row.id)
        }

    @Test
    fun `a recommendation opens with its translated name and the viewer's progress`() =
        opening(FixtureAnime.exactCaughtUp, TitleLanguage.Japanese) { graph, _ ->
            val recommendations =
                RecommendationsViewModel(
                    FixtureAnime.exactToWatch.id,
                    graph.anime,
                    graph.list,
                    graph.session,
                    graph.connection,
                    graph.clock,
                    graph.titleLanguage,
                    opened = null,
                ) {}
            showing(recommendations.state, recommendations.shown)
            advanceUntilIdle()
            val rows = (recommendations.state.value.content as RecommendationsContent.Shown).rows
            val row = rows.single { it.id == FixtureAnime.exactCaughtUp.id }
            row.title to recommendations.summaryOf(row.id)
        }

    // What the List shows of the title.
    private suspend fun summary(graph: TestGraph): TitleSummary {
        val entry = graph.list.observeEntry(FixtureAnime.exactToWatch.id).first()!!
        return TitleSummary(
            entry.anime,
            entry,
            graph.airing.observeAiring().first()[entry.anime.id],
            graph.session.observeSession().first(),
            graph.titleLanguage.first(),
        )
    }

    private fun title(
        graph: TestGraph,
        id: AnimeId,
        saved: SavedStateHandle,
        messages: ShellMessages,
        opened: TitleSummary? = null,
        repository: AnimeRepository = graph.anime,
    ) = TitleViewModel(
        id,
        repository,
        graph.list,
        graph.airing,
        graph.session,
        graph.connection,
        graph.clock,
        graph.titleLanguage,
        saved,
        messages,
        opened,
        adultSearchChoice = graph.adultSearchChoice,
    )

    private class CountedClock(
        private val inner: Clock,
    ) : Clock() {
        var reads = 0

        override fun instant(): Instant = inner.instant().also { reads++ }

        override fun getZone(): ZoneId = inner.zone

        override fun withZone(zone: ZoneId): Clock = inner.withZone(zone)
    }

    private companion object {
        const val STOPPED_AFTER_MILLIS = 5_001L
        const val ROTATION_MILLIS = 1_000L
        const val PATIENCE_MILLIS = 1_000L
        val DETAILS_LATENCY = 3.seconds
        const val HOUR = 3_600L
    }
}
