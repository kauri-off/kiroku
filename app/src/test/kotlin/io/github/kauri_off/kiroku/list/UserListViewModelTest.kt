package io.github.kauri_off.kiroku.list

import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import io.github.kauri_off.kiroku.core.demo.Demo
import io.github.kauri_off.kiroku.core.demo.DemoUserLists
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.fixtures.FixtureAnime
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.list.ListSort
import io.github.kauri_off.kiroku.core.list.SortDirection
import io.github.kauri_off.kiroku.core.list.order
import io.github.kauri_off.kiroku.core.model.EntryStatus
import io.github.kauri_off.kiroku.core.model.ListStatus
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import io.github.kauri_off.kiroku.core.repository.UserRepository
import io.github.kauri_off.kiroku.core.user.ScriptedUserLists
import io.github.kauri_off.kiroku.core.user.UserListKeeper
import io.github.kauri_off.kiroku.core.user.UserListPart
import io.github.kauri_off.kiroku.core.user.UserListProgress
import io.github.kauri_off.kiroku.core.user.UserListState
import io.github.kauri_off.kiroku.wiring.MainDispatcherRule
import io.github.kauri_off.kiroku.wiring.TestGraph
import io.github.kauri_off.kiroku.wiring.foregroundScope
import io.github.kauri_off.kiroku.wiring.showing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class UserListViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @get:Rule
    val main = MainDispatcherRule(dispatcher)

    private val fixtures = Fixtures.reference
    private val otherName = fixtures.otherUserName

    // One whole read of the public user's list: a request a part.
    private val wholeRead = (fixtures.otherUserList.size + DemoUserLists.PART_SIZE - 1) / DemoUserLists.PART_SIZE

    private class App(
        val graph: TestGraph,
        val failed: MutableList<DataError> = mutableListOf(),
    ) {
        val requests get() = graph.demo.userLists.requests
    }

    private fun TestScope.app(scope: CoroutineScope = foregroundScope()) = App(TestGraph(Demo(fixtures, scope)))

    private fun App.list(
        name: String = otherName,
        user: UserRepository = graph.user,
        saved: SavedStateHandle = SavedStateHandle(),
    ) = UserListViewModel(
        name,
        user,
        graph.list.observeOwnedEntries(),
        graph.session,
        graph.connection,
        graph.clock,
        graph.titleLanguage,
        saved,
        { failed += it },
        graph.background,
    )

    private val UserListViewModel.tabs get() = state.value.content as ListContent.Tabs

    private fun UserListViewModel.ids(status: EntryStatus) =
        tabs.pages
            .getValue(status)
            .rows
            .map { it.id }

    @Test
    fun `changing title language reorders and relabels the open public list without a new download`() =
        runTest(dispatcher) {
            val app = app()
            val list = app.list()
            showing(list.state, list.shown)
            advanceUntilIdle()
            list.onEvent(ListEvent.SelectSort(ListSort.Title))
            advanceUntilIdle()
            val before = list.tabs.pages.getValue(ListStatus.Watching)
            app.graph.preferences.setTitleLanguage(TitleLanguage.English)
            advanceUntilIdle()
            val after = list.tabs.pages.getValue(ListStatus.Watching)
            val expected =
                order(fixtures.otherUserList.filter { it.status == ListStatus.Watching }, ListSort.Title, { null }) {
                    it.anime.titles.preferred(TitleLanguage.English)
                }
            assertEquals(expected.map { it.anime.id }, after.rows.map { it.id })
            assertEquals(expected.map { it.anime.titles.preferred(TitleLanguage.English) }, after.rows.map { it.title })
            val row = after.rows.first()
            val summary = checkNotNull(list.summaryOf(row.id))
            assertEquals(TitleLanguage.English, summary.language)
            assertEquals(row.title, summary.anime.titles.preferred(summary.language))
            assertEquals(wholeRead, app.requests.size)
            assertEquals(before.ordering, after.ordering)
        }

    @Test
    fun `opened after the profile read the list, it asks for nothing and shows the whole list`() =
        runTest(dispatcher) {
            val app = app()
            app.graph.user.refreshList(otherName)
            assertEquals(wholeRead, app.requests.size)
            val airingAsked = app.graph.demo.airingSource.requests.size
            val list = app.list()
            showing(list.state, list.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(wholeRead, app.requests.size)
            assertEquals(
                fixtures.otherUserList.size,
                list.tabs.pages.values
                    .sumOf { it.rows.size },
            )
            assertNull(list.state.value.reading)
            assertEquals(airingAsked, app.graph.demo.airingSource.requests.size)
        }

    @Test
    fun `while the list is read each part goes at its tabs' ends, and the order is computed when the read ends`() =
        runTest(dispatcher) {
            val app = app()
            app.graph.demo.server.latency = 10.milliseconds
            val airingAsked = app.graph.demo.airingSource.requests.size
            val list = app.list()
            val seen = mutableListOf<ListState>()
            backgroundScope.launch { list.state.collect { seen += it } }
            showing(list.shown)
            runCurrent()
            advanceTimeBy(35.milliseconds)
            runCurrent()
            val reading = list.state.value.reading!!
            assertTrue(reading.loaded in 1 until fixtures.otherUserList.size)
            assertEquals(
                reading.loaded,
                list.tabs.pages.values
                    .sumOf { it.rows.size },
            )
            advanceUntilIdle()
            assertNull(list.state.value.reading)
            val shown = seen.mapNotNull { it.reading?.loaded }.filter { it > 0 }
            assertEquals(shown.sorted(), shown)
            assertTrue(seen.mapNotNull { (it.content as? ListContent.Tabs)?.pages?.values }.flatten().all { it.ordering == 0 })
            val completed = fixtures.otherUserList.filter { it.status == ListStatus.Completed }
            // No row moves while the list is read: each tab only grows at its end, in the order the titles came.
            val during =
                seen
                    .filter { it.reading != null }
                    .mapNotNull {
                        (it.content as? ListContent.Tabs)
                            ?.pages
                            ?.get(ListStatus.Completed)
                            ?.rows
                            ?.map { row -> row.id }
                    }
            assertTrue(during.size > 1)
            during.zipWithNext().forEach { (before, after) -> assertEquals(before, after.take(before.size)) }
            assertEquals(completed.map { it.anime.id }.take(during.last().size), during.last())
            assertEquals(
                order(completed, ListSort.LastUpdated, { null }) { it.anime.titles.romaji }.map { it.anime.id },
                list.ids(ListStatus.Completed),
            )
            assertEquals(airingAsked, app.graph.demo.airingSource.requests.size)
        }

    // Five seconds under a title page stop the page's state, not its read: coming back, the rows are as they were.
    @Test
    fun `a title page opened during a read keeps the read and the rows`() =
        runTest(dispatcher) {
            val app = app()
            app.graph.demo.server.latency = PART_TIME
            val list = app.list()
            val screen = showing(list.state, list.shown)
            runCurrent()
            advanceTimeBy(PART_TIME * 2 + 1.milliseconds)
            runCurrent()
            val before = list.ids(ListStatus.Completed)
            assertTrue(before.isNotEmpty())
            screen.cancel()
            advanceTimeBy(UNDER_A_TITLE)
            runCurrent()
            showing(list.state, list.shown)
            runCurrent()
            assertEquals(before, list.ids(ListStatus.Completed).take(before.size))
            advanceUntilIdle()
            assertEquals(wholeRead, app.requests.size)
            assertEquals(
                fixtures.otherUserList.size,
                list.tabs.pages.values
                    .sumOf { it.rows.size },
            )
        }

    @Test
    fun `a public row keeps its title without progress while the viewer's list is delayed`() =
        runTest(dispatcher) {
            val app = app()
            val list =
                UserListViewModel(
                    otherName,
                    app.graph.user,
                    kotlinx.coroutines.flow.flow { kotlinx.coroutines.awaitCancellation() },
                    app.graph.session,
                    app.graph.connection,
                    app.graph.clock,
                    flowOf(TitleLanguage.Romaji),
                    SavedStateHandle(),
                    {},
                    app.graph.background,
                )
            showing(list.state, list.shown)
            runCurrent()
            advanceUntilIdle()
            assertTrue(
                list.tabs.pages.values
                    .sumOf { it.rows.size } > 0,
            )
            val row =
                list.tabs.pages.values
                    .flatMap { it.rows }
                    .single { it.id == FixtureAnime.exactToWatch.id }
            val summary = checkNotNull(list.summaryOf(row.id))
            assertEquals(row.title, summary.title)
            assertNull(summary.entry)
        }

    @Test
    fun `a tab of a status the app does not know is not kept for a new process`() =
        runTest(dispatcher) {
            val app = app()
            val saved = SavedStateHandle()
            val list = app.list(saved = saved)
            list.onEvent(ListEvent.SelectTab(Fixtures.unknownListStatus))
            list.onEvent(ListEvent.SelectTab(ListStatus.Dropped))
            val again = app.list(saved = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }))
            assertEquals(ListStatus.Dropped, again.state.value.tab)
            list.onEvent(ListEvent.SelectTab(Fixtures.unknownListStatus))
            val third = app.list(saved = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }))
            assertEquals(ListStatus.Watching, third.state.value.tab)
        }

    @Test
    fun `no event of the screen reaches a write`() =
        runTest(dispatcher) {
            val app = app()
            val list = app.list()
            showing(list.state, list.shown)
            runCurrent()
            advanceUntilIdle()
            val writes = app.graph.demo.server.requests
            val downloads = app.graph.demo.server.listDownloads
            val id = FixtureAnime.exactToWatch.id
            listOf(
                ListEvent.PlusOne(id),
                ListEvent.Edit(id),
                ListEvent.SelectTab(ListStatus.Completed),
                ListEvent.OpenSort,
                ListEvent.SelectSort(ListSort.Score),
                ListEvent.SelectDirection(SortDirection.Ascending),
                ListEvent.DismissSort,
                ListEvent.StartFilter,
                ListEvent.FilterChanged("a"),
                ListEvent.EndFilter,
                ListEvent.Refresh,
                ListEvent.Retry,
                ListEvent.Open(id),
                ListEvent.Search,
                ListEvent.SignIn,
                ListEvent.Back,
            ).forEach(list::onEvent)
            advanceUntilIdle()
            assertEquals(writes, app.graph.demo.server.requests)
            assertEquals(downloads, app.graph.demo.server.listDownloads)
            assertEquals(
                fixtures.entries,
                app.graph.list
                    .observeEntries()
                    .first(),
            )
            assertTrue(app.failed.isEmpty())
        }

    @Test
    fun `a row opens its title with the person's own entry, not the other user's`() =
        runTest(dispatcher) {
            val app = app()
            val list = app.list()
            showing(list.state, list.shown)
            runCurrent()
            advanceUntilIdle()
            val summary = list.summaryOf(FixtureAnime.exactToWatch.id)!!
            assertEquals(fixtures.entryFor(FixtureAnime.exactToWatch.id), summary.entry)
            val madeUp = fixtures.otherUserList.last().anime
            assertNull(list.summaryOf(madeUp.id)!!.entry)
            assertEquals(madeUp, list.summaryOf(madeUp.id)!!.anime)
        }

    @Test
    fun `an entry of a status the app does not know is on its own tab`() =
        runTest(dispatcher) {
            val app = app()
            val source = ScriptedUserLists(latency = 0.milliseconds)
            val unknown = fixtures.otherUserEntries.first().let { it.copy(values = it.values.copy(status = Fixtures.unknownListStatus)) }
            source.has(otherName, listOf(UserListPart(fixtures.otherUserEntries.drop(1) + unknown)))
            val keeper = UserListKeeper(source, backgroundScope, unexpected = { throw it })
            val list = app.list(user = keeper.beside(app.graph.user))
            showing(list.state, list.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(ListStatus.entries + Fixtures.unknownListStatus, list.tabs.statuses)
            assertEquals(listOf(unknown.anime.id), list.ids(Fixtures.unknownListStatus))
            list.onEvent(ListEvent.SelectTab(Fixtures.unknownListStatus))
            advanceUntilIdle()
            assertEquals(Fixtures.unknownListStatus, list.state.value.tab)
        }

    @Test
    fun `a private list and an unknown name are each their own state, and are not asked again by the page`() =
        runTest(dispatcher) {
            val app = app()
            val private = app.list(fixtures.privateUserName)
            val nobody = app.list("no_such_user")
            showing(private.state, private.shown, nobody.state, nobody.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(ListContent.Failed(ListFailure.PrivateList), private.state.value.content)
            assertEquals(ListContent.Failed(ListFailure.UnknownUser), nobody.state.value.content)
            assertEquals(2, app.requests.size)
        }

    @Test
    fun `offline the page fails with Retry, which reads the list once the connection is back`() =
        runTest(dispatcher) {
            val app = app()
            app.graph.demo.server.offline.value = true
            val list = app.list()
            showing(list.state, list.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(ListContent.Failed(ListFailure.NoConnection), list.state.value.content)
            app.graph.demo.server.offline.value = false
            advanceUntilIdle()
            assertEquals(
                fixtures.otherUserList.size,
                list.tabs.pages.values
                    .sumOf { it.rows.size },
            )
        }

    @Test
    fun `reconnecting after two parts starts again at the first part and finishes once`() =
        runTest(dispatcher) {
            val app = app()
            val (first, second, third) = fixtures.otherUserEntries
            val parts = listOf(first, second, third).map { UserListPart(listOf(it)) }
            val source = ScriptedUserLists(PART_TIME)
            source.has(otherName, parts.take(2), DataError.NoConnection)
            val keeper = UserListKeeper(source, foregroundScope(), unexpected = { throw it })
            val list = app.list(user = keeper.beside(app.graph.user))
            showing(list.state, list.shown)
            advanceTimeBy(PART_TIME * 2)
            runCurrent()
            assertEquals(listOf(first.anime.id, second.anime.id), list.ids(ListStatus.Watching))
            app.graph.connectionSays.value = false
            advanceUntilIdle()
            assertEquals(ListContent.Failed(ListFailure.NoConnection), list.state.value.content)
            assertEquals(3, source.asked.size)

            source.has(otherName, parts)
            app.graph.connectionSays.value = true
            advanceTimeBy(PART_TIME)
            runCurrent()
            assertEquals(listOf(first.anime.id), list.ids(ListStatus.Watching))
            advanceUntilIdle()
            assertEquals(3, list.state.value.listSize)
            assertEquals(setOf(first.anime.id, second.anime.id, third.anime.id), list.ids(ListStatus.Watching).toSet())
            app.graph.connectionSays.value = false
            runCurrent()
            app.graph.connectionSays.value = true
            advanceUntilIdle()
            assertEquals(6, source.asked.size)
        }

    @Test
    fun `a replacement part without an observed reset uses its own statuses and arrival order`() =
        runTest(dispatcher) {
            val app = app()
            val (first, second, third) = fixtures.otherUserEntries
            val reads = MutableStateFlow<UserListState>(UserListState.Reading(listOf(second, first), null, null))
            val user =
                object : UserRepository by app.graph.user {
                    override fun observeList(name: String) = reads
                }
            val list = app.list(user = user)
            showing(list.state, list.shown)
            runCurrent()
            list.onEvent(ListEvent.SelectSort(ListSort.Title))
            runCurrent()
            assertEquals(listOf(first.anime.id, second.anime.id), list.ids(ListStatus.Watching))
            reads.value = UserListState.Reading(listOf(second, first, third), null, null)
            runCurrent()
            assertEquals(listOf(first.anime.id, second.anime.id, third.anime.id), list.ids(ListStatus.Watching))

            val moved = second.copy(values = second.values.copy(status = ListStatus.Completed))
            reads.value = UserListState.Reading(listOf(moved, first, third), null, null)
            runCurrent()
            assertEquals(listOf(first.anime.id, third.anime.id), list.ids(ListStatus.Watching))
            assertEquals(listOf(second.anime.id), list.ids(ListStatus.Completed))
            val completed = list.tabs.pages.getValue(ListStatus.Completed)

            val replacement = UserListState.Reading(listOf(third, moved, first), null, null)
            reads.value = replacement
            runCurrent()
            assertEquals(listOf(third.anime.id, first.anime.id), list.ids(ListStatus.Watching))
            assertSame(completed, list.tabs.pages.getValue(ListStatus.Completed))
            reads.value = UserListState.Whole(replacement.entries, null)
            runCurrent()
            assertEquals(listOf(first.anime.id, third.anime.id), list.ids(ListStatus.Watching))
            reads.value = replacement
            runCurrent()
            assertEquals(listOf(third.anime.id, first.anime.id), list.ids(ListStatus.Watching))
        }

    @Test
    fun `a pull reads the list again under the one shown, and the state says so from the read's start`() =
        runTest(dispatcher) {
            val app = app()
            val list = app.list()
            showing(list.state, list.shown)
            runCurrent()
            advanceUntilIdle()
            app.graph.demo.server.latency = 10.milliseconds
            list.onEvent(ListEvent.Refresh)
            runCurrent()
            assertTrue(list.state.value.readingAgain)
            assertEquals(UserListProgress(0, null), list.state.value.reading)
            assertEquals(
                fixtures.otherUserList.size,
                list.tabs.pages.values
                    .sumOf { it.rows.size },
            )
            advanceTimeBy(15.milliseconds)
            runCurrent()
            assertTrue(list.state.value.readingAgain)
            assertTrue(
                list.state.value.reading!!
                    .loaded > 0,
            )
            advanceUntilIdle()
            assertFalse(list.state.value.readingAgain)
            assertNull(list.state.value.reading)
        }

    @Test
    fun `a pull that fails over the list shown keeps it, with a message`() =
        runTest(dispatcher) {
            val app = app()
            val list = app.list()
            showing(list.state, list.shown)
            runCurrent()
            advanceUntilIdle()
            app.graph.demo.server.failingLoads.value = true
            list.onEvent(ListEvent.Refresh)
            advanceUntilIdle()
            assertEquals(
                fixtures.otherUserList.size,
                list.tabs.pages.values
                    .sumOf { it.rows.size },
            )
            assertEquals(listOf(DataError.ServerError), app.failed)
        }

    @Test
    fun `a new sort is core's order of the tab, from its top, and the other tabs keep theirs`() =
        runTest(dispatcher) {
            val app = app()
            val list = app.list()
            showing(list.state, list.shown)
            runCurrent()
            advanceUntilIdle()
            val planned = list.tabs.pages.getValue(ListStatus.Planned)
            list.onEvent(ListEvent.SelectTab(ListStatus.Completed))
            list.onEvent(ListEvent.SelectSort(ListSort.Score))
            advanceUntilIdle()
            val completed = fixtures.otherUserList.filter { it.status == ListStatus.Completed }
            assertEquals(
                order(completed, ListSort.Score, { null }) { it.anime.titles.romaji }.map { it.anime.id },
                list.ids(ListStatus.Completed),
            )
            assertEquals(
                1,
                list.tabs.pages
                    .getValue(ListStatus.Completed)
                    .ordering,
            )
            assertTrue(planned === list.tabs.pages.getValue(ListStatus.Planned))
        }

    @Test
    fun `a rotation during a read neither restarts it nor takes its progress back`() =
        runTest(dispatcher) {
            val app = app()
            app.graph.demo.server.latency = 10.milliseconds
            val list = app.list()
            val screen = showing(list.state, list.shown)
            runCurrent()
            advanceTimeBy(25.milliseconds)
            runCurrent()
            val before =
                list.state.value.reading!!
                    .loaded
            assertTrue(before > 0)
            screen.cancel()
            advanceTimeBy(ROTATION)
            showing(list.state, list.shown)
            runCurrent()
            assertTrue(
                (
                    list.state.value.reading
                        ?.loaded ?: Int.MAX_VALUE
                ) >= before,
            )
            advanceUntilIdle()
            assertEquals(wholeRead, app.requests.size)
        }

    @Test
    fun `a page left for good during a read asks for no further part`() =
        runTest(dispatcher) {
            val app = app()
            app.graph.demo.server.latency = 10.milliseconds
            val list = app.list()
            showing(list.state, list.shown)
            runCurrent()
            advanceTimeBy(25.milliseconds)
            runCurrent()
            val asked = app.requests.size
            assertTrue(asked in 1 until wholeRead)
            list.viewModelScope.cancel()
            advanceUntilIdle()
            assertEquals(asked, app.requests.size)
        }

    @Test
    fun `nothing is read before the page counts as shown`() =
        runTest(dispatcher) {
            val app = app()
            val list = app.list()
            showing(list.state)
            runCurrent()
            advanceUntilIdle()
            assertTrue(app.requests.isEmpty())
            assertEquals(ListContent.Loading, list.state.value.content)
        }

    @Test
    fun `all matching public entries keep their owner status without another request`() =
        runTest(dispatcher) {
            val app = app()
            val list = app.list()
            showing(list.state, list.shown)
            advanceUntilIdle()
            val before = list.tabs
            val requests = app.requests.toList()
            val airing =
                app.graph.demo.airingSource.requests
                    .toList()
            list.onEvent(ListEvent.FilterChanged("kagerou"))
            Snapshot.sendApplyNotifications()
            advanceUntilIdle()
            val matches = list.state.value.matches!!
            val expected =
                fixtures.otherUserList
                    .filter {
                        it.anime.titles.romaji
                            .contains("kagerou", ignoreCase = true)
                    }.associate { it.anime.id to it.status }
            assertTrue(expected.values.toSet().size > 1)
            assertEquals(expected, matches.associate { it.id to it.status })
            assertTrue(matches.none { it.plusOne || it.line3 != null })
            assertSame(before, list.tabs)
            assertEquals(requests, app.requests)
            assertEquals(airing, app.graph.demo.airingSource.requests)
        }

    @Test
    fun `the tab and the filter come back after a new process`() =
        runTest(dispatcher) {
            val app = app()
            val saved = SavedStateHandle()
            val list = app.list(saved = saved)
            showing(list.state, list.shown)
            runCurrent()
            advanceUntilIdle()
            list.onEvent(ListEvent.SelectTab(ListStatus.Completed))
            list.onEvent(ListEvent.FilterChanged("Kage"))
            val again = app.list(saved = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }))
            showing(again.state, again.shown)
            runCurrent()
            advanceUntilIdle()
            assertEquals(ListStatus.Completed, again.state.value.tab)
            assertEquals("Kage", again.filter)
        }

    private companion object {
        val ROTATION = 1_000.milliseconds
        val UNDER_A_TITLE = 6_000.milliseconds

        // Longer than a title page is looked at here, so the read is still going when the page is shown again.
        val PART_TIME = 4_000.milliseconds
    }
}
