package io.github.kauri_off.kiroku.notify

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import io.github.kauri_off.kiroku.R
import io.github.kauri_off.kiroku.core.demo.Demo
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import io.github.kauri_off.kiroku.core.notify.InMemoryNotificationAlarm
import io.github.kauri_off.kiroku.core.notify.InMemoryNotificationStore
import io.github.kauri_off.kiroku.core.notify.NotificationEngine
import io.github.kauri_off.kiroku.core.notify.NotificationRecord
import io.github.kauri_off.kiroku.core.notify.NotificationSettings
import io.github.kauri_off.kiroku.core.notify.NotifyCases
import io.github.kauri_off.kiroku.core.notify.Recheck
import io.github.kauri_off.kiroku.core.notify.RunEnd
import io.github.kauri_off.kiroku.core.notify.RunTrigger
import io.github.kauri_off.kiroku.core.notify.SentNotification
import io.github.kauri_off.kiroku.core.notify.Shown
import io.github.kauri_off.kiroku.core.notify.notificationsAt
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35], qualifiers = "en")
class RetainedEpisodeTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val system = app.getSystemService(NotificationManager::class.java)
    private val source = "account"
    private val title = NotifyCases.title
    private val tag = EpisodeNotifications.tag(source, title.id)
    private val at = NotifyCases.week(3)
    private val said = Shown(4, 2, 3, at, at)
    private val sent = SentNotification(title, 4, at, at, at, Recheck.NotAsked)
    private val owner = Fixtures.reference.session.signIn
    private val store = InMemoryNotificationStore()
    private val shown = EpisodeNotifications(app, source, { TitleLanguage.Romaji }, Duration.ZERO)

    private fun active(): Notification? =
        system.activeNotifications.singleOrNull { it.tag == tag && it.id == EpisodeNotifications.EPISODE_ID }?.notification

    private fun retain(
        values: Shown = said,
        action: Boolean = true,
    ): PendingIntent {
        val intent =
            Intent(app, MarkWatchedReceiver::class.java)
                .setAction("io.github.kauri_off.kiroku.notify.MARK_WATCHED")
                .setData(Uri.parse("kiroku://title/${title.id.value}?source=$source"))
                .putExtra("episode", values.marks)
                .putExtras(values.extras())
        val old = PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        shown.channel()
        val retained =
            NotificationCompat
                .Builder(app, EpisodeNotifications.CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title.titles.romaji)
                .setWhen(values.airedAt.toEpochMilli())
                .setGroup(EpisodeNotifications.group(source))
                .setAutoCancel(true)
                .setContentIntent(app.tap(title.id))
                .apply { if (action) addAction(0, app.getString(R.string.notify_mark_watched, values.marks), old) }
                .addExtras(values.extras())
                .build()
        system.notify(tag, EpisodeNotifications.EPISODE_ID, retained)
        return old
    }

    private suspend fun TestScope.updated(
        watched: Int = 2,
        session: Session = Session.SignedIn(owner),
        ledger: List<SentNotification> = listOf(sent),
        storedOwner: SignInId = owner,
    ) {
        val entries = listOf(NotifyCases.entry(watched = watched))
        val fixtures =
            Fixtures.reference.copy(entries = entries, schedules = NotifyCases.schedules, clock = Clock.fixed(at, ZoneOffset.UTC))
        val demo = Demo(fixtures, backgroundScope)
        val record =
            notificationsAt(
                listOf(NotifyCases.entry(watched = 2)),
                fixtures.schedules,
                NotificationSettings(),
                NotificationRecord(since = NotifyCases.week(2)),
                at,
            ).record
        store.clear(storedOwner)
        store.write(record, ledger, Instant.EPOCH)
        val engine =
            NotificationEngine(
                store,
                InMemoryNotificationAlarm(),
                shown,
                demo.list,
                demo.airing,
                flowOf(session),
                demo.connection,
                fixtures.clock,
                backgroundScope,
                unexpected = { throw it },
            )
        val report = engine.run(RunTrigger.AppUpdated)
        assertEquals(if (session == Session.SignedOut) RunEnd.SignedOut else RunEnd.Done, report.end)
        assertTrue(report.posted.isEmpty())
    }

    @Test
    fun `an update silently replaces the retained action of a recorded standing episode without accepting the old tap`() =
        runTest {
            val old = retain()
            assertEquals(said, shown.shown()[title.id])
            assertNull(shadowOf(old).savedIntent.markWatched())

            updated()

            val retained = active()!!
            val current = retained.actions.single().actionIntent
            assertNotEquals(old, current)
            assertEquals(MarkWatched(source, title.id, 3, said, owner), shadowOf(current).savedIntent.markWatched())
            assertNull(shadowOf(old).savedIntent.markWatched())
            assertTrue(retained.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals(at.toEpochMilli(), retained.`when`)
            assertEquals(listOf(sent), store.observeSent().first())
        }

    @Test
    fun `a retained action is refreshed with the next unwatched episode`() =
        runTest {
            retain()
            updated(watched = 3)
            val action = active()!!.actions.single().actionIntent
            val expected = MarkWatched(source, title.id, 4, said.copy(toWatch = 1, marks = 4), owner)
            assertEquals(expected, shadowOf(action).savedIntent.markWatched())
            assertTrue(active()!!.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        }

    @Test
    fun `an update cannot bind an action missing from the sent ledger even when progress changed`() =
        runTest {
            retain()
            updated(watched = 3, ledger = emptyList())
            assertNull(active()?.actions?.singleOrNull()?.let { shadowOf(it.actionIntent).savedIntent.markWatched() })
        }

    @Test
    fun `an update cannot bind an action for a different airing`() =
        runTest {
            retain(said.copy(airedAt = at.minusSeconds(1)))
            updated(watched = 3)
            assertNull(active()?.actions?.singleOrNull()?.let { shadowOf(it.actionIntent).savedIntent.markWatched() })
        }

    @Test
    fun `an update needs a visible post with matching title episode and notification time`() =
        runTest {
            val old = retain()
            updated(
                ledger =
                    listOf(
                        sent.copy(anime = NotifyCases.other),
                        sent.copy(episode = 3),
                        sent.copy(notifyAt = at.plusSeconds(1800)),
                        sent.copy(shown = false),
                    ),
            )
            assertEquals(old, active()!!.actions.single().actionIntent)
        }

    @Test
    fun `a matching sent record for an earlier airing cannot override a later one`() =
        runTest {
            val old = retain()
            val later = at.plusSeconds(60)
            updated(ledger = listOf(sent, sent.copy(airedAt = later, notifyAt = later)))
            assertEquals(old, active()!!.actions.single().actionIntent)
        }

    @Test
    fun `the posting record and session cannot bind an action from a different list owner`() =
        runTest {
            val old = retain()
            val other = SignInId("other")
            updated(session = Session.SignedIn(other), storedOwner = other)
            assertEquals(old, active()!!.actions.single().actionIntent)
        }

    @Test
    fun `a different posting owner is never treated as a legacy action`() =
        runTest {
            val other = SignInId("other")
            shown.post(title, said, other, alert = true)
            val action = active()!!.actions.single().actionIntent

            updated(watched = 3)

            assertEquals(action, active()!!.actions.single().actionIntent)
            assertEquals(other, shadowOf(action).savedIntent.markWatched()?.owner)
        }

    @Test
    fun `an update leaves a retained failure without an action`() =
        runTest {
            retain(action = false)
            updated()
            assertTrue(active()!!.actions.isNullOrEmpty())
        }

    @Test
    fun `an update leaves dismissed episodes dismissed`() =
        runTest {
            retain()
            system.cancel(tag, EpisodeNotifications.EPISODE_ID)
            updated()
            assertNull(active())
        }

    @Test
    fun `an update withdraws a watched episode`() =
        runTest {
            retain()
            updated(watched = 4)
            assertNull(active())
        }

    @Test
    fun `a sign-out removes a retained notification and its ledger`() =
        runTest {
            retain()
            updated(session = Session.SignedOut)
            assertNull(active())
            assertTrue(store.observeSent().first().isEmpty())
        }

    @Test
    fun `a new sign-in cannot inherit the retained notification or its ledger`() =
        runTest {
            retain()
            updated(session = Session.SignedIn(SignInId("new")))
            assertNull(active())
            assertTrue(store.observeSent().first().isEmpty())
        }
}
