package io.github.kauri_off.kiroku.sandbox

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.testing.TestListenableWorkerBuilder
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.DataException
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.ListStatus
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import io.github.kauri_off.kiroku.core.notify.Coming
import io.github.kauri_off.kiroku.core.notify.RunTrigger
import io.github.kauri_off.kiroku.core.notify.Shown
import io.github.kauri_off.kiroku.core.repository.ListWrite
import io.github.kauri_off.kiroku.core.repository.SignInStep
import io.github.kauri_off.kiroku.data.network.Device
import io.github.kauri_off.kiroku.data.sandbox.SandboxAiring
import io.github.kauri_off.kiroku.data.sandbox.SandboxMal
import io.github.kauri_off.kiroku.notify.EpisodeNotifications
import io.github.kauri_off.kiroku.notify.HeldRuns
import io.github.kauri_off.kiroku.notify.HeldRunsOwner
import io.github.kauri_off.kiroku.notify.MarkWatched
import io.github.kauri_off.kiroku.notify.MarkWatchedReceiver
import io.github.kauri_off.kiroku.notify.MarkWatchedTries
import io.github.kauri_off.kiroku.notify.MarkWatchedWork
import io.github.kauri_off.kiroku.notify.MarkWatchedWorker
import io.github.kauri_off.kiroku.notify.NotSavedNotice
import io.github.kauri_off.kiroku.notify.PeriodicWork
import io.github.kauri_off.kiroku.notify.PeriodicWorker
import io.github.kauri_off.kiroku.notify.Tap
import io.github.kauri_off.kiroku.notify.TestScheduledWork
import io.github.kauri_off.kiroku.notify.Tried
import io.github.kauri_off.kiroku.notify.WaitingEndWorker
import io.github.kauri_off.kiroku.notify.markWatched
import io.github.kauri_off.kiroku.scenario.Scenario
import io.github.kauri_off.kiroku.scenario.WriteFault
import io.github.kauri_off.kiroku.wiring.AppEnds
import io.github.kauri_off.kiroku.wiring.KeysInMemory
import io.github.kauri_off.kiroku.wiring.ListWork
import io.github.kauri_off.kiroku.wiring.LiveParts
import io.github.kauri_off.kiroku.wiring.WithoutScreen
import io.github.kauri_off.kiroku.wiring.WithoutScreenOwner
import io.github.kauri_off.kiroku.wiring.applicationScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

// "Mark watched" from a notification on the sandbox (N9): each try of a tap as its scheduled work makes it, in one process
// of the app after another over the same files, with no request leaving the device.
@RunWith(RobolectricTestRunner::class)
class SandboxMarkWatchedTest {
    @get:Rule(order = AppEnds.OUTERMOST)
    val appEnds = AppEnds()

    @get:Rule(order = 0)
    val keystore =
        object : ExternalResource() {
            override fun before() = KeysInMemory.install()

            override fun after() = KeysInMemory.uninstall()
        }

    @get:Rule(order = 1)
    val connections = SandboxAppTest.NoConnection()

    @get:Rule(order = 2)
    val hurried = HurriedAniList()

    @get:Rule(order = 2)
    val time = MovedClock()

    private val context get() = RuntimeEnvironment.getApplication()
    private val unexpected = CopyOnWriteArrayList<Throwable>()

    private class Process(
        val graph: SandboxGraph,
        val scope: CoroutineScope,
    )

    private var process: Process? = null

    private fun <T> waited(block: suspend () -> T): T = runBlocking { withTimeout(WAIT) { block() } }

    // A new process of the app on the sandbox, over the files the one before it left; that one has ended.
    private fun started(): SandboxGraph {
        ended()
        val scope = applicationScope(unexpected::add)
        val graph =
            SandboxGraph.create(context, Clock.systemUTC(), Online) { source, device, clock ->
                LiveParts(context, source, SandboxMal.CLIENT_ID, clock, scope, unexpected::add, device = device)
            }
        process = Process(graph, scope)
        return graph
    }

    private fun ended() {
        val was = process ?: return
        process = null
        waited {
            was.scope.coroutineContext.job
                .cancelAndJoin()
        }
    }

    @After
    fun end() {
        ended()
        assertEquals(emptyList<String>(), unexpected.map { it.stackTraceToString() })
        assertEquals(emptyList<URI>(), connections.asked)
    }

    private fun now(): Instant = Instant.now().plus(time.ahead)

    private fun SandboxGraph.signedIn() =
        waited {
            signIn.start { error("The sandbox opened a browser") }
            assertEquals(SignInStep.SignedIn, signIn.step.first { it == SignInStep.SignedIn || it is SignInStep.Failed })
        }

    private fun SandboxGraph.synced() {
        assertEquals(Outcome.Success(Unit), waited { list.sync() })
        assertEquals(Outcome.Success(Unit), waited { airing.refresh() })
    }

    // Signed in, with the list and its airing data downloaded.
    private fun ready(): SandboxGraph = started().also { it.signedIn() }.also { it.synced() }

    private fun SandboxGraph.tries() = MarkWatchedTries(withoutScreen, checkNotNull(SandboxGraph.movedClock), unexpected::add)

    // One try of a tap on [title]'s notification for [episode], tapped at [tappedAt], after [tried] tries.
    private fun SandboxGraph.tried(
        title: AnimeId,
        episode: Int,
        tappedAt: Instant = now(),
        tried: Int = 0,
        madeIn: SignInId? = null,
    ): Tried = waited { tries().attempt(markOf(title, episode, madeIn ?: signIn()), tappedAt, tried) }

    // The action of [title]'s notification as it is shown, or as one for [episode] would be.
    private fun markOf(
        title: AnimeId,
        episode: Int,
        owner: SignInId,
        source: String = SOURCE,
    ) = MarkWatched(source, title, episode, shown()[title] ?: Shown(episode, null, episode, now(), now()), owner)

    private fun SandboxGraph.watching(): ListEntry =
        waited { list.observeEntries().first() }.first { it.status == ListStatus.Watching && it.anime.id != soon }

    private fun SandboxGraph.entry(title: AnimeId): ListEntry = checkNotNull(waited { list.observeEntry(title).first() })

    // The count MAL has, as a download brings it.
    private fun SandboxGraph.watchedAtMal(title: AnimeId): Int {
        assertEquals(Outcome.Success(Unit), waited { list.sync() })
        return entry(title).values.watchedEpisodes
    }

    private fun SandboxGraph.requests(since: Int): List<String> = sandbox.mal.asked.drop(since)

    private fun SandboxGraph.asked(): Int = sandbox.mal.asked.size

    private fun SandboxGraph.writes(since: Int): List<String> = requests(since).filter { it.startsWith(PATCH) }

    // What the device shows of the sandbox's notifications, as the engine reads it back.
    private fun shown(): Map<AnimeId, Shown> = waited { EpisodeNotifications(context, SOURCE, { TitleLanguage.Romaji }).shown() }

    private fun posted(title: AnimeId): Notification? =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .activeNotifications
            .singleOrNull { it.tag == EpisodeNotifications.tag(SOURCE, title) && it.id == EpisodeNotifications.EPISODE_ID }
            ?.notification

    private val soon = AnimeId(SandboxAiring.SOON)

    private fun SandboxGraph.coming(): List<Coming> = waited { notifications.observeComing().first { it != null } }!!

    // Signed in to a sandbox laid out as of now and synced, with the soon title's episode aired since and announced by the alarm's run.
    private fun announced(): SandboxGraph {
        val graph = started()
        graph.signedIn()
        waited { withContext(Dispatchers.IO) { graph.sandbox.reset() } }
        graph.synced()
        waited { graph.withoutScreen.notificationRuns!!.run(RunTrigger.AppOpened) }
        val next = graph.coming().single { it.anime.id == soon }
        time.ahead = time.ahead + Duration.between(now(), next.notifyAt).plusSeconds(1)
        waited { graph.withoutScreen.notificationRuns!!.run(RunTrigger.Alarm) }
        assertEquals(next.episode, shown().getValue(soon).episode)
        return graph
    }

    @Test
    fun `two taps, a tap after a sync brought the change, and a second try after MAL accepted the first raise the count once (N9)`() {
        val graph = ready()
        val title = graph.watching()
        val next = title.values.watchedEpisodes + 1
        val before = graph.asked()

        assertEquals(Tried.Saved, graph.tried(title.anime.id, next))
        assertEquals(Tried.Saved, graph.tried(title.anime.id, next))
        // A new process, as a second try of the same tap after MAL had accepted the first.
        val later = started()
        assertEquals(Tried.Saved, later.tried(title.anime.id, next, tried = 1))

        assertEquals(listOf(PATCH + ENTRY.format(title.anime.id.value)), later.writes(0) + graph.writes(before))
        assertEquals(next, later.watchedAtMal(title.anime.id))

        // The next episode marked by a screen, and the list synced, before its notification's action is tapped.
        val another = later.entry(title.anime.id)
        assertEquals(Outcome.Success(Unit), waited { later.list.send(ListWrite.MarkWatched(another.anime, next + 1)) })
        assertEquals(next + 1, later.watchedAtMal(title.anime.id))
        val synced = later.asked()
        assertEquals(Tried.Saved, later.tried(title.anime.id, next + 1))
        assertEquals(emptyList<String>(), later.writes(synced))
        assertEquals(next + 1, later.watchedAtMal(title.anime.id))
    }

    @Test
    fun `a tap for an episode that is not the next unwatched one changes nothing, and its notification says it could not be saved`() {
        val graph = announced()
        val title = graph.entry(soon)
        val watched = title.values.watchedEpisodes
        val notification = shown().getValue(soon)
        val before = graph.asked()

        for (episode in listOf(watched + 2, watched + 5)) assertEquals(Tried.NotSaved, graph.tried(soon, episode))

        assertEquals(emptyList<String>(), graph.writes(before))
        assertEquals(watched, graph.watchedAtMal(soon))
        // The title's notification says so in its place, and the engine takes it for the notification it posted: a run keeps it.
        assertEquals(COULD_NOT_SAVE.format(watched + 5), posted(soon)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(notification, shown().getValue(soon))
        waited { graph.withoutScreen.notificationRuns!!.run(RunTrigger.AppOpened) }
        assertEquals(COULD_NOT_SAVE.format(watched + 5), posted(soon)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(0, posted(soon)!!.actions.orEmpty().size)
    }

    @Test
    fun `a write that succeeded leaves the notification the list asks for (N7)`() {
        val graph = announced()
        val title = graph.entry(soon)
        val announced = shown().getValue(soon)
        val watched = title.values.watchedEpisodes
        assertEquals(watched + 1, announced.marks)

        assertEquals(Tried.Saved, graph.tried(soon, watched + 1))

        // Watched up to the announced episode, it goes; short of it, it stays and names the next episode, posted silently.
        if (watched + 1 >= announced.episode) {
            assertEquals(null, shown()[soon])
        } else {
            assertEquals(announced.copy(toWatch = announced.toWatch?.minus(1), marks = watched + 2), shown().getValue(soon))
            assertTrue(posted(soon)!!.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        }
    }

    @Test
    fun `offline the write waits, sends nothing, and is sent when the connection returns`() {
        val graph = ready()
        val title = graph.watching()
        val next = title.values.watchedEpisodes + 1
        graph.scenarios.set(Scenario(offline = true))
        val before = graph.asked()

        val waited = graph.tried(title.anime.id, next)

        assertEquals(Tried.Again(MarkWatchedTries.waitAfter(0)), waited)
        assertEquals(emptyList<String>(), graph.writes(before))
        graph.scenarios.set(Scenario())
        assertEquals(Tried.Saved, graph.tried(title.anime.id, next, tried = 1))
        assertEquals(1, graph.writes(before).size)
        assertEquals(next, graph.watchedAtMal(title.anime.id))
    }

    // MAL refuses a write, which sets its back-off.
    private fun SandboxGraph.refused() {
        val other = waited { list.observeEntries().first() }.last { it.status == ListStatus.Watching }
        scenarios.set(Scenario(writes = WriteFault.Refused))
        assertEquals(Outcome.Failure(DataError.Refused), waited { list.send(ListWrite.MarkNextWatched(other.anime)) })
        scenarios.set(Scenario())
        assertTrue(File(context.noBackupFilesDir, "sandbox.backoff").isFile)
    }

    @Test
    fun `during MAL's refusal no request is sent before its end, and the write is sent after it`() {
        val graph = ready()
        val title = graph.watching()
        val next = title.values.watchedEpisodes + 1
        graph.refused()
        val before = graph.asked()

        val waiting = graph.tried(title.anime.id, next)

        assertTrue("$waiting", waiting is Tried.Again)
        val wait = (waiting as Tried.Again).after
        assertTrue("$wait", wait > Duration.ofMinutes(14) && wait <= Duration.ofMinutes(15))
        // A try that comes early sends nothing either, and waits for what is left.
        time.ahead = time.ahead + wait.minusMinutes(1)
        val early = graph.tried(title.anime.id, next, tried = 1)
        assertTrue("$early", early is Tried.Again && early.after <= Duration.ofMinutes(1))
        assertEquals(emptyList<String>(), graph.requests(before))

        time.ahead = time.ahead + (early as Tried.Again).after
        assertEquals(Tried.Saved, graph.tried(title.anime.id, next, tried = 2))
        assertEquals(1, graph.writes(before).size)
        assertEquals(next, graph.watchedAtMal(title.anime.id))
    }

    private fun worker(request: OneTimeWorkRequest): MarkWatchedWorker =
        TestListenableWorkerBuilder
            .from(context, MarkWatchedWorker::class.java)
            .setInputData(request.workSpec.input)
            .build()

    @Test
    @Config(application = SandboxWorkerApplication::class)
    fun `scheduled work survives a process restart and renewal of the same sign-in before the write`() {
        val first = announced()
        val action = posted(soon)!!.actions.single().actionIntent
        val owner = first.signIn()
        time.ahead += DUE
        val mark = checkNotNull(shadowOf(action).savedIntent.markWatched())
        assertEquals(owner, mark.owner)
        assertEquals(soon, mark.title)
        assertTrue(waited { first.tries().accepts(mark) })
        val request = MarkWatchedWork.tryOf(Tap(mark, Instant.now()), Duration.ZERO)
        val graph = started()
        (context as SandboxWorkerApplication).withoutScreen = graph.withoutScreen
        val before = graph.asked()

        assertEquals(ListenableWorker.Result.success(), waited { worker(request).doWork() })

        val sent = graph.requests(before)
        assertEquals(TOKEN, sent.first())
        assertEquals(listOf(PATCH + ENTRY.format(soon.value)), sent.filter { it.startsWith(PATCH) })
        assertEquals(owner, graph.signIn())
    }

    @Test
    fun `a restart before sign-out is written cannot revive the session or its posted action`() {
        val first = announced()
        val mark = checkNotNull(shadowOf(posted(soon)!!.actions.single().actionIntent).savedIntent.markWatched())
        assertEquals(first.signIn(), mark.owner)
        val active = started()
        assertTrue(waited { active.tries().accepts(mark) })
        val tokens = File(context.noBackupFilesDir, "$SOURCE.tokens")
        val scratch = File(tokens.path + ".tmp")
        check(scratch.mkdir())
        File(scratch, "held").writeText("fixture")
        waited { active.session.signOut() }
        assertEquals(Session.SignedOut, waited { active.withoutScreen.session() })
        ended()
        assertTrue(tokens.length() > 37)

        val restarted = started()
        val sync = waited { restarted.withoutScreen.syncList() }
        val tried = waited { restarted.tries().attempt(mark, now(), 0) }
        assertEquals(emptyList<String>(), restarted.requests(0))
        assertEquals(ListWork.SignedOut, sync)
        assertEquals(Tried.Dropped, tried)
        assertFalse(waited { restarted.tries().accepts(mark) })
        assertEquals(Session.SignedOut, waited { restarted.session.observeSession().first() })
        assertEquals(emptyList<Any>(), ours())
        assertEquals(listOf("SessionFailure", "SessionFailure"), unexpected.map { it.javaClass.simpleName })
        unexpected.clear()

        check(scratch.deleteRecursively())
        waited { restarted.writeOwed() }
        assertEquals(37L, tokens.length())
        restarted.signedIn()
        assertFalse(waited { restarted.tries().accepts(mark) })
        assertEquals(Outcome.Success(Unit), waited { restarted.list.sync() })
    }

    @Test
    fun `an expired sign-in retains the action but sends no write and shows the failure`() {
        val graph = announced()
        val mark = checkNotNull(shadowOf(posted(soon)!!.actions.single().actionIntent).savedIntent.markWatched())
        graph.scenarios.set(Scenario(sessionExpired = true))
        waited { graph.list.sync() }
        assertEquals(Session.Expired(mark.owner), waited { graph.session.observeSession().first() })
        val before = graph.asked()

        assertTrue(waited { graph.tries().accepts(mark) })
        assertEquals(Tried.NotSaved, waited { graph.tries().attempt(mark, now(), 0) })

        assertEquals(emptyList<String>(), graph.requests(before))
        assertEquals(COULD_NOT_SAVE.format(mark.episode), posted(soon)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
    }

    // The process dies after the tap was taken and before MAL answers: the work's next run, in a new process, sends it once.
    @Test
    fun `a write whose process died before MAL answered is sent once by the next try`() {
        var graph = ready()
        // MAL made the write and its answer was lost; and the process died before the write was sent.
        for (answered in listOf(true, false)) {
            val title = graph.watching()
            val watched = graph.watchedAtMal(title.anime.id)
            val before = graph.asked()
            graph.sandbox.mal.delayMillis = ANSWER_TAKES
            val awaited = if (answered) PATCH else GET
            val trying = graph.tryingAside(markOf(title.anime.id, watched + 1, graph.signIn()))
            waited { while (graph.requests(before).none { it.startsWith(awaited) }) delay(POLL) }
            // The process dies: its try first, then the rest of it.
            waited { trying.cancelAndJoin() }
            ended()
            // MAL makes what it was sent, and its answer reaches nobody.
            Thread.sleep(ANSWER_TAKES + POLL)

            val later = started()
            assertEquals("$answered", Tried.Saved, later.tried(title.anime.id, watched + 1, tried = 1))

            assertEquals("$answered", 1, (graph.writes(before) + later.writes(0)).size)
            assertEquals("$answered", watched + 1, later.watchedAtMal(title.anime.id))
            graph = later
        }
    }

    // A try in a thread of its own, as scheduled work makes it, which the test can end as the process's death would.
    private fun SandboxGraph.tryingAside(mark: MarkWatched): Job {
        val trying = Job()
        thread { runBlocking(trying) { tries().attempt(mark, now(), 0) } }
        return trying
    }

    @Test
    fun `the waiting ends a day after the tap, and a try that starts later, or would wait past it, sends nothing and says so`() {
        val graph = announced()
        val title = graph.entry(soon)
        val next = title.values.watchedEpisodes + 1
        val before = graph.asked()

        assertEquals(Tried.NotSaved, graph.tried(soon, next, tappedAt = now().minus(MarkWatchedTries.WAITED_AT_MOST)))
        assertEquals(emptyList<String>(), graph.requests(before))
        assertEquals(COULD_NOT_SAVE.format(next), posted(soon)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())

        // MAL's refusal outlasts what is left of the day.
        graph.refused()
        val refused = graph.asked()
        val late = now().minus(MarkWatchedTries.WAITED_AT_MOST).plusSeconds(600)
        assertEquals(Tried.NotSaved, graph.tried(soon, next, tappedAt = late))
        assertEquals(emptyList<String>(), graph.requests(refused))
        // A wait that ends within the day is waited.
        val early = now().minus(MarkWatchedTries.WAITED_AT_MOST).plus(Duration.ofMinutes(20))
        assertTrue(graph.tried(soon, next, tappedAt = early) is Tried.Again)
        assertEquals(next - 1, graph.watchedAtMal(soon))
    }

    @Test
    fun `a tap on another source's notification sends nothing to this one's list`() {
        val graph = ready()
        val title = graph.watching()
        val before = graph.asked()

        val tried =
            waited { graph.tries().attempt(markOf(title.anime.id, title.values.watchedEpisodes + 1, graph.signIn(), "account"), now(), 0) }

        assertEquals(Tried.Dropped, tried)
        assertEquals(emptyList<String>(), graph.requests(before))
    }

    private fun SandboxGraph.signIn(): SignInId = (waited { session.observeSession().first() } as Session.SignedIn).signIn

    // Everything of the sandbox's on the device, the group's summary included.
    private fun ours() =
        shadowOf(context.getSystemService(NotificationManager::class.java)).activeNotifications.filter {
            it.tag?.contains(":$SOURCE") == true
        }

    @Test
    @Config(application = SandboxWorkerApplication::class)
    fun `a receiver admitted before sign-out cannot put work back after cancellation and before publication`() {
        val graph = announced()
        val app = context as SandboxWorkerApplication
        val admitted = CompletableDeferred<Session>()
        val resume = CompletableDeferred<Unit>()
        app.withoutScreen =
            object : WithoutScreen by graph.withoutScreen {
                override suspend fun session(): Session =
                    graph.withoutScreen.session().also {
                        admitted.complete(it)
                        resume.await()
                    }
            }
        val cancelling = AtomicBoolean()
        TestScheduledWork.install(app) { task ->
            val cancel = cancelling.getAndSet(false)
            task.run()
            if (cancel) resume.complete(Unit)
        }
        val owner = graph.signIn()
        val action = posted(soon)!!.actions.single().actionIntent
        action.send()
        shadowOf(Looper.getMainLooper()).idle()
        val receiver =
            shadowOf(app)
                .registeredReceivers
                .map { it.broadcastReceiver }
                .filterIsInstance<MarkWatchedReceiver>()
                .single()
        val finished = shadowOf(shadowOf(receiver).originalPendingResult).future
        assertEquals(Session.SignedIn(owner), waited { admitted.await() })

        cancelling.set(true)
        waited { graph.session.signOut() }
        assertTrue(resume.isCompleted)
        finished.get(WAIT, TimeUnit.MILLISECONDS)

        assertEquals(Session.SignedOut, waited { graph.withoutScreen.session() })
        assertEquals(emptyList<Any>(), WorkManager.getInstance(app).getWorkInfosByTag(MarkWatchedWork.sourceTag(SOURCE)).get())
        assertEquals(emptyList<Any>(), ours())
    }

    @Test
    fun `a failure ready to post cannot bring back the episode and summary withdrawn at sign-out`() {
        val graph = announced()
        val action = posted(soon)!!.actions.single().actionIntent
        val mark = checkNotNull(shadowOf(action).savedIntent.markWatched())
        val notice = checkNotNull(graph.withoutScreen.notSaved)
        val delayed =
            object : NotSavedNotice by notice {
                override suspend fun couldNotSave(
                    mark: MarkWatched,
                    anime: Anime?,
                ): Boolean {
                    assertEquals(soon, anime?.id)
                    graph.session.signOut()
                    assertEquals(emptyList<Any>(), ours())
                    return notice.couldNotSave(mark, anime)
                }
            }
        val work =
            object : WithoutScreen by graph.withoutScreen {
                override val notSaved = delayed
            }

        waited { MarkWatchedTries(work, graph.clock, unexpected::add).gaveUp(mark) }

        assertEquals(Session.SignedOut, waited { graph.withoutScreen.session() })
        assertEquals(emptyList<Any>(), ours())
    }

    @Test
    @Config(application = SandboxWorkerApplication::class)
    fun `a failed read cannot queue a retry after sign-out`() {
        TestScheduledWork.install(context)
        val graph = announced()
        val mark = checkNotNull(shadowOf(posted(soon)!!.actions.single().actionIntent).savedIntent.markWatched())
        (context as SandboxWorkerApplication).withoutScreen =
            object : WithoutScreen by graph.withoutScreen {
                override suspend fun titleOnList(id: AnimeId): Nothing {
                    graph.session.signOut()
                    throw DataException(DataError.StorageError)
                }
            }

        val request = MarkWatchedWork.tryOf(Tap(mark, Instant.now()), Duration.ZERO)
        assertEquals(ListenableWorker.Result.success(), waited { worker(request).doWork() })

        assertEquals(Session.SignedOut, waited { graph.withoutScreen.session() })
        assertEquals(emptyList<Any>(), WorkManager.getInstance(context).getWorkInfosByTag(MarkWatchedWork.sourceTag(SOURCE)).get())
        assertEquals(emptyList<Any>(), ours())
    }

    // S9: a sign-out takes the user's taps with it.
    @Test
    fun `a tap waiting at a sign-out ends with it, sends and shows nothing, and leaves no work`() {
        TestScheduledWork.install(context)
        val graph = announced()
        val next = graph.entry(soon).values.watchedEpisodes + 1
        val madeIn = graph.signIn()
        graph.scenarios.set(Scenario(offline = true))
        val tap = Tap(markOf(soon, next, madeIn), now())
        waited { MarkWatchedWork.tapped(context, tap).forEach { it.await() } }
        assertTrue(graph.tried(soon, next, madeIn = madeIn) is Tried.Again)
        assertEquals(
            2,
            WorkManager
                .getInstance(context)
                .getWorkInfosByTag(MarkWatchedWork.sourceTag(SOURCE))
                .get()
                .size,
        )
        graph.scenarios.set(Scenario())
        PeriodicWork.schedule(context)
        val periodic = listOf(PeriodicWork.ONLINE, PeriodicWork.STORED).associateWith { TestScheduledWork.periodic(context, it).single() }
        val before = graph.asked()

        waited { graph.session.signOut() }

        assertEquals(emptyList<Any>(), WorkManager.getInstance(context).getWorkInfosByTag(MarkWatchedWork.sourceTag(SOURCE)).get())
        // The periodic works are nobody's: they stay as they were, named by their worker alone, and run signed out as the app does.
        for ((name, was) in periodic) {
            val now = TestScheduledWork.periodic(context, name).single()
            assertEquals(was.id to WorkInfo.State.ENQUEUED, now.id to now.state)
            assertEquals(setOf(PeriodicWorker::class.java.name), now.tags)
        }
        // A try that a failed cancel would have left finds nobody signed in.
        assertEquals(Tried.Dropped, graph.tried(soon, next, madeIn = madeIn))
        waited { graph.tries().gaveUp(tap.mark) }
        assertEquals(emptyList<String>(), graph.writes(before))
        assertEquals(emptyList<Any>(), ours())
    }

    // As an Undo and a Retry are, a tap is bound to the sign-in whose list it was made in.
    @Test
    fun `a tap made in another sign-in's list sends nothing and shows nothing`() {
        val graph = announced()
        val shownBefore = posted(soon)?.extras?.getCharSequence(Notification.EXTRA_TEXT)
        val before = graph.asked()

        assertEquals(Tried.Dropped, graph.tried(soon, graph.entry(soon).values.watchedEpisodes + 1, madeIn = SignInId("another")))

        assertEquals(emptyList<String>(), graph.requests(before))
        assertEquals(shownBefore, posted(soon)?.extras?.getCharSequence(Notification.EXTRA_TEXT))
    }

    private fun action(): MarkWatched = checkNotNull(shadowOf(posted(soon)!!.actions.single().actionIntent).savedIntent.markWatched())

    private fun dismiss() {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(EpisodeNotifications.tag(SOURCE, soon), EpisodeNotifications.EPISODE_ID)
    }

    @Test
    @Config(application = SandboxWorkerApplication::class)
    fun `a deadline with a retry still waiting cannot restore an episode watched on screen`() {
        TestScheduledWork.install(context)
        val graph = announced()
        (context as SandboxWorkerApplication).withoutScreen = graph.withoutScreen
        val tap = Tap(action(), Instant.now())
        graph.scenarios.set(Scenario(offline = true))
        val request = MarkWatchedWork.tryOf(tap, Duration.ZERO)
        assertEquals(ListenableWorker.Result.success(), waited { worker(request).doWork() })
        val work = WorkManager.getInstance(context)
        val retry = work.getWorkInfosByTag(MarkWatchedWork.tapTag(tap)).get().single()
        assertEquals(WorkInfo.State.ENQUEUED, retry.state)

        graph.scenarios.set(Scenario())
        val anime = graph.entry(soon).anime
        assertEquals(Outcome.Success(Unit), waited { graph.list.send(ListWrite.SetWatched(anime, tap.mark.said.episode)) })
        waited { graph.withoutScreen.notificationRuns!!.run(RunTrigger.Changed) }
        assertEquals(anime, waited { graph.withoutScreen.titleOnList(soon) })
        assertEquals(emptyList<Any>(), ours())
        val before = graph.asked()
        val end =
            TestListenableWorkerBuilder
                .from(context, WaitingEndWorker::class.java)
                .setInputData(request.workSpec.input)
                .build()

        assertEquals(ListenableWorker.Result.success(), waited { end.doWork() })

        assertEquals(WorkInfo.State.ENQUEUED, work.getWorkInfoById(retry.id).get()!!.state)
        assertEquals(emptyList<String>(), graph.requests(before))
        assertEquals(emptyList<Any>(), ours())
    }

    @Test
    fun `a dismissed post before its record can report failure only while that same action is due`() {
        val first = ready()
        waited { first.withoutScreen.notificationRuns!!.run(RunTrigger.AppOpened) }
        val next = first.coming().single { it.anime.id == soon }
        val watched = first.entry(soon).values.watchedEpisodes
        val said = Shown(next.episode, next.episode - watched, watched + 1, next.airsAt, next.notifyAt)
        val shown = EpisodeNotifications(context, SOURCE, { TitleLanguage.Romaji })
        time.ahead += Duration.between(now(), next.notifyAt).plusSeconds(1)
        val owner = first.signIn()
        waited { shown.post(next.anime, said, owner, alert = true) }
        val mark = action()
        dismiss()
        val graph = started()
        val before = graph.asked()
        val tries = graph.tries()
        waited {
            tries.gaveUp(mark.copy(said = said.copy(airedAt = said.airedAt.minusSeconds(1))))
            tries.gaveUp(mark.copy(said = said.copy(notifyAt = said.notifyAt.minusSeconds(1))))
            tries.gaveUp(mark.copy(said = said.copy(episode = said.episode - 1)))
            tries.gaveUp(mark.copy(episode = said.marks + 1))
            tries.gaveUp(mark.copy(episode = said.marks + 1, said = said.copy(marks = said.marks + 1)))
        }
        assertEquals(null, posted(soon))

        waited { tries.gaveUp(mark) }

        assertEquals(emptyList<String>(), graph.requests(before))
        assertEquals(COULD_NOT_SAVE.format(mark.episode), posted(soon)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(said, shown().getValue(soon))
    }

    @Test
    fun `a late terminal answer cannot restore the withdrawn announcement`() {
        val graph = announced()
        val mark = action()
        val anime = graph.entry(soon).anime
        val delayed =
            object : WithoutScreen by graph.withoutScreen {
                override suspend fun sendToList(write: ListWrite): ListWork<Outcome<Unit>> {
                    assertEquals(Outcome.Success(Unit), graph.list.send(ListWrite.SetWatched(anime, mark.said.episode)))
                    graph.withoutScreen.notificationRuns!!.run(RunTrigger.Changed)
                    assertEquals(emptyList<Any>(), ours())
                    return ListWork.Done(Outcome.Failure(DataError.InvalidRequest))
                }
            }

        waited { MarkWatchedTries(delayed, graph.clock, unexpected::add).attempt(mark, now(), 0) }

        assertEquals(emptyList<Any>(), ours())
    }

    @Test
    fun `an expired try for a dismissed but still relevant action shows the failure without sending`() {
        val graph = announced()
        val mark = action()
        dismiss()
        val before = graph.asked()

        waited { graph.tries().attempt(mark, now().minus(MarkWatchedTries.WAITED_AT_MOST), 1) }

        assertEquals(emptyList<String>(), graph.requests(before))
        assertEquals(COULD_NOT_SAVE.format(mark.episode), posted(soon)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
    }

    @Test
    fun `a deadline cannot replace a newer action or bring back its predecessor after dismissal`() {
        val graph = announced()
        val mark = action()
        assertTrue(mark.episode < mark.said.episode)
        val anime = graph.entry(soon).anime
        assertEquals(Outcome.Success(Unit), waited { graph.list.send(ListWrite.SetWatched(anime, mark.episode)) })
        waited { graph.withoutScreen.notificationRuns!!.run(RunTrigger.Changed) }
        val newer = action()
        assertEquals(mark.episode + 1, newer.episode)

        waited { graph.tries().gaveUp(mark) }
        assertEquals(newer, action())
        dismiss()
        waited { graph.tries().gaveUp(mark) }
        assertEquals(null, posted(soon))
        waited { graph.tries().gaveUp(newer) }
        assertEquals(COULD_NOT_SAVE.format(newer.episode), posted(soon)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
    }

    @Test
    fun `a deadline cannot restore a previous airing after a newer episode with the same action was dismissed`() {
        val graph = announced()
        val mark = action()
        val next = graph.coming().single { it.anime.id == soon }
        time.ahead += Duration.between(now(), next.notifyAt).plusSeconds(1)
        waited { graph.withoutScreen.notificationRuns!!.run(RunTrigger.Periodic) }
        val newer = action()
        assertTrue(newer.said.episode > mark.said.episode)
        assertEquals(mark.episode, newer.episode)
        dismiss()

        waited { graph.tries().gaveUp(mark) }

        assertEquals(null, posted(soon))
    }

    @Test
    fun `a deadline cannot restore an announcement after notifications were disabled`() {
        val graph = announced()
        val mark = action()
        assertEquals(Outcome.Success(Unit), waited { graph.notifications.changeSettings { it.copy(on = false) } })
        assertEquals(emptyList<Any>(), ours())

        waited { graph.tries().gaveUp(mark) }

        assertEquals(emptyList<Any>(), ours())
    }

    // The person dismissed the notification before the write failed; the failure is still the engine's to take back.
    @Test
    fun `could not save for a dismissed notification goes when the list shows the episode watched, and at a sign-out with its summary`() {
        for (signingOut in listOf(false, true)) {
            val graph = announced()
            val title = graph.entry(soon)
            val announced = shown().getValue(soon)
            val mark = markOf(soon, title.values.watchedEpisodes + 2, graph.signIn())
            dismiss()

            assertEquals(Tried.NotSaved, waited { graph.tries().attempt(mark, now(), 0) })
            assertEquals(COULD_NOT_SAVE.format(mark.episode), posted(soon)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            assertEquals(announced, shown().getValue(soon))

            if (signingOut) {
                waited { graph.session.signOut() }
            } else {
                // A screen marks the announced episode, as a sync would bring it.
                assertEquals(Outcome.Success(Unit), waited { graph.list.send(ListWrite.SetWatched(title.anime, announced.episode)) })
                waited { graph.withoutScreen.notificationRuns!!.run(RunTrigger.Changed) }
            }
            assertEquals("$signingOut", emptyList<Any>(), ours())
            if (!signingOut) waited { graph.session.signOut() }
            ended()
        }
    }

    // A device with a connection, which a test's has not.
    private object Online : Device {
        override fun isOnline() = true

        override fun observeOnline(): Flow<Boolean> = flowOf(true)

        override fun isMainThread() = Looper.getMainLooper().thread === Thread.currentThread()
    }

    private companion object {
        const val WAIT = 20_000L
        const val SOURCE = "sandbox"
        const val PATCH = "PATCH"
        const val GET = "GET sandbox.invalid/v2/anime/"
        const val ENTRY = " sandbox.invalid/v2/anime/%d/my_list_status"
        const val TOKEN = "POST sandbox.invalid/v1/oauth2/token"
        const val COULD_NOT_SAVE = "Could not save: episode\u00A0%d\u00A0watched"
        const val ANSWER_TAKES = 1_500L
        const val POLL = 20L

        // The age at which tokens are renewed, and a little more.
        val DUE: Duration = Duration.ofDays(7).plusHours(1)
    }
}

class SandboxWorkerApplication :
    Application(),
    WithoutScreenOwner,
    HeldRunsOwner {
    override lateinit var withoutScreen: WithoutScreen
    override val heldRuns = HeldRuns(CoroutineScope(Dispatchers.Unconfined)) { null }
}
