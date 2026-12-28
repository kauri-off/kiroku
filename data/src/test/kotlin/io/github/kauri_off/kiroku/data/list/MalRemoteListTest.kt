package io.github.kauri_off.kiroku.data.list

import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.fixtures.FixtureAnime
import io.github.kauri_off.kiroku.core.list.InMemoryLocalList
import io.github.kauri_off.kiroku.core.list.ListEngine
import io.github.kauri_off.kiroku.core.list.SentValues
import io.github.kauri_off.kiroku.core.list.sent
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.EntryStatus
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.ListField
import io.github.kauri_off.kiroku.core.model.ListStatus
import io.github.kauri_off.kiroku.core.model.ListValues
import io.github.kauri_off.kiroku.core.model.PartialDate
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.repository.ListWrite
import io.github.kauri_off.kiroku.data.anime.Repairs
import io.github.kauri_off.kiroku.data.anime.edited
import io.github.kauri_off.kiroku.data.anime.recordedJson
import io.github.kauri_off.kiroku.data.anime.recordedTitle
import io.github.kauri_off.kiroku.data.network.AUTHORIZATION
import io.github.kauri_off.kiroku.data.network.AnotherTitleAnswer
import io.github.kauri_off.kiroku.data.network.MalFields
import io.github.kauri_off.kiroku.data.network.MalJson
import io.github.kauri_off.kiroku.data.network.NetworkFixture
import io.github.kauri_off.kiroku.data.network.NetworkFixture.Companion.answer
import io.github.kauri_off.kiroku.data.network.RepairedAnswer
import io.github.kauri_off.kiroku.data.network.received
import io.github.kauri_off.kiroku.data.recorder.PlantedMal
import io.github.kauri_off.kiroku.data.recorder.PlantedMal.Companion.ACCESS
import io.github.kauri_off.kiroku.data.recorder.PlantedMal.Companion.CHANGED_AT
import io.github.kauri_off.kiroku.data.recorder.PlantedMal.Companion.REFRESH
import io.github.kauri_off.kiroku.data.recorder.PlantedMal.Companion.TITLE
import io.github.kauri_off.kiroku.data.recorder.RecordedAnswers
import io.github.kauri_off.kiroku.data.session.RENEW_AFTER
import io.github.kauri_off.kiroku.data.session.SessionFixture
import io.github.kauri_off.kiroku.data.session.TokenGrant
import io.github.kauri_off.kiroku.data.session.TokenReply
import io.github.kauri_off.kiroku.data.session.granted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.PrintWriter
import java.io.StringWriter
import java.net.URLDecoder
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.Year
import java.time.YearMonth
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// The client of the signed-in user's list against the recorder's stand-in, which keeps a list as requests change it.
class MalRemoteListTest {
    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    internal val network = NetworkFixture()

    private val mal = PlantedMal()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val sessions by lazy { SessionFixture(folder.newFolder()) }
    private val anime = recordedTitle("title_finished").anime.copy(id = AnimeId(TITLE))
    private val listed = AnimeId(101)

    @Before
    fun serve() {
        network.api.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request
                    return mal.dispatch(request)
                }
            }
    }

    @After
    fun close() = runBlocking { sessions.close() }

    private val client by lazy { client(signedIn = true) }

    private fun client(signedIn: Boolean): MalRemoteList {
        val session = sessions.open()
        if (signedIn) runBlocking { session.signIn(TokenGrant(ACCESS, REFRESH)) }
        return MalRemoteList(network.http, session)
    }

    private fun RecordedRequest.form(): Map<String, String> =
        body!!.utf8().split('&').filter { it.isNotEmpty() }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }

    private val values =
        ListValues(
            status = ListStatus.Completed,
            watchedEpisodes = 12,
            score = 8,
            startDate = PartialDate.Day(LocalDate.of(2020, 1, 2)),
            finishDate = PartialDate.Month(YearMonth.of(2020, 3)),
        )

    @Test
    fun `a change is one PATCH of the title's list status as the user, and answers with the entry as MAL has it then`() {
        val entry = runBlocking { client.put(anime, values.copy(timesRewatched = 2).sent) }

        assertEquals(Outcome.Success(ListEntry(anime, values, OffsetDateTime.parse(CHANGED_AT).toInstant())), entry)
        val request = requests.single()
        assertEquals("PATCH", request.method)
        assertEquals("/v2/anime/$TITLE/my_list_status", request.url.encodedPath)
        assertNull(request.url.query)
        assertEquals("Bearer $ACCESS", request.headers[AUTHORIZATION])
        assertTrue(request.headers["Content-Type"]!!.startsWith("application/x-www-form-urlencoded"))
        val sent =
            mapOf(
                "status" to "completed",
                "score" to "8",
                "num_watched_episodes" to "12",
                "start_date" to "2020-01-02",
                "finish_date" to "2020-03",
            )
        assertEquals(sent, request.form())
        assertTrue(network.unexpected.isEmpty())
    }

    @Test
    fun `each status is sent as MAL's code, no score and no date as MAL's empty values, a date with its precision`() {
        val codes =
            mapOf(
                ListStatus.Watching to "watching",
                ListStatus.Planned to "plan_to_watch",
                ListStatus.Completed to "completed",
                ListStatus.OnHold to "on_hold",
                ListStatus.Dropped to "dropped",
            )
        assertEquals(ListStatus.entries.toSet(), codes.keys)
        for ((status, code) in codes) {
            assertEquals(code, values.copy(status = status).sent.form()["status"])
        }
        val empty = ListValues(ListStatus.Planned, 0, null, null, null).sent.form()
        assertEquals(
            mapOf(
                "status" to "plan_to_watch",
                "score" to "0",
                "num_watched_episodes" to "0",
                "start_date" to "",
                "finish_date" to "",
            ),
            empty,
        )
        assertEquals("2020", values.copy(startDate = PartialDate.OnlyYear(Year.of(2020))).sent.form()["start_date"])

        for (status in ListStatus.entries) {
            requests.clear()
            val sent = values.copy(status = status, score = null, finishDate = null)
            val answer = runBlocking { client.put(anime, sent.sent) } as Outcome.Success
            assertEquals(status.name, sent, answer.value!!.values)
            assertEquals(codes.getValue(status), requests.single().form()["status"])
        }
    }

    // A value a write does not carry is left out, and MAL keeps its own (the recordings' rule).
    @Test
    fun `a write leaves out every value it does not carry`() {
        val form =
            SentValues(
                values.copy(watchedEpisodes = 3, finishDate = null),
                setOf(ListField.WatchedEpisodes, ListField.FinishDate),
            ).form()
        assertEquals(mapOf("num_watched_episodes" to "3", "finish_date" to ""), form)
    }

    @Test
    fun `a write to an entry whose status the app does not know carries no status field`() {
        val read = (runBlocking { client.fetchEntry(listed) } as Outcome.Success).value!!
        val unknown = read.values.copy(status = EntryStatus.Unrecognized("rewatching"), watchedEpisodes = read.values.watchedEpisodes + 1)

        assertTrue(runBlocking { client.put(read.anime, unknown.sent) } is Outcome.Success)

        val write = requests.last()
        assertEquals("PATCH", write.method)
        assertEquals(setOf("score", "num_watched_episodes", "start_date", "finish_date"), write.form().keys)
        assertEquals("${unknown.watchedEpisodes}", write.form()["num_watched_episodes"])
    }

    @Test
    fun `a write carries the values it is given alone, and nothing else MAL gave the entry`() {
        val read = (runBlocking { client.fetchEntry(listed) } as Outcome.Success).value!!
        assertTrue(mal.bodies.last().contains("comments"))

        val stepped = read.values.copy(watchedEpisodes = read.values.watchedEpisodes + 1)
        runBlocking { client.put(read.anime, SentValues(stepped, setOf(ListField.WatchedEpisodes))) }

        val write = requests.last()
        assertEquals("PATCH", write.method)
        assertEquals(mapOf("num_watched_episodes" to "25"), write.form())
        assertEquals("25", mal.onTheList().getValue(listed.value)["num_episodes_watched"])
    }

    // Nothing is filled in, no date's precision lost.
    @Test
    fun `each value of a recorded list, when a write carries it, is in the form MAL gave it`() {
        for (name in (1..3).map { "list_public_$it" }) assertWrittenAsGiven(name, RecordedAnswers.named(name).body)
    }

    // A fixture title edited over the real account, in any build: MAL holds real titles under such ids one day.
    @Test
    fun `no write for a made-up title is sent to MAL, nor a read of its entry, and each answer is MAL's for one it does not know`() {
        val film = FixtureAnime.film
        assertTrue(film.id.madeUp)
        assertEquals(Outcome.Failure(DataError.NotFound), runBlocking { client.put(film, values.sent) })
        assertEquals(Outcome.Success(null), runBlocking { client.put(film, null) })
        assertEquals(Outcome.Failure(DataError.NotFound), runBlocking { client.fetchEntry(film.id) })
        assertEquals(emptyList<String>(), requests.map { it.url.encodedPath })

        val highest = anime.copy(id = AnimeId(AnimeId.MADE_UP - 1))
        runBlocking { client.put(highest, values.sent) }
        assertEquals(listOf("/v2/anime/${highest.id.value}/my_list_status"), requests.map { it.url.encodedPath })
    }

    @Test
    fun `a removal is a DELETE as the user that answers with no entry, and so is the removal of a title not on the list`() {
        val title = anime.copy(id = listed)
        assertEquals(Outcome.Success(null), runBlocking { client.put(title, null) })
        val removal = requests.single()
        assertEquals("DELETE", removal.method)
        assertEquals("/v2/anime/${listed.value}/my_list_status", removal.url.encodedPath)
        assertEquals("Bearer $ACCESS", removal.headers[AUTHORIZATION])
        assertTrue(listed.value !in mal.onTheList())

        // The stand-in answers 404 for a title not on the list, as MAL's reference says; MAL itself answered as above.
        assertEquals(Outcome.Success(null), runBlocking { client.put(title, null) })
        assertEquals(2, requests.size)
        assertTrue(network.unexpected.isEmpty())
    }

    @Test
    fun `an entry is read from the title's own answer with its list values, as the user, and a title not on the list has none`() {
        val entry = (runBlocking { client.fetchEntry(listed) } as Outcome.Success).value!!
        val request = requests.single()
        assertEquals("GET", request.method)
        assertEquals("/v2/anime/${listed.value}", request.url.encodedPath)
        assertEquals(MalFields.OWN_ENTRY, request.url.queryParameter("fields"))
        assertEquals("Bearer $ACCESS", request.headers[AUTHORIZATION])
        assertEquals(listed, entry.anime.id)
        val expected =
            ListValues(
                ListStatus.Completed,
                24,
                9,
                PartialDate.Day(LocalDate.of(2015, 4, 5)),
                PartialDate.Day(LocalDate.of(2015, 6, 21)),
            )
        assertEquals(expected, entry.values)
        assertEquals(OffsetDateTime.parse(PlantedMal.UPDATED_AT).toInstant(), entry.updatedAt)

        assertEquals(Outcome.Success(null), runBlocking { client.fetchEntry(AnimeId(TITLE)) })
        assertEquals(Outcome.Failure(DataError.NotFound), runBlocking { client.fetchEntry(AnimeId(999)) })
        assertTrue(network.unexpected.isEmpty())
    }

    @Test
    fun `a title's answer about another title is no entry of the one asked, and is reported`() {
        runBlocking { client.fetchEntry(AnimeId(102)) }
        val another = mal.bodies.last()
        mal.instead = { if (it.url.encodedPath == "/v2/anime/${listed.value}") answer(200, another) else null }

        assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.fetchEntry(listed) })
        assertTrue(network.unexpected.single() is AnotherTitleAnswer)
    }

    @Test
    fun `a write MAL answers with a value it gave unreadably is read without it, and reported`() {
        val status =
            recordedJson("list_public_1")
                .getValue("data")
                .jsonArray[0]
                .jsonObject
                .getValue("list_status")
                .jsonObject
        val unreadable = status.edited(listOf("score"), JsonPrimitive("eight"))
        mal.instead = { if (it.method == "PATCH") answer(200, unreadable.toString()) else null }

        val entry = (runBlocking { client.put(anime, values.sent) } as Outcome.Success).value!!

        assertNull(entry.values.score)
        assertEquals(anime, entry.anime)
        assertEquals(setOf("list_status.score"), (network.unexpected.single() as RepairedAnswer).fields)
    }

    @Test
    fun `a refused value, a limit, a server failure and no session are the failures the engine expects, and a write is sent once`() {
        val failures =
            listOf(
                Triple(400, "{}", DataError.InvalidRequest),
                Triple(403, NetworkFixture.MalsRefusal, DataError.Refused),
                Triple(403, "<html><body>Blocked</body></html>", DataError.ServerError),
                Triple(429, "{}", DataError.Refused),
                Triple(500, "{}", DataError.ServerError),
            )
        for ((status, body, error) in failures) {
            for (write in listOf(values, null)) {
                requests.clear()
                mal.instead = { answer(status, body) }
                assertEquals("$status $write", Outcome.Failure(error), runBlocking { client.put(anime, write?.sent) })
                assertEquals("$status $write", 1, requests.size)
            }
        }
        mal.instead = { null }
        requests.clear()
        val signedOut = client(signedIn = false)
        assertEquals(Outcome.Failure(DataError.SessionExpired), runBlocking { signedOut.put(anime, values.sent) })
        assertEquals(Outcome.Failure(DataError.SessionExpired), runBlocking { signedOut.put(anime, null) })
        assertEquals(Outcome.Failure(DataError.SessionExpired), runBlocking { signedOut.fetchEntry(listed) })
        assertTrue(requests.isEmpty())
    }

    // The owner's pages go through the same function: a page that cannot be decoded fails by its name alone.
    @Test
    fun `a list page that cannot be decoded fails the round trip by its name, with no value of it in the failure`() {
        val marker = "planted-value-3e9a"
        val pages =
            listOf(
                recordedJson("list_public_1").edited(listOf("data", "0", "node", "title"), JsonObject(mapOf("x" to JsonPrimitive(marker)))),
                recordedJson("list_public_1").edited(listOf("data", "0", "node"), JsonArray(listOf(JsonPrimitive(marker)))),
            )
        for (page in pages) {
            val failure = assertThrows(AssertionError::class.java) { assertWrittenAsGiven("list_public_1", page.toString()) }
            val printed = StringWriter().also { failure.printStackTrace(PrintWriter(it)) }.toString()
            assertEquals("list_public_1 could not be read", failure.message)
            assertTrue(marker !in printed)
        }
    }

    @Test
    fun `a removal is confirmed only by MAL's answer to one, not by another success or a page a redirect led to`() {
        val title = anime.copy(id = listed)
        val others =
            listOf(
                answer(200, ""),
                answer(200, "<html>portal</html>", "text/html"),
                answer(200, "{}"),
                answer(200, "[1]"),
            )
        for (other in others) {
            mal.instead = { if (it.method == "DELETE") other else null }
            assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.put(title, null) })
        }
        mal.instead = {
            when {
                it.method == "DELETE" -> redirect("/elsewhere")
                it.url.encodedPath == "/elsewhere" -> answer(200, "<html>portal</html>", "text/html")
                else -> null
            }
        }
        assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.put(title, null) })
        assertTrue(listed.value in mal.onTheList())
    }

    @Test
    fun `a queued PATCH stops after replacement sign-in`() = queuedWrite(values.sent, Change.Replace)

    @Test
    fun `a queued DELETE stops after replacement sign-in`() = queuedWrite(null, Change.Replace)

    @Test
    fun `a queued PATCH stops after sign-out`() = queuedWrite(values.sent, Change.SignOut)

    @Test
    fun `a queued DELETE stops after sign-out`() = queuedWrite(null, Change.SignOut)

    @Test
    fun `a queued PATCH without an explicit owner stops during sign-out cleanup`() = queuedWrite(values.sent, Change.Cleanup)

    @Test
    fun `a queued DELETE without an explicit owner stops during sign-out cleanup`() = queuedWrite(null, Change.Cleanup)

    @Test
    fun `a queued write whose session expires reports expiry`() = queuedWrite(values.sent, Change.Expire)

    private enum class Change { Replace, SignOut, Cleanup, Expire }

    private fun queuedWrite(
        edit: SentValues?,
        change: Change,
    ) = runBlocking {
        val dispatcher = okhttp3.Dispatcher().apply { maxRequests = 1 }
        network.calls = dispatcher
        val session = sessions.open()
        val list = MalRemoteList(network.http, session)
        assertEquals(Outcome.Success(Unit), session.signIn(TokenGrant(ACCESS, REFRESH)))
        val owner = (session.currentSession() as Session.SignedIn).signIn
        val release = CountDownLatch(1)
        val cleanup = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val before = mal.onTheList()
        mal.instead = {
            if (it.method == "GET") check(release.await(10, TimeUnit.SECONDS))
            null
        }
        val occupying = async(Dispatchers.Default) { list.fetchEntry(listed, owner) }
        try {
            assertEquals("GET", network.api.received().method)
            val expected = owner.takeUnless { change == Change.Cleanup }
            val queued = async(Dispatchers.Default) { list.put(anime.copy(id = listed), edit, expected) }
            withTimeout(5.seconds) {
                while (dispatcher.queuedCallsCount() == 0) delay(1)
            }
            when (change) {
                Change.Replace -> {
                    assertEquals(Outcome.Success(Unit), session.signIn(TokenGrant("replacement", REFRESH)))
                    assertTrue((session.currentSession() as Session.SignedIn).signIn != owner)
                }
                Change.SignOut -> {
                    session.signOut()
                    assertEquals(Session.SignedOut, session.currentSession())
                }
                Change.Cleanup -> {
                    launch {
                        session.signOutIfCurrent(owner) {
                            cleanup.complete(Unit)
                            finish.await()
                        }
                    }
                    withTimeout(5.seconds) { cleanup.await() }
                    assertEquals(Session.SignedIn(owner), session.currentSession())
                }
                Change.Expire -> {
                    sessions.answer = { TokenReply.Answer(401, "") }
                    sessions.clock.advance(RENEW_AFTER)
                    session.renewIfDue()
                    assertEquals(Session.Expired(owner), session.currentSession())
                }
            }
            assertEquals(1, network.api.requestCount)
            release.countDown()
            assertTrue(occupying.await() is Outcome.Success)
            val error = if (change == Change.Expire) DataError.SessionExpired else DataError.ListEnded
            assertEquals(Outcome.Failure(error), withTimeout(5.seconds) { queued.await() })
            assertEquals(1, network.api.requestCount)
            assertEquals(before, mal.onTheList())
        } finally {
            release.countDown()
            finish.complete(Unit)
        }
    }

    @Test
    fun `a write started inside sign-out cleanup is refused without waiting for cleanup`() =
        runBlocking {
            val session = sessions.open()
            val list = MalRemoteList(network.http, session)
            assertEquals(Outcome.Success(Unit), session.signIn(TokenGrant(ACCESS, REFRESH)))
            val owner = (session.currentSession() as Session.SignedIn).signIn
            withTimeout(5.seconds) {
                val signedOut =
                    session.signOutIfCurrent(owner) {
                        val ended = Outcome.Failure(DataError.ListEnded)
                        assertEquals(ended, list.put(anime, values.sent, owner))
                        assertEquals(ended, list.put(anime.copy(id = listed), null))
                    }
                assertTrue(signedOut)
            }
            assertTrue(requests.isEmpty())
        }

    @Test
    fun `a redirect to the same title without requested list fields cannot authorize Add`() {
        val path = "/v2/anime/${listed.value}?moved"
        mal.tellsTheEntry = false
        mal.instead = { if (it.target == path) null else redirect(path) }
        val add = ListWrite.Save(anime.copy(id = listed), ListValues(ListStatus.Planned, 0, null, null, null), addOnly = true)
        withEngine { engine -> assertNull(engine.write(add)) }
        assertEquals(listOf("GET"), requests.map { it.method })
        assertEquals("24", mal.onTheList().getValue(listed.value)["num_episodes_watched"])
    }

    @Test
    fun `a redirect cannot supply the signed-in user's list`() {
        val path = "/v2/users/@me/animelist?fields=list_status&limit=1000"
        mal.instead = { if (it.target == path) null else redirect(path) }
        assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.fetch() })
        assertEquals(listOf("GET"), requests.map { it.method })
    }

    @Test
    fun `an episode one notification cannot mark an unreadable watched count as one`() {
        withEngine { engine ->
            val title = anime.copy(id = listed)
            assertEquals(Outcome.Success(Unit), engine.send(ListWrite.MarkWatched(title, 1)))
            val original = MalJson.parseToJsonElement(mal.bodies.last()).jsonObject
            val path = listOf("my_list_status", "num_episodes_watched")
            for (count in listOf(null, JsonNull, JsonPrimitive(-1), JsonPrimitive("bad"), JsonPrimitive(0.5), JsonArray(emptyList()))) {
                val broken = original.edited(path, count)
                mal.instead = { if (it.method == "GET") answer(200, broken.toString()) else null }
                assertEquals(Outcome.Failure(DataError.ServerError), engine.send(ListWrite.MarkWatched(title, 1)))
            }
            assertTrue(requests.all { it.method == "GET" })
            assertEquals("24", mal.onTheList().getValue(listed.value)["num_episodes_watched"])
        }
    }

    @Test
    fun `a malformed or overflowing count cannot be read as zero before marking an episode`() {
        withEngine { engine ->
            val mark = ListWrite.MarkWatched(anime.copy(id = listed), 1)
            assertEquals(Outcome.Success(Unit), engine.send(mark))
            val original = MalJson.parseToJsonElement(mal.bodies.last()).jsonObject
            for (bad in listOf("1e-999", "18446744073709551616", "\"0e\"")) {
                val count = MalJson.parseToJsonElement(bad)
                val broken = original.edited(listOf("my_list_status", "num_episodes_watched"), count)
                mal.instead = { if (it.method == "GET") answer(200, broken.toString()) else null }
                assertEquals(bad, Outcome.Failure(DataError.ServerError), engine.send(mark))
            }
            assertTrue(requests.all { it.method == "GET" })
            assertEquals("24", mal.onTheList().getValue(listed.value)["num_episodes_watched"])
        }
    }

    @Test
    fun `an overflowing id cannot masquerade as the requested anime`() {
        runBlocking { client.fetchEntry(listed) }
        val original = MalJson.parseToJsonElement(mal.bodies.last()).jsonObject
        val broken = original.edited(listOf("id"), MalJson.parseToJsonElement("18446744073709551717"))
        mal.instead = { answer(200, broken.toString()) }
        assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.fetchEntry(listed) })
    }

    @Test
    fun `a second data array cannot replace the signed-in user's list`() {
        runBlocking { client.fetch() }
        val body = mal.bodies.last().dropLast(1) + ""","data":[]}"""
        mal.instead = { answer(200, body) }
        assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.fetch() })
    }

    @Test
    fun `a list with an error or partial content cannot establish membership`() {
        runBlocking { client.fetch() }
        val body = mal.bodies.last()
        mal.instead = { answer(200, body.dropLast(1) + ""","error":"unavailable"}""") }
        assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.fetch() })
        mal.instead = { answer(206, body) }
        assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.fetch() })
    }

    @Test
    fun `a portal 404 cannot remove a cached entry missing from a paged sync`() =
        withEngine { engine ->
            assertEquals(Outcome.Success(Unit), engine.sync())
            val before = checkNotNull(engine.observeEntry(listed).first())
            mal.listHides = setOf(listed.value)
            val path = "/v2/anime/${listed.value}"
            mal.instead = { if (it.url.encodedPath == path) answer(404, "<html>portal</html>", "text/html") else null }

            assertEquals(Outcome.Success(Unit), engine.sync())

            assertEquals(before, engine.observeEntry(listed).first())
            val missing = RecordedAnswers.named("title_unknown")
            mal.instead = { if (it.url.encodedPath == path) answer(missing.status, missing.body) else null }
            assertEquals(Outcome.Success(Unit), engine.sync())
            assertNull(engine.observeEntry(listed).first())
        }

    @Test
    fun `only a direct MAL not found answer establishes a missing entry on GET`() =
        checkNotFound("GET", Outcome.Failure(DataError.NotFound)) { client.fetchEntry(listed) }

    @Test
    fun `only a direct MAL not found answer establishes a missing title on PATCH`() =
        checkNotFound("PATCH", Outcome.Failure(DataError.NotFound)) { client.put(anime, values.sent) }

    @Test
    fun `only a direct MAL not found answer confirms a removal on 404`() =
        checkNotFound("DELETE", Outcome.Success(null)) { client.put(anime, null) }

    private fun checkNotFound(
        method: String,
        expected: Outcome<ListEntry?>,
        request: suspend () -> Outcome<ListEntry?>,
    ) {
        val missing = RecordedAnswers.named("title_unknown")
        assertEquals(404, missing.status)
        mal.instead = { answer(missing.status, missing.body) }
        assertEquals(expected, runBlocking { request() })

        val failures =
            listOf(
                answer(404, "<html>portal</html>", "text/html"),
                answer(404, missing.body, "text/html"),
                answer(404, ""),
                answer(404, RecordedAnswers.named("list_private").body),
                answer(404, missing.body.replaceFirst("{", """{"error":"other",""")),
            )
        for (failure in failures) {
            mal.instead = { failure }
            assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { request() })
        }
        assertEquals(List(1 + failures.size) { method }, requests.map { it.method })
        assertTrue(requests.all { it.headers[AUTHORIZATION] == "Bearer $ACCESS" })
    }

    @Test
    fun `a partial empty array cannot confirm a removal`() {
        mal.instead = { answer(206, "[]") }
        assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.put(anime.copy(id = listed), null) })
        assertTrue(listed.value in mal.onTheList())
    }

    @Test
    fun `a repeated watched count cannot lower the progress confirmed by a PATCH`() {
        runBlocking { client.put(anime, values.sent) }
        val body = mal.bodies.last().dropLast(1) + ""","num_episodes_watched":0}"""
        mal.instead = { answer(200, body) }
        assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.put(anime, values.sent) })
        assertEquals(listOf("PATCH", "PATCH"), requests.map { it.method })
    }

    @Test
    fun `a second list status cannot hide an existing entry`() {
        runBlocking { client.fetchEntry(listed) }
        val body = mal.bodies.last().dropLast(1) + ""","my_list_stat\u0075s":null}"""
        mal.instead = { answer(200, body) }
        assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.fetchEntry(listed) })
    }

    @Test
    fun `an error attached to a title does not prove absence from the list`() {
        runBlocking { client.fetchEntry(anime.id) }
        val body = mal.bodies.last().dropLast(1) + ""","error":"unavailable"}"""
        mal.instead = { answer(200, body) }
        assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.fetchEntry(anime.id) })
    }

    @Test
    fun `partial content cannot prove absence from the list`() {
        runBlocking { client.fetchEntry(anime.id) }
        val body = mal.bodies.last()
        mal.instead = { answer(206, body) }
        assertEquals(Outcome.Failure(DataError.ServerError), runBlocking { client.fetchEntry(anime.id) })
    }

    @Test
    fun `an explicitly reported zero still permits marking episode one`() {
        withEngine { engine ->
            val title = anime.copy(id = listed)
            val watching = ListValues(ListStatus.Watching, 0, null, null, null)
            assertEquals(Outcome.Success(Unit), engine.send(ListWrite.Save(title, watching)))
            requests.clear()
            assertEquals(Outcome.Success(Unit), engine.send(ListWrite.MarkWatched(title, 1)))
            assertEquals("1", requests.single { it.method == "PATCH" }.form()["num_watched_episodes"])
        }
    }

    private fun withEngine(check: suspend (ListEngine) -> Unit) =
        runBlocking {
            val session = sessions.open()
            session.signIn(TokenGrant(ACCESS, REFRESH))
            val owner = (session.currentSession() as Session.SignedIn).signIn
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            try {
                val remote = MalRemoteList(network.http, session)
                val store = InMemoryLocalList(owner = owner)
                check(ListEngine(remote, store, session.observeSession(), Clock.systemUTC(), scope) { throw it })
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a redirected DELETE cannot confirm a removal from a GET returning 404`() = redirectedWrite(null, answer(404, PlantedMal.NOT_FOUND))

    @Test
    fun `a redirected PATCH cannot confirm a change from a GET returning valid list values`() {
        val status =
            recordedJson("list_public_1")
                .getValue("data")
                .jsonArray[0]
                .jsonObject
                .getValue("list_status")
        redirectedWrite(values.sent, answer(200, status.toString()))
    }

    @Test
    fun `a redirect target cannot trigger renewal for either write`() {
        for (edit in listOf(values.sent, null)) redirectedWrite(edit, answer(401, PlantedMal.NOT_FOUND))
    }

    private fun redirect(path: String) =
        MockResponse
            .Builder()
            .code(303)
            .setHeader("Location", network.api.url(path))
            .build()

    private fun redirectedWrite(
        edit: SentValues?,
        target: MockResponse,
    ) {
        requests.clear()
        mal.instead = { if (it.method == "GET") target else redirect("/elsewhere") }
        val result = runBlocking { client.put(anime.copy(id = listed), edit) }
        assertTrue(sessions.grants.isEmpty())
        assertEquals(Outcome.Failure(DataError.ServerError), result)
        assertEquals(listOf(if (edit == null) "DELETE" else "PATCH"), requests.map { it.method })
        assertTrue(listed.value in mal.onTheList())
    }

    @Test
    fun `owner-bound edits cannot acquire replacement credentials for PATCH or DELETE`() =
        runBlocking {
            val session = sessions.open()
            val list = MalRemoteList(network.http, session)
            session.signIn(TokenGrant(ACCESS, REFRESH))
            val owner = (session.currentSession() as Session.SignedIn).signIn
            session.signIn(TokenGrant("replacement", REFRESH))
            assertEquals(Outcome.Failure(DataError.ListEnded), list.put(anime, values.sent, owner))
            assertEquals(Outcome.Failure(DataError.ListEnded), list.put(anime.copy(id = listed), null, owner))
            assertTrue(requests.isEmpty())
        }

    @Test
    fun `a write whose token MAL rejects is sent once more after one refresh, with the new token`() {
        sessions.answer = { granted(ACCESS, "refresh-2") }
        val session = sessions.open()
        val stale = MalRemoteList(network.http, session)

        runBlocking { session.signIn(TokenGrant("stale-access-1", REFRESH)) }
        val entry = runBlocking { stale.put(anime, values.sent) }
        assertEquals(Outcome.Success(ListEntry(anime, values, OffsetDateTime.parse(CHANGED_AT).toInstant())), entry)
        assertEquals(1, sessions.grants.size)
        assertEquals(
            listOf("Bearer stale-access-1", "Bearer $ACCESS"),
            requests.filter { it.method == "PATCH" }.map { it.headers[AUTHORIZATION] },
        )

        runBlocking { session.signIn(TokenGrant("stale-access-2", REFRESH)) }
        assertEquals(Outcome.Success(null), runBlocking { stale.put(anime.copy(id = listed), null) })
        assertEquals(2, sessions.grants.size)
        assertEquals(
            listOf("Bearer stale-access-2", "Bearer $ACCESS"),
            requests.filter { it.method == "DELETE" }.map { it.headers[AUTHORIZATION] },
        )
        assertTrue(listed.value !in mal.onTheList())
    }

    // The engine over this client: an unreadable score is read as none, and a "+1" leaves it out, so MAL keeps its own.
    @Test
    fun `a +1 after a score MAL gave unreadably leaves the score out, and the row then shows MAL's`() {
        val page = recordedJson("list_public_1").edited(listOf("data", "0", "list_status", "score"), JsonPrimitive("eight"))
        val read = page.toListPage(Repairs()).entries[0].let { it.copy(anime = it.anime.copy(id = listed)) }
        assertNull(read.values.score)
        val session = sessions.open()
        runBlocking { session.signIn(TokenGrant(ACCESS, REFRESH)) }
        val owner = (runBlocking { session.currentSession() } as Session.SignedIn).signIn
        val remote = MalRemoteList(network.http, session)
        val store = InMemoryLocalList(listOf(read), owner)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val unexpected = CopyOnWriteArrayList<Throwable>()
        try {
            val engine = ListEngine(remote, store, session.observeSession(), Clock.systemUTC(), scope) { unexpected += it }
            runBlocking {
                engine.write(ListWrite.MarkNextWatched(read.anime))
                withTimeout(10.seconds) { while (store.read(listed)?.entry?.unconfirmed != false) delay(10.milliseconds) }
            }
        } finally {
            scope.cancel()
        }

        assertEquals(mapOf("num_watched_episodes" to "${read.values.watchedEpisodes + 1}"), requests.single().form())
        assertEquals("9", mal.onTheList().getValue(listed.value)["score"])
        assertEquals(
            9,
            runBlocking { store.read(listed) }
                ?.entry
                ?.shown
                ?.values
                ?.score,
        )
        assertEquals(emptyList<Throwable>(), unexpected)
    }

    @Test
    fun `the whole list is the signed-in user's, read as the user`() {
        val entries = (runBlocking { client.fetch() } as Outcome.Success).value
        assertEquals(mal.onTheList().keys, entries.map { it.anime.id.value }.toSet())
        assertTrue(requests.all { it.url.encodedPath == "/v2/users/@me/animelist" && it.headers[AUTHORIZATION] == "Bearer $ACCESS" })
    }
}
