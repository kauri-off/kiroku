package io.github.kauri_off.kiroku

import androidx.lifecycle.SavedStateHandle
import io.github.kauri_off.kiroku.core.demo.Demo
import io.github.kauri_off.kiroku.core.demo.DemoUserLists
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.repository.UserRepository
import io.github.kauri_off.kiroku.core.user.ScriptedUserLists
import io.github.kauri_off.kiroku.core.user.UserListKeeper
import io.github.kauri_off.kiroku.core.user.UserListPart
import io.github.kauri_off.kiroku.core.user.UserListRead
import io.github.kauri_off.kiroku.list.ListContent
import io.github.kauri_off.kiroku.list.ListEvent
import io.github.kauri_off.kiroku.list.ListFailure
import io.github.kauri_off.kiroku.list.UserListViewModel
import io.github.kauri_off.kiroku.profile.OpenedProfiles
import io.github.kauri_off.kiroku.profile.ProfileContent
import io.github.kauri_off.kiroku.profile.ProfileEvent
import io.github.kauri_off.kiroku.profile.ProfileOwner
import io.github.kauri_off.kiroku.profile.ProfileViewModel
import io.github.kauri_off.kiroku.shell.ShellMessage
import io.github.kauri_off.kiroku.shell.ShellMessages
import io.github.kauri_off.kiroku.statistics.StatisticsContent
import io.github.kauri_off.kiroku.statistics.StatisticsEvent
import io.github.kauri_off.kiroku.statistics.StatisticsPage
import io.github.kauri_off.kiroku.statistics.StatisticsViewModel
import io.github.kauri_off.kiroku.wiring.MainDispatcherRule
import io.github.kauri_off.kiroku.wiring.TestGraph
import io.github.kauri_off.kiroku.wiring.foregroundScope
import io.github.kauri_off.kiroku.wiring.showing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class OtherUserRecoveryTest(
    immediate: Boolean,
    private val hide: Boolean,
) {
    private val dispatcher = if (immediate) UnconfinedTestDispatcher() else StandardTestDispatcher()

    @get:Rule
    val main = MainDispatcherRule(dispatcher)

    private val fixtures = Fixtures.reference
    private val name = fixtures.otherUserName
    private val wholeRead = (fixtures.otherUserList.size + DemoUserLists.PART_SIZE - 1) / DemoUserLists.PART_SIZE

    private class HeldRetry(
        private val user: UserRepository,
        private val hold: Int = 2,
    ) : UserRepository by user {
        val held = CompletableDeferred<Outcome<Unit>>()
        val release = CompletableDeferred<Unit>()
        var refreshes = 0

        override suspend fun refreshList(
            name: String,
            onRead: (UserListRead?) -> Unit,
        ): Outcome<Unit> {
            refreshes++
            val result = user.refreshList(name, onRead)
            if (refreshes == hold) {
                held.complete(result)
                release.await()
            }
            return result
        }
    }

    private fun TestScope.recover(
        graph: TestGraph,
        user: HeldRetry,
        state: StateFlow<*>,
        shown: StateFlow<Unit>,
        retry: () -> Unit,
        failed: () -> Boolean,
    ) {
        val screen = showing(state, shown)
        advanceTimeBy(1.seconds)
        assertTrue(failed())
        graph.connectionSays.value = true
        advanceTimeBy(1.seconds)
        assertEquals(1, user.refreshes)
        assertTrue(failed())
        graph.connectionSays.value = false
        runCurrent()
        retry()
        runCurrent()
        assertFalse(failed())
        graph.connectionSays.value = true
        advanceTimeBy(1.seconds)
        assertTrue(failed())
        assertEquals(2, user.refreshes)
        if (hide) {
            screen.cancel()
            runCurrent()
        }
        graph.demo.server.offline.value = false
        user.release.complete(Unit)
        advanceTimeBy(1.seconds)
        if (hide) {
            assertEquals(2, user.refreshes)
            assertEquals(3, graph.demo.userLists.requests.size)
            showing(state, shown)
            advanceTimeBy(1.seconds)
        }
        assertEquals(3, user.refreshes)
        graph.connectionSays.value = false
        runCurrent()
        graph.connectionSays.value = true
        advanceTimeBy(1.seconds)
        assertEquals(3, user.refreshes)
        assertEquals(3 + wholeRead, graph.demo.userLists.requests.size)
    }

    @Test
    fun `the list retries after the keeper publishes the second outage before returning`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(fixtures, scope, 10.milliseconds))
            graph.demo.server.offline.value = true
            val user = HeldRetry(graph.user)
            val list =
                UserListViewModel(
                    name,
                    user,
                    graph.list.observeOwnedEntries(),
                    graph.session,
                    graph.connection,
                    graph.clock,
                    graph.titleLanguage,
                    SavedStateHandle(),
                    { error("Unexpected message") },
                    graph.background,
                )
            recover(graph, user, list.state, list.shown, { list.onEvent(ListEvent.Retry) }) {
                list.state.value.content == ListContent.Failed(ListFailure.NoConnection)
            }
            assertEquals(fixtures.otherUserList.size, list.state.value.listSize)
            scope.cancel()
        }

    @Test
    fun `the profile retries after the keeper publishes the second outage before returning`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(fixtures, scope, 10.milliseconds))
            graph.demo.server.offline.value = true
            val user = HeldRetry(graph.user)
            val profile = graph.profile(scope, user)
            recover(graph, user, profile.state, profile.shown, { profile.onEvent(ProfileEvent.Retry) }) {
                profile.state.value.content == ProfileContent.Failed(DataError.NoConnection)
            }
            assertTrue(profile.state.value.content is ProfileContent.Shown)
            scope.cancel()
        }

    @Test
    fun `statistics retry after the keeper publishes the second outage before returning`() =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph(Demo(fixtures, scope, 10.milliseconds))
            graph.demo.server.offline.value = true
            val user = HeldRetry(graph.user)
            val statistics =
                StatisticsViewModel(StatisticsPage.Genres, name, graph.session, graph.list, user, graph.connection, graph.background)
            recover(graph, user, statistics.state, statistics.shown, { statistics.onEvent(StatisticsEvent.Retry) }) {
                statistics.state.value.content == StatisticsContent.Failed(DataError.NoConnection)
            }
            assertTrue(statistics.state.value.content is StatisticsContent.Shown)
            scope.cancel()
        }

    private fun TestGraph.profile(
        scope: CoroutineScope,
        user: UserRepository = this.user,
        messages: ShellMessages = ShellMessages(scope, list),
    ) = ProfileViewModel(
        ProfileOwner.Other(name),
        session,
        list,
        user,
        connection,
        clock,
        background,
        SavedStateHandle(),
        messages,
        OpenedProfiles(preferences),
    )

    private fun cachedPull(
        hold: Boolean = false,
        afterPull: TestScope.(TestGraph, ProfileViewModel, HeldRetry) -> Unit,
    ) = runTest(dispatcher) {
        val scope = foregroundScope()
        val graph = TestGraph(Demo(fixtures, scope, 10.milliseconds))
        val user = HeldRetry(graph.user, hold = if (hold) 1 else 0)
        val messages = ShellMessages(scope, graph.list)
        val profile = graph.profile(scope, user, messages)
        val screen = showing(profile.state, profile.shown)
        advanceTimeBy(1.seconds)
        assertTrue(profile.state.value.content is ProfileContent.Shown)
        graph.connectionSays.value = false
        graph.demo.server.offline.value = true
        profile.onEvent(ProfileEvent.Refresh)
        advanceTimeBy(1.seconds)
        assertEquals(wholeRead + 1, graph.demo.userLists.requests.size)
        assertEquals(hold, profile.state.value.refreshing)
        if (hold) {
            assertEquals(Outcome.Failure(DataError.NoConnection), user.held.getCompleted())
        } else {
            val posted = messages.current.value
            assertEquals(ShellMessage.Text.RefreshFailed(DataError.NoConnection), posted?.message?.text)
        }
        if (hide) {
            screen.cancel()
            advanceTimeBy(6.seconds)
        }
        afterPull(graph, profile, user)
        scope.cancel()
    }

    @Test
    fun `a cached profile still owes one reconnect after showing the same list again`() =
        cachedPull { graph, profile, _ ->
            if (hide) showing(profile.state, profile.shown)
            advanceTimeBy(1.seconds)
            assertTrue(profile.state.value.content is ProfileContent.Shown)
            assertEquals(wholeRead + 1, graph.demo.userLists.requests.size)
            graph.connectionSays.value = true
            advanceTimeBy(1.seconds)
            assertEquals(wholeRead + 2, graph.demo.userLists.requests.size)
            graph.connectionSays.value = false
            runCurrent()
            graph.demo.server.offline.value = false
            graph.connectionSays.value = true
            advanceTimeBy(1.seconds)
            assertEquals(2 * wholeRead + 2, graph.demo.userLists.requests.size)
            graph.connectionSays.value = false
            runCurrent()
            graph.connectionSays.value = true
            advanceTimeBy(1.seconds)
            assertEquals(2 * wholeRead + 2, graph.demo.userLists.requests.size)
        }

    @Test
    fun `a successful read elsewhere of the same entries settles the offline pull`() =
        cachedPull { graph, profile, _ ->
            graph.demo.server.offline.value = false
            launch { assertEquals(Outcome.Success(Unit), graph.user.refreshList(name)) }
            advanceTimeBy(1.seconds)
            assertEquals(2 * wholeRead + 1, graph.demo.userLists.requests.size)
            graph.connectionSays.value = true
            runCurrent()
            if (hide) showing(profile.state, profile.shown)
            advanceTimeBy(1.seconds)
            assertTrue(profile.state.value.content is ProfileContent.Shown)
            assertEquals(2 * wholeRead + 1, graph.demo.userLists.requests.size)
        }

    @Test
    fun `a newer whole list still wins when the offline pull returns late`() =
        cachedPull(hold = true) { graph, profile, user ->
            graph.demo.server.offline.value = false
            launch { assertEquals(Outcome.Success(Unit), graph.user.refreshList(name)) }
            advanceTimeBy(1.seconds)
            if (hide) showing(profile.state, profile.shown)
            advanceTimeBy(1.seconds)
            user.release.complete(Unit)
            runCurrent()
            assertFalse(profile.state.value.refreshing)
            graph.connectionSays.value = true
            advanceTimeBy(1.seconds)
            assertEquals(2 * wholeRead + 1, graph.demo.userLists.requests.size)
        }

    @Test
    fun `a private list supersedes a late offline pull`() = supersededPull(DataError.PrivateList)

    @Test
    fun `an unknown user supersedes a late offline pull`() = supersededPull(DataError.UnknownUser)

    private fun supersededPull(error: DataError) =
        runTest(dispatcher) {
            val scope = foregroundScope()
            val graph = TestGraph.over(scope)
            val source = ScriptedUserLists(latency = 10.milliseconds)
            source.has(name, listOf(UserListPart(fixtures.otherUserList.take(1))))
            val keeper = UserListKeeper(source, scope, unexpected = { throw it })
            val user = HeldRetry(keeper.beside(graph.user), hold = 1)
            val messages = ShellMessages(scope, graph.list)
            val profile = graph.profile(scope, user, messages)
            val screen = showing(profile.state, profile.shown)
            advanceTimeBy(1.seconds)
            assertTrue(profile.state.value.content is ProfileContent.Shown)

            graph.connectionSays.value = false
            source.failure = DataError.NoConnection
            profile.onEvent(ProfileEvent.Refresh)
            advanceUntilIdle()
            assertEquals(Outcome.Failure(DataError.NoConnection), user.held.getCompleted())
            if (hide) {
                screen.cancel()
                advanceTimeBy(6.seconds)
            }
            source.failure = error
            val newer = async { keeper.refreshList(name) }
            advanceUntilIdle()
            assertEquals(Outcome.Failure(error), newer.getCompleted())
            if (hide) showing(profile.state, profile.shown)
            runCurrent()
            assertEquals(ProfileContent.Failed(error), profile.state.value.content)
            assertTrue(profile.state.value.refreshing)
            assertEquals(3, source.asked.size)

            user.release.complete(Unit)
            runCurrent()
            assertFalse(profile.state.value.refreshing)
            assertNull(messages.current.value)
            graph.connectionSays.value = true
            advanceTimeBy(1.seconds)
            assertEquals(3, source.asked.size)
            assertEquals(ProfileContent.Failed(error), profile.state.value.content)
            scope.cancel()
        }

    @Test
    fun `a later successful pull supersedes the pending reconnect`() =
        cachedPull { graph, profile, _ ->
            if (hide) showing(profile.state, profile.shown)
            advanceTimeBy(1.seconds)
            graph.demo.server.offline.value = false
            profile.onEvent(ProfileEvent.Refresh)
            advanceTimeBy(1.seconds)
            assertEquals(2 * wholeRead + 1, graph.demo.userLists.requests.size)
            graph.connectionSays.value = true
            advanceTimeBy(1.seconds)
            assertEquals(2 * wholeRead + 1, graph.demo.userLists.requests.size)
        }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "immediate = {0}, hidden = {1}")
        fun modes() = listOf(arrayOf(false, false), arrayOf(true, false), arrayOf(false, true), arrayOf(true, true))
    }
}
