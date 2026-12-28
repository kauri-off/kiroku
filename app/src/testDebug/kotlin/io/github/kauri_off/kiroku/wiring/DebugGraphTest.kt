package io.github.kauri_off.kiroku.wiring

import android.app.NotificationManager
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.fixtures.FixtureAnime
import io.github.kauri_off.kiroku.core.fixtures.FixtureTime
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.notify.RunTrigger
import io.github.kauri_off.kiroku.core.repository.ListWrite
import io.github.kauri_off.kiroku.notify.EpisodeNotifications
import io.github.kauri_off.kiroku.notify.MarkWatchedTries
import io.github.kauri_off.kiroku.notify.markWatched
import io.github.kauri_off.kiroku.sandbox.SandboxGraph
import io.github.kauri_off.kiroku.search.searchStandIn
import io.github.kauri_off.kiroku.source.DataSource
import io.github.kauri_off.kiroku.source.SourceChoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.ZoneId
import java.util.TimeZone

// The graph a debug or preview build starts with, by the client id it was built with and the source chosen.
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class DebugGraphTest {
    @get:Rule(order = AppEnds.OUTERMOST)
    val appEnds = AppEnds()

    private val device = Clock.offset(FixtureTime.clock, Duration.ofDays(7 * 30 + 2))
    private val context get() = RuntimeEnvironment.getApplication()

    // The graph of a process that starts now.
    private fun TestScope.started(
        clientId: String,
        clock: Clock = device,
    ) = createGraph(context, clientId, clock, backgroundScope)

    @Test
    fun `a debug build without a client id runs on the demo data of the device's week`() =
        runTest {
            for (id in listOf("", "  ")) {
                val graph = started(id)
                assertTrue(graph is DemoGraph)
                assertNull(graph.manga)
                assertNull(graph.mangaList)
                assertNull(graph.mangaListEditor)
                assertEquals(Fixtures.at(device).entries, graph.list.observeEntries().first())
                assertEquals(Fixtures.at(device).now, graph.clock.instant())
            }
        }

    @Test
    fun `the demo cannot restore a withdrawn failure after notifications are enabled again`() =
        runTest {
            var now = device.instant()
            val clock =
                object : Clock() {
                    override fun instant() = now

                    override fun getZone() = device.zone

                    override fun withZone(zone: ZoneId) = this
                }
            val graph = started("", clock) as DemoGraph
            val next = checkNotNull(graph.notifications.run(RunTrigger.AppOpened).alarm)
            now = now.plus(Duration.between(graph.clock.instant(), next)).plusSeconds(1)
            val report = graph.notifications.run(RunTrigger.Alarm)
            val sent = report.posted.first()
            val tag = EpisodeNotifications.tag(DataSource.Demo.key, sent.anime.id)
            val system = context.getSystemService(NotificationManager::class.java)
            val posted = system.activeNotifications.single { it.tag == tag }
            val action = posted.notification.actions.single()
            val mark = checkNotNull(shadowOf(action.actionIntent).savedIntent.markWatched())
            val tries = MarkWatchedTries(graph.withoutScreen, graph.clock) { throw it }
            system.cancel(tag, posted.id)
            tries.gaveUp(mark)
            val failure = system.activeNotifications.single { it.tag == tag }
            assertTrue(failure.notification.actions.isNullOrEmpty())

            graph.notifications.changeSettings { it.copy(on = false) }
            graph.notifications.changeSettings { it.copy(on = true) }
            assertTrue(system.activeNotifications.none { it.tag == tag })

            tries.attempt(mark, graph.clock.instant().minus(MarkWatchedTries.WAITED_AT_MOST), 1)

            assertTrue(system.activeNotifications.none { it.tag == tag })
        }

    @Test
    fun `the demo clock follows the device's time zone`() =
        runTest {
            val original = TimeZone.getDefault()
            try {
                val graph = started("", DeviceClock)
                TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
                assertEquals(ZoneId.of("Asia/Tokyo"), graph.clock.zone)
                TimeZone.setDefault(TimeZone.getTimeZone("Europe/Lisbon"))
                assertEquals(ZoneId.of("Europe/Lisbon"), graph.clock.zone)
            } finally {
                TimeZone.setDefault(original)
            }
        }

    @Test
    fun `with a client id a debug build starts on the real account, and after the choice on the demo`() =
        runTest {
            val first = started("0123abcd")
            assertTrue(first is LiveGraph)
            assertNotNull(first.mangaList)
            assertSame(first.mangaList, first.mangaListEditor)
            assertNotNull(first.mangaCatalogue)
            assertEquals(Session.SignedOut, first.session.observeSession().first())
            assertEquals(emptyList<ListEntry>(), first.list.observeEntries().first())

            assertTrue(SourceChoice(context).choose(DataSource.Demo))
            val next = started("0123abcd")
            assertTrue(next is DemoGraph)
            assertEquals(Fixtures.at(device).entries, next.list.observeEntries().first())
        }

    // The sandbox reads its files at its first request: a start reads none, and holds no sign-in of the real account.
    @Test
    fun `after the choice a debug build starts on the sandbox, with a client id and without, and nothing is asked before a request`() =
        runTest {
            assertTrue(SourceChoice(context).choose(DataSource.Sandbox))
            for (id in listOf("0123abcd", "")) {
                // One process holds one graph: this start's work ends before the next one opens the same files.
                val process = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
                val graph = createGraph(context, id, device, process, live = { error("The sandbox started the real account") })
                assertTrue(graph is SandboxGraph)
                assertTrue(graph.manga != null && graph.mangaList != null)
                assertSame(graph.mangaList, graph.mangaListEditor)
                assertNull(graph.mangaCatalogue)
                assertEquals(emptyList<String>(), (graph as SandboxGraph).sandbox.mal.asked)
                assertEquals(Session.SignedOut, graph.session.observeSession().first())
                assertTrue(graph.signIn.canStart)
                process.coroutineContext.job.cancelAndJoin()
            }
            assertFalse(
                context.noBackupFilesDir
                    .list()
                    .orEmpty()
                    .any { it.startsWith("sandbox.mal") },
            )
        }

    @Test
    fun `the browse fixtures belong to the demo and the sandbox`() =
        runTest {
            val graphs =
                DataSource.entries.associateWith { source ->
                    assertTrue(SourceChoice(context).choose(source))
                    started("0123abcd")
                }
            val standingIn = graphs.filterValues { searchStandIn(it) != null }.keys
            assertEquals(setOf(DataSource.Demo, DataSource.Sandbox), standingIn)
            assertEquals(standingIn, graphs.filterValues { it.madeUp }.keys)
            assertTrue(graphs.getValue(DataSource.Account) is LiveGraph)
        }

    @Test
    fun `without a client id a debug build can be told to start on the real account`() =
        runTest {
            assertTrue(SourceChoice(context).choose(DataSource.Account))
            val graph = started("")
            assertFalse(graph is DemoGraph)
            assertEquals(Session.SignedOut, graph.session.observeSession().first())
        }

    // The live graph alone makes the HTTP client, so a start that never asks for it has none.
    @Test
    fun `either non account source retires the account capture directory at startup`() =
        runTest {
            for (source in listOf(DataSource.Demo, DataSource.Sandbox)) {
                val root = mangaCaptureRoot(context)
                File(root, "run-abandoned").apply { mkdirs() }.resolve("answer.tmp").writeText("projected test evidence")
                File(root, "capture-abandoned").apply { mkdirs() }.resolve("reply.txt").writeText("projected test evidence")
                assertTrue(SourceChoice(context).choose(source))
                createGraph(context, "", Clock.systemUTC(), backgroundScope, live = { error("Unexpected account graph") })
                withContext(Dispatchers.IO) {
                    withTimeout(5_000) { while (root.exists()) delay(20) }
                }
            }
        }

    @Test
    fun `a start on the demo builds no live graph, with a client id and without`() =
        runTest {
            assertTrue(SourceChoice(context).choose(DataSource.Demo))
            for (id in listOf("0123abcd", "")) {
                val graph = createGraph(context, id, device, backgroundScope, live = { error("The demo built a live graph") })
                assertTrue(graph is DemoGraph)
                assertEquals(Outcome.Success(Unit), graph.list.sync())
            }
        }

    @Test
    fun `a +1 made through the demo list reaches an observer of that list`() =
        runTest {
            val graph = started("")
            val seen = mutableListOf<List<ListEntry>>()
            backgroundScope.launch { graph.list.observeEntries().collect { seen += it } }
            runCurrent()
            val anime = FixtureAnime.exactToWatch
            val before =
                seen
                    .last()
                    .single { it.anime.id == anime.id }
                    .values.watchedEpisodes

            graph.list.write(ListWrite.MarkNextWatched(anime))
            runCurrent()

            assertEquals(
                before + 1,
                seen
                    .last()
                    .single { it.anime.id == anime.id }
                    .values.watchedEpisodes,
            )
        }
}
