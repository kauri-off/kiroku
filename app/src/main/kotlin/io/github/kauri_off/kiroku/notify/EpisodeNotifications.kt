package io.github.kauri_off.kiroku.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.kauri_off.kiroku.R
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import io.github.kauri_off.kiroku.core.notify.PostedNotification
import io.github.kauri_off.kiroku.core.notify.Shown
import io.github.kauri_off.kiroku.core.notify.ShownNotifications
import io.github.kauri_off.kiroku.notShown
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

// Episode notifications on the system's own: one a title, grouped under a summary, worded in the language at each post.
class EpisodeNotifications(
    context: Context,
    // Whose list they are of: a debug build's sources share the device, and each sees and removes its own alone.
    override val source: String,
    private val language: suspend () -> TitleLanguage,
    private val gap: Duration = ENQUEUE_GAP,
    private val mayRestore: suspend (MarkWatched) -> Boolean = { false },
    private val mayShowFailure: suspend (owner: SignInId, fromNotification: Boolean) -> Boolean = { _, _ -> false },
) : ShownNotifications,
    NotSavedNotice {
    private val context = context.applicationContext
    private val system = this.context.getSystemService(NotificationManager::class.java)
    private val summaryTag = summaryTag(source)
    private val lock = Mutex()
    private var enqueuedAt: Long? = null

    override suspend fun posted(): Map<AnimeId, PostedNotification> =
        lock.withLock {
            val shown = episodes()
            // A summary whose episodes the person dismissed goes with the last of them.
            if (shown.isEmpty()) system.cancel(summaryTag, SUMMARY_ID)
            shown.mapNotNull { (title, posted) -> posted.details()?.let { title to it } }.toMap()
        }

    override suspend fun post(
        anime: Anime,
        notification: Shown,
        owner: SignInId,
        alert: Boolean,
    ): Boolean =
        lock.withLock {
            val shown = episodes()
            val was = shown[anime.id]
            if (alert || was != null) {
                channel()
                enqueue {
                    val replacement = episode(anime, notification, owner, alert)
                    if (!alert) {
                        val current = episodes()
                        if (current[anime.id]?.details() != was?.details()) {
                            summary(current.isNotEmpty())
                            return@withLock enabled()
                        }
                    }
                    system.notify(tag(source, anime.id), EPISODE_ID, replacement)
                }
            }
            summary(shown.isNotEmpty() || alert)
            enabled()
        }

    override suspend fun withdraw(titles: Set<AnimeId>) =
        lock.withLock {
            val shown = episodes()
            val gone = titles.filter { it in shown }
            if (gone.isEmpty()) return@withLock
            gone.forEach { system.cancel(tag(source, it), EPISODE_ID) }
            summary(shown.size > gone.size)
        }

    // A notification of no title on the channel of new episodes, under its own id, which no run reads or removes; whether it shows.
    suspend fun test(): Boolean =
        lock.withLock {
            channel()
            val test =
                NotificationCompat
                    .Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(context.getString(R.string.notify_test_title))
                    .setContentText(context.getString(R.string.notify_test_text))
                    .setAutoCancel(true)
                    .setContentIntent(context.open())
                    .build()
            enqueue { system.notify(testTag(source), TEST_ID, test) }
            enabled()
        }

    // Whether the device shows the app's episode notifications at all: neither the app's nor the channel's are turned off.
    fun enabled(): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            system.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    // The channel of new episodes, named in the language in effect; the system keeps what the person set on it.
    fun channel() =
        system.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.notify_new_episodes), NotificationManager.IMPORTANCE_DEFAULT),
        )

    private fun episodes(): Map<AnimeId, StatusBarNotification> =
        system.activeNotifications
            .filter { it.id == EPISODE_ID }
            .mapNotNull { posted -> posted.tag?.let { titleOf(source, it) }?.let { it to posted } }
            .toMap()

    private suspend fun episode(
        anime: Anime,
        notification: Shown,
        owner: SignInId,
        alert: Boolean,
    ): Notification {
        val (episode, toWatch, marks, airedAt, notifyAt) = notification
        val text =
            if (toWatch != null && toWatch > 1) {
                context.getString(R.string.notify_episode_aired_to_watch, episode, toWatch)
            } else {
                context.getString(R.string.notify_episode_aired, episode)
            }
        return NotificationCompat
            .Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(anime.titles.preferred(language()))
            .setContentText(text)
            // The time the episode aired, which a silent replacement keeps, so the stack does not reorder.
            .setWhen(airedAt.toEpochMilli())
            .setOnlyAlertOnce(!alert)
            .setGroup(group(source))
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setAutoCancel(true)
            .setContentIntent(context.tap(anime.id))
            .addAction(
                0,
                context.getString(R.string.notify_mark_watched, marks),
                context.markWatched(MarkWatched(source, anime.id, marks, notification, owner)),
            ).addExtras(notification.extras(owner))
            .build()
    }

    override suspend fun couldNotSave(
        mark: MarkWatched,
        anime: Anime?,
    ): Boolean =
        lock.withLock {
            if (source != mark.source) return@withLock false
            val title = mark.title
            val was = episodes()[title]
            val posted = was?.details()
            if (was != null && posted?.owner != mark.owner) return@withLock false
            val values = posted?.values ?: mark.said
            if (values.marks != mark.said.marks && values.marks != mark.episode) return@withLock false
            val previousName = was?.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)
            val name = anime?.titles?.preferred(language()) ?: previousName ?: return@withLock false
            val failed =
                NotificationCompat
                    .Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(name)
                    .setContentText(context.getString(R.string.notify_could_not_save, mark.episode))
                    .setWhen(values.airedAt.toEpochMilli())
                    .setOnlyAlertOnce(true)
                    .setGroup(group(source))
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                    .setAutoCancel(true)
                    .setContentIntent(context.tap(title))
                    .addExtras(values.extras(mark.owner))
                    .build()
            channel()
            enqueue {
                if (was == null && !mayRestore(mark)) return@withLock false
                if (!mayShowFailure(mark.owner, anime == null)) return@withLock false
                system.notify(tag(source, title), EPISODE_ID, failed)
            }
            summary(true)
            true
        }

    // The group's summary while one of its notifications is [shown]; it holds no count, so only a new language posts it again.
    private suspend fun summary(shown: Boolean) {
        val title = context.getString(R.string.notify_new_episodes)
        val current = system.activeNotifications.firstOrNull { it.id == SUMMARY_ID && it.tag == summaryTag }
        when {
            !shown -> system.cancel(summaryTag, SUMMARY_ID)
            current
                ?.notification
                ?.extras
                ?.getCharSequence(Notification.EXTRA_TITLE)
                ?.toString() == title -> Unit
            else -> {
                val summary =
                    NotificationCompat
                        .Builder(context, CHANNEL)
                        .setSmallIcon(R.drawable.ic_notification)
                        .setContentTitle(title)
                        .setGroup(group(source))
                        .setGroupSummary(true)
                        .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                        .setOnlyAlertOnce(true)
                        .setContentIntent(context.open())
                        .build()
                enqueue { system.notify(summaryTag, SUMMARY_ID, summary) }
            }
        }
    }

    // The system drops a replacement when the app posts more than five a second, so posts are spaced.
    private suspend inline fun enqueue(post: () -> Unit) {
        val since = enqueuedAt?.let { (System.nanoTime() - it).nanoseconds }
        if (since != null && since < gap) delay(gap - since)
        post()
        enqueuedAt = System.nanoTime()
    }

    // What the notification was posted with; null for one without it, which no post of this class makes.
    private fun StatusBarNotification.details(): PostedNotification? {
        val values = notification.extras.shown() ?: return null
        val owner = notification.extras.getString(OWNER)?.let(::SignInId)
        return PostedNotification(values, owner, !notification.actions.isNullOrEmpty())
    }

    private fun Shown.extras(owner: SignInId) = extras().apply { putString(OWNER, owner.value) }

    companion object {
        private val OWNER = notShown("kiroku.owner")
        val CHANNEL = notShown("episodes")
        val ENQUEUE_GAP = 250.milliseconds

        // Every episode notification has this id under its title's tag; the summary has its own.
        const val EPISODE_ID = 1
        const val SUMMARY_ID = 2
        const val TEST_ID = 4

        fun testTag(source: String): String = notShown("test:$source")

        fun group(source: String): String = notShown("episodes:$source")

        fun summaryTag(source: String): String = notShown("summary:$source")

        fun tag(
            source: String,
            title: AnimeId,
        ): String = prefix(source) + title.value

        // The title of an episode notification of [source]; none for another source's tag.
        fun titleOf(
            source: String,
            tag: String,
        ): AnimeId? =
            tag
                .removePrefix(prefix(source))
                .takeIf { it != tag }
                ?.toLongOrNull()
                ?.let(::AnimeId)

        private fun prefix(source: String) = notShown("episode:$source:")
    }
}
