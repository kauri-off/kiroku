package io.github.kauri_off.kiroku.data.manga

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.AndroidSQLiteDriver
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.MangaFormat
import io.github.kauri_off.kiroku.core.model.MangaId
import io.github.kauri_off.kiroku.core.model.MangaPublication
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.TitlePicture
import io.github.kauri_off.kiroku.core.model.owner
import io.github.kauri_off.kiroku.core.repository.MangaRepository
import io.github.kauri_off.kiroku.core.repository.StoredManga
import io.github.kauri_off.kiroku.data.anime.MalTitles
import io.github.kauri_off.kiroku.data.anime.edited
import io.github.kauri_off.kiroku.data.anime.recordedJson
import io.github.kauri_off.kiroku.data.db.KirokuDatabase
import io.github.kauri_off.kiroku.data.db.RoomLocalList
import io.github.kauri_off.kiroku.data.db.TitleStore
import io.github.kauri_off.kiroku.data.db.execute
import io.github.kauri_off.kiroku.data.network.MalFields
import io.github.kauri_off.kiroku.data.network.NetworkFixture
import io.github.kauri_off.kiroku.data.network.NetworkFixture.Companion.answer
import io.github.kauri_off.kiroku.data.network.RepairedAnswer
import io.github.kauri_off.kiroku.data.network.received
import io.github.kauri_off.kiroku.data.recorder.RecordedAnswers
import io.github.kauri_off.kiroku.data.session.SessionFixture
import io.github.kauri_off.kiroku.data.session.TokenGrant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Dispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class MalMangaRepositoryTest {
    @get:Rule
    internal val network = NetworkFixture()

    private val context = RuntimeEnvironment.getApplication()

    @get:Rule
    val files = TemporaryFolder()

    private val sessions by lazy { SessionFixture(files.root) }
    private val session by lazy { sessions.open() }

    private val dbName = "manga-test.db"
    private val clock = Clock.fixed(Instant.parse("2026-11-25T12:00:00Z"), ZoneOffset.UTC)

    @After
    fun removeTestDatabase() {
        runBlocking { sessions.close() }
        context.deleteDatabase(dbName)
    }

    @Test
    fun `the real manga response and the anime with the same id live in separate tables across restart`() {
        val id = MangaId(1)
        serve("title_finished")
        serve("manga_completed")

        val saved =
            KirokuDatabase.open(context, dbName).withDatabase { db ->
                runBlocking {
                    val anime = (MalTitles(network.http).title(AnimeId(1), adult = false) as Outcome.Success).value
                    assertEquals("Cowboy Bebop", anime.anime.titles.romaji)
                    TitleStore(db, Dispatchers.IO, network.unexpected::add).refresh(anime.anime, anime.details, clock.instant())
                    val repository = repository(db)
                    assertEquals(Outcome.Success(null), repository.stored(id))
                    (repository.refresh(id) as Outcome.Success).value
                }
            }

        assertEquals(
            "/v2/anime/1",
            network.api
                .received()
                .url.encodedPath,
        )
        val request = network.api.received()
        assertEquals("/v2/manga/1", request.url.encodedPath)
        assertEquals(MalFields.MANGA_DETAILS, request.url.queryParameter("fields"))
        assertEquals(clock.instant(), saved.fetchedAt)
        with(saved.details) {
            assertEquals(id, this.id)
            assertEquals("Monster", titles.romaji)
            assertEquals(MangaFormat.Known.Manga, format)
            assertEquals(MangaPublication.Known.Finished, publication)
            assertEquals(18, volumes)
            assertEquals(162, chapters)
            assertEquals(9.16, meanScore)
            assertEquals(6, rank)
            assertEquals(297_816, members)
            assertTrue(synopsis.orEmpty().contains("Tenma"))
            assertNotNull(posterUrl)
            assertNotNull(largePosterUrl)
            assertTrue(pictures.isEmpty())
        }

        KirokuDatabase.open(context, dbName).withDatabase { db ->
            runBlocking {
                val repository = repository(db)
                assertEquals(Outcome.Success(saved), repository.stored(id))
                val store = TitleStore(db, Dispatchers.IO, network.unexpected::add)
                assertEquals(
                    "Cowboy Bebop",
                    store
                        .observeAnime(AnimeId(1))
                        .first()
                        ?.titles
                        ?.romaji,
                )
            }
        }
        assertTrue(network.unexpected.isEmpty())
    }

    @Test
    fun `the recorded manga gallery excludes the repeated cover and survives reopening in provider order`() {
        serve("manga_pictures")
        val id = MangaId(1)
        KirokuDatabase.open(context, dbName).withDatabase { db ->
            runBlocking { assertTrue(repository(db).refresh(id) is Outcome.Success) }
        }

        val request = network.api.received()
        assertTrue(
            request.url
                .queryParameter("fields")
                .orEmpty()
                .split(',')
                .contains("pictures"),
        )
        val extras = (recordedJson("manga_pictures")["pictures"] as JsonArray).drop(1)
        KirokuDatabase.open(context, dbName).withDatabase { db ->
            runBlocking {
                val stored = (repository(db).stored(id) as Outcome.Success).value
                val pictures = checkNotNull(stored).details.pictures
                assertEquals(extras.map { ((it as JsonObject)["medium"] as JsonPrimitive).content }, pictures.map { it.medium })
                assertEquals(extras.map { ((it as JsonObject)["large"] as JsonPrimitive).content }, pictures.map { it.large })
            }
        }
        assertTrue(network.unexpected.isEmpty())
    }

    @Test
    fun `manga keeps its complete gallery on a pictures repair and clears it on a clean empty answer`() {
        val id = MangaId(1)
        val page = recordedJson("manga_pictures")
        val complete = page.toManga(id, mutableSetOf()).pictures
        val first = (page.getValue("pictures") as JsonArray)[1]
        val partial = page.edited(listOf("pictures"), JsonArray(listOf(first, JsonNull)))

        KirokuDatabase.builder(context, null).build().withDatabase { db ->
            runBlocking {
                val repository = repository(db)

                suspend fun refresh(page: JsonObject): List<TitlePicture> {
                    network.api.enqueue(answer(200, page.toString()))
                    val stored = (repository.refresh(id) as Outcome.Success).value
                    assertEquals(Outcome.Success(stored), repository.stored(id))
                    return stored.details.pictures
                }

                assertEquals(complete.take(1), refresh(partial))
                assertEquals(complete, refresh(page))
                val warm = refresh(partial)
                val empty = refresh(page.edited(listOf("pictures"), JsonArray(emptyList())))
                assertEquals(List(2) { setOf("pictures") }, network.unexpected.map { (it as RepairedAnswer).fields })
                assertTrue(empty.isEmpty())
                assertEquals(complete, warm)
            }
        }
    }

    @Test
    fun `a late manga response returns the newer page and leaves its gallery details and freshness intact`() {
        val (newer, late) = overlappingRefreshes("manga_pictures")
        val saved = (newer as Outcome.Success).value
        assertTrue(saved.details.pictures.isNotEmpty())
        assertNull(saved.details.rank)
        assertEquals(network.clock.now.minusSeconds(60), saved.fetchedAt)
        assertEquals(saved, late)
        assertTrue(network.unexpected.isEmpty())
    }

    @Test
    fun `a failed newer manga refresh leaves the older response usable`() {
        val (newer, late) = overlappingRefreshes("title_unknown")
        assertEquals(Outcome.Failure(DataError.NotFound), newer)
        assertEquals(6, late.details.rank)
        assertEquals(network.clock.now, late.fetchedAt)
        assertTrue(network.unexpected.isEmpty())
    }

    @Test
    fun `a rolled back newer manga refresh leaves the older response usable`() {
        val (newer, late) =
            overlappingRefreshes("manga_pictures") { db ->
                db.execute(
                    "CREATE TRIGGER reject_gallery AFTER INSERT ON manga WHEN NEW.pictures IS NOT NULL " +
                        "BEGIN SELECT RAISE(ABORT, 'cannot save gallery'); END",
                )
            }
        assertEquals(Outcome.Failure(DataError.StorageError), newer)
        assertEquals(6, late.details.rank)
        assertEquals(network.clock.now, late.fetchedAt)
        assertEquals(1, network.unexpected.size)
    }

    @Test
    fun `a newer refresh cancelled during the database write rolls back without invalidating the older one`() {
        val cancel = AtomicReference<Job?>()
        val driver =
            object : SQLiteDriver by AndroidSQLiteDriver() {
                override fun open(fileName: String): SQLiteConnection {
                    val db = AndroidSQLiteDriver().open(fileName)
                    return object : SQLiteConnection by db {
                        override fun prepare(sql: String): SQLiteStatement {
                            val statement = db.prepare(sql)
                            if (!sql.startsWith("INSERT") || "INTO `manga` " !in sql) return statement
                            return object : SQLiteStatement by statement {
                                override fun step() = statement.step().also { cancel.getAndSet(null)?.cancel() }
                            }
                        }
                    }
                }
            }
        val first = AtomicBoolean(true)
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        network.answers {
            if (first.getAndSet(false)) {
                arrived.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                answer(200, recordedJson("manga_completed").toString())
            } else {
                answer(200, recordedJson("manga_pictures").toString())
            }
        }
        KirokuDatabase.builder(context, null).setDriver(driver).build().withDatabase { db ->
            runBlocking {
                val repo = repository(db)
                val id = MangaId(1)
                val older = async(Dispatchers.IO) { repo.refresh(id) }
                try {
                    assertTrue(arrived.await(5, TimeUnit.SECONDS))
                    val newer =
                        async(Dispatchers.IO) {
                            cancel.set(currentCoroutineContext()[Job])
                            repo.refresh(id)
                        }
                    withTimeout(5_000) { newer.join() }
                    assertTrue(newer.isCancelled)
                    assertNull(cancel.get())
                    assertEquals(Outcome.Success(null), repo.stored(id))
                } finally {
                    release.countDown()
                }
                val saved = (older.await() as Outcome.Success).value
                assertEquals(6, saved.details.rank)
                assertEquals(Outcome.Success(saved), repo.stored(id))
                assertEquals(2, network.api.requestCount)
            }
        }
        assertTrue(network.unexpected.isEmpty())
    }

    @Test
    fun `a newer publication for another manga does not suppress the held response`() {
        val (newer, late) = overlappingRefreshes("manga_publishing", MangaId(13))
        assertEquals(MangaId(13), (newer as Outcome.Success).value.details.id)
        assertEquals(MangaId(1), late.details.id)
        assertEquals(6, late.details.rank)
        assertTrue(network.unexpected.isEmpty())
    }

    private fun overlappingRefreshes(
        next: String,
        nextId: MangaId = MangaId(1),
        beforeNext: suspend (KirokuDatabase) -> Unit = {},
    ): Pair<Outcome<StoredManga>?, StoredManga> {
        val first = AtomicBoolean(true)
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        network.answers {
            val recorded =
                if (first.getAndSet(false)) {
                    arrived.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    RecordedAnswers.named("manga_completed")
                } else {
                    RecordedAnswers.named(next)
                }
            answer(recorded.status, recorded.body)
        }
        return KirokuDatabase.builder(context, null).build().withDatabase { db ->
            runBlocking {
                val repository = MalMangaRepository(network.http, { db }, network.clock, session) {}
                val id = MangaId(1)
                val older = async(Dispatchers.IO) { repository.refresh(id) }
                val newer =
                    try {
                        assertTrue(arrived.await(5, TimeUnit.SECONDS))
                        beforeNext(db)
                        val result = repository.refresh(nextId)
                        if (result is Outcome.Success) assertEquals(result, repository.stored(nextId))
                        assertTrue(!older.isCompleted)
                        network.clock.now = network.clock.now.plusSeconds(60)
                        result
                    } finally {
                        release.countDown()
                    }
                val late = (older.await() as Outcome.Success).value
                assertEquals(Outcome.Success(late), repository.stored(id))
                assertEquals(2, network.api.requestCount)
                newer to late
            }
        }
    }

    @Test
    fun `publishing manga omits unknown totals and a failed read keeps the cached page`() {
        serve("manga_publishing")
        serve("title_unknown")
        KirokuDatabase.builder(context, null).build().withDatabase { db ->
            runBlocking {
                val id = MangaId(13)
                val repository = repository(db)
                val saved = (repository.refresh(id) as Outcome.Success).value
                assertEquals("One Piece", saved.details.titles.romaji)
                assertEquals(MangaPublication.Known.Publishing, saved.details.publication)
                assertNull(saved.details.volumes)
                assertNull(saved.details.chapters)

                assertEquals(Outcome.Failure(DataError.NotFound), repository.refresh(id))
                assertEquals(Outcome.Success(saved), repository.stored(id))
            }
        }
        assertTrue(network.unexpected.isEmpty())
    }

    @Test
    fun `missing fields are omitted, bad fields are reported and a response for the wrong id is rejected`() {
        val changed =
            recordedJson("manga_completed")
                .edited(listOf("main_picture"))
                .edited(listOf("synopsis"))
                .edited(listOf("num_chapters"), JsonPrimitive(-42))
                .edited(listOf("rank"))
                .edited(listOf("num_list_users"), JsonPrimitive(-1))
                .edited(listOf("media_type"), JsonPrimitive("some_new_type"))
        network.api.enqueue(answer(200, changed.toString()))
        serve("manga_publishing")
        KirokuDatabase.builder(context, null).build().withDatabase { db ->
            runBlocking {
                val id = MangaId(1)
                val repository = repository(db)
                val saved = (repository.refresh(id) as Outcome.Success).value
                assertNull(saved.details.posterUrl)
                assertNull(saved.details.synopsis)
                assertNull(saved.details.chapters)
                assertNull(saved.details.rank)
                assertNull(saved.details.members)
                assertEquals(MangaFormat.Unrecognized("some_new_type"), saved.details.format)
                assertEquals(setOf("num_chapters", "num_list_users"), (network.unexpected.single() as RepairedAnswer).fields)
                assertEquals(Outcome.Failure(DataError.ServerError), repository.refresh(id))
                assertEquals(Outcome.Success(saved), repository.stored(id))
            }
        }
    }

    @Test
    fun `signed-out cache survives a signed-out start and is erased when the list changes hands`() {
        serve("manga_completed")
        KirokuDatabase.builder(context, null).build().withDatabase { db ->
            val scope = CoroutineScope(Dispatchers.IO)
            try {
                runBlocking {
                    val id = MangaId(1)
                    val list = RoomLocalList(db, scope, Dispatchers.IO, network.unexpected::add)
                    val repository = repository(db)
                    val saved = repository.refresh(id)
                    assertTrue(saved is Outcome.Success)
                    list.clear(null)
                    assertEquals(saved, repository.stored(id))
                    assertEquals(Outcome.Success(Unit), session.signIn(TokenGrant("access", "refresh")))
                    assertEquals(Outcome.Failure(DataError.ListEnded), repository.stored(id))
                    list.clear(session.currentSession()?.owner)
                    assertEquals(Outcome.Success(null), repository.stored(id))
                }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun `signed-out cold cache read waits for cleanup of the persisted owner`() {
        val id = MangaId(1)
        KirokuDatabase.builder(context, null).build().withDatabase { db ->
            runBlocking {
                val oldOwner = SignInId("retired")
                db.list().setState { it.copy(owner = oldOwner.value) }
                db.manga().save(recordedJson("manga_completed").toManga(id, mutableSetOf()).toRow(1))
                val cleanupStarted = CompletableDeferred<Unit>()
                val cleanupFinished = CompletableDeferred<Unit>()
                val guarded =
                    repository(db) {
                        cleanupStarted.complete(Unit)
                        cleanupFinished.await()
                    }
                val lookup = async { guarded.stored(id) }
                withTimeout(5_000) { cleanupStarted.await() }
                assertTrue(!lookup.isCompleted)
                assertEquals(Outcome.Failure(DataError.ListEnded), repository(db).stored(id))
                db.manga().deleteAll()
                db.list().setState { it.copy(owner = null) }
                cleanupFinished.complete(Unit)
                assertEquals(Outcome.Success(null), lookup.await())
            }
        }
    }

    @Test
    fun `an in-flight signed-out read cannot save after a sign-in and back to signed out`() {
        val recorded = RecordedAnswers.named("manga_completed")
        val release = CountDownLatch(1)
        network.answers {
            check(release.await(5, TimeUnit.SECONDS))
            answer(recorded.status, recorded.body)
        }
        KirokuDatabase.builder(context, null).build().withDatabase { db ->
            runBlocking {
                val id = MangaId(1)
                val repository = repository(db)
                val before = repository.observeOwner().first()
                val request = async(Dispatchers.Default) { repository.refresh(id, before) { true } }
                try {
                    assertEquals(
                        "/v2/manga/1",
                        network.api
                            .received()
                            .url.encodedPath,
                    )
                    assertEquals(Outcome.Success(Unit), session.signIn(TokenGrant("access", "refresh")))
                    assertEquals(Outcome.Failure(DataError.ListEnded), repository.stored(id, before))
                    session.signOut()
                    assertTrue(before !== repository.observeOwner().first())
                } finally {
                    release.countDown()
                }
                assertEquals(Outcome.Failure(DataError.ListEnded), request.await())
                assertEquals(Outcome.Success(null), repository.stored(id))
            }
        }
    }

    @Test
    fun `refresh leaving a held preflight defers while hidden without sending to MAL`() {
        serve("manga_completed")
        KirokuDatabase.builder(context, null).build().withDatabase { db ->
            runBlocking {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val repository =
                    MalMangaRepository(network.http, {
                        entered.complete(Unit)
                        release.await()
                        db
                    }, clock, session) {}
                val id = MangaId(1)
                val owner = repository.observeOwner().first()
                val visible = AtomicBoolean(true)
                val pending = async { repository.refresh(id, owner, visible::get) }
                withTimeout(5_000) { entered.await() }
                visible.set(false)
                release.complete(Unit)
                assertNull(pending.await())
                assertEquals(0, network.api.requestCount)
                assertTrue(network.unexpected.isEmpty())

                visible.set(true)
                assertTrue(repository.refresh(id, owner, visible::get) is Outcome.Success)
                assertEquals(1, network.api.requestCount)
            }
        }
    }

    @Test
    fun `hidden preflight storage failure defers refresh but reports the storage error`() {
        serve("manga_completed")
        KirokuDatabase.builder(context, null).build().withDatabase { db ->
            runBlocking {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                var failStorage = true
                val repository =
                    MalMangaRepository(network.http, {
                        entered.complete(Unit)
                        release.await()
                        check(!failStorage)
                        db
                    }, clock, session) {}
                val id = MangaId(1)
                val owner = repository.observeOwner().first()
                val visible = AtomicBoolean(true)
                val pending = async { repository.refresh(id, owner, visible::get) }
                withTimeout(5_000) { entered.await() }
                visible.set(false)
                release.complete(Unit)
                assertNull(pending.await())
                assertEquals(0, network.api.requestCount)
                assertEquals(1, network.unexpected.size)

                failStorage = false
                visible.set(true)
                assertTrue(repository.refresh(id, owner, visible::get) is Outcome.Success)
                assertEquals(1, network.api.requestCount)
            }
        }
    }

    @Test
    fun `first send queued by OkHttp defers while hidden and sends once on return`() {
        val visible = AtomicBoolean(true)
        queuedRead(change = { visible.set(false) }, canDispatch = visible::get, expected = null, reopen = true)
    }

    @Test
    fun `a queued read from a retired owner ends even if it is hidden too`() {
        val visible = AtomicBoolean(true)
        queuedRead(
            change = {
                visible.set(false)
                assertEquals(Outcome.Success(Unit), session.signIn(TokenGrant("replacement-access", "replacement-refresh")))
            },
            canDispatch = visible::get,
            expected = Outcome.Failure(DataError.ListEnded),
        )
    }

    private fun queuedRead(
        change: suspend () -> Unit,
        canDispatch: () -> Boolean,
        expected: Outcome<StoredManga>?,
        reopen: Boolean = false,
    ) {
        val dispatcher = Dispatcher().apply { maxRequests = 1 }
        network.calls = dispatcher
        val release = CountDownLatch(1)
        val recorded = RecordedAnswers.named("manga_completed")
        network.answers { request ->
            if (request.url.encodedPath == "/v2/thing") {
                check(release.await(5, TimeUnit.SECONDS))
                answer()
            } else {
                answer(recorded.status, recorded.body)
            }
        }
        KirokuDatabase.builder(context, null).build().withDatabase { db ->
            runBlocking {
                val repository = repository(db)
                val owner = repository.observeOwner().first()
                val id = MangaId(1)
                val occupying = async(Dispatchers.Default) { network.http.call { network.things.value.read() } }
                val pending =
                    try {
                        assertEquals(
                            "/v2/thing",
                            network.api
                                .received()
                                .url.encodedPath,
                        )
                        val pending = async { repository.refresh(id, owner, canDispatch) }
                        withTimeout(5_000) {
                            while (dispatcher.queuedCallsCount() == 0) delay(1)
                        }
                        change()
                        pending
                    } finally {
                        release.countDown()
                    }

                occupying.await()
                assertEquals(expected, pending.await())
                assertEquals(1, network.api.requestCount)
                assertTrue(network.unexpected.isEmpty())
                if (reopen) {
                    assertTrue(repository.refresh(id, owner) { true } is Outcome.Success)
                    assertEquals(
                        "/v2/manga/1",
                        network.api
                            .received()
                            .url.encodedPath,
                    )
                    assertEquals(2, network.api.requestCount)
                }
            }
        }
    }

    private fun repository(
        db: KirokuDatabase,
        awaitList: suspend () -> Unit = {},
    ): MalMangaRepository = MalMangaRepository(network.http, { db }, clock, session, awaitList)

    private suspend fun MangaRepository.stored(id: MangaId) = stored(id, observeOwner().first())

    private suspend fun MangaRepository.refresh(id: MangaId) = refresh(id, observeOwner().first()) { true }

    private fun <T> KirokuDatabase.withDatabase(block: (KirokuDatabase) -> T): T =
        try {
            block(this)
        } finally {
            close()
        }

    private fun serve(name: String) {
        val recorded = RecordedAnswers.named(name)
        network.api.enqueue(answer(recorded.status, recorded.body))
    }
}
