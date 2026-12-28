package io.github.kauri_off.kiroku.list

import androidx.lifecycle.SavedStateHandle
import io.github.kauri_off.kiroku.core.demo.Demo
import io.github.kauri_off.kiroku.core.demo.DemoServer
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.fixtures.FixtureAnime
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.list.InMemoryLocalList
import io.github.kauri_off.kiroku.core.list.ListEngine
import io.github.kauri_off.kiroku.core.list.ListSort
import io.github.kauri_off.kiroku.core.list.SortDirection
import io.github.kauri_off.kiroku.core.list.TabSort
import io.github.kauri_off.kiroku.core.model.ListStatus
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import io.github.kauri_off.kiroku.core.repository.Connection
import io.github.kauri_off.kiroku.core.repository.ListSource
import io.github.kauri_off.kiroku.core.repository.ListWrite
import io.github.kauri_off.kiroku.core.repository.PreferencesRepository
import io.github.kauri_off.kiroku.core.repository.SessionRepository
import io.github.kauri_off.kiroku.shell.ShellMessages
import io.github.kauri_off.kiroku.wiring.MainDispatcherRule
import io.github.kauri_off.kiroku.wiring.foregroundScope
import io.github.kauri_off.kiroku.wiring.showing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

// The List while the list's owner changes under it, and while a download the engine owes waits for the connection.
@OptIn(ExperimentalCoroutinesApi::class)
class ListOwnerTest {
    private val dispatcher = StandardTestDispatcher()

    @get:Rule
    val main = MainDispatcherRule(dispatcher)

    private val set = Fixtures.reference
    private val a = Session.SignedIn(SignInId("a"))
    private val b = Session.SignedIn(SignInId("b"))

    // Choices read with their value as it was when asked; while held, each read waits until it is let go, in turn.
    private class HeldPreferences(
        private val inner: PreferencesRepository,
    ) : PreferencesRepository by inner {
        @Volatile
        var held = false
        val waiting = mutableListOf<CompletableDeferred<Unit>>()

        override fun observeListSorts(): Flow<Map<ListStatus, TabSort>> =
            flow {
                val asked = inner.observeListSorts().first()
                if (held) CompletableDeferred<Unit>().also { waiting += it }.await()
                emit(asked)
            }
    }

    private class Subject(
        val server: DemoServer,
        val sessions: MutableStateFlow<Session>,
        val engine: ListEngine,
        val online: MutableStateFlow<Boolean>,
        val messages: ShellMessages,
        val list: ListViewModel,
        val screen: Job,
    ) {
        fun ownerChanges() {
            sessions.value = Session.SignedOut
            sessions.value = Session.SignedIn(SignInId("b"))
        }
    }

    // A List over the engine, MAL being the demo's server, with a session and a connection the test sets; shown.
    private fun test(
        initial: Session = a,
        source: (ListSource) -> ListSource = { it },
        preferences: (PreferencesRepository) -> PreferencesRepository = { it },
        beforeShown: suspend () -> Unit = {},
        body: suspend TestScope.(Subject) -> Unit,
    ) = runTest(dispatcher) {
        val scope: CoroutineScope = foregroundScope()
        val demo = Demo(set, scope)
        val server = DemoServer(set.entries, set.clock, Demo.latency)
        val sessions = MutableStateFlow(initial)
        val engine = ListEngine(server, InMemoryLocalList(), sessions, set.clock, scope) { throw it }
        val online = MutableStateFlow(true)
        val session =
            object : SessionRepository {
                override fun observeSession() = sessions

                override suspend fun signOut() {
                    sessions.value = Session.SignedOut
                }
            }
        val connection =
            object : Connection {
                override fun observeOnline() = online
            }
        val messages = ShellMessages(scope, engine)
        val list =
            ListViewModel(
                source(engine),
                demo.anime,
                demo.airing,
                session,
                connection,
                preferences(demo.preferences),
                set.clock,
                flowOf(TitleLanguage.Romaji),
                SavedStateHandle(),
                messages,
                Dispatchers.Main,
            )
        beforeShown()
        val screen = showing(list.state, list.shown)
        runCurrent()
        body(Subject(server, sessions, engine, online, messages, list, screen))
        scope.cancel()
    }

    private fun TestScope.signInWhileAway(s: Subject) {
        assertEquals(ListContent.SignedOut, s.list.state.value.content)
        s.screen.cancel()
        advanceTimeBy(5_001)
        s.sessions.value = a
    }

    @Test
    fun `returning from sign-in past the stop timeout downloads the list once`() =
        test(initial = Session.SignedOut) { s ->
            signInWhileAway(s)
            showing(s.list.state, s.list.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(1, s.server.listDownloads)
            assertTrue(s.list.state.value.content is ListContent.Tabs)
        }

    @Test
    fun `a show before the list reads the new sign-in still downloads once`() =
        test(initial = Session.SignedOut) { s ->
            signInWhileAway(s)
            showing(s.list.shown)
            runCurrent()
            showing(s.list.state)
            runCurrent()
            advanceUntilIdle()
            assertEquals(1, s.server.listDownloads)
            assertTrue(s.list.state.value.content is ListContent.Tabs)
        }

    @Test
    fun `a reconnect owed before a new sign-in cannot download the new list before its screen does`() =
        test { s ->
            advanceUntilIdle()
            s.online.value = false
            s.server.offline.value = true
            s.list.onEvent(ListEvent.Refresh)
            advanceUntilIdle()
            val downloads = s.server.listDownloads
            s.screen.cancel()
            advanceTimeBy(5_001)
            s.ownerChanges()
            s.server.offline.value = false
            s.online.value = true
            showing(s.list.shown)
            runCurrent()
            showing(s.list.state)
            runCurrent()
            advanceUntilIdle()
            assertEquals(downloads + 1, s.server.listDownloads)
            assertTrue(s.list.state.value.content is ListContent.Tabs)
        }

    @Test
    fun `an offline pull followed by a hidden owner change waits for the new list to be shown`() {
        val attempts = mutableListOf<SignInId?>()
        val counted = { list: ListSource ->
            object : ListSource by list {
                override suspend fun sync(expectedOwner: SignInId?): Outcome<Unit> {
                    attempts += expectedOwner
                    return list.sync(expectedOwner)
                }
            }
        }
        test(source = counted) { s ->
            advanceUntilIdle()
            attempts.clear()
            s.online.value = false
            s.server.offline.value = true
            s.list.onEvent(ListEvent.Refresh)
            runCurrent()
            assertTrue(s.list.state.value.refreshing)
            s.screen.cancel()
            advanceTimeBy(Demo.latency)
            runCurrent()
            s.ownerChanges()
            runCurrent()
            s.server.offline.value = false
            s.online.value = true
            runCurrent()
            assertEquals(listOf(a.signIn), attempts)
            showing(s.list.state, s.list.shown)
            advanceUntilIdle()
            assertEquals(listOf(a.signIn, b.signIn), attempts)
            assertEquals(b.signIn, s.list.state.value.listOwner)
            assertTrue(s.list.state.value.content is ListContent.Tabs)
        }
    }

    @Test
    fun `a late offline pull from the previous owner leaves just one reconnect for the new list`() {
        val release = CompletableDeferred<Unit>()
        val attempts = mutableListOf<SignInId?>()
        var hold = false
        val delayed = { list: ListSource ->
            object : ListSource by list {
                override suspend fun sync(expectedOwner: SignInId?): Outcome<Unit> {
                    attempts += expectedOwner
                    if (hold && expectedOwner == a.signIn) {
                        release.await()
                        return Outcome.Failure(DataError.NoConnection)
                    }
                    return list.sync(expectedOwner)
                }
            }
        }
        test(source = delayed) { s ->
            advanceUntilIdle()
            attempts.clear()
            s.online.value = false
            s.server.offline.value = true
            hold = true
            s.list.onEvent(ListEvent.Refresh)
            runCurrent()
            assertTrue(s.list.state.value.refreshing)
            s.ownerChanges()
            advanceUntilIdle()
            assertEquals(listOf(a.signIn, b.signIn), attempts)
            assertEquals(ListContent.Failed(ListFailure.NoConnection), s.list.state.value.content)
            release.complete(Unit)
            runCurrent()
            s.server.offline.value = false
            s.online.value = true
            advanceUntilIdle()
            assertEquals(listOf(a.signIn, b.signIn, b.signIn), attempts)
            assertEquals(b.signIn, s.list.state.value.listOwner)
            assertEquals(b, s.list.summaryOf(FixtureAnime.exactToWatch.id)?.session)
            assertFalse(s.list.state.value.refreshing)
        }
    }

    @Test
    fun `a stale check completed while hidden waits for a short return before downloading`() {
        val release = CompletableDeferred<Unit>()
        val delayed = { list: ListSource ->
            object : ListSource by list {
                override fun observeSyncedAt() = list.observeSyncedAt().onEach { release.await() }
            }
        }
        test(source = delayed) { s ->
            s.screen.cancel()
            runCurrent()
            release.complete(Unit)
            advanceTimeBy(Demo.latency)
            runCurrent()
            assertEquals(0, s.server.listDownloads)
            showing(s.list.state, s.list.shown)
            advanceUntilIdle()
            assertEquals(1, s.server.listDownloads)
            assertTrue(s.list.state.value.content is ListContent.Tabs)
        }
    }

    @Test
    fun `a late stale read on show does not repeat the new owner's finished download`() = lateRead(onShow = true)

    @Test
    fun `a late stale read on owner change does not repeat the download started on show`() = lateRead(onShow = false)

    private fun lateRead(onShow: Boolean) {
        val changed = CompletableDeferred<Unit>()
        val shown = CompletableDeferred<Unit>()
        var gate: CompletableDeferred<Unit>? = null
        val delayed = { list: ListSource ->
            object : ListSource by list {
                override fun observeSyncedAt() = list.observeSyncedAt().onEach { gate?.await() }
            }
        }
        test(initial = Session.SignedOut, source = delayed) { s ->
            gate = changed
            s.sessions.value = a
            runCurrent()
            s.screen.cancel()
            advanceTimeBy(5_001)
            gate = shown
            showing(s.list.state, s.list.shown)
            runCurrent()
            gate = null
            assertEquals(0, s.server.listDownloads)
            val (first, last) = if (onShow) changed to shown else shown to changed
            first.complete(Unit)
            advanceUntilIdle()
            assertEquals(1, s.server.listDownloads)
            last.complete(Unit)
            runCurrent()
            advanceUntilIdle()
            assertEquals(1, s.server.listDownloads)
        }
    }

    @Test
    fun `a pull during the first download after sign-in queues another download`() =
        test(initial = Session.SignedOut) { s ->
            signInWhileAway(s)
            showing(s.list.state, s.list.shown)
            advanceTimeBy(Demo.latency)
            runCurrent()
            assertEquals(1, s.server.listDownloads)
            s.list.onEvent(ListEvent.Refresh)
            runCurrent()
            assertTrue(s.list.state.value.refreshing)
            assertEquals(1, s.server.listDownloads)
            advanceUntilIdle()
            assertEquals(2, s.server.listDownloads)
            assertFalse(s.list.state.value.refreshing)
        }

    // The previous owner's download ends as an expired session after the new owner's began; it must not fail that list.
    @Test
    fun `a sync begun for the previous owner is discarded once the owner changed`() =
        test { s ->
            advanceUntilIdle()
            assertTrue(s.list.state.value.content is ListContent.Tabs)
            s.list.onEvent(ListEvent.Refresh)
            runCurrent()
            s.ownerChanges()
            runCurrent()
            // The previous owner's download has ended; the new owner's follows it.
            advanceTimeBy(1000.milliseconds)
            assertFalse(
                s.list.state.value.content
                    .toString(),
                s.list.state.value.content is ListContent.Failed,
            )
            assertNull(s.messages.current.value)

            advanceUntilIdle()
            val tabs = s.list.state.value.content as ListContent.Tabs
            assertEquals(set.entries.size, tabs.pages.values.sumOf { it.rows.size })
            assertEquals(b, s.sessions.value)
        }

    // The previous owner's sync reads the sorts while the owner changes: what it read was that owner's.
    @Test
    fun `a sort read begun for the previous owner is not kept for the next one`() {
        var held: HeldPreferences? = null
        val hold: suspend () -> Unit = {
            val preferences = checkNotNull(held)
            preferences.setListSort(ListStatus.Completed, TabSort(ListSort.Score, SortDirection.Ascending))
            preferences.held = true
        }
        test(preferences = { HeldPreferences(it).also { p -> held = p } }, beforeShown = hold) { s ->
            val preferences = checkNotNull(held)
            // The first sync has read the list and waits for the sorts, as the List's own read does.
            advanceTimeBy(1000.milliseconds)
            s.ownerChanges()
            preferences.setListSort(ListStatus.Completed, TabSort.defaultFor(ListStatus.Completed))
            runCurrent()
            // The reads end in the order they were asked: the previous owner's before the next owner's.
            preferences.held = false
            assertEquals(3, preferences.waiting.size)
            preferences.waiting.forEach {
                it.complete(Unit)
                runCurrent()
            }
            advanceUntilIdle()

            val tabs = s.list.state.value.content as ListContent.Tabs
            assertEquals(ListSort.LastUpdated, tabs.pages.getValue(ListStatus.Completed).sort)
        }
    }

    @Test
    fun `a download owed after a write failed offline runs when the connection returns while the List is shown`() =
        test { s ->
            advanceUntilIdle()
            assertNotNull(s.engine.observeSyncedAt().first())
            s.online.value = false
            s.server.offline.value = true
            s.engine.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            advanceUntilIdle()
            assertNull(s.engine.observeSyncedAt().first())
            val downloads = s.server.listDownloads

            s.server.offline.value = false
            s.online.value = true
            advanceUntilIdle()
            assertNotNull(s.engine.observeSyncedAt().first())
            assertEquals(downloads + 1, s.server.listDownloads)
        }
}
