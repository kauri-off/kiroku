package io.github.kauri_off.kiroku.notify

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.Build
import android.os.Looper
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.kauri_off.kiroku.R
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.fixtures.FixtureAnime
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import io.github.kauri_off.kiroku.core.model.owner
import io.github.kauri_off.kiroku.core.notify.RunTrigger
import io.github.kauri_off.kiroku.core.notify.Shown
import io.github.kauri_off.kiroku.core.repository.ListWrite
import io.github.kauri_off.kiroku.wiring.ListWork
import io.github.kauri_off.kiroku.wiring.WithoutScreen
import io.github.kauri_off.kiroku.wiring.WithoutScreenOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// The tap kept by scheduled work (N9): the receiver hands it over, each try schedules the next while it waits, each tap's
// waiting ends a day after it, and a sign-out ends them all. On Android 11, where the system runs such work as a foreground
// service, on Android 12, where it no longer does, and on a current one.
@RunWith(RobolectricTestRunner::class)
@Config(application = TapsApplication::class, sdk = [30, 31, 35], qualifiers = "en")
class MarkWatchedWorkTest {
    private val application = RuntimeEnvironment.getApplication() as TapsApplication
    private val app get() = application.app
    private val work get() = WorkManager.getInstance(application)

    // Scheduled work's own tasks (its records), which a test may hold to see what waits for them.
    private val tasks = SteppedExecutor()

    private val title = FixtureAnime.exactToWatch
    private val said = Shown(4, 1, 4, NOW, NOW)
    private val signIn = SignInId("a")
    private val mark = MarkWatched(SOURCE, title.id, 4, said, signIn)

    @Before
    fun scheduledWork() = TestScheduledWork.install(application, Dispatchers.IO, tasks)

    @After
    fun noScheduledWork() {
        // A test that failed while holding them would leave the end waiting for them.
        tasks.refusing = false
        tasks.release()
        TestScheduledWork.end()
    }

    private fun receiver() =
        shadowOf(application)
            .registeredReceivers
            .map { it.broadcastReceiver }
            .filterIsInstance<MarkWatchedReceiver>()
            .single()

    private fun pending() = shadowOf(receiver()).originalPendingResult

    private fun released() = pending()?.let { shadowOf(it).future.isDone } == true

    // A tap on the action of [on], and its broadcast let go.
    private fun tapped(on: MarkWatched = mark) {
        val before = pending()
        application.sendBroadcast(markWatchedIntent(application, on))
        until { pending() !== before && released() }
    }

    private fun PendingIntent.deliver() {
        val before = pending()
        send()
        until { pending() !== before && released() }
    }

    private fun until(condition: () -> Boolean) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!condition()) {
            check(System.nanoTime() < limit) { "Not within $WAIT_SECONDS s" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(POLL)
        }
    }

    private fun tries(of: MarkWatched = mark): List<WorkInfo> = work.getWorkInfosForUniqueWork(MarkWatchedWork.triesName(of)).get()

    private fun all(source: String = SOURCE): List<WorkInfo> = work.getWorkInfosByTag(MarkWatchedWork.sourceTag(source)).get()

    // The ends of the waiting of the taps on [of], one a tap.
    private fun ends(of: MarkWatched = mark): List<WorkInfo> {
        val tries = tries(of).map { it.id }.toSet()
        return all(of.source).filter { it.id !in tries }
    }

    // Runs work whose constraints and time have come, and waits for it to end.
    private fun ran(id: UUID): WorkInfo {
        TestScheduledWork.run(application, work.getWorkInfoById(id).get()!!)
        lateinit var info: WorkInfo
        until {
            work
                .getWorkInfoById(id)
                .get()!!
                .also { info = it }
                .state.isFinished
        }
        return info
    }

    private fun shown(): Notification? =
        application
            .getSystemService(NotificationManager::class.java)
            .activeNotifications
            .singleOrNull { it.tag == EpisodeNotifications.tag(SOURCE, title.id) && it.id == EpisodeNotifications.EPISODE_ID }
            ?.notification

    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    @Test
    fun `a delayed action from a former sign-in cannot mark the same title on the new list`() {
        runBlocking { application.shown.post(title, said, signIn, alert = true) }
        val old = shown()!!.actions.single().actionIntent
        app.session = Session.SignedIn(SignInId("b"))

        old.deliver()

        assertEquals(emptyList<ListWrite>(), app.sent.toList())
        assertEquals(emptyList<WorkInfo>(), all())
        assertEquals(emptyList<RunTrigger>(), app.runs.started.toList())
    }

    @Test
    fun `a retained action still marks episode three after the notification offers four`() {
        runBlocking { application.shown.post(title, said.copy(toWatch = 2, marks = 3), signIn, alert = true) }
        val old = shown()!!.actions.single().actionIntent
        runBlocking { application.shown.post(title, said, signIn, alert = false) }
        val current = shown()!!.actions.single().actionIntent

        old.deliver()
        ran(tries().single().id)
        assertEquals(listOf<ListWrite>(ListWrite.MarkWatched(title, 3, signIn)), app.sent.toList())

        assertNotEquals(old, current)
        current.deliver()
        ran(tries().single { !it.state.isFinished }.id)
        assertEquals(listOf<ListWrite>(ListWrite.MarkWatched(title, 3, signIn), ListWrite.MarkWatched(title, 4, signIn)), app.sent.toList())
    }

    @Test
    fun `a failed write for three leaves the action for four usable and its own failure visible`() {
        runBlocking { application.shown.post(title, said.copy(toWatch = 2, marks = 3), signIn, alert = true) }
        val old = shown()!!.actions.single().actionIntent
        old.deliver()
        val answer = CompletableDeferred<Unit>()
        app.holding = answer
        app.answers += ListWork.Done(Outcome.Failure(DataError.InvalidRequest))
        val first = tries().single()
        TestScheduledWork.run(application, first)
        until { app.sent.isNotEmpty() }

        runBlocking { application.shown.post(title, said, signIn, alert = false) }
        val current = shown()!!.actions.single().actionIntent
        answer.complete(Unit)
        until { work.getWorkInfoById(first.id).get()!!.state == WorkInfo.State.SUCCEEDED }

        assertEquals(listOf<ListWrite>(ListWrite.MarkWatched(title, 3, signIn)), app.sent.toList())
        assertEquals(current, shown()?.actions?.singleOrNull()?.actionIntent)
        app.answers += ListWork.Done(Outcome.Failure(DataError.InvalidRequest))
        current.deliver()
        ran(tries().single { !it.state.isFinished }.id)
        assertEquals(ListWrite.MarkWatched(title, 4, signIn), app.sent.last())
        assertEquals("Could not save: episode\u00A04\u00A0watched", shown()?.text())
        assertTrue(shown()!!.actions.isNullOrEmpty())
    }

    @Test
    fun `the deadline for three cannot replace the action for four while the try is waiting`() {
        runBlocking { application.shown.post(title, said.copy(toWatch = 2, marks = 3), signIn, alert = true) }
        val old = shown()!!.actions.single().actionIntent
        old.deliver()
        runBlocking { application.shown.post(title, said, signIn, alert = false) }
        val current = shown()!!.actions.single().actionIntent

        assertEquals(WorkInfo.State.SUCCEEDED, ran(ends().single().id).state)

        assertEquals(current, shown()?.actions?.singleOrNull()?.actionIntent)
        assertEquals(WorkInfo.State.ENQUEUED, tries().single().state)
        assertTrue(app.sent.isEmpty())
    }

    @Test
    fun `posting the same title for a new sign-in leaves the original pending intent alone`() {
        runBlocking { application.shown.post(title, said, signIn, alert = true) }
        val old = shown()!!.actions.single().actionIntent
        val replacement = mark.copy(owner = SignInId("b"))
        app.session = Session.SignedIn(replacement.owner)
        runBlocking { application.shown.post(title, replacement.said, replacement.owner, alert = true) }
        val current = shown()!!.actions.single().actionIntent

        assertNotEquals(old, current)
        assertEquals(mark, shadowOf(old).savedIntent.markWatched())
        assertEquals(replacement, shadowOf(current).savedIntent.markWatched())
        current.deliver()
        val scheduled = all().associate { it.id to it.state }
        old.deliver()

        assertEquals(scheduled, all().associate { it.id to it.state })
        assertEquals(current, shown()!!.actions.single().actionIntent)
        assertEquals(WorkInfo.State.SUCCEEDED, ran(tries(replacement).single().id).state)
        assertEquals(listOf<ListWrite>(ListWrite.MarkWatched(title, 4, replacement.owner)), app.sent.toList())
        assertEquals(listOf(RunTrigger.MarkedWatched), app.runs.started.toList())
    }

    @Test
    fun `two owners' taps at the same time neither block each other nor share a deadline`() {
        val old = Tap(mark, Instant.now())
        runBlocking { MarkWatchedWork.tapped(application, old).forEach { it.await() } }
        val waiting = tries().single()
        val deadline = ends().single()
        val replacement = mark.copy(owner = SignInId("b"))
        app.session = Session.SignedIn(replacement.owner)
        runBlocking {
            application.shown.post(title, said, replacement.owner, alert = true)
            MarkWatchedWork.tapped(application, old.copy(mark = replacement)).forEach { it.await() }
        }
        val action = shown()!!.actions.single().actionIntent
        val current = tries(replacement).single()
        val currentEnd = all().single { it.id !in setOf(waiting.id, deadline.id, current.id) }
        assertEquals(WorkInfo.State.ENQUEUED, current.state)

        ran(deadline.id)
        assertEquals(WorkInfo.State.ENQUEUED, work.getWorkInfoById(current.id).get()!!.state)
        ran(current.id)
        ran(currentEnd.id)
        ran(waiting.id)

        assertEquals(action, shown()!!.actions.single().actionIntent)
        assertEquals(listOf<ListWrite>(ListWrite.MarkWatched(title, 4, replacement.owner)), app.sent.toList())
    }

    private fun legacyTap(tappedAt: Instant) =
        Data
            .Builder()
            .putString("source", SOURCE)
            .putLong("title", title.id.value)
            .putInt("episode", 4)
            .putLong("tappedAt", tappedAt.toEpochMilli())
            .putInt("tried", 2)
            .putInt("said.episode", 4)
            .putInt("said.toWatch", 1)
            .putInt("said.marks", 4)
            .putLong("said.airedAt", NOW.toEpochMilli())
            .putLong("said.notifyAt", NOW.toEpochMilli())
            .putString("madeIn", "b")
            .build()

    @Test
    fun `a legacy try stamped with B at delivery cannot mark A's episode under B`() {
        app.session = Session.SignedIn(SignInId("b"))
        val request =
            OneTimeWorkRequest
                .Builder(MarkWatchedWorker::class.java)
                .setInputData(legacyTap(Instant.now()))
                .setInitialDelay(Duration.ofMinutes(1))
                .build()
        runBlocking { work.enqueue(request).await() }

        assertEquals(WorkInfo.State.SUCCEEDED, ran(request.id).state)

        assertEquals(emptyList<ListWrite>(), app.sent.toList())
        assertEquals(emptyList<RunTrigger>(), app.runs.started.toList())
        assertNull(shown())
    }

    @Test
    fun `a legacy deadline stamped with B at delivery cannot replace B's notification while A's try waits`() {
        val owner = SignInId("b")
        app.session = Session.SignedIn(owner)
        val time = Instant.now().minus(Duration.ofDays(1))
        val data = legacyTap(time)
        val waiting =
            OneTimeWorkRequest
                .Builder(MarkWatchedWorker::class.java)
                .setInputData(data)
                .addTag("mark-watched:$SOURCE:${title.id.value}:${time.toEpochMilli()}")
                .setInitialDelay(Duration.ofMinutes(1))
                .build()
        val end =
            OneTimeWorkRequest
                .Builder(WaitingEndWorker::class.java)
                .setInputData(data)
                .setInitialDelay(Duration.ofDays(1))
                .build()
        runBlocking {
            application.shown.post(title, said, owner, alert = true)
            work.enqueue(listOf(waiting, end)).await()
        }
        val action = shown()!!.actions.single().actionIntent

        assertEquals(WorkInfo.State.SUCCEEDED, ran(end.id).state)

        assertEquals(WorkInfo.State.ENQUEUED, work.getWorkInfoById(waiting.id).get()!!.state)
        assertEquals(action, shown()?.actions?.singleOrNull()?.actionIntent)
        assertEquals(emptyList<ListWrite>(), app.sent.toList())
    }

    @Test
    fun `a tap requires the posting sign-in and stores no delivery sign-in`() {
        val tap = Tap(mark, NOW, 2)
        with(MarkWatchedWork) {
            val data = tryOf(tap, Duration.ZERO).workSpec.input
            assertEquals(tap, data.tap())
            assertNull(data.getString("madeIn"))
            assertNull(legacyTap(NOW).tap())
            val blank =
                Data
                    .Builder()
                    .putAll(data)
                    .putString("postedIn", " ")
                    .build()
            assertNull(blank.tap())
        }
    }

    @Test
    fun `a tap is held until scheduled work keeps it, a try at once with a connection, and the end of the waiting a day later`() {
        tasks.held = true
        application.sendBroadcast(markWatchedIntent(application, mark))
        until { shadowOf(receiver()).wentAsync() }
        Thread.sleep(HELD)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("let go before scheduled work kept the tap", released())

        tasks.release()
        until { released() }

        val first = tries().single()
        assertEquals(WorkInfo.State.ENQUEUED, first.state)
        assertEquals(NetworkType.CONNECTED, first.constraints.requiredNetworkType)
        assertEquals(0L, first.initialDelayMillis)
        assertTrue(MarkWatchedWork.tryOf(Tap(mark, NOW), Duration.ZERO).workSpec.expedited)
        val waitingEnds = ends().single()
        assertEquals(WorkInfo.State.ENQUEUED, waitingEnds.state)
        assertEquals(NetworkType.NOT_REQUIRED, waitingEnds.constraints.requiredNetworkType)
        val day = MarkWatchedTries.WAITED_AT_MOST.toMillis()
        assertTrue("${waitingEnds.initialDelayMillis}", waitingEnds.initialDelayMillis in day - WAIT_SECONDS * 1000..day)
        // Nothing is sent before the try runs.
        assertEquals(emptyList<ListWrite>(), app.sent.toList())

        assertEquals(WorkInfo.State.SUCCEEDED, ran(first.id).state)
        assertEquals(listOf<ListWrite>(ListWrite.MarkWatched(title, 4, signIn)), app.sent.toList())
        assertEquals(listOf(RunTrigger.MarkedWatched), app.runs.started.toList())
    }

    // Scheduled work's own records could not be written: the tap is not lost without a word.
    @Test
    fun `a tap that scheduled work cannot keep says at once that it could not be saved`() {
        tasks.refusing = true

        tapped()

        assertEquals("Could not save: episode\u00A04\u00A0watched", shown()?.text())
        assertEquals(emptyList<ListWrite>(), app.sent.toList())
    }

    @Test
    fun `a try that has to wait schedules the next at the end of the wait, in the same sign-in's list, also waiting for a connection`() {
        app.answers += ListWork.Refused(Duration.ofMinutes(15))
        app.answers += ListWork.Done(Outcome.Failure(DataError.NoConnection))
        tapped()

        ran(tries().single().id)

        val next = tries().single { !it.state.isFinished }
        assertEquals(Duration.ofMinutes(15).toMillis(), next.initialDelayMillis)
        assertEquals(NetworkType.CONNECTED, next.constraints.requiredNetworkType)
        assertFalse(MarkWatchedWork.tryOf(Tap(mark, NOW), Duration.ofMinutes(15)).workSpec.expedited)
        ran(next.id)
        val third = tries().single { !it.state.isFinished }
        assertEquals(MarkWatchedTries.waitAfter(1).toMillis(), third.initialDelayMillis)
        // The sign-in changes while it waits: the tap is not its user's, and nothing is sent or shown.
        app.session = Session.SignedIn(SignInId("b"))
        ran(third.id)
        assertEquals(listOf<ListWrite>(ListWrite.MarkWatched(title, 4, signIn)), app.sent.distinct())
        assertEquals(2, app.sent.size)
        assertTrue(tries().all { it.state == WorkInfo.State.SUCCEEDED })
        assertEquals(emptyList<RunTrigger>(), app.runs.started.toList())
        assertNull(shown())
    }

    @Test
    fun `taps on one title are tried one after another, in the order they came`() {
        tapped()
        tapped(mark.copy(episode = 5, said = said.copy(episode = 5, marks = 5)))

        val first = tries().single { it.state == WorkInfo.State.ENQUEUED }
        val second = tries().single { it.state == WorkInfo.State.BLOCKED }
        ran(first.id)
        assertEquals(WorkInfo.State.ENQUEUED, work.getWorkInfoById(second.id).get()!!.state)
        ran(second.id)

        assertEquals(listOf<ListWrite>(ListWrite.MarkWatched(title, 4, signIn), ListWrite.MarkWatched(title, 5, signIn)), app.sent.toList())
    }

    // N9: each tap's waiting ends a day after it, whatever taps come later.
    @Test
    fun `at the end of a tap's waiting its tries still waiting for a connection say so and are left, and a later tap keeps its own day`() {
        runBlocking { application.shown.post(title, said, signIn, alert = true) }
        tapped()
        Thread.sleep(2)
        tapped(mark.copy(episode = 5, said = said.copy(episode = 5, marks = 5)))
        val (firstEnd, secondEnd) =
            ends().sortedBy { info ->
                info.tags
                    .single { it.startsWith(END) }
                    .substringAfterLast(':')
                    .toLong()
            }
        val waiting = tries()

        assertEquals(WorkInfo.State.SUCCEEDED, ran(firstEnd.id).state)

        assertEquals(emptyList<ListWrite>(), app.sent.toList())
        assertEquals("Could not save: episode\u00A04\u00A0watched", shown()?.text())
        // Neither tap's tries are cut off: they end themselves, and the later tap has its own end still to come.
        assertEquals(waiting.map { it.state }, tries().map { it.state })
        assertEquals(WorkInfo.State.ENQUEUED, work.getWorkInfoById(secondEnd.id).get()!!.state)
    }

    private fun overdue(): Pair<WorkInfo, WorkInfo> {
        val endsAt = Instant.now().plusMillis(500)
        val tap = Tap(mark, endsAt.minus(MarkWatchedTries.WAITED_AT_MOST))
        runBlocking { MarkWatchedWork.tapped(application, tap).forEach { it.await() } }
        val retry = work.getWorkInfosByTag(MarkWatchedWork.tapTag(tap)).get().single()
        val end = work.getWorkInfosByTag(MarkWatchedWork.endTag(tap)).get().single()
        until { !Instant.now().isBefore(endsAt) }
        return end to retry
    }

    @Test
    @Config(sdk = [35])
    fun `a deadline that cannot read the session leaves the overdue retry to report without writing`() {
        runBlocking { application.shown.post(title, said, signIn, alert = true) }
        val action = shown()!!.actions.single().actionIntent
        val (end, retry) = overdue()
        app.unreadable = true

        assertEquals(WorkInfo.State.SUCCEEDED, ran(end.id).state)
        assertEquals(action, shown()!!.actions.single().actionIntent)
        app.unreadable = false
        assertEquals(WorkInfo.State.SUCCEEDED, ran(retry.id).state)

        assertTrue(app.sent.isEmpty())
        assertEquals("Could not save: episode\u00A04\u00A0watched", shown()?.text())
    }

    @Test
    @Config(sdk = [35])
    fun `a retry interrupted after racing the deadline can replay without losing the failure`() = raceDeadline(interrupt = true)

    @Test
    @Config(sdk = [35])
    fun `a retry that starts while the deadline decides does not report twice`() = raceDeadline(interrupt = false)

    private fun raceDeadline(interrupt: Boolean) {
        runBlocking { application.shown.post(title, said, signIn, alert = true) }
        val (end, retry) = overdue()
        val sawWaiting = CountDownLatch(1)
        val continueDeadline = CountDownLatch(1)
        val retryStarted = CountDownLatch(1)
        val continueRetry = CountDownLatch(1)
        application.lookups += {
            sawWaiting.countDown()
            check(continueDeadline.await(WAIT_SECONDS, TimeUnit.SECONDS))
        }
        application.lookups += {
            retryStarted.countDown()
            if (interrupt) check(continueRetry.await(WAIT_SECONDS, TimeUnit.SECONDS))
        }
        try {
            TestScheduledWork.run(application, end)
            until { sawWaiting.count == 0L }
            TestScheduledWork.run(application, retry)
            until { retryStarted.count == 0L }
            continueDeadline.countDown()
            until { work.getWorkInfoById(end.id).get()!!.state == WorkInfo.State.SUCCEEDED }
            if (interrupt) {
                val driver = checkNotNull(WorkManagerTestInitHelper.getTestDriver(application))
                driver.stopRunningWorkWithReason(retry.id, WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY)
            }
        } finally {
            continueDeadline.countDown()
            continueRetry.countDown()
        }
        if (interrupt) {
            until { work.getWorkInfoById(retry.id).get()!!.state == WorkInfo.State.ENQUEUED }
            assertEquals(WorkInfo.State.SUCCEEDED, ran(retry.id).state)
        } else {
            until { work.getWorkInfoById(retry.id).get()!!.state == WorkInfo.State.SUCCEEDED }
        }

        assertTrue(app.sent.isEmpty())
        assertEquals("Could not save: episode\u00A04\u00A0watched", shown()?.text())
        assertEquals(1, application.reports.get())
    }

    @Test
    fun `the deadline and the overdue retry report once in either order and leave the following tap runnable`() {
        for (deadlineFirst in listOf(true, false)) {
            val (end, retry) = overdue()
            tapped()
            val next = tries().single { it.state == WorkInfo.State.BLOCKED }
            val (first, last) = if (deadlineFirst) end to retry else retry to end

            assertEquals(WorkInfo.State.SUCCEEDED, ran(first.id).state)
            assertEquals("Could not save: episode\u00A04\u00A0watched", shown()?.text())
            application.getSystemService(NotificationManager::class.java).cancelAll()
            if (deadlineFirst) {
                runBlocking { work.pruneWork().await() }
                assertNull(work.getWorkInfoById(end.id).get())
            }
            assertEquals(WorkInfo.State.SUCCEEDED, ran(last.id).state)

            assertNull(shown())
            assertTrue(app.sent.isEmpty())
            assertEquals(WorkInfo.State.ENQUEUED, work.getWorkInfoById(next.id).get()!!.state)
            assertEquals(WorkInfo.State.SUCCEEDED, ran(next.id).state)
            assertEquals(listOf<ListWrite>(ListWrite.MarkWatched(title, 4, signIn)), app.sent.toList())
            app.sent.clear()
        }
    }

    @Test
    fun `once the tries have ended, the end of the waiting does nothing`() {
        tapped()
        ran(tries().single().id)
        val sent = app.sent.toList()

        ran(ends().single().id)

        assertEquals(sent, app.sent.toList())
        assertNull(shown())
    }

    // S9: a sign-out ends the source's taps, and scheduled work keeps nothing of them; another source's are not its own.
    @Test
    fun `a sign-out ends every tap of its source and leaves nothing of them in scheduled work`() {
        tapped()
        // Another source's tap, as that source's process keeps it.
        runBlocking { MarkWatchedWork.tapped(application, Tap(mark.copy(source = OTHER), Instant.now())).forEach { it.await() } }
        val ended = all()
        assertEquals(2, ended.size)

        runBlocking { MarkWatchedWork.forget(application, SOURCE) }

        assertEquals(emptyList<WorkInfo>(), all())
        for (info in ended) assertNull(work.getWorkInfoById(info.id).get())
        assertEquals(2, all(OTHER).size)
        assertEquals(emptyList<ListWrite>(), app.sent.toList())
    }

    @Test
    fun `a try with nobody signed in, or another sign-in than the tap's, sends and shows nothing`() {
        runBlocking { application.shown.post(title, said, signIn, alert = true) }
        val tries = MarkWatchedTries(app, Clock.systemUTC()) { error("Reported: $it") }
        val notification = shown()

        app.session = Session.SignedOut
        assertEquals(Tried.Dropped, runBlocking { tries.attempt(mark, Instant.now(), 0) })
        runBlocking { tries.gaveUp(mark) }
        app.session = Session.SignedIn(signIn)
        assertEquals(Tried.Dropped, runBlocking { tries.attempt(mark.copy(owner = SignInId("b")), Instant.now(), 1) })
        runBlocking { tries.gaveUp(mark.copy(owner = SignInId("b"))) }

        assertEquals(emptyList<ListWrite>(), app.sent.toList())
        // A sign-out that comes between the try's look at the session and its write.
        app.answers += ListWork.SignedOut
        assertEquals(Tried.Dropped, runBlocking { tries.attempt(mark, Instant.now(), 0) })
        assertEquals(notification?.text(), shown()?.text())
    }

    // A sign-in from the "Session expired" banner never goes through the sign-out: the tap is still the list's it was made in.
    @Test
    fun `a tap is neither written nor said under a sign-in made after it, also one made after an expiry`() {
        for (at in listOf(Session.SignedIn(signIn), Session.Expired(signIn))) {
            app.sent.clear()
            app.session = at
            runBlocking { application.shown.post(title, said, signIn, alert = true) }
            val notification = shown()?.text()
            tapped()
            app.session = Session.SignedIn(SignInId("b"))

            // The end of the waiting while the try still waits, then the try.
            ran(ends().single { !it.state.isFinished }.id)
            assertEquals("$at", notification, shown()?.text())
            assertEquals("$at", WorkInfo.State.SUCCEEDED, ran(tries().single { !it.state.isFinished }.id).state)

            assertEquals("$at", emptyList<ListWrite>(), app.sent.toList())
            assertEquals("$at", notification, shown()?.text())
        }
    }

    @Test
    fun `a tap with nobody signed in or of another source is refused and kept nowhere, and one whose session cannot be read says so`() {
        runBlocking { application.shown.post(title, said, signIn, alert = true) }
        val notification = shown()?.text()
        app.session = Session.SignedOut

        tapped()

        assertEquals(emptyList<WorkInfo>(), all())
        assertEquals(notification, shown()?.text())
        // A tap on another source's notification, whose list this process does not have, is refused as well.
        app.session = Session.SignedIn(signIn)
        tapped(mark.copy(source = OTHER))
        assertEquals(emptyList<WorkInfo>(), all(OTHER))

        app.unreadable = true
        tapped()

        assertEquals(emptyList<WorkInfo>(), all())
        assertEquals("Could not save: episode\u00A04\u00A0watched", shown()?.text())
        assertEquals(emptyList<ListWrite>(), app.sent.toList())
    }

    // A try that starts just before the day ends may still save: its end says nothing over it.
    @Test
    fun `the end of the waiting says nothing while a try of its tap runs`() {
        val answer = CompletableDeferred<Unit>()
        app.holding = answer
        tapped()
        val trying = tries().single()
        TestScheduledWork.run(application, trying)
        until { work.getWorkInfoById(trying.id).get()!!.state == WorkInfo.State.RUNNING }

        assertEquals(WorkInfo.State.SUCCEEDED, ran(ends().single().id).state)

        assertNull(shown())
        answer.complete(Unit)
        until {
            work
                .getWorkInfoById(trying.id)
                .get()!!
                .state.isFinished
        }
        assertNull(shown())
    }

    @Test
    fun `a write that throws counts as failed, is reported, and its notification says so`() {
        app.thrown = IllegalStateException(BROKEN)
        val unexpected = CopyOnWriteArrayList<Throwable>()

        val tried = runBlocking { MarkWatchedTries(app, Clock.systemUTC(), unexpected::add).attempt(mark, Instant.now(), 0) }

        assertEquals(Tried.NotSaved, tried)
        assertEquals(listOf(BROKEN), unexpected.map { it.message })
        assertEquals("Could not save: episode\u00A04\u00A0watched", shown()?.text())
    }

    // N9: before Android 12 the work runs as a foreground service, which shows "Saving…" on its own quiet channel; from 12 none runs.
    @Test
    fun `the foreground service is there before Android 12 alone, and says it is saving on its own low-importance channel`() {
        assertEquals(Build.VERSION.SDK_INT < Build.VERSION_CODES.S, application.resources.getBoolean(R.bool.saving_in_the_foreground))
        val worker = TestListenableWorkerBuilder.from(application, MarkWatchedWorker::class.java).build() as MarkWatchedWorker

        val info = runBlocking { worker.getForegroundInfo() }

        assertEquals(MarkWatchedWorker.SAVING_ID, info.notificationId)
        assertFalse(info.notificationId in setOf(EpisodeNotifications.EPISODE_ID, EpisodeNotifications.SUMMARY_ID))
        assertEquals(
            "Saving…",
            info.notification.extras
                .getCharSequence(Notification.EXTRA_TITLE)
                ?.toString(),
        )
        val channel = application.getSystemService(NotificationManager::class.java).getNotificationChannel(info.notification.channelId)
        assertEquals("Saving changes", channel.name)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
    }

    private companion object {
        const val SOURCE = "test"
        const val OTHER = "other"
        const val END = "mark-watched-end:"
        const val BROKEN = "broken"
        const val WAIT_SECONDS = 15L
        const val POLL = 10L

        // Long enough for a broadcast let go too early to show it.
        const val HELD = 300L
        val NOW: Instant = Instant.parse("2026-11-12T09:00:00Z")
    }
}

// Runs a task at once, or, while held, when released; while refusing, takes none, as a store that cannot be written.
class SteppedExecutor : Executor {
    @Volatile
    var held = false

    @Volatile
    var refusing = false

    private val waiting = ConcurrentLinkedQueue<Runnable>()

    override fun execute(command: Runnable) {
        if (refusing) throw RejectedExecutionException("Scheduled work's store takes nothing")
        if (held) waiting += command else command.run()
    }

    fun release() {
        held = false
        while (true) (waiting.poll() ?: return).run()
    }
}

// The application of these tests: the app as code without a screen has it, with the list's answers scripted.
class TapsApplication :
    Application(),
    WithoutScreenOwner,
    HeldRunsOwner {
    val reports = AtomicInteger()
    val shown by lazy {
        EpisodeNotifications(
            this,
            "test",
            { TitleLanguage.Romaji },
            kotlin.time.Duration.ZERO,
            mayRestore = { true },
        ) { owner, fromNotification ->
            val allowed = if (app.unreadable) fromNotification else app.session.owner == owner
            if (allowed) reports.incrementAndGet()
            allowed
        }
    }
    val app: ScriptedList by lazy { ScriptedList(shown) }
    val lookups = ConcurrentLinkedQueue<() -> Unit>()
    override val withoutScreen: WithoutScreen
        get() {
            lookups.poll()?.invoke()
            return app
        }
    override val heldRuns = HeldRuns(CoroutineScope(SupervisorJob() + Dispatchers.Default)) { null }
}

class ScriptedList(
    override val notSaved: EpisodeNotifications,
) : WithoutScreen {
    val sent = CopyOnWriteArrayList<ListWrite>()

    // Answered in turn; once none is left, every write succeeds.
    val answers = CopyOnWriteArrayList<ListWork<Outcome<Unit>>>()

    @Volatile
    var thrown: Exception? = null

    @Volatile
    var session: Session = Session.SignedIn(SignInId("a"))

    // The session's store cannot be read: its read never ends.
    @Volatile
    var unreadable = false

    // What a write waits for before it is answered.
    @Volatile
    var holding: CompletableDeferred<Unit>? = null

    val runs = RecordedRuns()
    override val notificationRuns get() = runs

    override suspend fun syncList(): ListWork<Outcome<Unit>> = error("Not asked")

    override suspend fun updateAiring(): Outcome<Unit> = error("Not asked")

    override suspend fun sendToList(write: ListWrite): ListWork<Outcome<Unit>> {
        thrown?.let { throw it }
        sent += write
        holding?.await()
        // As the list's engine refuses a write bound to a list that is not the session's.
        if (write.list != null &&
            write.list != (session as? Session.SignedIn)?.signIn
        ) {
            return ListWork.Done(Outcome.Failure(DataError.ListEnded))
        }
        return answers.removeFirstOrNull() ?: ListWork.Done(Outcome.Success(Unit))
    }

    override suspend fun titleOnList(id: AnimeId): Anime? = listOf(FixtureAnime.exactToWatch).firstOrNull { it.id == id }

    override suspend fun session(): Session = if (unreadable) awaitCancellation() else session
}
