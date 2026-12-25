package io.github.kauri_off.kiroku.data.db

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kauri_off.kiroku.core.airing.AiringSchedule
import io.github.kauri_off.kiroku.core.airing.ScheduledEpisode
import io.github.kauri_off.kiroku.core.airing.StoredAiring
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.ListStatus
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.UserProfile
import io.github.kauri_off.kiroku.core.notify.Announced
import io.github.kauri_off.kiroku.core.notify.Followed
import io.github.kauri_off.kiroku.core.notify.NotificationDelay
import io.github.kauri_off.kiroku.core.notify.NotificationRecord
import io.github.kauri_off.kiroku.core.notify.NotificationSettings
import io.github.kauri_off.kiroku.core.notify.Recheck
import io.github.kauri_off.kiroku.core.notify.SentNotification
import io.github.kauri_off.kiroku.core.notify.StoredNotifications
import io.github.kauri_off.kiroku.core.notify.TitleRecord
import io.github.kauri_off.kiroku.data.preferences.StoredPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

// Section 7.1 on the device's own SQLite: the database the app's version 1 wrote becomes the current one, keeps every row, and stores a profile and a record.
class MigrationOnDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "migrated-1.db"

    @After
    fun delete() {
        context.deleteDatabase(name)
        File(context.filesDir, PREFERENCES).delete()
    }

    private fun written(asset: String = "kiroku-1.db"): File {
        context.deleteDatabase(name)
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        instrumentation.context.assets
            .open(asset)
            .use { input -> file.outputStream().use { input.copyTo(it) } }
        return file
    }

    private fun <T> raw(
        file: File,
        read: (SQLiteDatabase) -> T,
    ): T = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use(read)

    private fun SQLiteDatabase.tables(): List<String> =
        rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        } - setOf("android_metadata", "room_master_table", "sqlite_sequence")

    // Each value as SQLite holds it: a long, a double, a text, bytes or null.
    private fun SQLiteDatabase.rows(table: String): List<List<Any?>> =
        rawQuery("SELECT * FROM $table ORDER BY rowid", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        (0 until cursor.columnCount).map {
                            when (cursor.getType(it)) {
                                Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(it)
                                Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(it)
                                Cursor.FIELD_TYPE_STRING -> cursor.getString(it)
                                Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(it).toList()
                                else -> null
                            }
                        },
                    )
                }
            }
        }

    @Test
    fun the_app_opens_a_version_1_database_it_wrote_and_keeps_every_row() {
        val file = written()
        val before =
            raw(file) { database ->
                assertEquals(1, database.version)
                database.rawQuery("SELECT sqlite_version()", null).use {
                    it.moveToFirst()
                    Log.i(TAG, "SQLite ${it.getString(0)}")
                }
                database.tables().associateWith { database.rows(it) }
            }
        assertTrue(
            before.keys.containsAll(listOf("title", "title_details", "title_relation", "title_recommendation", "list_entry", "list_state")),
        )
        assertTrue(before.values.all { it.isNotEmpty() })

        val database = KirokuDatabase.open(context, name)
        val scope = CoroutineScope(Dispatchers.IO)
        val unexpected = mutableListOf<Throwable>()
        try {
            runBlocking {
                val list = RoomLocalList(database, scope, Dispatchers.IO) { unexpected += it }
                assertEquals(before.getValue("list_entry").size, list.readAll().size)
                val airing = RoomAiringStore(database, Dispatchers.IO) { unexpected += it }
                assertEquals(emptyMap<AnimeId, StoredAiring>(), airing.read())
                val stored =
                    mapOf(
                        AnimeId(1) to
                            StoredAiring(
                                AiringSchedule(listOf(ScheduledEpisode(1, Instant.parse("2026-01-17T14:30:00.000000001Z"))), 12),
                                Instant.EPOCH,
                            ),
                        AnimeId(2) to StoredAiring(null, Instant.EPOCH),
                    )
                airing.write(stored)
                assertEquals(stored, airing.read())
                val profiles = RoomProfileStore(database, Dispatchers.IO) { unexpected += it }
                assertEquals(null, profiles.observe().first())
                val profile = StoredProfile(SignInId("owner"), UserProfile("someone", null, null), Instant.EPOCH)
                assertTrue(profiles.replace(profile) { true })
                assertEquals(profile, profiles.observe().first())

                val preferences = StoredPreferences(File(context.filesDir, PREFERENCES), scope) { unexpected += it }
                val notifications = RoomNotificationStore(database, preferences, Dispatchers.IO) { unexpected += it }
                assertEquals(StoredNotifications(null, NotificationRecord()), notifications.read())
                val id = list.readAll().keys.first()
                val anime = checkNotNull(list.read(id)).anime
                val record =
                    NotificationRecord(
                        since = Instant.EPOCH,
                        titles =
                            mapOf(
                                id to
                                    TitleRecord(Followed(ListStatus.Watching, Instant.EPOCH), Announced(2, Instant.EPOCH), standing = true),
                            ),
                    )
                val sent =
                    SentNotification(anime, 2, Instant.EPOCH, Instant.EPOCH, Instant.parse("2026-01-17T14:30:00.000000001Z"), Recheck.Late)
                notifications.clear(SignInId("owner"))
                notifications.write(record, listOf(sent), Instant.EPOCH)
                assertEquals(StoredNotifications(SignInId("owner"), record), notifications.read())
                assertEquals(listOf(sent), notifications.observeSent().first())
                val settings = NotificationSettings(on = false, alsoPlanned = true, delay = NotificationDelay.HalfHour)
                notifications.writeSettings(settings)
                assertEquals(settings, notifications.observeSettings().first())
            }
        } finally {
            scope.cancel()
            database.close()
        }
        assertEquals(emptyList<Throwable>(), unexpected)

        raw(file) { migrated ->
            assertEquals(KirokuDatabase.VERSION, migrated.version)
            for ((table, rows) in before) assertEquals(table, rows, migrated.rows(table).map { it.take(rows.firstOrNull()?.size ?: 0) })
        }
        Log.i(TAG, "Every row of ${before.size} tables kept: ${before.mapValues { it.value.size }}")
    }

    // N10: from the version after the record's on, the device migrates a database the record's version wrote, holding announced episodes.
    @Test
    fun every_version_after_the_records_is_reached_from_a_database_holding_announced_episodes() {
        if (KirokuDatabase.VERSION == RECORD_VERSION) return
        val asset = "kiroku-$RECORD_VERSION.db"
        assertTrue(
            "Version ${KirokuDatabase.VERSION} needs $asset, a database the app's version $RECORD_VERSION wrote with announced episodes",
            asset in
                instrumentation.context.assets
                    .list("")
                    .orEmpty(),
        )
        val file = written(asset)
        val before =
            raw(file) { database ->
                assertEquals(RECORD_VERSION, database.version)
                database.rawQuery("SELECT COUNT(*) FROM notification_title WHERE announced_episode IS NOT NULL", null).use {
                    it.moveToFirst()
                    assertTrue(it.getInt(0) > 0)
                }
                database.tables().associateWith { database.rows(it) }
            }

        migrate()

        raw(file) { migrated ->
            assertEquals(KirokuDatabase.VERSION, migrated.version)
            for ((table, rows) in before) assertEquals(table, rows, migrated.rows(table).map { it.take(rows.firstOrNull()?.size ?: 0) })
        }
    }

    @Test
    fun version_13_overflow_creates_a_global_sequence_when_none_exists() {
        val file = written("kiroku-$RECORD_VERSION.db")
        AndroidSQLiteDriver().open(file.path).use { connection ->
            for (migration in KirokuDatabase.migrations) {
                if (migration.startVersion in RECORD_VERSION until 13) migration.migrate(connection)
            }
            connection.execSQL(
                "INSERT INTO recent_title (visit, owner, manga, title_id, romaji) VALUES " +
                    "(1, 'owner', 1, 2, 'F'), (2, 'owner', 0, 1, 'A'), (4, 'owner', 1, 1, 'B'), " +
                    "(5, 'owner', 0, 2, 'C'), (6, 'owner', 0, 3, 'D'), (9, 'guest', 0, 4, 'E')",
            )
            connection.execSQL("PRAGMA user_version = 13")
        }

        migrate()

        raw(file) { migrated ->
            assertEquals(listOf(4L, 5L, 6L, 9L), migrated.rows("recent_title").map { it.first() })
            assertEquals(listOf(0L, 9L, 2L), migrated.rows("recent_visit_sequence").single())
        }
    }

    private fun migrate() {
        val database = KirokuDatabase.open(context, name)
        try {
            runBlocking { RoomAiringStore(database, Dispatchers.IO) { throw it }.read() }
        } finally {
            database.close()
        }
    }

    private companion object {
        const val RECORD_VERSION = 5
        const val TAG = "KirokuMigration"
        const val PREFERENCES = "migrated.preferences_pb"
    }
}
