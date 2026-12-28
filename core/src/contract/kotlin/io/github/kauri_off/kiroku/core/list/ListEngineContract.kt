package io.github.kauri_off.kiroku.core.list

import io.github.kauri_off.kiroku.core.demo.DemoServer
import io.github.kauri_off.kiroku.core.demo.ListRequest
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.DataException
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.fixtures.FixtureAnime
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.EntryStatus
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.ListField
import io.github.kauri_off.kiroku.core.model.ListStatus
import io.github.kauri_off.kiroku.core.model.ListValues
import io.github.kauri_off.kiroku.core.model.PartialDate
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.changedFrom
import io.github.kauri_off.kiroku.core.repository.ListChange
import io.github.kauri_off.kiroku.core.repository.ListRepository
import io.github.kauri_off.kiroku.core.repository.ListWrite
import io.github.kauri_off.kiroku.core.repository.OwnedEntries
import io.github.kauri_off.kiroku.core.repository.Untouched
import io.github.kauri_off.kiroku.core.repository.WriteFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// What the list engine must do over any store and any client of MAL; a pair of ports passes it by subclassing.
@OptIn(ExperimentalCoroutinesApi::class)
abstract class ListEngineContract {
    // A new, empty store.
    protected abstract fun local(scope: TestScope): LocalList

    // What the engine asks in place of MAL: the scripted server itself, or a client under test in front of it.
    protected open fun remote(server: DemoServer): RemoteList = server

    private val fixtures = Fixtures.reference
    private val today = PartialDate.Day(LocalDate.now(fixtures.clock))
    private val a = Session.SignedIn(SignInId("a"))
    private val b = Session.SignedIn(SignInId("b"))
    private val expired = Session.Expired(a.signIn)

    // When the store's list was downloaded, before the engine's clock.
    private val seededAt = fixtures.now.minusSeconds(3600)

    // [store] is the store under test, [local] the engine's way to it; the session is not known while it is null.
    private inner class Subject(
        val server: DemoServer,
        val store: LocalList,
        scope: CoroutineScope,
        session: Session?,
        private val checks: Int = ListEngine.CHECKS_PER_SYNC,
    ) {
        // Every sync's checks start at the lowest id, so a test knows their order.
        private val fromFirst =
            object : Random() {
                override fun nextBits(bitCount: Int) = 0
            }

        val session = MutableStateFlow(session)

        // The session becomes [next] at this many of its reads from now; 0 leaves it alone.
        @Volatile
        var readsUntilNext = 0

        @Volatile
        var next: Session = b

        private val sessions =
            flow {
                if (readsUntilNext > 0 && --readsUntilNext == 0) this@Subject.session.value = next
                emitAll(this@Subject.session.filterNotNull())
            }
        val mal = FaultyRemote(remote(server)) { this.session.value }
        val local = DatabaseLike(store)
        val clock = FaultyClock(fixtures.clock)
        val unexpected = mutableListOf<Throwable>()
        val list = engine(scope)

        fun engine(
            scope: CoroutineScope,
            random: Random = fromFirst,
        ): ListRepository = ListEngine(mal, local, sessions, clock, scope, checks, random) { unexpected += it }

        suspend fun syncedAt() = list.observeSyncedAt().first()

        fun serverWatched(anime: Anime) = server.entry(anime.id)?.values?.watchedEpisodes

        suspend fun shown(id: AnimeId) = list.observeEntry(id).first()

        suspend fun shownWatched(anime: Anime) = shown(anime.id)?.values?.watchedEpisodes

        fun editOnWebsite(
            anime: Anime,
            watched: Int?,
        ) = server.editOnWebsite(anime, watched?.let { checkNotNull(server.entry(anime.id)).values.copy(watchedEpisodes = it) })
    }

    // A client of MAL that throws while told to, answers with other titles or data, and keeps the session of each write.
    private class FaultyRemote(
        private val inner: RemoteList,
        private val session: () -> Session?,
    ) : RemoteList {
        val expectedOwners = CopyOnWriteArrayList<SignInId?>()
        val putsUnder = CopyOnWriteArrayList<Session?>()
        val readsUnder = CopyOnWriteArrayList<Session?>()
        val fetchesUnder = CopyOnWriteArrayList<Session?>()

        // Runs when MAL has answered a write, before the engine hears the answer.
        @Volatile
        var afterPut: () -> Unit = {}

        var storedAnswer: (ListEntry) -> ListEntry = { it }

        @Volatile
        var throwing: Exception? = null

        @Volatile
        var entryReads = 0

        // The reads of these titles alone fail so.
        @Volatile
        var failingEntries: Map<AnimeId, DataError> = emptyMap()

        @Volatile
        var answering: (Anime) -> Anime = { it }

        // MAL makes this many writes more, and its answer to each is lost as [unreadAs].
        @Volatile
        var unreadAnswers = 0

        @Volatile
        var unreadAs: DataError = DataError.ServerError

        var beforeRefusalCheck: suspend () -> Unit = {}
        var afterEntryRead: suspend (Outcome<ListEntry?>) -> Unit = {}

        override suspend fun refusedFor(): Duration {
            beforeRefusalCheck()
            return inner.refusedFor()
        }

        override suspend fun fetch(expectedOwner: SignInId?): Outcome<List<ListEntry>> {
            fetchesUnder += session()
            fault()
            return inner.fetch(expectedOwner).also { fault() }
        }

        override suspend fun fetchEntry(
            id: AnimeId,
            expectedOwner: SignInId?,
        ): Outcome<ListEntry?> {
            entryReads++
            expectedOwners += expectedOwner
            readsUnder += session()
            fault()
            val answer =
                failingEntries[id]?.let { Outcome.Failure(it) } ?: inner.fetchEntry(id, expectedOwner).answered().also { fault() }
            afterEntryRead(answer)
            return answer
        }

        override suspend fun put(
            anime: Anime,
            values: SentValues?,
            expectedOwner: SignInId?,
        ): Outcome<ListEntry?> {
            expectedOwners += expectedOwner
            putsUnder += session()
            fault()
            val answer = inner.put(anime, values, expectedOwner).also { afterPut() }
            if (unreadAnswers > 0) {
                unreadAnswers--
                return Outcome.Failure(unreadAs)
            }
            val stored = if (answer is Outcome.Success) Outcome.Success(answer.value?.let(storedAnswer)) else answer
            return stored.answered().also { fault() }
        }

        private fun Outcome<ListEntry?>.answered() =
            if (this is Outcome.Success) Outcome.Success(value?.let { it.copy(anime = answering(it.anime)) }) else this

        private fun fault() {
            throwing?.let { throw it }
        }
    }

    // A store as a database is: a query emits after every write, changed or not; it fails as told to and keeps its calls.
    private class DatabaseLike(
        private val inner: LocalList,
    ) : LocalList {
        class Download(
            val titles: List<Anime>,
            val entries: Map<AnimeId, StoredEntry?>,
            val at: Instant?,
        )

        @Volatile
        var throwing = false

        @Volatile
        var failingWrites = false

        @Volatile
        var writesToFail = 0

        @Volatile
        var writeGate: CompletableDeferred<Unit>? = null

        @Volatile
        var subscriptions = 0

        @Volatile
        var subscriptionsToFail = 0

        // Nothing a process does after its death reaches the store.
        @Volatile
        var dead = false

        val calls = CopyOnWriteArrayList<String>()
        val downloads = CopyOnWriteArrayList<Download>()

        val writes: List<String> get() = calls.filter { it in WRITING }

        private val written = MutableStateFlow(0)
        private val closed = MutableStateFlow(0)

        // Every running query ends with a failure.
        fun close() = closed.update { it + 1 }

        override fun observeEntries(): Flow<List<ListEntry>> = query("observeEntries") { inner.observeEntries() }

        override fun observeEntry(id: AnimeId): Flow<ListEntry?> = query("observeEntry") { inner.observeEntry(id) }

        var beforeOwnedQuery: suspend () -> Unit = {}

        override fun observeEntriesOf(ids: Set<AnimeId>): Flow<Map<AnimeId, ListEntry>> =
            query("observeEntriesOf") {
                flow {
                    beforeOwnedQuery()
                    emitAll(inner.observeEntriesOf(ids))
                }
            }

        override suspend fun state(): StoredList = reading("state") { inner.state() }

        override suspend fun read(id: AnimeId): StoredTitle? = reading("read") { inner.read(id) }

        var failReadAllAt = 0

        override suspend fun readAll(): Map<AnimeId, StoredEntry> =
            reading("readAll") {
                if (failReadAllAt > 0 && --failReadAllAt == 0) throw IOException("The list could not be read")
                inner.readAll()
            }

        override suspend fun write(entries: Map<AnimeId, StoredEntry?>) = writing("write") { inner.write(entries) }

        override suspend fun add(
            anime: Anime,
            entry: StoredEntry,
        ) = writing("add") { inner.add(anime, entry) }

        override suspend fun download(
            titles: List<Anime>,
            entries: Map<AnimeId, StoredEntry?>,
            at: Instant?,
        ) = writing("download") {
            downloads += Download(titles, entries, at)
            inner.download(titles, entries, at)
        }

        override suspend fun restore(entries: Map<AnimeId, StoredEntry?>) = writing("restore") { inner.restore(entries) }

        override suspend fun clear(owner: SignInId?) = writing("clear") { inner.clear(owner) }

        private fun <T> query(
            name: String,
            source: () -> Flow<T>,
        ): Flow<T> =
            flow {
                calls += name
                subscriptions++
                fault()
                if (subscriptionsToFail > 0) {
                    subscriptionsToFail--
                    throw IOException("The store cannot be opened")
                }
                val opened = closed.value
                emitAll(
                    combine(source(), written, closed) { value, _, now ->
                        if (now != opened) throw IOException("The store was closed")
                        value
                    },
                )
            }

        private inline fun <T> reading(
            name: String,
            call: () -> T,
        ): T {
            calls += name
            fault()
            return call()
        }

        private suspend inline fun writing(
            name: String,
            call: () -> Unit,
        ) {
            if (dead) return
            calls += name
            writeGate?.await()
            fault()
            if (failingWrites) throw IOException("The disk is full")
            if (writesToFail > 0) {
                writesToFail--
                throw IOException("The write was aborted")
            }
            call()
            written.update { it + 1 }
        }

        private fun fault() {
            if (throwing) throw IOException("The store cannot be opened")
        }

        private companion object {
            val WRITING = setOf("write", "add", "download", "restore", "clear")
        }
    }

    // The engine's clock, which throws while told to, so the engine itself fails where no port is called.
    private class FaultyClock(
        private val inner: Clock,
    ) : Clock() {
        @Volatile
        var throwing = false

        @Volatile
        var ahead: java.time.Duration = java.time.Duration.ZERO

        override fun getZone(): ZoneId = inner.zone

        override fun withZone(zone: ZoneId): Clock = inner.withZone(zone)

        override fun instant(): Instant = check(!throwing) { "The engine failed" }.let { inner.instant() + ahead }
    }

    // A store that takes its time, as a database does.
    // A store whose writes run in the engine's scope, as a database's on the app's scope do, so that the scope's end cuts them.
    private class ScopedLocalList(
        private val inner: LocalList,
        private val scope: CoroutineScope,
    ) : LocalList by inner {
        override suspend fun write(entries: Map<AnimeId, StoredEntry?>) =
            scope
                .async {
                    delay(STORE_TIME)
                    inner.write(entries)
                }.await()
    }

    private class SlowLocalList(
        private val inner: LocalList,
    ) : LocalList by inner {
        override suspend fun read(id: AnimeId): StoredTitle? {
            delay(STORE_TIME)
            return inner.read(id)
        }

        override suspend fun write(entries: Map<AnimeId, StoredEntry?>) {
            delay(STORE_TIME)
            inner.write(entries)
        }
    }

    // MAL and the store start with the fixtures' list, all of it confirmed; the store's is the list of [a].
    private suspend fun TestScope.subject(
        latency: Duration = 1.seconds,
        scope: CoroutineScope = backgroundScope,
        slowStore: Boolean = false,
        scopedStore: Boolean = false,
        serverClock: Clock = fixtures.clock,
        session: Session? = a,
        checks: Int = ListEngine.CHECKS_PER_SYNC,
    ): Subject {
        val local = local(this)
        local.clear(a.signIn)
        local.download(
            fixtures.entries.map { it.anime },
            fixtures.entries.associate { it.anime.id to StoredEntry.settled(it.record) },
            seededAt,
        )
        val store =
            when {
                slowStore -> SlowLocalList(local)
                scopedStore -> ScopedLocalList(local, scope)
                else -> local
            }
        return Subject(DemoServer(fixtures.entries, serverClock, latency), store, scope, session, checks).also { runCurrent() }
    }

    // The process dies: its scope ends, and nothing it does while ending reaches the store.
    private fun TestScope.kill(
        subject: Subject,
        process: CoroutineScope,
    ) {
        subject.local.dead = true
        process.cancel()
        runCurrent()
        subject.local.dead = false
    }

    private fun TestScope.observe(subject: Subject): List<List<ListEntry>> {
        val seen = mutableListOf<List<ListEntry>>()
        backgroundScope.launch { subject.list.observeEntries().collect { seen += it } }
        runCurrent()
        return seen
    }

    private fun failed(
        error: DataError,
        write: ListWrite,
        list: SignInId? = a.signIn,
        untouched: Set<ListValues?>? = null,
    ) = WriteFailure(error, write, list, untouched?.let(::Untouched))

    private fun fixtureValues(anime: Anime) = checkNotNull(fixtures.entryFor(anime.id)).values

    private fun TestScope.failures(subject: Subject): List<WriteFailure> {
        val seen = mutableListOf<WriteFailure>()
        backgroundScope.launch { subject.list.observeWriteFailures().collect { seen += it } }
        runCurrent()
        return seen
    }

    private fun List<List<ListEntry>>.watched(anime: Anime) = last().single { it.anime.id == anime.id }.values.watchedEpisodes

    private fun TestScope.childScope() = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))

    private fun TestScope.settle() {
        advanceTimeBy(1.minutes)
        runCurrent()
    }

    // The title as MAL or a screen has it at another time than the store.
    private fun Anime.renewed() = copy(titles = titles.copy(synonyms = titles.synonyms + "Renewed"))

    private fun ListValues.carrying(vararg fields: ListField) = SentValues(this, fields.toSet())

    @Test
    fun `a +1 reaches an observer of the list at once`() =
        runTest {
            val s = subject()
            val seen = observe(s)
            assertEquals(12, seen.watched(FixtureAnime.exactToWatch))

            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            runCurrent()

            assertEquals(13, seen.watched(FixtureAnime.exactToWatch))
            assertEquals(emptyList<ListRequest>(), s.server.requests)
            settle()
            assertEquals(
                13,
                s.server
                    .entry(FixtureAnime.exactToWatch.id)
                    ?.values
                    ?.watchedEpisodes,
            )
        }

    @Test
    fun `the entries of several titles are read together, only those that exist, and follow a write`() =
        runTest {
            val s = subject()
            val ids = setOf(FixtureAnime.exactToWatch.id, FixtureAnime.exactCaughtUp.id, FixtureAnime.notOnListAiring.id)
            val seen = mutableListOf<Map<AnimeId, ListEntry>>()
            backgroundScope.launch { s.list.observeEntriesOf(ids).collect { seen += it } }
            runCurrent()
            assertEquals(listOf("observeEntriesOf"), s.local.calls.filter { it.startsWith("observe") })
            assertEquals(ids - FixtureAnime.notOnListAiring.id, seen.last().keys)
            assertEquals(s.shown(FixtureAnime.exactToWatch.id), seen.last()[FixtureAnime.exactToWatch.id])

            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            runCurrent()
            assertEquals(13, seen.last()[FixtureAnime.exactToWatch.id]?.values?.watchedEpisodes)
        }

    @Test
    fun `W3 each of several quick writes reports its own change, so Undo of the last takes back only that one`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val changes = List(3) { async(start = CoroutineStart.UNDISPATCHED) { s.list.write(ListWrite.MarkNextWatched(anime)) } }
            val counts =
                changes.map {
                    checkNotNull(it.await()).let { c ->
                        c.before!!.values.watchedEpisodes to
                            c.after!!.values.watchedEpisodes
                    }
                }
            assertEquals(listOf(12 to 13, 13 to 14, 14 to 15), counts)
            s.list.write(checkNotNull(changes.last().await()).undo!!)
            assertEquals(14, s.shownWatched(anime))
            assertNull(s.list.write(ListWrite.Save(anime, checkNotNull(s.list.observeEntry(anime.id).first()).values)))
        }

    @Test
    fun `W3 a rejected completion and a step cancelled behind it cannot undo the rollback`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.editOnWebsite(anime, 23)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            s.server.refusingWrites.value = true
            val completed = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertTrue(completed.completed)
            val undo = checkNotNull(completed.undo)
            val cancelled = checkNotNull(s.list.write(ListWrite.StepWatched(anime, -1))?.undo)
            settle()
            s.server.refusingWrites.value = false
            assertEquals(23, s.shownWatched(anime))
            assertNull(s.list.write(undo))
            assertNull(s.list.write(cancelled))
            assertEquals(Outcome.Success(Unit), s.list.send(undo))
            assertEquals(Outcome.Success(Unit), s.list.send(cancelled))
            settle()
            assertEquals(1, s.server.requests.size)
            assertEquals(23, s.serverWatched(anime))
            assertEquals(23, s.shownWatched(anime))
        }

    @Test
    fun `W3 an unanswered step cannot undo the rollback or a matching step found later`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.oneShortOfTotal
            s.mal.unreadAnswers = 1
            s.server.failingLoads.value = true
            val undo = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime))?.undo)
            settle()
            assertEquals(11, s.shownWatched(anime))
            assertEquals(12, s.serverWatched(anime))
            assertNull(s.list.write(undo))
            s.server.failingLoads.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(12, s.shownWatched(anime))
            assertNull(s.list.write(undo))
            settle()
            assertEquals(1, s.server.requests.size)
        }

    @Test
    fun `W3 a failure under the store discards only the affected edits and leaves an earlier step undoable`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val earlier = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime))?.undo)
            settle()
            s.server.refusingWrites.value = true
            val failed = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime))?.undo)
            val dropped = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime))?.undo)
            s.local.writesToFail = 1
            settle()
            s.server.refusingWrites.value = false
            assertEquals(13, s.shownWatched(anime))
            assertNull(s.list.write(dropped))
            assertNull(s.list.write(failed))
            checkNotNull(s.list.write(earlier))
            settle()
            assertEquals(12, s.serverWatched(anime))
        }

    @Test
    fun `W3 Undo of a completing step keeps a score saved and a step made after it`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.oneShortOfTotal
            val change = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertEquals(true, change.completed)
            val now = checkNotNull(s.list.observeEntry(anime.id).first()).values
            s.list.write(ListWrite.Save(anime, now.copy(score = 10)))
            s.list.write(ListWrite.StepWatched(anime, 1))
            s.list.write(change.undo!!)
            val after = checkNotNull(s.list.observeEntry(anime.id).first()).values
            assertEquals(ListStatus.Watching, after.status)
            assertEquals(10, after.score)
            assertEquals(12, after.watchedEpisodes)
            assertEquals(change.before!!.values.finishDate, after.finishDate)
        }

    @Test
    fun `W7 the last episode completes the entry and Undo restores it in one write`() =
        runTest {
            val s = subject()
            val seen = observe(s)
            val before = checkNotNull(fixtures.entryFor(FixtureAnime.oneShortOfTotal.id))

            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.oneShortOfTotal))
            settle()
            val completed = seen.last().single { it.anime.id == FixtureAnime.oneShortOfTotal.id }.values
            assertEquals(ListStatus.Completed, completed.status)
            assertEquals(12, completed.watchedEpisodes)
            assertEquals(today, completed.finishDate)
            assertEquals(before.values.startDate, completed.startDate)

            s.list.write(ListWrite.Save(before.anime, before.values))
            settle()
            val restored = seen.last().single { it.anime.id == FixtureAnime.oneShortOfTotal.id }.values
            assertEquals(before.values, restored)
            assertEquals(
                listOf(
                    ListRequest(before.anime.id, completed.carrying(ListField.Status, ListField.WatchedEpisodes, ListField.FinishDate)),
                    ListRequest(before.anime.id, before.values.carrying(ListField.Status, ListField.WatchedEpisodes, ListField.FinishDate)),
                ),
                s.server.requests,
            )
            assertEquals(before.values, s.server.entry(before.anime.id)?.values)
        }

    // The owner's rule: what the app sends MAL never carries a status code the app does not know.
    @Test
    fun `a write to an entry whose status the app does not know leaves the status out, MAL keeps it, and a chosen one is sent`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.onHoldAiring
            val website = checkNotNull(s.server.entry(anime.id)).values.copy(status = EntryStatus.Unrecognized("rewatching"))
            s.server.editOnWebsite(anime, website)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(website, s.shown(anime.id)?.values)

            s.list.write(ListWrite.StepWatched(anime, 1))
            settle()
            val stepped = website.copy(watchedEpisodes = website.watchedEpisodes + 1)
            assertEquals(stepped, s.shown(anime.id)?.values)
            assertEquals(stepped, s.server.entry(anime.id)?.values)

            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, stepped.watchedEpisodes + 1)))
            val marked = stepped.copy(watchedEpisodes = stepped.watchedEpisodes + 1)
            assertEquals(marked, s.server.entry(anime.id)?.values)

            val chosen = marked.copy(status = ListStatus.Watching)
            s.list.write(ListWrite.Save(anime, chosen))
            settle()
            assertEquals(chosen, s.server.entry(anime.id)?.values)
            assertEquals(listOf(null, null, ListStatus.Watching), s.server.requests.map { it.values?.status })
            assertEquals(
                listOf(
                    stepped.carrying(ListField.WatchedEpisodes),
                    marked.carrying(ListField.WatchedEpisodes),
                    chosen.carrying(ListField.Status),
                ),
                s.server.requests.map { it.values },
            )
        }

    // The owner's decision: a website edit of a value the app's write did not change stands.
    @Test
    fun `a step and its Undo carry the count alone, and a website edit of another value stands and shows once MAL answers`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val website = checkNotNull(s.server.entry(anime.id)).values.copy(score = 3, finishDate = today)
            s.server.editOnWebsite(anime, website)

            val step = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            settle()
            s.list.write(checkNotNull(step.undo))
            settle()

            assertEquals(
                listOf(website.copy(watchedEpisodes = 13).carrying(ListField.WatchedEpisodes), website.carrying(ListField.WatchedEpisodes)),
                s.server.requests.map { it.values },
            )
            assertEquals(website, s.server.entry(anime.id)?.values)
            assertEquals(website, s.shown(anime.id)?.values)
        }

    @Test
    fun `a save of the values the user changed carries them alone, over a website edit of the rest`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val opened = checkNotNull(s.shown(anime.id)).values
            val website = opened.copy(watchedEpisodes = 15, startDate = null)
            s.server.editOnWebsite(anime, website)
            assertEquals(Outcome.Success(Unit), s.list.sync())

            s.list.write(
                ListWrite.Save(anime, opened.copy(score = 10, status = ListStatus.OnHold), setOf(ListField.Status, ListField.Score)),
            )
            settle()

            val saved = website.copy(score = 10, status = ListStatus.OnHold)
            assertEquals(listOf(saved.carrying(ListField.Status, ListField.Score)), s.server.requests.map { it.values })
            assertEquals(saved, s.server.entry(anime.id)?.values)
            assertEquals(saved, s.shown(anime.id)?.values)
        }

    @Test
    fun `Add after sign-in preserves a Watching entry before the first download`() =
        runTest {
            val s = subject(session = b)
            val anime = FixtureAnime.exactToWatch
            val existing = fixtureValues(anime)
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            assertEquals(OwnedEntries(b.signIn, emptyList()), s.list.observeOwnedEntriesOf(setOf(anime.id)).first())
            assertNull(s.syncedAt())
            assertEquals(ListStatus.Watching, existing.status)
            val change = s.list.write(ListWrite.Save(anime, planned, madeIn = b.signIn, addOnly = true))
            settle()
            assertEquals(existing, s.server.entry(anime.id)?.values)
            assertTrue(s.server.requests.isEmpty())
            assertEquals(existing, s.shown(anime.id)?.values)
            assertNull(change)
            assertNull(s.syncedAt())
            assertEquals(listOf(b.signIn), s.mal.expectedOwners)
        }

    @Test
    fun `Add after a failed first download retries the entry check without overwriting progress`() =
        runTest {
            val s = subject(session = b)
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            s.server.failingLoads.value = true
            assertEquals(Outcome.Failure(DataError.ServerError), s.list.sync())
            assertNull(s.list.write(ListWrite.Save(anime, planned, madeIn = b.signIn, addOnly = true)))
            settle()
            assertNull(s.shown(anime.id))
            assertEquals(DataError.ServerError, failures.single().error)
            s.server.failingLoads.value = false
            assertNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(fixtureValues(anime), s.shown(anime.id)?.values)
            assertTrue(s.server.requests.isEmpty())
            assertEquals(listOf(b.signIn, b.signIn), s.mal.expectedOwners)
        }

    @Test
    fun `a failed Add lookup write leaves the Watching entry to the first sync and Retry leaves it alone`() =
        runTest {
            val s = subject(session = b)
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val sync = async { s.list.sync() }
            advanceTimeBy(500.milliseconds)
            s.local.writesToFail = 1
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            assertNull(s.list.write(ListWrite.Save(anime, planned, madeIn = b.signIn, addOnly = true)))
            assertEquals(Outcome.Success(Unit), sync.await())
            assertEquals(DataError.StorageError, failures.single().error)
            assertEquals(fixtures.now, s.syncedAt())
            val retried = s.list.write(failures.single().retry)
            settle()
            assertTrue(s.server.requests.isEmpty())
            assertNull(retried)
            assertEquals(fixtureValues(anime), s.shown(anime.id)?.values)
            assertEquals(fixtureValues(anime), s.server.entry(anime.id)?.values)
        }

    @Test
    fun `a lookup that the store cannot keep leaves the held Add failure for the shell`() =
        runTest {
            val s = subject(session = b)
            val anime = FixtureAnime.exactToWatch
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            s.mal.failingEntries = mapOf(anime.id to DataError.NoConnection)
            assertNull(s.list.write(ListWrite.Save(anime, planned, madeIn = b.signIn, addOnly = true)))
            s.mal.failingEntries = emptyMap()
            s.local.writesToFail = 1
            assertEquals(Outcome.Failure(DataError.StorageError), s.list.entryForEdit(anime.id, b.signIn))
            assertNull(s.shown(anime.id))
            assertEquals(DataError.NoConnection, failures(s).single().error)
        }

    @Test
    fun `W4 Add checks one absent title and the first sync cannot remove it`() =
        runTest {
            val s = subject(session = b)
            val anime = FixtureAnime.notOnListAiring
            s.server.retitle(anime)
            s.server.writeLatency = { Duration.ZERO }
            val sync = async { s.list.sync() }
            advanceTimeBy(500.milliseconds)
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            val add = ListWrite.Save(anime, planned, madeIn = b.signIn, addOnly = true)
            val change = s.list.write(add)
            assertEquals(planned, change?.after?.values)
            runCurrent()
            assertEquals(planned, s.server.entry(anime.id)?.values)
            assertEquals(Outcome.Success(Unit), sync.await())
            assertEquals(planned, s.shown(anime.id)?.values)
            assertEquals(1, s.server.listDownloads)
            assertEquals(1, s.mal.entryReads)
            assertEquals(listOf(b.signIn, b.signIn), s.mal.expectedOwners)
        }

    @Test
    fun `Add admission survives caller cancellation during its lookup and the caller hears cancellation`() =
        runTest {
            val s = subject(session = b)
            val anime = FixtureAnime.notOnListAiring
            s.server.retitle(anime)
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            var returned = false
            val caller =
                launch {
                    s.list.write(ListWrite.Save(anime, planned, madeIn = b.signIn, addOnly = true))
                    returned = true
                }
            runCurrent()
            assertEquals(1, s.mal.entryReads)
            caller.cancel()
            settle()
            assertEquals(planned, s.server.entry(anime.id)?.values)
            assertEquals(planned, s.shown(anime.id)?.values)
            assertEquals(listOf(b.signIn, b.signIn), s.mal.expectedOwners)
            assertFalse(returned)
            assertTrue(s.unexpected.isEmpty())
        }

    @Test
    fun `closing the page cancels entryForEdit without a report or a write`() =
        runTest {
            val s = subject(session = b)
            val anime = FixtureAnime.exactToWatch
            var returned = false
            val page =
                launch {
                    s.list.entryForEdit(anime.id, b.signIn)
                    returned = true
                }
            runCurrent()
            assertEquals(1, s.mal.entryReads)
            page.cancel()
            settle()
            assertTrue(s.unexpected.isEmpty())
            assertFalse(returned)
            assertTrue(s.server.requests.isEmpty())
            assertNull(s.shown(anime.id))
        }

    @Test
    fun `Add cannot carry the entry check or the new title into a replacement list`() =
        runTest {
            for (anime in listOf(FixtureAnime.exactToWatch, FixtureAnime.notOnListAiring)) {
                val s = subject(session = b)
                s.server.retitle(anime)
                val planned = ListValues(ListStatus.Planned, 0, null, null, null)
                val add = async { s.list.write(ListWrite.Save(anime, planned, madeIn = b.signIn, addOnly = true)) }
                runCurrent()
                assertEquals(listOf(b.signIn), s.mal.expectedOwners)
                s.session.value = a
                settle()
                assertNull(add.await())
                assertTrue(s.server.requests.isEmpty())
                assertEquals(OwnedEntries(a.signIn, emptyList()), s.list.observeOwnedEntries().first())
            }
        }

    @Test
    fun `a downloaded list needs no additional read to Add an absent title`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.notOnListAiring
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            assertEquals(Outcome.Success(null), s.list.entryForEdit(anime.id, a.signIn))
            val add = ListWrite.Save(anime, planned, madeIn = a.signIn, addOnly = true)
            val change = s.list.write(add)
            assertEquals(planned, change?.after?.values)
            settle()
            assertEquals(0, s.mal.entryReads)
            assertEquals(0, s.server.listDownloads)
            assertEquals(planned, s.server.entry(anime.id)?.values)
        }

    @Test
    fun `a delayed Add check cannot undo a removal made after the first sync`() =
        runTest {
            val s = subject(session = b)
            val anime = FixtureAnime.exactToWatch
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            val add = async { s.list.write(ListWrite.Save(anime, planned, madeIn = b.signIn, addOnly = true)) }
            runCurrent()
            s.server.latency = Duration.ZERO
            assertEquals(Outcome.Success(Unit), s.list.sync())
            s.list.write(ListWrite.Remove(anime, b.signIn))
            runCurrent()
            assertNull(s.shown(anime.id))
            assertNull(add.await())
            settle()
            assertNull(s.server.entry(anime.id))
            assertEquals(listOf(ListRequest(anime.id, null)), s.server.requests)
        }

    @Test
    fun `a quick Add after removal keeps both writes in order`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            s.list.write(ListWrite.Remove(anime, a.signIn))
            runCurrent()
            assertNull(s.shown(anime.id))
            val added = s.list.write(ListWrite.Save(anime, planned, madeIn = a.signIn, addOnly = true))
            assertEquals(planned, added?.after?.values)
            settle()
            assertEquals(2, s.server.requests.size)
            assertNull(s.server.requests[0].values)
            assertEquals(planned, s.server.entry(anime.id)?.values)
            assertEquals(planned, s.shown(anime.id)?.values)
        }

    @Test
    fun `Add cannot replace an existing entry even on Retry after a failed local read`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val add = ListWrite.Save(anime, ListValues(ListStatus.Planned, 0, null, null, null), madeIn = a.signIn, addOnly = true)
            val failures = failures(s)
            s.local.throwing = true
            assertNull(s.list.write(add))
            s.local.throwing = false
            runCurrent()
            val failure = failures.single()
            assertEquals(DataError.StorageError, failure.error)
            assertNull(s.list.write(failure.retry))
            assertNull(s.list.write(add))
            assertTrue(failure.settledBy(fixtureValues(anime)))
            settle()
            assertEquals(fixtureValues(anime), s.shown(anime.id)?.values)
            assertTrue(s.server.requests.isEmpty())
        }

    @Test
    fun `Add leaves an entry confirmed by a request already in flight alone`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.notOnListAiring
            val existing = fixtureValues(FixtureAnime.exactToWatch)
            s.server.retitle(anime)
            val first = async { s.list.send(ListWrite.Save(anime, existing)) }
            runCurrent()
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            s.list.write(ListWrite.Save(anime, planned, madeIn = a.signIn, addOnly = true))
            assertEquals(Outcome.Success(Unit), first.await())
            settle()
            assertEquals(1, s.server.requests.size)
            assertEquals(existing, s.server.entry(anime.id)?.values)
            assertEquals(existing, s.shown(anime.id)?.values)
        }

    @Test
    fun `a failed Add can only retry while the entry is absent`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.notOnListAiring
            s.server.retitle(anime)
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            val add = ListWrite.Save(anime, planned, madeIn = a.signIn, addOnly = true)
            val failures = failures(s)
            s.server.offline.value = true
            s.list.write(add)
            settle()
            assertNull(s.shown(anime.id))
            val failure = failures.single()
            s.server.offline.value = false
            val retried = s.list.write(failure.retry)
            assertEquals(planned, retried?.after?.values)
            settle()
            val website = planned.copy(score = 8)
            s.server.editOnWebsite(anime, website)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertNull(failure.left(website))
            assertNull(s.list.write(failure.retry))
            settle()
            assertEquals(website, s.server.entry(anime.id)?.values)
            assertEquals(website, s.shown(anime.id)?.values)
        }

    @Test
    fun `W2 a removal left hidden after rollback and recovery fail can be retried or removed from Search`() =
        runTest {
            for (retry in listOf(true, false)) {
                val s = subject()
                val anime = FixtureAnime.exactToWatch
                val before = fixtureValues(anime)
                val failures = failures(s)
                val remove = ListWrite.Remove(anime, a.signIn)
                s.server.refusingWrites.value = true
                s.list.write(remove)
                s.local.writesToFail = 2
                s.server.failingLoads.value = true
                settle()
                assertNull(s.shown(anime.id))
                assertEquals(before, s.server.entry(anime.id)?.values)
                assertEquals(DataError.StorageError, failures.single().error)
                s.server.refusingWrites.value = false
                s.server.failingLoads.value = false
                if (!retry) {
                    val opened = s.list.entryForEdit(anime.id, a.signIn) as Outcome.Success
                    assertEquals(before, opened.value?.values)
                }
                val change = s.list.write(if (retry) failures.single().retry else remove)
                assertEquals(before, change?.before?.values)
                assertNull(change?.after)
                settle()
                assertEquals(2, s.server.requests.size)
                assertNull(s.server.entry(anime.id))
                assertNull(s.local.read(anime.id)?.entry)
            }
        }

    @Test
    fun `W2 Add after a hidden removal checks whether MAL removed the entry or kept newer progress`() =
        runTest {
            for (changed in listOf(false, true)) {
                val s = subject()
                val anime = FixtureAnime.exactToWatch
                val failures = failures(s)
                checkNotNull(s.list.write(ListWrite.Remove(anime)))
                s.local.writesToFail = 2
                s.server.failingLoads.value = true
                settle()
                assertNull(s.shown(anime.id))
                assertNull(s.server.entry(anime.id))
                assertEquals(DataError.StorageError, failures.single().error)
                s.server.failingLoads.value = false
                val website = fixtureValues(anime).copy(watchedEpisodes = 15)
                if (changed) s.server.editOnWebsite(anime, website)
                val planned = ListValues(ListStatus.Planned, 0, null, null, null)
                val add = s.list.write(ListWrite.Save(anime, planned, addOnly = true))
                assertEquals(!changed, add != null)
                settle()
                val expected = if (changed) website else planned
                assertEquals(expected, s.server.entry(anime.id)?.values)
                assertEquals(expected, s.shown(anime.id)?.values)
                assertNull(s.list.write(failures.single().retry))
                assertEquals(if (changed) 1 else 2, s.server.requests.size)
            }
        }

    @Test
    fun `W2 removing an Add left showing after recovery failed checks for changed membership`() = runTest { removeAfterLostAdd() }

    @Test
    fun `W2 a failed membership check can retry removing only the unanswered Add`() = runTest { removeAfterLostAdd(failCheck = true) }

    @Test
    fun `W2 a membership check contradicting recovery protects an Add left showing`() = runTest { removeAfterLostAdd(overlap = true) }

    private suspend fun TestScope.removeAfterLostAdd(
        failCheck: Boolean = false,
        overlap: Boolean = false,
    ) {
        for (changed in listOf(false, true)) {
            val s = subject()
            val anime = FixtureAnime.notOnListAiring
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            s.server.retitle(anime)
            checkNotNull(s.list.write(ListWrite.Save(anime, planned, addOnly = true)))
            s.local.writesToFail = 2
            s.server.failingLoads.value = true
            settle()
            assertEquals(planned, s.shown(anime.id)?.values)
            assertEquals(planned, s.server.entry(anime.id)?.values)
            val failures = failures(s)
            val remove = ListWrite.Remove(anime)
            if (failCheck) {
                assertNull(s.list.write(remove))
                settle()
                assertEquals(1, s.server.requests.size)
                assertEquals(DataError.ServerError, failures.last().error)
            }
            s.server.failingLoads.value = false
            val website = fixtureValues(FixtureAnime.exactToWatch)
            val recovery = if (overlap) async { s.list.sync() } else null
            if (overlap) advanceTimeBy(1250.milliseconds)
            if (changed) s.server.editOnWebsite(anime, website)
            val change = s.list.write(if (failCheck) failures.last().retry else remove)
            if (recovery != null) assertEquals(Outcome.Success(Unit), recovery.await())
            settle()
            assertEquals(!changed, change != null)
            val expected = if (changed) website else null
            assertEquals(expected, s.server.entry(anime.id)?.values)
            assertEquals(expected, s.shown(anime.id)?.values)
            assertEquals(if (changed) 1 else 2, s.server.requests.size)
        }
    }

    @Test
    fun `W2 a removal Retry held through a quick remove and identical Add cannot delete the new entry`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.notOnListAiring
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            val add = ListWrite.Save(anime, planned, addOnly = true)
            val remove = ListWrite.Remove(anime)
            val failures = failures(s)
            s.list.write(add)
            settle()
            s.server.failingLoads.value = true
            s.server.refusingWrites.value = true
            checkNotNull(s.list.write(remove))
            s.local.throwing = true
            settle()
            val retry = failures.single().retry
            assertEquals(DataError.StorageError, retry.failure.error)
            s.local.throwing = false
            s.server.failingLoads.value = false
            s.server.refusingWrites.value = false
            assertNull(s.shown(anime.id))
            val opened = s.list.entryForEdit(anime.id, a.signIn) as Outcome.Success
            assertEquals(planned, opened.value?.values)
            checkNotNull(s.list.write(remove))
            assertNull(s.list.write(remove))
            checkNotNull(s.list.write(add))
            assertNull(s.list.write(retry))
            settle()
            assertEquals(planned, s.server.entry(anime.id)?.values)
            val requests = s.server.requests.size
            assertNull(s.list.write(retry))
            assertEquals(Outcome.Success(Unit), s.list.send(retry))
            settle()
            assertEquals(requests, s.server.requests.size)
            assertEquals(planned, s.server.entry(anime.id)?.values)
            assertEquals(planned, s.shown(anime.id)?.values)
        }

    @Test
    fun `W2 an explicit removal waiting for rollback retires the held failure before its own answer`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val remove = ListWrite.Remove(anime)
            s.server.refusingWrites.value = true
            checkNotNull(s.list.write(remove))
            val gate = CompletableDeferred<Unit>()
            s.local.writeGate = gate
            advanceTimeBy(1500.milliseconds)
            assertEquals(1, s.server.requests.size)
            val next = async { s.list.write(remove) }
            runCurrent()
            assertFalse(next.isCompleted)
            s.server.refusingWrites.value = false
            gate.complete(Unit)
            assertEquals(fixtureValues(anime), next.await()?.before?.values)
            val heard = failures(s)
            assertEquals(1, s.server.requests.size)
            settle()
            assertTrue(heard.isEmpty())
            assertEquals(2, s.server.requests.size)
            assertNull(s.server.entry(anime.id))
        }

    @Test
    fun `W2 a download that removes the entry settles its Retry even after identical values return`() =
        runTest {
            observedRemoval { s, anime ->
                assertEquals(Outcome.Success(Unit), s.list.sync())
                assertNull(s.shown(anime.id))
            }
        }

    @Test
    fun `W2 downloaded progress protects the entry when the first store read fails`() = runTest { failedDownloadRead(1) }

    @Test
    fun `W2 downloaded progress protects the entry when the final store read fails`() = runTest { failedDownloadRead(2) }

    private suspend fun TestScope.failedDownloadRead(read: Int) {
        val s = subject()
        val anime = FixtureAnime.exactToWatch
        val other = FixtureAnime.oneShortOfTotal
        val failures = failures(s)
        s.server.refusingWrites.value = true
        s.list.write(ListWrite.Remove(anime))
        s.list.write(ListWrite.Remove(other))
        settle()
        s.server.refusingWrites.value = false
        s.editOnWebsite(anime, 13)
        s.local.failReadAllAt = read
        assertEquals(Outcome.Failure(DataError.StorageError), s.list.sync())
        assertEquals(12, s.shownWatched(anime))
        assertEquals(13, s.serverWatched(anime))
        s.list.write(failures.first().retry)
        checkNotNull(s.list.write(failures.last().retry))
        settle()
        assertEquals(13, s.serverWatched(anime))
        assertNull(s.server.entry(other.id))
        assertEquals(1, s.server.requests.count { it.id == anime.id })
    }

    @Test
    fun `W2 one unavailable baseline cannot hide a download's evidence for a second removal`() =
        runTest {
            val s = subject()
            val first = FixtureAnime.exactToWatch
            val second = FixtureAnime.oneShortOfTotal
            val failures = failures(s)
            s.local.throwing = true
            assertNull(s.list.write(ListWrite.Remove(first)))
            assertNull(s.list.write(ListWrite.Remove(second)))
            runCurrent()
            s.editOnWebsite(first, 13)
            s.editOnWebsite(second, 10)
            assertEquals(Outcome.Failure(DataError.StorageError), s.list.sync())
            s.local.throwing = false
            for (failure in failures) assertNull(s.list.write(failure.retry))
            settle()
            assertEquals(2, failures.size)
            assertTrue(s.server.requests.isEmpty())
        }

    @Test
    fun `W4 a download started before a failed removal cannot retire its Retry`() =
        runTest {
            for (local in listOf(false, true)) {
                val s = subject()
                val anime = FixtureAnime.exactToWatch
                val failures = failures(s)
                s.editOnWebsite(anime, 13)
                val sync = async { s.list.sync() }
                advanceTimeBy(1500.milliseconds)
                assertEquals(1, s.server.listDownloads)
                s.editOnWebsite(anime, 12)
                s.server.writeLatency = { Duration.ZERO }
                s.server.refusingWrites.value = true
                s.local.failingWrites = local
                assertEquals(!local, s.list.write(ListWrite.Remove(anime)) != null)
                runCurrent()
                s.local.failingWrites = false
                assertEquals(Outcome.Success(Unit), sync.await())
                s.server.refusingWrites.value = false
                checkNotNull(s.list.write(failures.single().retry))
                settle()
                assertNull(s.server.entry(anime.id))
            }
        }

    @Test
    fun `W2 a removal seen before a failed download write invalidates the old Retry`() =
        runTest {
            observedRemoval { s, _ ->
                s.local.failingWrites = true
                assertEquals(Outcome.Failure(DataError.StorageError), s.list.sync())
                s.local.failingWrites = false
                assertEquals(1, s.mal.entryReads)
            }
        }

    @Test
    fun `W2 a removal seen by Mark watched invalidates the old Retry even when nothing is sent`() =
        runTest {
            observedRemoval { s, anime ->
                assertEquals(Outcome.Failure(DataError.NotFound), s.list.send(ListWrite.MarkWatched(anime, 13)))
            }
        }

    private suspend fun TestScope.observedRemoval(observe: suspend (Subject, Anime) -> Unit) {
        val s = subject()
        val anime = FixtureAnime.exactToWatch
        val before = fixtureValues(anime)
        val failures = failures(s)
        s.server.refusingWrites.value = true
        s.list.write(ListWrite.Remove(anime))
        settle()
        s.server.refusingWrites.value = false
        val retry = failures.single().retry
        s.server.editOnWebsite(anime, null)
        observe(s, anime)
        s.server.editOnWebsite(anime, before)
        assertEquals(Outcome.Success(Unit), s.list.sync())
        assertEquals(before, s.shown(anime.id)?.values)
        assertNull(s.list.write(retry))
        settle()
        assertEquals(1, s.server.requests.size)
        assertEquals(before, s.server.entry(anime.id)?.values)
    }

    @Test
    fun `W2 a removal queued after an unanswered step remains retryable when the sync confirms that step`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val failures = failures(s)
            s.mal.unreadAnswers = 1
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.Remove(anime))
            settle()
            assertEquals(13, s.shownWatched(anime))
            val retry = failures.single().retry
            assertTrue(retry.failure.write is ListWrite.Remove)
            checkNotNull(s.list.write(retry))
            settle()
            assertNull(s.server.entry(anime.id))
            assertNull(s.shown(anime.id))
        }

    @Test
    fun `W2 a notification lookup protects progress from a removal that failed while it was reading`() =
        runTest { removalDuringLookup(watched = 13) }

    @Test
    fun `W2 a notification lookup protects progress even when the store cannot read the removal baseline`() =
        runTest { removalDuringLookup(watched = 13, unreadable = true) }

    @Test
    fun `W2 a notification lookup leaves a concurrent removal retryable when the entry is unchanged`() =
        runTest { removalDuringLookup(watched = 12) }

    private suspend fun TestScope.removalDuringLookup(
        watched: Int,
        unreadable: Boolean = false,
    ) {
        val s = subject()
        val anime = FixtureAnime.exactToWatch
        val mark = async { s.list.send(ListWrite.MarkWatched(anime, watched)) }
        runCurrent()
        assertEquals(1, s.mal.entryReads)
        val retry = localRemovalFailure(s, anime)
        s.editOnWebsite(anime, watched)
        s.local.throwing = unreadable
        assertEquals(if (unreadable) Outcome.Failure(DataError.StorageError) else Outcome.Success(Unit), mark.await())
        s.local.throwing = false
        assertEquals(if (unreadable) 12 else watched, s.shownWatched(anime))
        assertEquals(watched == 12, s.list.write(retry) != null)
        settle()
        assertEquals(if (watched == 12) null else watched, s.serverWatched(anime))
        assertEquals(if (watched == 12) 1 else 0, s.server.requests.size)
    }

    @Test
    fun `W2 a queued removal Retry cannot delete progress confirmed by the preceding notification`() =
        runTest { removalBehindNotification() }

    @Test
    fun `W2 a queued removal Retry cannot delete progress the store failed to keep`() =
        runTest { removalBehindNotification(failedWrites = 1) }

    @Test
    fun `W2 failing to restore a cancelled removal cannot offer another Retry`() = runTest { removalBehindNotification(failedWrites = 3) }

    @Test
    fun `W2 a queued removal Retry still applies after a refused notification`() = runTest { removalBehindNotification(refused = true) }

    @Test
    fun `W1 an explicit removal still applies after a notification changes the count`() =
        runTest { removalBehindNotification(explicit = true) }

    private suspend fun TestScope.removalBehindNotification(
        failedWrites: Int = 0,
        refused: Boolean = false,
        explicit: Boolean = false,
    ) {
        val s = subject()
        val anime = FixtureAnime.exactToWatch
        val failures = failures(s)
        val remove = ListWrite.Remove(anime)
        s.server.refusingWrites.value = true
        checkNotNull(s.list.write(remove))
        settle()
        s.server.refusingWrites.value = refused
        val mark = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
        s.server.writing.first { it == 1 }
        val change = checkNotNull(s.list.write(if (explicit) remove else failures.single().retry))
        assertEquals(12, change.before?.values?.watchedEpisodes)
        assertNull(s.shown(anime.id))
        assertFalse(mark.isCompleted)
        s.server.failingLoads.value = failedWrites > 0
        s.mal.afterPut = {
            s.server.refusingWrites.value = false
            s.local.writesToFail = failedWrites
        }
        val expected =
            when {
                refused -> Outcome.Failure(DataError.Refused)
                failedWrites > 0 -> Outcome.Failure(DataError.StorageError)
                else -> Outcome.Success(Unit)
            }
        assertEquals(expected, mark.await())
        settle()
        val removed = refused || explicit
        assertEquals(if (removed) null else 13, s.serverWatched(anime))
        assertEquals(if (removed) 3 else 2, s.server.requests.size)
        assertEquals(1, failures.size)
        if (failedWrites > 0) {
            s.server.failingLoads.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
        }
        assertEquals(s.serverWatched(anime), s.shownWatched(anime))
        val stored = s.local.read(anime.id)?.entry
        assertFalse(stored?.unconfirmed == true)
    }

    @Test
    fun `W2 a queued removal Retry stays cancelled when a later send restores the count`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val retry = localRemovalFailure(s, anime)
            val mark = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
            val restore = async { s.list.send(ListWrite.SetWatched(anime, 12)) }
            runCurrent()
            assertEquals(1, s.mal.entryReads)
            s.editOnWebsite(anime, 13)
            val change = checkNotNull(s.list.write(retry))
            assertNull(s.shown(anime.id))
            assertEquals(Outcome.Success(Unit), mark.await())
            assertEquals(Outcome.Success(Unit), restore.await())
            settle()
            assertEquals(listOf(12), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(12, s.shownWatched(anime))
            assertFalse(change.matchesAfter(null))
        }

    @Test
    fun `W2 a recovery download protects progress from a removal Retry already waiting to send`() = runTest { retryAfterLostMark() }

    @Test
    fun `W2 a recovery download retires a queued removal even when the previous count returns`() =
        runTest { retryAfterLostMark(restore = true) }

    @Test
    fun `W2 a queued removal must not guess the outcome of an unanswered notification`() =
        runTest { retryAfterLostMark(unavailable = true) }

    @Test
    fun `W2 a failed entry check cannot undo a recovery download that invalidated a queued removal`() =
        runTest { retryAfterLostMark(failedCheck = true) }

    private suspend fun TestScope.retryAfterLostMark(
        failedCheck: Boolean = false,
        restore: Boolean = false,
        unavailable: Boolean = false,
    ) {
        val s = subject()
        val anime = FixtureAnime.exactToWatch
        val other = FixtureAnime.oneShortOfTotal
        val retry = localRemovalFailure(s, anime)
        s.mal.unreadAnswers = 1
        s.server.writeLatency = { if (it.id == other.id) 10.seconds else 1.seconds }
        val mark = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
        s.server.writing.first { it == 1 }
        checkNotNull(s.list.write(ListWrite.MarkNextWatched(other)))
        checkNotNull(s.list.write(retry))
        assertNull(s.shown(anime.id))
        s.server.failingLoads.value = unavailable
        assertEquals(Outcome.Failure(DataError.ServerError), mark.await())
        advanceTimeBy(3.seconds)
        assertEquals(13, s.serverWatched(anime))
        if (!unavailable) assertEquals(1, s.server.listDownloads)
        if (failedCheck) {
            val stored = s.local.read(anime.id)?.entry
            assertEquals(13, stored?.confirmed?.values?.watchedEpisodes)
            assertEquals(13, s.shownWatched(anime))
            s.mal.failingEntries = mapOf(anime.id to DataError.NoConnection)
        }
        if (restore) s.editOnWebsite(anime, 12)
        settle()
        assertTrue(s.server.requests.none { it.values == null })
        assertEquals(if (restore) 12 else 13, s.serverWatched(anime))
        if (!unavailable) assertEquals(s.serverWatched(anime), s.shownWatched(anime))
        if (failedCheck) {
            assertEquals(2, s.mal.entryReads)
            assertEquals(fixtures.now, s.local.state().syncedAt)
            assertFalse(checkNotNull(s.local.read(anime.id)?.entry).unconfirmed)
        }
    }

    @Test
    fun `W3 a queued Undo of a typed completion keeps the episode the notification already marked`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.oneShortOfTotal
            val mark = async { s.list.send(ListWrite.MarkWatched(anime, 12)) }
            s.server.writing.first { it == 1 }
            val completed = fixtureValues(anime).copy(watchedEpisodes = 12, status = ListStatus.Completed, finishDate = today)
            val fields = setOf(ListField.Status, ListField.WatchedEpisodes, ListField.FinishDate)
            val change = checkNotNull(s.list.write(ListWrite.Save(anime, completed, fields)))
            checkNotNull(s.list.write(checkNotNull(change.undo)))
            assertEquals(11, s.shownWatched(anime))
            assertEquals(Outcome.Success(Unit), mark.await())
            settle()
            assertEquals(listOf(12), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(completed, s.server.entry(anime.id)?.values)
            assertEquals(completed, s.shown(anime.id)?.values)
        }

    @Test
    fun `W1 a failed download cannot change a waiting step or its Undo`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val other = FixtureAnime.oneShortOfTotal
            s.editOnWebsite(anime, 11)
            s.server.writeLatency = { if (it.id == other.id) 10.seconds else 1.seconds }
            checkNotNull(s.list.write(ListWrite.MarkNextWatched(other)))
            s.server.writing.first { it == 1 }
            val change = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            val gate = CompletableDeferred<Unit>()
            s.local.writeGate = gate
            s.local.writesToFail = 1
            val sync = async { s.list.sync() }
            advanceTimeBy(3.seconds)
            assertFalse(sync.isCompleted)
            val staged = change.applications.first()
            gate.complete(Unit)
            assertEquals(Outcome.Failure(DataError.StorageError), sync.await())
            assertEquals(13, staged.after?.watchedEpisodes)
            assertEquals(13, s.shownWatched(anime))
            val projected = change.applications.first()
            settle()
            val requests = s.server.requests.filter { it.id == anime.id }
            assertEquals(listOf(13), requests.map { it.values?.watchedEpisodes })
            assertEquals(13, s.serverWatched(anime))
            assertEquals(13, projected.after?.watchedEpisodes)
            checkNotNull(s.list.write(checkNotNull(change.undo)))
            settle()
            assertEquals(12, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
        }

    @Test
    fun `W3 a typed count after a lost mark undoes to the verified count`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.mal.unreadAnswers = 1
            val mark = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
            s.server.writing.first { it == 1 }
            val typed = checkNotNull(s.list.write(ListWrite.SetWatched(anime, 15)))
            checkNotNull(s.list.write(checkNotNull(typed.undo)))
            assertEquals(Outcome.Failure(DataError.ServerError), mark.await())
            settle()
            assertEquals(listOf(13, 15, 13), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(13, s.serverWatched(anime))
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `W1 a step dispatched immediately after a lost mark verifies what MAL accepted`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.mal.unreadAnswers = 1
            val mark = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
            s.server.writing.first { it == 1 }
            val step = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertEquals(Outcome.Failure(DataError.ServerError), mark.await())
            settle()
            assertEquals(listOf(13, 14), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(14, s.serverWatched(anime))
            checkNotNull(s.list.write(checkNotNull(step.undo)))
            settle()
            assertEquals(13, s.serverWatched(anime))
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `W2 a later entry check vetoes removal even when recovery committed the original count`() =
        runTest {
            val s = lateEntryCheck(removing = true)
            settle()
            assertTrue(s.server.requests.none { it.values == null })
            assertEquals(15, s.serverWatched(FixtureAnime.exactToWatch))
            assertEquals(15, s.shownWatched(FixtureAnime.exactToWatch))
        }

    @Test
    fun `W2 contradictory evidence cancels removal even if a fresh read finds the original count again`() =
        runTest {
            val s = lateEntryCheck(removing = true)
            val anime = FixtureAnime.exactToWatch
            s.mal.afterEntryRead = { s.editOnWebsite(anime, 12) }
            settle()
            assertTrue(s.server.requests.none { it.values == null })
            assertEquals(12, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
        }

    @Test
    fun `W2 agreeing entry and recovery checks allow removal without more reads`() =
        runTest {
            val s = lateEntryCheck(removing = true, changed = false)
            settle()
            assertEquals(2, s.mal.entryReads)
            assertNull(s.serverWatched(FixtureAnime.exactToWatch))
        }

    @Test
    fun `W1 a step follows the newer count when recovery captured the older one`() =
        runTest {
            val s = lateEntryCheck(removing = false)
            settle()
            assertEquals(16, s.serverWatched(FixtureAnime.exactToWatch))
            assertEquals(16, s.shownWatched(FixtureAnime.exactToWatch))
            assertEquals(3, s.mal.entryReads)
        }

    @Test
    fun `W2 a step cannot guess between conflicting reads when fresh confirmation fails`() =
        runTest {
            val s = lateEntryCheck(removing = false)
            val failures = failures(s)
            s.mal.afterEntryRead = { s.mal.failingEntries = mapOf(FixtureAnime.exactToWatch.id to DataError.NoConnection) }
            settle()
            assertEquals(15, s.serverWatched(FixtureAnime.exactToWatch))
            assertEquals(DataError.NoConnection, failures.single().error)
            assertEquals(3, s.mal.entryReads)
        }

    private suspend fun TestScope.lateEntryCheck(
        removing: Boolean,
        changed: Boolean = true,
    ): Subject {
        val s = subject()
        val anime = FixtureAnime.exactToWatch
        val other = FixtureAnime.oneShortOfTotal
        val edit = if (removing) localRemovalFailure(s, anime) else ListWrite.MarkNextWatched(anime)
        s.server.failingWrites.value = true
        s.server.writeLatency = { if (it.id == other.id) 1500.milliseconds else 1.seconds }
        val mark = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
        s.server.writing.first { it == 1 }
        checkNotNull(s.list.write(ListWrite.MarkNextWatched(other)))
        checkNotNull(s.list.write(edit))
        assertEquals(Outcome.Failure(DataError.ServerError), mark.await())
        s.server.failingWrites.value = false
        advanceTimeBy(1250.milliseconds)
        assertEquals(1, s.server.listDownloads)
        if (changed) s.editOnWebsite(anime, 15)
        advanceTimeBy(1.seconds)
        assertEquals(2, s.mal.entryReads)
        val stored = s.local.read(anime.id)?.entry
        assertEquals(12, stored?.confirmed?.values?.watchedEpisodes)
        assertEquals(1, s.local.downloads.size)
        return s
    }

    @Test
    fun `W4 a delayed verification cannot overwrite newer progress committed by recovery`() = runTest { verificationDuringRecovery() }

    @Test
    fun `W4 a delayed verification failure cannot discard the step over recovered progress`() =
        runTest { verificationDuringRecovery(failCheck = true) }

    @Test
    fun `W1 another optimistic step alone cannot supersede verification of a lost mark`() =
        runTest { verificationDuringRecovery(anotherStep = true) }

    @Test
    fun `W4 a cancelled removal's delayed verification cannot rebase a new step over stale progress`() =
        runTest { verificationDuringRecovery(removing = true) }

    @Test
    fun `W4 a cancelled removal's delayed verification error cannot discard a new step`() =
        runTest { verificationDuringRecovery(removing = true, failCheck = true) }

    @Test
    fun `W4 a step respects progress received while recovery checks another missing title`() =
        runTest { verificationDuringRecovery(missing = true) }

    @Test
    fun `W4 a step respects another recovery during the conflict check`() = runTest { verificationDuringRecovery(recoverAgain = true) }

    private suspend fun TestScope.verificationDuringRecovery(
        missing: Boolean = false,
        recoverAgain: Boolean = false,
        failCheck: Boolean = false,
        anotherStep: Boolean = false,
        removing: Boolean = false,
    ) {
        val s = subject()
        val anime = FixtureAnime.exactToWatch
        val failures = failures(s)
        val removal = if (removing) localRemovalFailure(s, anime, failures) else null
        val checked = CompletableDeferred<Outcome<ListEntry?>>()
        val release = CompletableDeferred<Unit>()
        s.mal.unreadAnswers = 1
        val mark = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
        s.server.writing.first { it == 1 }
        s.mal.afterEntryRead = {
            checked.complete(it)
            release.await()
        }
        if (failCheck) s.mal.failingEntries = mapOf(anime.id to DataError.NoConnection)
        s.mal.beforeRefusalCheck = {
            checked.await()
            if (missing) s.editOnWebsite(FixtureAnime.oneShortOfTotal, null)
            if (anotherStep) s.server.failingLoads.value = true else s.editOnWebsite(anime, 15)
        }
        val change = checkNotNull(s.list.write(removal ?: ListWrite.MarkNextWatched(anime)))
        assertEquals(Outcome.Failure(DataError.ServerError), mark.await())
        val result = checked.await()
        if (failCheck) {
            assertEquals(Outcome.Failure(DataError.NoConnection), result)
        } else {
            val entry = (result as Outcome.Success).value
            assertEquals(13, entry?.values?.watchedEpisodes)
        }
        if (anotherStep) checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
        advanceTimeBy(if (missing) 2250.milliseconds else 3.seconds)
        val stored = checkNotNull(s.local.read(anime.id)?.entry)
        assertEquals(if (anotherStep || missing) 12 else 15, stored.confirmed?.values?.watchedEpisodes)
        if (removing) {
            assertFalse(change.matchesAfter(null))
            assertEquals(15, s.shownWatched(anime))
            checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
        }
        val shown =
            when {
                anotherStep -> 14
                missing -> 13
                else -> 16
            }
        assertEquals(shown, s.shownWatched(anime))
        val fresh = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        if (recoverAgain) {
            s.mal.afterEntryRead = {
                fresh.complete(Unit)
                resume.await()
            }
        }
        release.complete(Unit)
        if (recoverAgain) {
            fresh.await()
            s.editOnWebsite(anime, 17)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            resume.complete(Unit)
        }
        settle()
        if (recoverAgain) assertEquals(4, s.mal.entryReads)
        val expected = if (anotherStep) listOf(13, 14, 15) else listOf(13, if (recoverAgain) 18 else 16)
        assertEquals(expected, s.server.requests.map { it.values?.watchedEpisodes })
        assertEquals(expected.last(), s.serverWatched(anime))
        assertEquals(expected.last(), s.shownWatched(anime))
        assertEquals(if (removing) 1 else 0, failures.size)
    }

    @Test
    fun `W2 no step is sent against uncertain progress if neither check nor recovery succeeds`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.mal.unreadAnswers = 1
            val mark = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
            s.server.writing.first { it == 1 }
            val step = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            s.server.failingLoads.value = true
            assertEquals(Outcome.Failure(DataError.ServerError), mark.await())
            settle()
            assertEquals(listOf(13), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(12, s.shownWatched(anime))
            assertNull(s.list.write(checkNotNull(step.undo)))
            assertEquals(DataError.ServerError, failures.single().error)
            assertNull(s.syncedAt())
            s.server.failingLoads.value = false
            s.editOnWebsite(anime, 15)
            checkNotNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(15, s.serverWatched(anime))
            assertEquals(15, s.shownWatched(anime))
            assertEquals(1, s.server.requests.size)
        }

    @Test
    fun `W9 a step at the largest count rebases and undoes only what MAL kept even after Retry`() =
        runTest {
            for (refused in listOf(false, true)) {
                val s = subject()
                val failures = failures(s)
                val anime = FixtureAnime.unknownTotal
                val max = Int.MAX_VALUE
                s.editOnWebsite(anime, max - 2)
                assertEquals(Outcome.Success(Unit), s.list.sync())
                val mark = async { s.list.send(ListWrite.MarkWatched(anime, max - 1)) }
                s.server.writing.first { it == 1 }
                val step = checkNotNull(s.list.write(ListWrite.StepWatched(anime, 2)))
                assertEquals(Outcome.Success(Unit), mark.await())
                s.server.refusingWrites.value = refused
                settle()
                val applied =
                    if (refused) {
                        assertEquals(max - 1, s.shownWatched(anime))
                        assertNull(s.list.write(checkNotNull(step.undo)))
                        s.server.refusingWrites.value = false
                        checkNotNull(s.list.write(failures.single().retry)).also { settle() }
                    } else {
                        step
                    }
                assertEquals(max, s.serverWatched(anime))
                assertEquals(max, s.shownWatched(anime))
                checkNotNull(s.list.write(checkNotNull(applied.undo)))
                settle()
                assertEquals(max - 1, s.serverWatched(anime))
                assertEquals(max - 1, s.shownWatched(anime))
                val expected = if (refused) listOf(max - 1, max, max, max - 1) else listOf(max - 1, max, max - 1)
                assertEquals(expected, s.server.requests.map { it.values?.watchedEpisodes })
            }
        }

    @Test
    fun `W1 a waiting step follows the recovered notification and Undo keeps its episode`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val other = FixtureAnime.oneShortOfTotal
            s.mal.unreadAnswers = 1
            s.server.writeLatency = { if (it.id == other.id) 10.seconds else 1.seconds }
            val mark = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
            s.server.writing.first { it == 1 }
            checkNotNull(s.list.write(ListWrite.MarkNextWatched(other)))
            val change = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertEquals(Outcome.Failure(DataError.ServerError), mark.await())
            advanceTimeBy(3.seconds)
            assertEquals(1, s.server.listDownloads)
            assertEquals(13, s.serverWatched(anime))
            val projected = s.shownWatched(anime)
            settle()
            assertEquals(14, s.serverWatched(anime))
            assertEquals(14, projected)
            checkNotNull(s.list.write(checkNotNull(change.undo)))
            settle()
            assertEquals(13, s.shownWatched(anime))
            assertEquals(13, s.serverWatched(anime))
        }

    @Test
    fun `W4 a download cannot apply a dispatched step again before its answer arrives`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.server.writeLatency = { 10.seconds }
            checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            s.server.writing.first { it == 1 }
            checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            s.editOnWebsite(anime, 13)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(14, s.shownWatched(anime))
            val stored = s.local.read(anime.id)?.entry
            assertEquals(12, stored?.confirmed?.values?.watchedEpisodes)
            settle()
            assertEquals(listOf(13, 14), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(14, s.shownWatched(anime))
        }

    @Test
    fun `W1 a draft saved while a removal Retry is waiting cannot reset unnamed progress or dates`() =
        runTest { draftAfterRemoval(steps = false) }

    @Test
    fun `W1 steps after a partial Save follow the notification that invalidated a waiting removal`() =
        runTest { draftAfterRemoval(steps = true) }

    private suspend fun TestScope.draftAfterRemoval(steps: Boolean) {
        val s = subject()
        val anime = FixtureAnime.exactToWatch
        val retry = localRemovalFailure(s, anime)
        val mark = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
        s.server.writing.first { it == 1 }
        checkNotNull(s.list.write(retry))
        val draft = ListValues(ListStatus.Watching, 0, 9, null, null)
        checkNotNull(s.list.write(ListWrite.Save(anime, draft, setOf(ListField.Status, ListField.Score))))
        if (steps) {
            checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            checkNotNull(s.list.write(ListWrite.StepWatched(anime, 1)))
            assertEquals(2, s.shownWatched(anime))
        }
        assertEquals(Outcome.Success(Unit), mark.await())
        val marked = fixtureValues(anime).copy(watchedEpisodes = 13)
        val saved = marked.copy(score = 9)
        val expected = if (steps) saved.copy(watchedEpisodes = 15) else saved
        assertEquals(expected, s.shown(anime.id)?.values)
        settle()
        val writes = mutableListOf(marked.carrying(ListField.WatchedEpisodes), saved.carrying(ListField.Score))
        if (steps) {
            writes += saved.copy(watchedEpisodes = 14).carrying(ListField.WatchedEpisodes)
            writes += expected.carrying(ListField.WatchedEpisodes)
        }
        assertEquals(writes, s.server.requests.map { it.values })
        assertEquals(expected, s.server.entry(anime.id)?.values)
        assertEquals(expected, s.shown(anime.id)?.values)
    }

    private fun Subject.capCounts(anime: Anime) {
        mal.storedAnswer = { entry ->
            editOnWebsite(anime, entry.values.watchedEpisodes.coerceAtMost(checkNotNull(anime.malEpisodes)))
            checkNotNull(server.entry(anime.id))
        }
    }

    @Test
    fun `W3 Undo during verification of a lost mark restores the count before a capped completion`() = runTest { undoAroundLostMark(25) }

    @Test
    fun `W3 Undo restores the previous mark at and above the total before its reply is lost`() =
        runTest {
            undoAroundLostMark(24, beforeReply = true)
            undoAroundLostMark(25, beforeReply = true)
        }

    @Test
    fun `W3 Undo during verification of a lost mark at the exact total restores the verified count`() = runTest { undoAroundLostMark(24) }

    @Test
    fun `W3 Undo during verification of a lost mark leaves an independent count equal to the cap`() =
        runTest { undoAroundLostMark(25, independentCount = true) }

    private suspend fun TestScope.undoAroundLostMark(
        watched: Int,
        beforeReply: Boolean = false,
        independentCount: Boolean = false,
    ) {
        val s = subject()
        val anime = FixtureAnime.exactToWatch
        s.capCounts(anime)
        s.editOnWebsite(anime, 22)
        assertEquals(Outcome.Success(Unit), s.list.sync())
        s.mal.unreadAnswers = 1
        val mark = async { s.list.send(ListWrite.MarkWatched(anime, 23)) }
        s.server.writing.first { it == 1 }
        if (!beforeReply) assertEquals(Outcome.Failure(DataError.ServerError), mark.await())
        val completed = fixtureValues(anime).copy(watchedEpisodes = watched, status = ListStatus.Completed, finishDate = today)
        val fields = setOf(ListField.Status, ListField.WatchedEpisodes, ListField.FinishDate)
        val change = checkNotNull(s.list.write(ListWrite.Save(anime, completed, fields)))
        runCurrent()
        if (beforeReply) {
            assertFalse(mark.isCompleted)
        } else {
            assertEquals(2, s.mal.entryReads)
            assertEquals(2, s.mal.fetchesUnder.size)
            val stored = s.local.read(anime.id)?.entry
            assertEquals(22, stored?.confirmed?.values?.watchedEpisodes)
            assertEquals(23, s.serverWatched(anime))
        }
        if (independentCount) checkNotNull(s.list.write(ListWrite.SetWatched(anime, 24)))
        checkNotNull(s.list.write(checkNotNull(change.undo)))
        assertEquals(Outcome.Failure(DataError.ServerError), mark.await())
        settle()
        val expected = fixtureValues(anime).copy(watchedEpisodes = if (independentCount) 24 else 23)
        assertEquals(listOf(23, watched, if (independentCount) null else 23), s.server.requests.map { it.values?.watchedEpisodes })
        assertEquals(expected, s.server.entry(anime.id)?.values)
        assertEquals(expected, s.shown(anime.id)?.values)
    }

    @Test
    fun `W3 Undo restores progress once verification finds a capped completion unchanged`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.capCounts(anime)
            s.editOnWebsite(anime, 23)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            val change = checkNotNull(s.list.write(ListWrite.SetWatched(anime, 25)))
            settle()
            assertEquals(24, s.shownWatched(anime))
            s.server.failingWrites.value = true
            s.server.failingLoads.value = true
            checkNotNull(s.list.write(ListWrite.SetWatched(anime, 22)))
            settle()
            assertEquals(24, s.serverWatched(anime))
            s.server.failingWrites.value = false
            s.server.failingLoads.value = false
            checkNotNull(s.list.write(checkNotNull(change.undo)))
            settle()
            assertEquals(1, s.mal.entryReads)
            assertEquals(listOf(25, 22, 23), s.server.requests.map { it.values?.watchedEpisodes })
            val expected = fixtureValues(anime).copy(watchedEpisodes = 23)
            assertEquals(expected, s.server.entry(anime.id)?.values)
            assertEquals(expected, s.shown(anime.id)?.values)
        }

    @Test
    fun `W3 Undo of a capped completion leaves progress from a later write whose reply was lost`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.capCounts(anime)
            val change = checkNotNull(s.list.write(ListWrite.SetWatched(anime, 25)))
            settle()
            assertEquals(24, s.shownWatched(anime))
            s.mal.unreadAnswers = 1
            assertEquals(Outcome.Failure(DataError.ServerError), s.list.send(ListWrite.SetWatched(anime, 21)))
            val undo = checkNotNull(s.list.write(checkNotNull(change.undo)))
            assertEquals(24, undo.after?.values?.watchedEpisodes)
            settle()
            val expected = fixtureValues(anime).copy(watchedEpisodes = 21)
            assertEquals(listOf(25, 21, null), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(expected, s.server.entry(anime.id)?.values)
            assertEquals(expected, s.shown(anime.id)?.values)
        }

    @Test
    fun `W3 a score queued behind a capped completion keeps its Undo and is not reverted by it`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.oneShortOfTotal
            s.capCounts(anime)
            val change = checkNotNull(s.list.write(ListWrite.SetWatched(anime, 20)))
            val scored = checkNotNull(change.after).values.copy(score = 9)
            checkNotNull(s.list.write(ListWrite.Save(anime, scored, setOf(ListField.Score))))
            settle()
            assertEquals(scored.copy(watchedEpisodes = 12), s.shown(anime.id)?.values)
            checkNotNull(s.list.write(checkNotNull(change.undo)))
            settle()
            val expected = fixtureValues(anime).copy(score = 9)
            assertEquals(expected, s.server.entry(anime.id)?.values)
            assertEquals(expected, s.shown(anime.id)?.values)
        }

    @Test
    fun `W1 a waiting decrement steps down from the count MAL capped`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.oneShortOfTotal
            s.capCounts(anime)
            checkNotNull(s.list.write(ListWrite.SetWatched(anime, 20)))
            checkNotNull(s.list.write(ListWrite.StepWatched(anime, -1)))
            settle()
            assertEquals(listOf(20, 11), s.server.requests.map { it.values?.watchedEpisodes })
            val expected = fixtureValues(anime).copy(status = ListStatus.Completed, finishDate = today)
            assertEquals(expected, s.server.entry(anime.id)?.values)
            assertEquals(expected, s.shown(anime.id)?.values)
        }

    @Test
    fun `W7 and W3 a step that completes only after a notification can undo its own status and date`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.editOnWebsite(anime, 22)
            val mark = async { s.list.send(ListWrite.MarkWatched(anime, 23)) }
            s.server.writing.first { it == 1 }
            val change = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertEquals(Outcome.Success(Unit), mark.await())
            settle()
            val before = fixtureValues(anime).copy(watchedEpisodes = 23)
            val completed = before.copy(watchedEpisodes = 24, status = ListStatus.Completed, finishDate = today)
            assertEquals(completed, s.shown(anime.id)?.values)
            assertTrue(change.matchesAfter(completed))
            checkNotNull(s.list.write(checkNotNull(change.undo)))
            settle()
            assertEquals(before, s.server.entry(anime.id)?.values)
            assertEquals(before, s.shown(anime.id)?.values)
            assertEquals(listOf(23, 24, 23), s.server.requests.map { it.values?.watchedEpisodes })
        }

    @Test
    fun `W3 a queued Undo of a step MAL did not apply keeps the notification's episode`() = runTest { undoUnappliedStep(queued = true) }

    @Test
    fun `W3 a confirmed no-op step cannot undo the notification's episode later`() = runTest { undoUnappliedStep(queued = false) }

    private suspend fun TestScope.undoUnappliedStep(queued: Boolean) {
        val s = subject()
        val anime = FixtureAnime.oneShortOfTotal
        s.capCounts(anime)
        val mark = async { s.list.send(ListWrite.MarkWatched(anime, 12)) }
        s.server.writing.first { it == 1 }
        val change = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
        val undo = checkNotNull(change.undo)
        assertTrue(change.completed)
        if (queued) checkNotNull(s.list.write(undo))
        assertEquals(Outcome.Success(Unit), mark.await())
        val expected = fixtureValues(anime).copy(watchedEpisodes = 12, status = ListStatus.Completed, finishDate = today)
        assertEquals(expected.copy(watchedEpisodes = if (queued) 12 else 13), s.shown(anime.id)?.values)
        settle()
        if (!queued) assertNull(s.list.write(undo))
        assertEquals(Outcome.Success(Unit), s.list.send(undo))
        settle()
        assertEquals(listOf(12, 13), s.server.requests.map { it.values?.watchedEpisodes })
        assertEquals(false, undo.actionPending?.value)
        assertEquals(expected, s.server.entry(anime.id)?.values)
        assertEquals(expected, s.shown(anime.id)?.values)
    }

    @Test
    fun `W3 a capped step undoes only the count and completion MAL applied`() =
        runTest {
            for (watched in listOf(11, 12)) {
                val s = subject()
                val anime = FixtureAnime.oneShortOfTotal
                s.capCounts(anime)
                val before = fixtureValues(anime).copy(watchedEpisodes = watched)
                s.server.editOnWebsite(anime, before)
                assertEquals(Outcome.Success(Unit), s.list.sync())
                val step = checkNotNull(s.list.write(ListWrite.StepWatched(anime, 2)))
                settle()
                val completed = before.copy(status = ListStatus.Completed, watchedEpisodes = 12, finishDate = today)
                assertEquals(completed, s.shown(anime.id)?.values)
                assertTrue(step.matchesAfter(completed))
                checkNotNull(s.list.write(checkNotNull(step.undo)))
                settle()
                assertEquals(before, s.server.entry(anime.id)?.values)
                assertEquals(before, s.shown(anime.id)?.values)
                val counts = s.server.requests.map { it.values?.watchedEpisodes }
                assertEquals(listOf(watched + 2, watched.takeIf { it < 12 }), counts)
            }
        }

    @Test
    fun `W2 a failed step retries the rebased count and fields shown before failure`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.editOnWebsite(anime, 21)
            val mark = async { s.list.send(ListWrite.MarkWatched(anime, 22)) }
            s.server.writing.first { it == 1 }
            val change = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            checkNotNull(s.list.write(ListWrite.StepWatched(anime, 1)))
            assertEquals(Outcome.Success(Unit), mark.await())
            s.server.refusingWrites.value = true
            val expected = fixtureValues(anime).copy(watchedEpisodes = 24, status = ListStatus.Completed, finishDate = today)
            assertEquals(expected, s.shown(anime.id)?.values)
            settle()
            assertEquals(22, s.shownWatched(anime))
            assertNull(s.list.write(checkNotNull(change.undo)))
            s.server.refusingWrites.value = false
            checkNotNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(listOf(22, 23, 24), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(expected, s.server.entry(anime.id)?.values)
            assertEquals(expected, s.shown(anime.id)?.values)
        }

    @Test
    fun `W1 skipping a removal Retry preserves the score queued after an Add and the notification's progress`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val retry = localRemovalFailure(s, anime)
            val mark = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
            s.server.writing.first { it == 1 }
            checkNotNull(s.list.write(retry))
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            checkNotNull(s.list.write(ListWrite.Save(anime, planned, addOnly = true)))
            checkNotNull(s.list.write(ListWrite.Save(anime, planned.copy(score = 9), setOf(ListField.Score))))
            assertEquals(9, s.shown(anime.id)?.values?.score)
            assertEquals(Outcome.Success(Unit), mark.await())
            settle()
            val expected = fixtureValues(anime).copy(watchedEpisodes = 13, score = 9)
            assertEquals(expected, s.server.entry(anime.id)?.values)
            assertEquals(expected, s.shown(anime.id)?.values)
            assertEquals(listOf(setOf(ListField.WatchedEpisodes), setOf(ListField.Score)), s.server.requests.map { it.values?.fields })
        }

    @Test
    fun `W2 a removal refused by storage expires when a notification sees changed progress`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val retry = localRemovalFailure(s, anime)
            s.editOnWebsite(anime, 13)
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 13)))
            assertEquals(13, s.shownWatched(anime))
            assertNull(s.list.write(retry))
            settle()
            assertEquals(13, s.serverWatched(anime))
            assertTrue(s.server.requests.isEmpty())
        }

    @Test
    fun `W2 a removal refused by storage cannot directly delete newer progress`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val retry = localRemovalFailure(s, anime)
            s.editOnWebsite(anime, 13)
            assertEquals(Outcome.Success(Unit), s.list.send(retry))
            assertEquals(13, s.serverWatched(anime))
            assertTrue(s.server.requests.isEmpty())
        }

    @Test
    fun `W2 a removal refused by storage before the entry was read checks its old membership`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val failures = failures(s)
            s.local.throwing = true
            assertNull(s.list.write(ListWrite.Remove(anime)))
            runCurrent()
            s.local.throwing = false
            s.editOnWebsite(anime, 13)
            assertEquals(Outcome.Success(Unit), s.list.send(failures.single().retry))
            assertEquals(13, s.serverWatched(anime))
            assertTrue(s.server.requests.isEmpty())
        }

    @Test
    fun `W2 a removal with a failed baseline read cannot delete the newly observed progress`() =
        runTest {
            for (direct in listOf(false, true)) {
                val s = subject()
                val anime = FixtureAnime.exactToWatch
                val retry = observeWithUnreadableStore(s, anime, 13)
                if (direct) assertEquals(Outcome.Success(Unit), s.list.send(retry)) else assertNull(s.list.write(retry))
                settle()
                assertEquals(13, s.serverWatched(anime))
                assertTrue(s.server.requests.isEmpty())
            }
        }

    @Test
    fun `W2 a removal with a failed baseline read cannot revive when the website restores the count`() =
        runTest {
            for (direct in listOf(true, false)) {
                val s = subject()
                val anime = FixtureAnime.exactToWatch
                val retry = observeWithUnreadableStore(s, anime, 13)
                s.editOnWebsite(anime, 12)
                if (direct) assertEquals(Outcome.Success(Unit), s.list.send(retry)) else assertNull(s.list.write(retry))
                settle()
                assertEquals(12, s.serverWatched(anime))
                assertTrue(s.server.requests.isEmpty())
            }
        }

    @Test
    fun `W2 a removal with a failed baseline read stays available when both counts match`() =
        runTest {
            for (direct in listOf(false, true)) {
                val s = subject()
                val anime = FixtureAnime.exactToWatch
                val retry = observeWithUnreadableStore(s, anime, 12)
                if (direct) assertEquals(Outcome.Success(Unit), s.list.send(retry)) else checkNotNull(s.list.write(retry))
                settle()
                assertNull(s.server.entry(anime.id))
                assertEquals(1, s.server.requests.size)
            }
        }

    private suspend fun TestScope.observeWithUnreadableStore(
        s: Subject,
        anime: Anime,
        count: Int,
    ): ListWrite.Retry {
        val retry = localRemovalFailure(s, anime)
        s.editOnWebsite(anime, count)
        s.local.throwing = true
        assertEquals(Outcome.Failure(DataError.StorageError), s.list.send(ListWrite.MarkWatched(anime, count)))
        s.local.throwing = false
        return retry
    }

    @Test
    fun `W2 a removal refused by storage remains available for an unchanged entry`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val retry = localRemovalFailure(s, anime)
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 12)))
            checkNotNull(s.list.write(retry))
            settle()
            assertNull(s.server.entry(anime.id))
            assertEquals(1, s.server.requests.size)
        }

    private suspend fun TestScope.localRemovalFailure(
        s: Subject,
        anime: Anime,
        failures: List<WriteFailure> = failures(s),
    ): ListWrite.Retry {
        s.local.failingWrites = true
        assertNull(s.list.write(ListWrite.Remove(anime)))
        runCurrent()
        s.local.failingWrites = false
        assertEquals(DataError.StorageError, failures.single().error)
        assertEquals(12, s.shownWatched(anime))
        return failures.single().retry
    }

    @Test
    fun `W2 a recovered removal Retry expires when the website restores the previous count`() =
        runTest { recoveredRemovalChanged(stepAccepted = true) }

    @Test
    fun `W2 a recovered removal Retry expires when the website later makes the refused step`() =
        runTest { recoveredRemovalChanged(stepAccepted = false) }

    @Test
    fun `W2 a recovered removal Retry cannot delete the other count seen by a direct send`() =
        runTest { recoveredRemovalChanged(stepAccepted = true, direct = true) }

    private suspend fun TestScope.recoveredRemovalChanged(
        stepAccepted: Boolean,
        direct: Boolean = false,
    ) {
        val s = subject()
        val anime = FixtureAnime.exactToWatch
        val failures = failures(s)
        s.mal.unreadAnswers = 1
        s.server.refusingWrites.value = !stepAccepted
        s.list.write(ListWrite.MarkNextWatched(anime))
        s.list.write(ListWrite.Remove(anime))
        settle()
        s.server.refusingWrites.value = false
        assertEquals(if (stepAccepted) 13 else 12, s.shownWatched(anime))
        val retry = failures.single().retry
        assertTrue(retry.failure.left(s.shown(anime.id)?.values) is ListWrite.Remove)
        val changed = if (stepAccepted) 12 else 13
        s.editOnWebsite(anime, changed)
        if (direct) {
            assertEquals(Outcome.Success(Unit), s.list.send(retry))
        } else {
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertNull(s.list.write(retry))
        }
        settle()
        assertEquals(changed, s.serverWatched(anime))
        assertEquals(1, s.server.requests.size)
    }

    @Test
    fun `W2 retrying a failed removal can fail again and survives unrelated writes and rewatch changes`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val failures = failures(s)
            s.server.refusingWrites.value = true
            s.list.write(ListWrite.Remove(anime))
            settle()
            val first = failures.single().retry
            s.local.failingWrites = true
            assertNull(s.list.write(first))
            runCurrent()
            s.local.failingWrites = false
            assertEquals(DataError.StorageError, failures[1].error)
            checkNotNull(s.list.write(failures[1].retry))
            settle()
            s.server.refusingWrites.value = false
            assertEquals(DataError.Refused, failures[2].error)
            assertNull(s.list.write(first))
            assertNull(s.list.write(failures[1].retry))
            val rewatched = fixtureValues(anime).copy(timesRewatched = 3)
            s.server.editOnWebsite(anime, rewatched)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            val before = checkNotNull(s.shown(anime.id)).values
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.oneShortOfTotal))
            assertNull(s.list.write(ListWrite.Save(anime, before)))
            val retried = checkNotNull(s.list.write(failures[2].retry))
            assertEquals(before, retried.before?.values)
            settle()
            assertNull(s.server.entry(anime.id))
            assertNull(s.shown(anime.id))
        }

    @Test
    fun `W2 a removal behind an unanswered Add can retry once the download restores membership`() =
        runTest {
            val s = subject()
            val retry = unansweredAddThenRemove(s)
            val anime = retry.anime
            assertEquals(ListStatus.Planned, s.shown(anime.id)?.status)
            checkNotNull(s.list.write(retry))
            settle()
            assertNull(s.server.entry(anime.id))
            assertEquals(2, s.server.requests.size)
        }

    @Test
    fun `W2 a removal retried before recovery checks the uncertain Add and protects changed progress`() =
        runTest {
            for (changed in listOf(false, true)) {
                val s = subject()
                s.server.failingLoads.value = true
                val retry = unansweredAddThenRemove(s)
                val anime = retry.anime
                assertNull(s.shown(anime.id))
                assertEquals(0, s.serverWatched(anime))
                s.server.failingLoads.value = false
                if (changed) s.editOnWebsite(anime, 1)
                val removed = s.list.write(retry)
                settle()
                assertEquals(!changed, removed != null)
                assertEquals(if (changed) 1 else null, s.serverWatched(anime))
                assertEquals(if (changed) 1 else 2, s.server.requests.size)
            }
        }

    @Test
    fun `W2 a removal Retry and the editor can both confirm the same unanswered Add`() = runTest { retryAlongsideEditor(changed = false) }

    @Test
    fun `W2 a removal Retry cannot use the editor's earlier confirmation once the unanswered Add has changed`() =
        runTest { retryAlongsideEditor(changed = true) }

    private suspend fun TestScope.retryAlongsideEditor(changed: Boolean) {
        val s = subject()
        s.server.failingLoads.value = true
        val retry = unansweredAddThenRemove(s)
        val anime = retry.anime
        s.server.failingLoads.value = false
        val editor = async { s.list.entryForEdit(anime.id, a.signIn) }
        runCurrent()
        s.server.latency = 2.seconds
        val removal = async { s.list.write(retry) }
        runCurrent()
        assertEquals(2, s.mal.entryReads)
        val planned = checkNotNull((editor.await() as Outcome.Success).value)
        assertEquals(ListStatus.Planned, planned.status)
        assertFalse(removal.isCompleted)
        assertEquals(planned.values, s.shown(anime.id)?.values)
        if (changed) {
            s.editOnWebsite(anime, 1)
            assertNull(removal.await())
        } else {
            assertEquals(planned.values, removal.await()?.before?.values)
            assertNull(s.shown(anime.id))
        }
        settle()
        assertEquals(if (changed) 1 else null, s.serverWatched(anime))
        assertEquals(if (changed) 1 else 2, s.server.requests.size)
    }

    @Test
    fun `W2 verified absence ends a removal behind an unanswered Add before an identical entry returns`() =
        runTest {
            val s = subject()
            val retry = unansweredAddThenRemove(s, accepted = false)
            assertNull(s.shown(retry.anime.id))
            assertEquals(1, s.mal.entryReads)
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            s.server.editOnWebsite(retry.anime, planned)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertNull(s.list.write(retry))
            settle()
            assertEquals(planned, s.server.entry(retry.anime.id)?.values)
        }

    private suspend fun TestScope.unansweredAddThenRemove(
        s: Subject,
        accepted: Boolean = true,
    ): ListWrite.Retry {
        val anime = FixtureAnime.notOnListAiring
        val failures = failures(s)
        s.server.retitle(anime)
        s.server.refusingWrites.value = !accepted
        s.mal.unreadAnswers = 1
        checkNotNull(s.list.write(ListWrite.Save(anime, ListValues(ListStatus.Planned, 0, null, null, null), addOnly = true)))
        checkNotNull(s.list.write(ListWrite.Remove(anime)))
        settle()
        s.server.refusingWrites.value = false
        assertTrue(failures.single().write is ListWrite.Remove)
        assertEquals(1, s.server.requests.size)
        return failures.single().retry
    }

    @Test
    fun `removing an absent title after an uncertain Add leaves no pending removal`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.notOnListAiring
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            s.server.retitle(anime)
            s.server.offline.value = true
            s.list.write(ListWrite.Save(anime, planned, madeIn = a.signIn, addOnly = true))
            settle()
            assertNull(s.shown(anime.id))
            val requests = s.server.requests.size
            s.server.offline.value = false
            assertNull(s.list.write(ListWrite.Remove(anime, a.signIn)))
            settle()
            assertEquals(requests, s.server.requests.size)
            assertNull(s.local.read(anime.id)?.entry)
            s.server.editOnWebsite(anime, planned)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(planned, s.shown(anime.id)?.values)
        }

    private suspend fun TestScope.addWithoutRollback(s: Subject): WriteFailure {
        val failures = failures(s)
        val anime = FixtureAnime.notOnListAiring
        val planned = ListValues(ListStatus.Planned, 0, null, null, null)
        s.server.retitle(anime)
        s.server.refusingWrites.value = true
        s.list.write(ListWrite.Save(anime, planned, madeIn = a.signIn, addOnly = true))
        s.local.writesToFail = 2
        s.server.failingLoads.value = true
        settle()
        assertEquals(1, s.mal.fetchesUnder.size)
        assertEquals(DataError.StorageError, failures.single().error)
        assertNull(s.syncedAt())
        assertNull(s.server.entry(anime.id))
        assertEquals(planned, s.shown(anime.id)?.values)
        assertTrue(checkNotNull(s.local.read(anime.id)?.entry).unconfirmed)
        s.server.refusingWrites.value = false
        s.server.failingLoads.value = false
        return failures.single()
    }

    @Test
    fun `W2 Retry checks and sends an Add left showing after both rollback and recovery failed`() =
        runTest {
            val s = subject()
            val failure = addWithoutRollback(s)
            val add = failure.write as ListWrite.Save
            val retried = s.list.write(failure.retry)
            settle()
            assertEquals(1, s.mal.entryReads)
            assertEquals(add.values, retried?.after?.values)
            assertEquals(2, s.server.requests.size)
            assertEquals(add.values, s.server.entry(add.anime.id)?.values)
            assertFalse(checkNotNull(s.local.read(add.anime.id)?.entry).unconfirmed)
        }

    @Test
    fun `W2 Retry of an Add left showing confirms existing membership even for identical values`() =
        runTest {
            for (status in listOf(ListStatus.Planned, ListStatus.Watching)) {
                val s = subject()
                val failure = addWithoutRollback(s)
                val add = failure.write as ListWrite.Save
                val existing = if (status == ListStatus.Planned) add.values else fixtureValues(FixtureAnime.exactToWatch)
                s.server.editOnWebsite(add.anime, existing)
                assertNull(s.list.write(failure.retry))
                settle()
                assertEquals(1, s.mal.entryReads)
                assertEquals(1, s.server.requests.size)
                assertEquals(existing, s.shown(add.anime.id)?.values)
                assertFalse(checkNotNull(s.local.read(add.anime.id)?.entry).unconfirmed)
                assertNull(s.list.write(failure.retry))
                assertEquals(1, s.mal.entryReads)
            }
        }

    @Test
    fun `an explicit edit during an orphaned Add Retry takes precedence while pending and once confirmed`() =
        runTest {
            val s = subject()
            val retry = addWithoutRollback(s).retry
            val delayed = async { s.list.write(retry) }
            runCurrent()
            assertEquals(1, s.mal.entryReads)
            val edited = fixtureValues(FixtureAnime.exactToWatch)
            s.list.write(ListWrite.Save(retry.anime, edited))
            assertNull(s.list.write(retry))
            assertNull(delayed.await())
            settle()
            assertNull(s.list.write(retry))
            assertEquals(1, s.mal.entryReads)
            assertEquals(2, s.server.requests.size)
            assertEquals(edited, s.server.entry(retry.anime.id)?.values)
            assertEquals(edited, s.shown(retry.anime.id)?.values)
        }

    @Test
    fun `W2 a score waiting behind a lost Add can be retried over newer progress`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.notOnListAiring
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            val failures = failures(s)
            s.mal.unreadAnswers = 1
            s.list.write(ListWrite.Save(anime, planned, madeIn = a.signIn, addOnly = true))
            s.list.write(ListWrite.Save(anime, planned.copy(score = 9), setOf(ListField.Score)))
            settle()
            assertEquals(planned, s.shown(anime.id)?.values)
            val website = planned.copy(status = ListStatus.Watching, watchedEpisodes = 3, startDate = today)
            s.server.editOnWebsite(anime, website)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            s.list.write(failures.single().retry)
            settle()
            assertEquals(website.copy(score = 9), s.server.entry(anime.id)?.values)
            assertEquals(website.copy(score = 9), s.shown(anime.id)?.values)
        }

    @Test
    fun `a title added to the list carries its status alone`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.notOnListAiring
            val planned = ListValues(ListStatus.Planned, 0, null, null, null)
            s.list.write(ListWrite.Save(anime, planned))
            settle()
            assertEquals(listOf(ListRequest(anime.id, planned.carrying(ListField.Status))), s.server.requests)
            assertEquals(planned, s.server.entry(anime.id)?.values)
        }

    @Test
    fun `a waiting edit whose change MAL's answer to the one before already holds is not sent, and the entry shows MAL's`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val website = checkNotNull(s.server.entry(anime.id)).values.copy(score = 3)
            s.server.editOnWebsite(anime, website)

            s.list.write(ListWrite.MarkNextWatched(anime))
            val stepped = checkNotNull(s.shown(anime.id)).values
            s.list.write(ListWrite.Save(anime, stepped.copy(score = 3), setOf(ListField.Score)))
            settle()

            assertEquals(
                listOf(website.copy(watchedEpisodes = 13).carrying(ListField.WatchedEpisodes)),
                s.server.requests.map { it.values },
            )
            assertEquals(website.copy(watchedEpisodes = 13), s.shown(anime.id)?.values)
            assertFalse(checkNotNull(s.local.read(anime.id)?.entry).unconfirmed)
        }

    private suspend fun TestScope.draftAcrossRollback(
        s: Subject,
        first: ListValues,
        draft: ListValues,
    ): ListWrite.Save {
        val anime = FixtureAnime.exactToWatch
        val before = fixtureValues(anime)
        s.mal.unreadAnswers = 1
        s.server.failingLoads.value = true
        checkNotNull(s.list.write(ListWrite.Save(anime, first, first.changedFrom(before))))
        val opened = checkNotNull(s.shown(anime.id)).values
        assertEquals(first, opened)
        val save = ListWrite.Save(anime, draft, draft.changedFrom(opened))
        settle()
        assertEquals(first, s.server.entry(anime.id)?.values)
        assertEquals(before, s.shown(anime.id)?.values)
        s.server.failingLoads.value = false
        return save
    }

    @Test
    fun `W2 a held draft can retry over the unanswered save after verification fails`() = runTest { retryUnverifiedDraft() }

    @Test
    fun `W2 a held draft can retry after repeated failed checks and a failed rollback`() =
        runTest { retryUnverifiedDraft(repeatCheck = true) }

    @Test
    fun `W2 a held draft retries only fields still eligible after verification fails`() =
        runTest {
            retryUnverifiedDraft(independent = ListField.Score)
            retryUnverifiedDraft(independent = ListField.WatchedEpisodes)
            retryUnverifiedDraft(independent = ListField.Status)
        }

    @Test
    fun `W2 a superseded draft score stays superseded when an independent save repeats an unanswered score`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val before = fixtureValues(anime)
            val recovered = before.copy(score = 7)
            val retry = failedDraft(s, before.copy(watchedEpisodes = 14), recovered)
            val scored = before.copy(score = 9)
            checkNotNull(s.list.write(ListWrite.Save(anime, scored, setOf(ListField.Score))))
            settle()
            assertEquals(scored, s.shown(anime.id)?.values)
            checkNotNull(s.list.write(retry))
            settle()
            val expected = scored.copy(watchedEpisodes = 14)
            val sent = s.server.requests.last()
            assertEquals(expected.carrying(ListField.WatchedEpisodes), sent.values)
            assertEquals(expected, s.server.entry(anime.id)?.values)
        }

    @Test
    fun `W2 confirming an unchanged rollback releases the other possible score`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val before = fixtureValues(anime)
            val retry = failedDraft(s, before.copy(watchedEpisodes = 14), before)
            s.server.editOnWebsite(anime, before.copy(score = 9))
            assertEquals(Outcome.Success(Unit), s.list.sync())
            checkNotNull(s.list.write(retry))
            settle()
            assertEquals(before.copy(watchedEpisodes = 14, score = 9), s.server.entry(anime.id)?.values)
        }

    @Test
    fun `W2 an independent save can supersede an unanswered score before recovery succeeds`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val before = fixtureValues(anime)
            val first = before.copy(watchedEpisodes = 13, score = 9)
            val save = draftAcrossRollback(s, first, before.copy(watchedEpisodes = 14))
            s.server.failingLoads.value = true
            checkNotNull(s.list.write(save))
            settle()
            val retry = failures.last().retry
            s.server.failingLoads.value = false
            checkNotNull(s.list.write(ListWrite.Save(anime, first, setOf(ListField.Score))))
            settle()
            assertEquals(first, s.shown(anime.id)?.values)
            checkNotNull(s.list.write(retry))
            settle()
            assertEquals(first.copy(watchedEpisodes = 14), s.server.entry(anime.id)?.values)
        }

    @Test
    fun `W2 a draft Retry queued behind a matching score confirmation sends only the count`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val before = fixtureValues(anime)
            val first = before.copy(watchedEpisodes = 13, score = 9)
            val draft = before.copy(watchedEpisodes = 14)
            s.server.offline.value = true
            checkNotNull(s.list.write(ListWrite.Save(anime, first, first.changedFrom(before))))
            val opened = checkNotNull(s.shown(anime.id)).values
            settle()
            checkNotNull(s.list.write(ListWrite.Save(anime, draft, draft.changedFrom(opened))))
            settle()
            assertEquals(2, failures.size)
            s.server.offline.value = false
            checkNotNull(s.list.write(ListWrite.Save(anime, first, setOf(ListField.Score))))
            checkNotNull(s.list.write(failures.last().retry))
            settle()
            val expected = draft.copy(score = 9)
            val sent = s.server.requests.last()
            assertEquals(expected.carrying(ListField.WatchedEpisodes), sent.values)
            assertEquals(expected, s.server.entry(anime.id)?.values)
            assertEquals(expected, s.shown(anime.id)?.values)
        }

    @Test
    fun `W2 a failed editor read commit keeps both possible counts for Retry`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.mal.unreadAnswers = 1
            s.server.failingLoads.value = true
            repeat(2) { checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime))) }
            settle()
            s.server.failingLoads.value = false
            s.local.writesToFail = 1
            assertEquals(Outcome.Failure(DataError.StorageError), s.list.entryForEdit(anime.id, a.signIn))
            assertEquals(12, s.shownWatched(anime))
            assertEquals(13, s.serverWatched(anime))
            checkNotNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(listOf(13, 14), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(14, s.shownWatched(anime))
        }

    @Test
    fun `W2 a draft loses progress and dates together even if the website restores an earlier candidate`() =
        runTest {
            val anime = FixtureAnime.exactToWatch
            val before = fixtureValues(anime)
            val first = before.copy(watchedEpisodes = 13, score = 9)
            val draft = before.copy(watchedEpisodes = 14, finishDate = today)
            val replacements =
                listOf(first.copy(status = ListStatus.OnHold), first.copy(watchedEpisodes = 15), first.copy(finishDate = today))
            for (changed in replacements) {
                val s = subject()
                val retry = failedDraft(s, draft, changed)
                s.server.editOnWebsite(anime, first)
                assertEquals(Outcome.Success(Unit), s.list.sync())
                checkNotNull(s.list.write(retry))
                settle()
                val expected = first.copy(score = 8)
                val sent = s.server.requests.last()
                assertEquals(expected.carrying(ListField.Score), sent.values)
                assertEquals(expected, s.server.entry(anime.id)?.values)
            }
        }

    private suspend fun TestScope.failedDraft(
        s: Subject,
        draft: ListValues,
        recovered: ListValues,
    ): ListWrite.Retry {
        val anime = FixtureAnime.exactToWatch
        val failures = failures(s)
        val first = fixtureValues(anime).copy(watchedEpisodes = 13, score = 9)
        val save = draftAcrossRollback(s, first, draft)
        s.mal.failingEntries = mapOf(anime.id to DataError.ServerError)
        checkNotNull(s.list.write(save))
        s.server.editOnWebsite(anime, recovered)
        settle()
        assertEquals(2, failures.size)
        assertEquals(recovered, s.shown(anime.id)?.values)
        s.mal.failingEntries = emptyMap()
        return failures.last().retry
    }

    private suspend fun TestScope.retryUnverifiedDraft(
        repeatCheck: Boolean = false,
        independent: ListField? = null,
    ) {
        val s = subject()
        val failures = failures(s)
        val anime = FixtureAnime.exactToWatch
        val before = fixtureValues(anime)
        val first = before.copy(watchedEpisodes = 13, score = 9)
        val draft = before.copy(watchedEpisodes = 14)
        val save = draftAcrossRollback(s, first, draft)
        s.mal.failingEntries = mapOf(anime.id to DataError.ServerError)
        if (repeatCheck) {
            s.server.failingLoads.value = true
            checkNotNull(s.list.write(save))
            s.local.writesToFail = 1
            settle()
            assertEquals(DataError.StorageError, failures.last().error)
            s.server.failingLoads.value = false
        }
        val recovered =
            when (independent) {
                ListField.Score -> first.copy(score = 7)
                ListField.WatchedEpisodes -> first.copy(watchedEpisodes = 15)
                ListField.Status -> first.copy(status = ListStatus.OnHold)
                else -> first
            }
        if (independent != null) s.server.editOnWebsite(anime, recovered)
        checkNotNull(s.list.write(if (repeatCheck) failures.last().retry else save))
        settle()
        assertEquals(if (repeatCheck) 2 else 1, s.mal.entryReads)
        assertEquals(1, s.mal.putsUnder.size)
        assertEquals(if (repeatCheck) 3 else 2, failures.size)
        assertEquals(recovered, s.shown(anime.id)?.values)
        val failure = failures.last()
        assertFalse(failure.settledBy(recovered))
        s.mal.failingEntries = emptyMap()
        checkNotNull(s.list.write(failure.retry))
        settle()
        val expected =
            when (independent) {
                ListField.Score -> draft.copy(score = 7)
                ListField.WatchedEpisodes, ListField.Status -> recovered.copy(score = 8)
                else -> draft
            }
        val sent = s.server.requests.last()
        assertEquals(SentValues(expected, expected.changedFrom(recovered)), sent.values)
        assertEquals(expected, s.server.entry(anime.id)?.values)
        assertEquals(expected, s.shown(anime.id)?.values)
    }

    @Test
    fun `W2 a refused request cannot justify overwriting a later website change when rollback failed`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val failures = failures(s)
            s.server.refusingWrites.value = true
            s.server.failingLoads.value = true
            checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            s.local.writesToFail = 1
            settle()
            assertEquals(DataError.StorageError, failures.single().error)
            assertEquals(12, s.serverWatched(anime))
            s.server.refusingWrites.value = false
            s.server.offline.value = true
            checkNotNull(s.list.write(ListWrite.SetWatched(anime, 14)))
            settle()
            assertEquals(2, failures.size)
            s.server.failingLoads.value = false
            s.server.offline.value = false
            s.editOnWebsite(anime, 13)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertNull(s.list.write(failures.last().retry))
            settle()
            assertEquals(13, s.serverWatched(anime))
        }

    @Test
    fun `W2 a committed read retires unanswered values even if the server later returns to them`() =
        runTest {
            for (sync in listOf(true, false)) {
                val s = subject()
                val anime = FixtureAnime.exactToWatch
                val failures = failures(s)
                val before = fixtureValues(anime)
                val first = before.copy(watchedEpisodes = 13, score = 9)
                val draft = draftAcrossRollback(s, first, before.copy(watchedEpisodes = 14))
                s.server.editOnWebsite(anime, before)
                if (sync) {
                    assertEquals(Outcome.Success(Unit), s.list.sync())
                } else {
                    val read = s.list.entryForEdit(anime.id, a.signIn) as Outcome.Success
                    assertEquals(before, read.value?.values)
                }
                s.server.offline.value = true
                checkNotNull(s.list.write(draft))
                settle()
                assertEquals(2, failures.size)
                s.server.offline.value = false
                s.server.editOnWebsite(anime, first)
                assertEquals(Outcome.Success(Unit), s.list.sync())
                assertNull(s.list.write(failures.last().retry))
                settle()
                assertEquals(first, s.server.entry(anime.id)?.values)
            }
        }

    @Test
    fun `S9 a delayed draft check cannot confirm its answer in the replacement list`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val failures = failures(s)
            val before = fixtureValues(anime)
            val draft = draftAcrossRollback(s, before.copy(watchedEpisodes = 13, score = 9), before.copy(watchedEpisodes = 14))
            val checked = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            s.mal.afterEntryRead = {
                checked.complete(Unit)
                release.await()
            }
            checkNotNull(s.list.write(draft))
            checked.await()
            s.session.value = b
            runCurrent()
            s.editOnWebsite(anime, 15)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime, b.signIn)))
            release.complete(Unit)
            settle()
            assertEquals(listOf(13, 16), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(listOf(a.signIn, a.signIn, b.signIn), s.mal.expectedOwners)
            assertEquals(16, s.shownWatched(anime))
            assertEquals(1, failures.size)
        }

    @Test
    fun `W1 verification keeps both fields of a draft opened before rollback`() =
        runTest {
            val anime = FixtureAnime.exactToWatch
            val before = fixtureValues(anime)
            val cases =
                listOf(
                    before.copy(watchedEpisodes = 13, score = 9) to before.copy(watchedEpisodes = 14),
                    before.copy(status = ListStatus.OnHold) to before.copy(watchedEpisodes = 13),
                )
            for ((first, draft) in cases) {
                val s = subject()
                val save = draftAcrossRollback(s, first, draft)
                checkNotNull(s.list.write(save))
                settle()
                assertEquals(1, s.mal.entryReads)
                assertEquals(2, s.server.requests.size)
                val sent = s.server.requests.last()
                assertEquals(SentValues(draft, draft.changedFrom(first)), sent.values)
                assertEquals(draft, s.server.entry(anime.id)?.values)
                assertEquals(draft, s.shown(anime.id)?.values)
            }
        }

    @Test
    fun `W1 sync keeps a draft score matching the rollback and preserves newer progress and status`() =
        runTest { saveAcrossSync(changeCount = false) }

    @Test
    fun `W1 a draft held through sync restores the chosen count and score but leaves a newer status`() =
        runTest { saveAcrossSync(changeCount = true) }

    private suspend fun TestScope.saveAcrossSync(changeCount: Boolean) {
        val anime = FixtureAnime.exactToWatch
        val first = fixtureValues(anime).copy(watchedEpisodes = 13, score = 9)
        val draft = first.copy(watchedEpisodes = if (changeCount) 14 else 13, score = 8)
        val website = first.copy(status = ListStatus.OnHold, watchedEpisodes = 15)
        val expected = website.copy(score = 8, watchedEpisodes = if (changeCount) 14 else 15)
        val fields = if (changeCount) setOf(ListField.Score, ListField.WatchedEpisodes) else setOf(ListField.Score)
        for (queued in listOf(true, false)) {
            val s = subject()
            val save = draftAcrossRollback(s, first, draft)
            s.server.editOnWebsite(anime, website)
            if (queued) {
                val other = FixtureAnime.oneShortOfTotal
                s.server.writeLatency = { if (it.id == other.id) 10.seconds else 1.seconds }
                checkNotNull(s.list.write(ListWrite.MarkNextWatched(other)))
                s.server.writing.first { it == 1 }
                checkNotNull(s.list.write(save))
            }
            assertEquals(Outcome.Success(Unit), s.list.sync())
            if (!queued) checkNotNull(s.list.write(save))
            assertEquals(expected, s.shown(anime.id)?.values)
            settle()
            val requests = s.server.requests.filter { it.id == anime.id }
            assertEquals(2, requests.size)
            assertEquals(SentValues(expected, fields), requests.last().values)
            assertEquals(expected, s.server.entry(anime.id)?.values)
            assertEquals(expected, s.shown(anime.id)?.values)
        }
    }

    @Test
    fun `W2 verifying Retry restores the score taken back by a queued save`() = runTest { retryScoreAndCount() }

    @Test
    fun `W2 verifying Retry after a failed check still restores the score taken back by a queued save`() =
        runTest { retryScoreAndCount(failCheck = true) }

    @Test
    fun `W2 verifying Retry preserves a score changed independently after a queued save`() =
        runTest { retryScoreAndCount(independentScore = 7) }

    private suspend fun TestScope.retryScoreAndCount(
        failCheck: Boolean = false,
        independentScore: Int? = null,
    ) {
        val s = subject()
        val anime = FixtureAnime.exactToWatch
        val failures = failures(s)
        val before = fixtureValues(anime)
        val fields = setOf(ListField.WatchedEpisodes, ListField.Score)
        val first = before.copy(watchedEpisodes = 13, score = 9)
        val last = before.copy(watchedEpisodes = 14)
        s.mal.unreadAnswers = 1
        s.server.failingLoads.value = true
        checkNotNull(s.list.write(ListWrite.Save(anime, first, fields)))
        checkNotNull(s.list.write(ListWrite.Save(anime, last, fields)))
        settle()
        assertEquals(first, s.server.entry(anime.id)?.values)
        assertEquals(before, s.shown(anime.id)?.values)
        if (failCheck) {
            checkNotNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(2, failures.size)
            assertEquals(1, s.mal.putsUnder.size)
        }
        if (independentScore != null) s.server.editOnWebsite(anime, first.copy(score = independentScore))
        s.server.failingLoads.value = false
        checkNotNull(s.list.write(failures.last().retry))
        settle()
        val expected = last.copy(score = independentScore ?: before.score)
        val sent = if (independentScore == null) fields else setOf(ListField.WatchedEpisodes)
        assertEquals(listOf(SentValues(first, fields), SentValues(expected, sent)), s.server.requests.map { it.values })
        assertEquals(expected, s.server.entry(anime.id)?.values)
        assertEquals(expected, s.shown(anime.id)?.values)
    }

    @Test
    fun `W2 verifying Retry restores a count taken back when putting a title on hold`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val failures = failures(s)
            val before = fixtureValues(anime)
            val held = before.copy(status = ListStatus.OnHold)
            val fields = setOf(ListField.Status, ListField.WatchedEpisodes)
            s.mal.unreadAnswers = 1
            s.server.failingLoads.value = true
            checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            checkNotNull(s.list.write(ListWrite.Save(anime, held, fields)))
            settle()
            assertEquals(13, s.serverWatched(anime))
            assertEquals(before, s.shown(anime.id)?.values)
            s.server.failingLoads.value = false
            checkNotNull(s.list.write(failures.single().retry))
            settle()
            val retried = s.server.requests.last()
            assertEquals(SentValues(held, fields), retried.values)
            assertEquals(held, s.server.entry(anime.id)?.values)
            assertEquals(held, s.shown(anime.id)?.values)
        }

    @Test
    fun `W2 an offline Retry keeps an unanswered status even when it matches the rollback locally`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val failures = failures(s)
            val before = fixtureValues(anime)
            val held = before.copy(status = ListStatus.OnHold)
            val scored = before.copy(score = 9)
            val fields = setOf(ListField.Status, ListField.Score)
            s.mal.unreadAnswers = 1
            s.mal.afterPut = { s.server.offline.value = true }
            checkNotNull(s.list.write(ListWrite.Save(anime, held, setOf(ListField.Status))))
            checkNotNull(s.list.write(ListWrite.Save(anime, scored, fields)))
            settle()
            assertEquals(held, s.server.entry(anime.id)?.values)
            assertEquals(before, s.shown(anime.id)?.values)
            checkNotNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(2, failures.size)
            assertEquals(DataError.NoConnection, failures.last().error)
            s.mal.afterPut = {}
            s.server.offline.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(held, s.shown(anime.id)?.values)
            checkNotNull(s.list.write(failures.last().retry))
            settle()
            val retried = s.server.requests.last()
            assertEquals(SentValues(scored, fields), retried.values)
            assertEquals(scored, s.server.entry(anime.id)?.values)
            assertEquals(scored, s.shown(anime.id)?.values)
        }

    @Test
    fun `W2 Retry after failed verification still recognises the first of two steps MAL stored`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val failures = failures(s)
            s.mal.unreadAnswers = 1
            s.server.failingLoads.value = true
            repeat(2) { checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime))) }
            settle()
            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))

            s.server.offline.value = true
            checkNotNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(1, s.mal.entryReads)
            assertEquals(1, s.mal.putsUnder.size)
            assertEquals(listOf(DataError.ServerError, DataError.NoConnection), failures.map { it.error })
            s.server.offline.value = false
            s.server.failingLoads.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(13, s.shownWatched(anime))
            val failure = failures.last()
            val stored = checkNotNull(s.shown(anime.id)).values
            assertFalse(failure.settledBy(stored))
            assertTrue(failure.settledBy(stored.copy(watchedEpisodes = 15)))
            assertTrue(failure.settledBy(stored.copy(status = ListStatus.OnHold)))
            checkNotNull(s.list.write(failure.retry))
            settle()
            assertEquals(listOf(13, 14), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(14, s.serverWatched(anime))
            assertEquals(14, s.shownWatched(anime))
        }

    @Test
    fun `W2 repeated failed checks preserve Retry over an independent score until a new write is refused`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val failures = failures(s)
            s.mal.unreadAnswers = 1
            s.server.failingLoads.value = true
            repeat(2) { checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime))) }
            settle()
            repeat(2) {
                checkNotNull(s.list.write(failures.last().retry))
                settle()
            }
            assertEquals(3, failures.size)
            assertEquals(1, s.mal.putsUnder.size)
            s.server.failingLoads.value = false
            val scored = fixtureValues(anime).copy(watchedEpisodes = 13, score = 9)
            s.server.editOnWebsite(anime, scored)
            s.server.refusingWrites.value = true
            checkNotNull(s.list.write(failures.last().retry))
            settle()
            assertEquals(listOf(13, 14), s.server.requests.map { it.values?.watchedEpisodes })
            val refused = s.server.requests.last()
            assertEquals(setOf(ListField.WatchedEpisodes), refused.values?.fields)
            assertEquals(scored, s.shown(anime.id)?.values)
            assertEquals(DataError.Refused, failures.last().error)
            assertFalse(failures.last().settledBy(scored))
            assertTrue(failures.last().settledBy(scored.copy(watchedEpisodes = 12)))
        }

    private suspend fun TestScope.discardTwoSteps(
        s: Subject,
        anime: Anime,
    ) {
        val failures = failures(s)
        val before = fixtureValues(anime)
        s.server.refusingWrites.value = true
        repeat(2) { checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime))) }
        s.local.writesToFail = 2
        s.server.failingLoads.value = true
        settle()
        assertEquals(DataError.StorageError, failures.single().error)
        assertEquals(before.watchedEpisodes + 2, s.shownWatched(anime))
        val stored = checkNotNull(s.local.read(anime.id)?.entry)
        assertTrue(stored.unconfirmed)
        assertEquals(before, stored.confirmed?.values)
        assertEquals(before, s.server.entry(anime.id)?.values)
        s.server.refusingWrites.value = false
        s.server.failingLoads.value = false
    }

    @Test
    fun `W2 a new step starts from confirmed progress when rollback and recovery both failed`() =
        runTest {
            val anime = FixtureAnime.exactToWatch
            val steps =
                listOf(
                    ListWrite.MarkNextWatched(anime) to 13,
                    ListWrite.StepWatched(anime, 1) to 13,
                    ListWrite.StepWatched(anime, -1) to 11,
                )
            for ((step, expected) in steps) {
                val s = subject()
                discardTwoSteps(s, anime)
                val change = checkNotNull(s.list.write(step))
                settle()
                assertEquals(12, change.before?.values?.watchedEpisodes)
                assertEquals(expected, change.after?.values?.watchedEpisodes)
                assertEquals(listOf(13, expected), s.server.requests.map { it.values?.watchedEpisodes })
                assertEquals(expected, s.serverWatched(anime))
                assertEquals(expected, s.shownWatched(anime))
            }
        }

    @Test
    fun `W2 a new score leaves a completion discarded after failed rollback off the server`() =
        runTest {
            val anime = FixtureAnime.oneShortOfTotal
            for (only in listOf(null, setOf(ListField.Score))) {
                val s = subject()
                discardTwoSteps(s, anime)
                val scored = checkNotNull(s.shown(anime.id)).values.copy(score = 9)
                val change = checkNotNull(s.list.write(ListWrite.Save(anime, scored, only)))
                settle()
                val expected = fixtureValues(anime).copy(score = 9)
                val saved = s.server.requests.last()
                assertEquals(expected, change.after?.values)
                assertEquals(expected.carrying(ListField.Score), saved.values)
                assertEquals(expected, s.server.entry(anime.id)?.values)
                assertEquals(expected, s.shown(anime.id)?.values)
            }
        }

    @Test
    fun `Retry after a failed write carries the failed change alone, over what the download it owes brought`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val website = checkNotNull(s.server.entry(anime.id)).values.copy(score = 3)
            s.server.editOnWebsite(anime, website)
            s.server.failingWrites.value = true

            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            assertEquals(website, s.shown(anime.id)?.values)

            s.server.failingWrites.value = false
            s.list.write(failures.single().retry)
            settle()
            val retried = website.copy(watchedEpisodes = 14)
            assertEquals(
                retried.carrying(ListField.WatchedEpisodes),
                s.server.requests
                    .last()
                    .values,
            )
            assertEquals(retried, s.server.entry(anime.id)?.values)
            assertEquals(retried, s.shown(anime.id)?.values)
        }

    // The edits took the count back, but MAL may hold the one in between, so Retry still sets it.
    @Test
    fun `Retry sets a value the failed edits changed and took back, once a download shows MAL holds another`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.mal.unreadAnswers = 1
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.StepWatched(anime, -1))
            settle()
            assertEquals(13, s.shownWatched(anime))

            s.list.write(failures.single().retry)
            settle()
            assertEquals(listOf(13, 12), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(12, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
        }

    @Test
    fun `Retry sets a value the failed edits changed and took back, also before the download it owes has landed`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.mal.unreadAnswers = 1
            s.mal.afterPut = { s.server.offline.value = true }
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.StepWatched(anime, -1))
            settle()
            s.mal.afterPut = {}
            s.server.offline.value = false
            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
            assertNull(s.syncedAt())

            s.list.write(failures.single().retry)
            settle()
            assertEquals(listOf(13, 12), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(12, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
        }

    @Test
    fun `an edit of a title MAL may have changed unseen sends the value it sets, also one equal to the confirmed`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val confirmed = checkNotNull(s.shown(anime.id)).values
            s.mal.unreadAnswers = 1
            s.mal.afterPut = { s.server.offline.value = true }
            s.list.write(ListWrite.Save(anime, confirmed.copy(score = 3), setOf(ListField.Score)))
            settle()
            s.mal.afterPut = {}
            s.server.offline.value = false
            assertEquals(
                3,
                s.server
                    .entry(anime.id)
                    ?.values
                    ?.score,
            )
            assertEquals(confirmed, s.shown(anime.id)?.values)

            assertTrue(s.list.write(ListWrite.Save(anime, confirmed, setOf(ListField.Score))) != null)
            settle()
            assertEquals(
                confirmed.carrying(ListField.Score),
                s.server.requests
                    .last()
                    .values,
            )
            assertEquals(confirmed, s.server.entry(anime.id)?.values)
            assertNull(s.list.write(ListWrite.Save(anime, confirmed, setOf(ListField.Score))))
        }

    @Test
    fun `Retry sets each value the failed edit and the dropped ones behind it set`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.server.failingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            val stepped = checkNotNull(s.shown(anime.id)).values
            s.list.write(ListWrite.Save(anime, stepped.copy(score = 9), setOf(ListField.Score)))
            settle()
            s.server.failingWrites.value = false

            s.list.write(failures.single().retry)
            settle()
            val retried = stepped.copy(score = 9)
            assertEquals(
                retried.carrying(ListField.WatchedEpisodes, ListField.Score),
                s.server.requests
                    .last()
                    .values,
            )
            assertEquals(retried, s.server.entry(anime.id)?.values)
            assertEquals(retried, s.shown(anime.id)?.values)
        }

    // Section 7.3: a sheet sends the values its user changed, so "Mark watched" from a notification meanwhile stays.
    @Test
    fun `a sheet opened before a send and saved after it with the score alone leaves the send's episode`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 13)))
            val opened = checkNotNull(s.shown(anime.id)).values
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 14)))

            s.list.write(ListWrite.Save(anime, opened.copy(score = 3), setOf(ListField.Score)))
            settle()
            val saved = opened.copy(watchedEpisodes = 14, score = 3)
            assertEquals(saved, s.server.entry(anime.id)?.values)
            assertEquals(saved, s.shown(anime.id)?.values)
        }

    // W1: the count the sheet showed last is the one the user chose.
    @Test
    fun `a sheet opened before a send and saved after it with the count changed leaves the sheet's count`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 13)))
            val opened = checkNotNull(s.shown(anime.id)).values
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 14)))

            s.list.write(ListWrite.Save(anime, opened.copy(watchedEpisodes = 15), setOf(ListField.WatchedEpisodes)))
            settle()
            assertEquals(opened.copy(watchedEpisodes = 15), s.server.entry(anime.id)?.values)
            assertEquals(opened.copy(watchedEpisodes = 15), s.shown(anime.id)?.values)
        }

    // W2: a Retry sets only what MAL has not changed since the failure, so a held one puts back no episode.
    @Test
    fun `a Retry tapped after a send changed the count sets the other values it carries and leaves the send's count`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val opened = checkNotNull(s.shown(anime.id)).values
            s.server.failingWrites.value = true
            s.list.write(
                ListWrite.Save(anime, opened.copy(watchedEpisodes = 15, score = 3), setOf(ListField.WatchedEpisodes, ListField.Score)),
            )
            settle()
            s.server.failingWrites.value = false
            assertEquals(opened, s.shown(anime.id)?.values)
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 13)))

            s.list.write(failures.single().retry)
            settle()
            assertEquals(
                opened.copy(score = 3).carrying(ListField.Score),
                s.server.requests
                    .last()
                    .values,
            )
            assertEquals(opened.copy(watchedEpisodes = 13, score = 3), s.server.entry(anime.id)?.values)
            assertEquals(opened.copy(watchedEpisodes = 13, score = 3), s.shown(anime.id)?.values)
        }

    @Test
    fun `a Retry tapped after a send moved the count past the failed one writes nothing`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.server.failingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            s.server.failingWrites.value = false
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 13)))
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 14)))
            val requests = s.server.requests.size

            assertNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(requests, s.server.requests.size)
            assertEquals(14, s.serverWatched(anime))
            assertEquals(14, s.shownWatched(anime))
        }

    @Test
    fun `a Retry tapped after a download changed the count leaves the count it brought`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.server.failingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            s.server.failingWrites.value = false
            s.editOnWebsite(anime, 20)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            val requests = s.server.requests.size

            assertNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(requests, s.server.requests.size)
            assertEquals(20, s.serverWatched(anime))
            assertEquals(20, s.shownWatched(anime))
        }

    // The status, the count and the dates mean something together, so a Retry sets none of them once one has changed.
    @Test
    fun `a Retry of a failed completion tapped after a send marked an episode leaves the title watching at that episode`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val opened = checkNotNull(s.shown(anime.id)).values
            val completed = opened.copy(status = ListStatus.Completed, watchedEpisodes = 24, finishDate = today)
            s.server.failingWrites.value = true
            s.list.write(ListWrite.Save(anime, completed, setOf(ListField.Status, ListField.WatchedEpisodes, ListField.FinishDate)))
            settle()
            s.server.failingWrites.value = false
            assertEquals(opened, s.shown(anime.id)?.values)
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 13)))
            val requests = s.server.requests.size

            assertNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(requests, s.server.requests.size)
            assertEquals(opened.copy(watchedEpisodes = 13), s.server.entry(anime.id)?.values)
            assertEquals(opened.copy(watchedEpisodes = 13), s.shown(anime.id)?.values)
        }

    // A unit is judged on the fields the Retry sets and the status, so a step that leaves the status alone keeps a date.
    @Test
    fun `a Retry of the start date alone tapped after a send marked an episode sets the date`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val opened = checkNotNull(s.shown(anime.id)).values
            val dated = opened.copy(startDate = PartialDate.Day(LocalDate.of(2025, 10, 5)))
            s.server.failingWrites.value = true
            s.list.write(ListWrite.Save(anime, dated, setOf(ListField.StartDate)))
            settle()
            s.server.failingWrites.value = false
            assertEquals(opened, s.shown(anime.id)?.values)
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 13)))

            assertTrue(s.list.write(failures.single().retry) != null)
            settle()
            assertEquals(
                dated.copy(watchedEpisodes = 13).carrying(ListField.StartDate),
                s.server.requests
                    .last()
                    .values,
            )
            assertEquals(dated.copy(watchedEpisodes = 13), s.server.entry(anime.id)?.values)
            assertEquals(dated.copy(watchedEpisodes = 13), s.shown(anime.id)?.values)
        }

    @Test
    fun `a Retry of the start date alone tapped after the status changed sets nothing`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val opened = checkNotNull(s.shown(anime.id)).values
            s.server.failingWrites.value = true
            s.list.write(
                ListWrite.Save(anime, opened.copy(startDate = PartialDate.Day(LocalDate.of(2025, 10, 5))), setOf(ListField.StartDate)),
            )
            settle()
            s.server.failingWrites.value = false
            s.server.editOnWebsite(anime, opened.copy(status = ListStatus.OnHold))
            assertEquals(Outcome.Success(Unit), s.list.sync())
            val requests = s.server.requests.size

            assertNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(requests, s.server.requests.size)
            assertEquals(opened.copy(status = ListStatus.OnHold), s.server.entry(anime.id)?.values)
        }

    // The start date moves with the first episode (W7), so a website change of it alone sets the rest of the unit aside too.
    @Test
    fun `a Retry of a planned title's first episode tapped after the website changed its start date sets nothing`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.plannedAiring
            val opened = checkNotNull(s.shown(anime.id)).values
            val first = opened.copy(status = ListStatus.Watching, watchedEpisodes = 1, startDate = today)
            s.server.failingWrites.value = true
            s.list.write(ListWrite.Save(anime, first, setOf(ListField.Status, ListField.WatchedEpisodes, ListField.StartDate)))
            settle()
            s.server.failingWrites.value = false
            val website = opened.copy(startDate = PartialDate.Day(LocalDate.of(2026, 1, 1)))
            s.server.editOnWebsite(anime, website)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            val requests = s.server.requests.size

            assertNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(requests, s.server.requests.size)
            assertEquals(website, s.server.entry(anime.id)?.values)
        }

    // A removal destroys every value, so it is retried only while the entry is exactly as it was at the failure.
    @Test
    fun `a Retry of a failed removal tapped after a send marked an episode removes nothing`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.server.offline.value = true
            s.list.write(ListWrite.Remove(anime))
            settle()
            s.server.offline.value = false
            assertEquals(12, s.shownWatched(anime))
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 13)))
            val requests = s.server.requests.size

            assertNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(requests, s.server.requests.size)
            assertEquals(13, s.serverWatched(anime))
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `a Retry tapped after the title was deleted on the website does not bring it back`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.server.failingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            s.server.failingWrites.value = false
            s.editOnWebsite(anime, null)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertNull(s.shown(anime.id))
            val requests = s.server.requests.size

            assertNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(requests, s.server.requests.size)
            assertNull(s.server.entry(anime.id))
            assertNull(s.shown(anime.id))
        }

    // W3: a step is taken back by the opposite step, so the episode a send marked since stays.
    @Test
    fun `an Undo of a +1 tapped after a send takes back its own step alone`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val change = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            settle()
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 14)))

            s.list.write(checkNotNull(change.undo))
            settle()
            assertEquals(listOf(13, 14, 13), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(13, s.serverWatched(anime))
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `W1 an edit taking back the value of the edit waiting before it is sent, and the server ends where the row is`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val opened = checkNotNull(s.shown(anime.id)).values
            s.list.write(ListWrite.Save(anime, opened.copy(score = 9), setOf(ListField.Score)))
            s.list.write(ListWrite.Save(anime, opened, setOf(ListField.Score)))
            settle()
            assertEquals(
                listOf(opened.copy(score = 9).carrying(ListField.Score), opened.carrying(ListField.Score)),
                s.server.requests.map {
                    it.values
                },
            )
            assertEquals(opened, s.server.entry(anime.id)?.values)
            assertEquals(opened, s.shown(anime.id)?.values)
        }

    // MAL made the "+1" and the store could not keep its answer: the title stays marked until a download says more.
    @Test
    fun `when the store fails under MAL's answer, a download is owed and Retry of a take-back still sends it`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.server.failingLoads.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.StepWatched(anime, -1))
            s.local.writesToFail = 1
            settle()
            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
            assertNull(s.syncedAt())
            assertEquals(DataError.StorageError, failures.single().error)

            assertTrue(s.list.write(failures.single().retry) != null)
            settle()
            assertEquals(listOf(13, 12), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(12, s.serverWatched(anime))
            s.server.failingLoads.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(12, s.shownWatched(anime))
        }

    // A download already on its way when the store failed under MAL's answer says nothing of that title.
    @Test
    fun `a download begun before the store failed under MAL's answer leaves the list owing one, and the title marked`() =
        runTest {
            val s = subject(latency = 5.seconds)
            s.server.writeLatency = { 2.seconds }
            val anime = FixtureAnime.exactToWatch
            val confirmed = checkNotNull(s.shown(anime.id)).values
            s.list.write(ListWrite.MarkNextWatched(anime))
            advanceTimeBy(1.seconds)
            val sync = async { s.list.sync() }
            advanceTimeBy(500.milliseconds)
            s.local.writesToFail = 1
            advanceTimeBy(1.seconds)
            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
            advanceTimeBy(4.seconds)
            assertEquals(Outcome.Success(Unit), sync.await())
            s.server.failingLoads.value = true
            settle()
            assertNull(s.syncedAt())
            assertEquals(12, s.shownWatched(anime))

            assertTrue(s.list.write(ListWrite.Save(anime, confirmed, setOf(ListField.WatchedEpisodes))) != null)
            settle()
            assertEquals(
                confirmed.carrying(ListField.WatchedEpisodes),
                s.server.requests
                    .last()
                    .values,
            )
            assertEquals(12, s.serverWatched(anime))
        }

    @Test
    fun `W5 a list owing a download after the store failed under MAL's answer still owes it after a process death`() =
        runTest {
            val process = childScope()
            val s = subject(scope = process)
            val anime = FixtureAnime.exactToWatch
            s.server.failingLoads.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.local.writesToFail = 1
            settle()
            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
            kill(s, process)

            val restarted = s.engine(backgroundScope)
            assertNull(restarted.observeSyncedAt().first())
            s.server.failingLoads.value = false
            assertEquals(Outcome.Success(Unit), restarted.sync())
            assertEquals(
                13,
                restarted
                    .observeEntry(anime.id)
                    .first()
                    ?.values
                    ?.watchedEpisodes,
            )
        }

    @Test
    fun `N9 a send MAL answered under a failing store or an exception of the engine's own marks the title and owes a download`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val confirmed = checkNotNull(s.shown(anime.id)).values
            s.mal.afterPut = {
                s.server.failingLoads.value = true
                s.local.writesToFail = 1
            }
            assertEquals(Outcome.Failure(DataError.StorageError), s.list.send(ListWrite.MarkWatched(anime, 13)))
            s.mal.afterPut = {}
            settle()
            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
            assertNull(s.syncedAt())
            assertTrue(s.list.write(ListWrite.Save(anime, confirmed, setOf(ListField.WatchedEpisodes))) != null)
            settle()
            assertEquals(
                confirmed.carrying(ListField.WatchedEpisodes),
                s.server.requests
                    .last()
                    .values,
            )
            assertEquals(12, s.serverWatched(anime))

            s.server.failingLoads.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(fixtures.now, s.syncedAt())
            val reported = s.unexpected.size
            s.mal.afterPut = {
                s.server.failingLoads.value = true
                s.mal.answering = { FixtureAnime.exactCaughtUp }
            }
            assertTrue(runCatching { s.list.send(ListWrite.MarkWatched(anime, 13)) }.isFailure)
            s.mal.answering = { it }
            s.mal.afterPut = {}
            assertEquals(reported + 1, s.unexpected.size)
            settle()
            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
            assertNull(s.syncedAt())
            assertTrue(s.list.write(ListWrite.Save(anime, confirmed, setOf(ListField.WatchedEpisodes))) != null)
            settle()
            assertEquals(12, s.serverWatched(anime))
        }

    @Test
    fun `N9 a send whose answer was lost marks the title, so a save of the value it had is still sent`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val confirmed = checkNotNull(s.shown(anime.id)).values
            s.mal.unreadAnswers = 1
            s.mal.afterPut = { s.server.offline.value = true }
            assertEquals(Outcome.Failure(DataError.ServerError), s.list.send(ListWrite.MarkWatched(anime, 13)))
            settle()
            s.mal.afterPut = {}
            s.server.offline.value = false
            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))

            assertTrue(s.list.write(ListWrite.Save(anime, confirmed, setOf(ListField.WatchedEpisodes))) != null)
            settle()
            assertEquals(
                confirmed.carrying(ListField.WatchedEpisodes),
                s.server.requests
                    .last()
                    .values,
            )
            assertEquals(12, s.serverWatched(anime))
        }

    @Test
    fun `a download begun before a write failed unseen keeps the title marked, so a save of the confirmed value is still sent`() =
        runTest {
            val s = subject(latency = 5.seconds)
            s.server.writeLatency = { 1.seconds }
            val anime = FixtureAnime.exactToWatch
            val confirmed = checkNotNull(s.shown(anime.id)).values
            val sync = async { s.list.sync() }
            runCurrent()
            s.mal.unreadAnswers = 1
            s.list.write(ListWrite.Save(anime, confirmed.copy(score = 3), setOf(ListField.Score)))
            advanceTimeBy(5500.milliseconds)
            assertEquals(Outcome.Success(Unit), sync.await())
            s.server.offline.value = true
            settle()
            s.server.offline.value = false
            assertEquals(
                3,
                s.server
                    .entry(anime.id)
                    ?.values
                    ?.score,
            )
            assertEquals(confirmed, s.shown(anime.id)?.values)

            assertTrue(s.list.write(ListWrite.Save(anime, confirmed, setOf(ListField.Score))) != null)
            settle()
            assertEquals(
                confirmed.carrying(ListField.Score),
                s.server.requests
                    .last()
                    .values,
            )
            assertEquals(confirmed, s.server.entry(anime.id)?.values)
        }

    @Test
    fun `W5 a title whose edit died with the process stays marked until a download, so a save of the confirmed value is sent`() =
        runTest {
            val process = childScope()
            val s = subject(scope = process)
            val anime = FixtureAnime.exactToWatch
            val confirmed = checkNotNull(s.shown(anime.id)).values
            s.server.latency = 1.minutes
            s.list.write(ListWrite.Save(anime, confirmed.copy(score = 2), setOf(ListField.Score)))
            runCurrent()
            kill(s, process)
            s.server.latency = 1.seconds
            s.server.editOnWebsite(anime, confirmed.copy(score = 2))
            s.server.failingLoads.value = true

            val restarted = s.engine(backgroundScope)
            assertEquals(confirmed, restarted.observeEntry(anime.id).first()?.values)
            assertTrue(restarted.write(ListWrite.Save(anime, confirmed, setOf(ListField.Score))) != null)
            settle()
            assertEquals(
                confirmed.carrying(ListField.Score),
                s.server.requests
                    .last()
                    .values,
            )
            assertEquals(confirmed, s.server.entry(anime.id)?.values)
        }

    @Test
    fun `after a restart a write carries its own change alone, not one that died with the process`() =
        runTest {
            val process = childScope()
            val s = subject(scope = process)
            val anime = FixtureAnime.exactToWatch
            val confirmed = checkNotNull(s.shown(anime.id)).values
            s.server.latency = 1.minutes
            s.list.write(ListWrite.Save(anime, confirmed.copy(score = 2), setOf(ListField.Score)))
            runCurrent()
            kill(s, process)
            s.server.latency = 1.seconds

            val restarted = s.engine(backgroundScope)
            restarted.write(ListWrite.MarkNextWatched(anime))
            settle()
            assertEquals(
                confirmed.copy(watchedEpisodes = 13).carrying(ListField.WatchedEpisodes),
                s.server.requests
                    .last()
                    .values,
            )
            assertEquals(confirmed.copy(watchedEpisodes = 13), restarted.observeEntry(anime.id).first()?.values)
        }

    // The owner's decision: no Undo for a change off a status the app does not know, which cannot be sent back.
    @Test
    fun `a change off a status the app does not know offers no Undo, and any other change of that entry undoes as usual`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.oneShortOfTotal
            val website = checkNotNull(s.server.entry(anime.id)).values.copy(status = Fixtures.unknownListStatus)
            s.server.editOnWebsite(anime, website)
            assertEquals(Outcome.Success(Unit), s.list.sync())

            val step = checkNotNull(s.list.write(ListWrite.StepWatched(anime, -1)))
            settle()
            s.list.write(checkNotNull(step.undo))
            settle()
            assertEquals(website, s.shown(anime.id)?.values)
            assertEquals(website, s.server.entry(anime.id)?.values)

            val completing = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertTrue(completing.completed)
            assertNull(completing.undo)
            settle()
            assertEquals(ListStatus.Completed, s.server.entry(anime.id)?.status)

            s.server.editOnWebsite(anime, website)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            val chosen = checkNotNull(s.list.write(ListWrite.Save(anime, website.copy(status = ListStatus.OnHold))))
            assertNull(chosen.undo)
            val scored = checkNotNull(s.list.write(ListWrite.Save(anime, website.copy(status = ListStatus.OnHold, score = 9))))
            assertTrue(scored.undo != null)
        }

    @Test
    fun `W7 the first episode of a planned title sets Watching and the start date`() =
        runTest {
            val s = subject()
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.plannedFinished))
            val values = checkNotNull(s.list.observeEntry(FixtureAnime.plannedFinished.id).first()).values
            assertEquals(ListStatus.Watching, values.status)
            assertEquals(1, values.watchedEpisodes)
            assertEquals(today, values.startDate)
        }

    @Test
    fun `W1 quick edits are sent in order and the server ends with the last value shown`() =
        runTest {
            val s = subject()
            s.server.writeLatency = { if (it.values?.watchedEpisodes == 13) 5.seconds else 1.seconds }
            repeat(3) { s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch)) }
            settle()
            assertEquals(listOf(13, 14, 15), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(
                15,
                s.server
                    .entry(FixtureAnime.exactToWatch.id)
                    ?.values
                    ?.watchedEpisodes,
            )
        }

    @Test
    fun `W1 an answered request does not take back the edits still waiting behind it`() =
        runTest {
            val s = subject()
            val seen = observe(s)
            val anime = FixtureAnime.exactToWatch
            repeat(3) { s.list.write(ListWrite.MarkNextWatched(anime)) }
            runCurrent()

            advanceTimeBy(1500.milliseconds)
            assertEquals(13, s.serverWatched(anime))
            assertEquals(15, seen.watched(anime))
            settle()

            val counts = seen.map { entries -> entries.single { it.anime.id == anime.id }.values.watchedEpisodes }
            assertEquals(counts.sorted(), counts)
            assertEquals(15, counts.last())
        }

    @Test
    fun `an answer that confirms the values shown reaches no observer again, and one that differs does`() =
        runTest {
            val s = subject(serverClock = Clock.offset(fixtures.clock, java.time.Duration.ofSeconds(1)))
            val seen = observe(s)
            val anime = FixtureAnime.exactToWatch

            val change = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            settle()
            assertEquals(2, seen.size)
            assertEquals(change.after, s.shown(anime.id))

            s.editOnWebsite(anime, 14)
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 14)))
            runCurrent()
            assertEquals(3, seen.size)
            assertEquals(s.server.entry(anime.id), s.shown(anime.id))
        }

    @Test
    fun `W2 a failed write returns to the server's state, drops waiting edits and offers Retry`() =
        runTest {
            val s = subject()
            val seen = observe(s)
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.server.failingWrites.value = true

            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.MarkNextWatched(anime))
            runCurrent()
            assertEquals(14, seen.watched(anime))
            val shown = seen.last().single { it.anime.id == anime.id }.values

            settle()
            assertEquals(12, seen.watched(anime))
            assertEquals(listOf(13), s.server.requests.map { it.values?.watchedEpisodes })
            val failure = failures.single()
            assertEquals(DataError.ServerError, failure.error)
            assertEquals(ListWrite.Save(anime, shown, setOf(ListField.WatchedEpisodes)), failure.write)

            s.server.failingWrites.value = false
            s.list.write(failure.retry)
            settle()
            assertEquals(14, seen.watched(anime))
            assertEquals(
                14,
                s.server
                    .entry(anime.id)
                    ?.values
                    ?.watchedEpisodes,
            )
        }

    @Test
    fun `a failed removal brings the entry back and Retry removes it`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.droppedMovie
            s.server.offline.value = true

            s.list.write(ListWrite.Remove(anime))
            runCurrent()
            assertNull(s.list.observeEntry(anime.id).first())
            settle()
            assertEquals(s.server.entry(anime.id), s.list.observeEntry(anime.id).first())
            assertEquals(
                failed(DataError.NoConnection, ListWrite.Remove(anime), untouched = setOf(fixtureValues(anime), null)),
                failures.single(),
            )
        }

    // W2: a failure made while nothing collects, as with no shell, waits for the next collector, and reaches one alone.
    @Test
    fun `a failure with nothing collecting it waits for the next collector, and is heard once`() =
        runTest {
            val s = subject()
            s.server.failingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            settle()
            val first = failures(s)
            val second = failures(s)
            settle()
            assertEquals(listOf(DataError.ServerError), (first + second).map { it.error })
            assertEquals(emptyList<WriteFailure>(), failures(s).also { settle() })
        }

    // W2: a held failure whose change the download it owes shows MAL made would only offer a Retry that does nothing.
    @Test
    fun `a failure nothing collected is dropped once a download shows MAL holds what its Retry would set`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.mal.unreadAnswers = 1
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            assertEquals(13, s.shownWatched(anime))

            val heard = failures(s)
            settle()
            assertEquals(emptyList<WriteFailure>(), heard)
        }

    // W2: a collector cut off after a failure was handed to it, before it could act on it, as a shell that is closing.
    @Test
    fun `a failure handed to a collector cut off before it heard it waits for the next`() =
        runTest {
            val s = subject()
            val queued = ArrayDeque<Runnable>()
            val held =
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        queued += block
                    }
                }

            fun runHeld() {
                while (queued.isNotEmpty()) queued.removeFirst().run()
            }
            val shell = CoroutineScope(held + Job())
            val cutOff = mutableListOf<WriteFailure>()
            shell.launch { s.list.observeWriteFailures().collect { cutOff += it } }
            runHeld()
            s.server.failingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            settle()
            assertTrue(queued.isNotEmpty())
            shell.cancel()
            runHeld()

            val next = failures(s)
            settle()
            assertEquals(emptyList<WriteFailure>(), cutOff)
            assertEquals(listOf(DataError.ServerError), next.map { it.error })
        }

    @Test
    fun `a failure nothing collected is dropped when its list ends`() =
        runTest {
            val s = subject()
            s.server.failingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            settle()
            s.session.value = Session.SignedOut
            settle()
            s.session.value = b
            settle()
            val heard = failures(s)
            settle()
            assertEquals(emptyList<WriteFailure>(), heard)
        }

    @Test
    fun `an added title shows at once and reaches the server`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.notOnListAiring
            val values = checkNotNull(fixtures.entryFor(FixtureAnime.premiereDate.id)).values
            s.list.write(ListWrite.Save(anime, values))
            assertEquals(
                values,
                s.list
                    .observeEntry(anime.id)
                    .first()
                    ?.values,
            )
            settle()
            assertEquals(values, s.server.entry(anime.id)?.values)
        }

    @Test
    fun `N9 send waits for the server and applies the step to the values as they are`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.list.write(ListWrite.MarkNextWatched(anime))

            val sent = s.list.send(ListWrite.MarkWatched(anime, 14))

            assertEquals(Outcome.Success(Unit), sent)
            assertEquals(listOf(13, 14), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(
                14,
                s.list
                    .observeEntry(anime.id)
                    .first()
                    ?.values
                    ?.watchedEpisodes,
            )
        }

    @Test
    fun `N9 a mark watched made in one sign-in's list is refused under another, and sends and changes nothing`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val made = ListWrite.MarkWatched(anime, 13, a.signIn)
            s.session.value = Session.SignedOut
            runCurrent()
            assertEquals(Outcome.Failure(DataError.ListEnded), s.list.send(made))
            s.session.value = b
            assertEquals(Outcome.Success(Unit), s.list.sync())
            val synced = s.server.requests.toList()

            assertEquals(Outcome.Failure(DataError.ListEnded), s.list.send(made))
            settle()

            assertEquals(synced, s.server.requests)
            assertEquals(12, s.shownWatched(anime))
            assertEquals(emptyList<WriteFailure>(), failures)
            // In its own list it is sent as any other.
            assertEquals(Outcome.Success(Unit), s.list.send(made.copy(madeIn = b.signIn)))
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `N9 send reports a failure and changes nothing`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.server.offline.value = true
            assertEquals(Outcome.Failure(DataError.NoConnection), s.list.send(ListWrite.MarkWatched(anime, 13)))
            assertEquals(
                12,
                s.list
                    .observeEntry(anime.id)
                    .first()
                    ?.values
                    ?.watchedEpisodes,
            )
            assertTrue(s.server.requests.isEmpty())
        }

    @Test
    fun `N9 send never reports success for a step that a later failing edit only showed`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactCaughtUp))
            val sent = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
            runCurrent()
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.server.failingWrites.value = true

            settle()

            assertEquals(Outcome.Failure(DataError.ServerError), sent.await())
            assertEquals(12, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
        }

    @Test
    fun `N9 send compares with the server's confirmed state`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.editOnWebsite(anime, 13)

            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 13)))

            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(13, s.serverWatched(anime))
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `N9 a sync that already brought the change does not raise the count again`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.editOnWebsite(anime, 13)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(13, s.shownWatched(anime))

            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 13)))
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 13)))

            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `a sync brings changes made on the website, removals included`() =
        runTest {
            val s = subject()
            val raised = FixtureAnime.exactToWatch
            val removed = FixtureAnime.droppedMovie
            val added = FixtureAnime.notOnListAiring
            val values = checkNotNull(fixtures.entryFor(FixtureAnime.premiereDate.id)).values
            s.editOnWebsite(raised, 15)
            s.editOnWebsite(removed, null)
            s.server.editOnWebsite(added, values)
            assertEquals(12, s.shownWatched(raised))
            assertEquals(fixtures.entryFor(removed.id), s.list.observeEntry(removed.id).first())

            assertEquals(Outcome.Success(Unit), s.list.sync())

            assertEquals(15, s.shownWatched(raised))
            assertNull(s.list.observeEntry(removed.id).first())
            assertEquals(
                values,
                s.list
                    .observeEntry(added.id)
                    .first()
                    ?.values,
            )
            assertEquals(
                s.server.entries().toSet(),
                s.list
                    .observeEntries()
                    .first()
                    .toSet(),
            )
        }

    // Section 2.2: a title removed on the website after the first page shifts the list, so the next page starts one later.
    @Test
    fun `a title a download in pages missed while the list shifted stays, and the title removed meanwhile goes next time`() =
        runTest {
            val s = subject()
            val inOrder = s.server.inTitleOrder()
            val removed = inOrder[0]
            val missed = inOrder[2]
            var pages = 0
            s.server.pageSize = 2
            s.server.beforePage = { if (++pages == 2) s.server.editOnWebsite(removed.anime, null) }

            assertEquals(Outcome.Success(Unit), s.list.sync())

            assertTrue(pages > 2)
            assertEquals(missed.values, s.shown(missed.anime.id)?.values)
            assertEquals(removed.values, s.shown(removed.anime.id)?.values)
            // MAL is asked about the one title the download did not bring, and about no other.
            assertEquals(1, s.mal.entryReads)

            assertEquals(Outcome.Success(Unit), s.list.sync())

            assertNull(s.shown(removed.anime.id))
            assertEquals(
                s.server.entries().toSet(),
                s.list
                    .observeEntries()
                    .first()
                    .toSet(),
            )
            assertEquals(2, s.mal.entryReads)
        }

    @Test
    fun `a title MAL no longer knows leaves the list at a sync`() =
        runTest {
            val s = subject()
            val withdrawn = FixtureAnime.droppedMovie
            s.server.withdraw(withdrawn.id)

            assertEquals(Outcome.Success(Unit), s.list.sync())

            assertNull(s.shown(withdrawn.id))
            assertEquals(1, s.mal.entryReads)
        }

    // A title whose check failed stays as stored and holds back nothing; the next sync asks about it again.
    @Test
    fun `a missing title MAL could not be asked about stays as stored, and the rest of the download is stored`() =
        runTest {
            val s = subject()
            val unanswered = FixtureAnime.droppedMovie
            val removed = FixtureAnime.plannedFinished
            val raised = FixtureAnime.exactToWatch
            s.editOnWebsite(unanswered, null)
            s.editOnWebsite(removed, null)
            s.editOnWebsite(raised, 15)
            s.mal.failingEntries = mapOf(unanswered.id to DataError.ServerError)
            val before = s.syncedAt()

            assertEquals(Outcome.Success(Unit), s.list.sync())

            assertEquals(fixtures.entryFor(unanswered.id), s.shown(unanswered.id))
            assertNull(s.shown(removed.id))
            assertEquals(15, s.shownWatched(raised))
            assertTrue(checkNotNull(s.syncedAt()) > checkNotNull(before))
            assertEquals(2, s.mal.entryReads)

            s.mal.failingEntries = emptyMap()
            assertEquals(Outcome.Success(Unit), s.list.sync())

            assertNull(s.shown(unanswered.id))
            assertEquals(
                s.server.entries().toSet(),
                s.list
                    .observeEntries()
                    .first()
                    .toSet(),
            )
            assertEquals(3, s.mal.entryReads)
        }

    // 2.3: a refusal or a lost connection ends the checks of the sync, and the titles not asked about wait for the next.
    @Test
    fun `MAL refusing a check ends the checks of that sync, and the next sync asks again`() =
        runTest {
            for (error in listOf(DataError.Refused, DataError.NoConnection)) {
                val s = subject()
                val removed =
                    fixtures.entries
                        .sortedBy { it.anime.id.value }
                        .take(2)
                        .map { it.anime }
                removed.forEach { s.editOnWebsite(it, null) }
                s.mal.failingEntries = mapOf(removed[0].id to error)

                assertEquals(Outcome.Success(Unit), s.list.sync())

                assertEquals(1, s.mal.entryReads)
                removed.forEach { assertEquals(fixtures.entryFor(it.id), s.shown(it.id)) }

                s.mal.failingEntries = emptyMap()
                assertEquals(Outcome.Success(Unit), s.list.sync())

                removed.forEach { assertNull(s.shown(it.id)) }
                assertEquals(3, s.mal.entryReads)
            }
        }

    // A failing entry endpoint costs two checks a sync, while one broken title among them holds back nothing.
    @Test
    fun `two failed checks in a row end the checks of that sync, and one failed check does not`() =
        runTest {
            for (failing in listOf(1, 4)) {
                val s = subject()
                val removed =
                    fixtures.entries
                        .sortedBy { it.anime.id.value }
                        .take(4)
                        .map { it.anime }
                removed.forEach { s.editOnWebsite(it, null) }
                s.mal.failingEntries = removed.take(failing).associate { it.id to DataError.ServerError }

                assertEquals(Outcome.Success(Unit), s.list.sync())

                assertEquals(if (failing == 1) 4 else 2, s.mal.entryReads)
                removed.forEachIndexed { i, anime -> assertEquals(i < failing, s.shown(anime.id) != null) }
            }
        }

    // A restart forgets which checks failed; its checks do not always start at the same titles, so broken ones block nothing.
    @Test
    fun `after restarts the titles whose check keeps failing do not hold back the others`() =
        runTest {
            val s = subject(checks = 2)
            val removed =
                fixtures.entries
                    .sortedBy { it.anime.id.value }
                    .take(4)
                    .map { it.anime }
            removed.forEach { s.editOnWebsite(it, null) }
            s.mal.failingEntries = removed.take(2).associate { it.id to DataError.ServerError }
            val random = Random(7)

            repeat(8) {
                val process = childScope()
                assertEquals(Outcome.Success(Unit), s.engine(process, random).sync())
                process.cancel()
            }

            removed.take(2).forEach { assertEquals(fixtures.entryFor(it.id), s.shown(it.id)) }
            removed.drop(2).forEach { assertNull(s.shown(it.id)) }
        }

    // A sign-out and another sign-in while the checks run: no title of the ended list is asked about under the new one.
    @Test
    fun `the checks of a sync stop when its list ends`() =
        runTest {
            val s = subject()
            val removed =
                fixtures.entries
                    .sortedBy { it.anime.id.value }
                    .take(2)
                    .map { it.anime }
            removed.forEach { s.editOnWebsite(it, null) }
            val sync = async { s.list.sync() }
            advanceTimeBy(2500.milliseconds)
            assertEquals(1, s.mal.entryReads)

            s.session.value = Session.SignedOut
            runCurrent()
            s.session.value = b
            runCurrent()
            settle()

            assertEquals(Outcome.Failure(DataError.SessionExpired), sync.await())
            assertEquals(listOf<Session?>(a), s.mal.readsUnder.toList())
        }

    // W2: a held failure whose Retry would still change what MAL holds is not taken for one MAL already made.
    @Test
    fun `a failure nothing collected stays held when a download shows other values than its Retry would set`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.server.editOnWebsite(anime, checkNotNull(s.server.entry(anime.id)).values.copy(score = 3))
            s.server.failingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            assertEquals(3, s.shown(anime.id)?.values?.score)
            assertEquals(12, s.shownWatched(anime))

            val heard = failures(s)
            settle()
            assertEquals(listOf(DataError.ServerError), heard.map { it.error })
        }

    // W2: a download that changed every value the Retry sets leaves it nothing to set.
    @Test
    fun `a failure nothing collected is dropped once a download shows MAL changed each value its Retry would set`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.editOnWebsite(anime, 20)
            s.server.failingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            assertEquals(20, s.shownWatched(anime))

            val heard = failures(s)
            settle()
            assertEquals(emptyList<WriteFailure>(), heard)
        }

    // A title MAL may have changed unseen, whose check then failed, is still sent every value an edit names.
    @Test
    fun `a title kept after a failed check stays marked as possibly changed by MAL`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val confirmed = checkNotNull(s.shown(anime.id)).values
            s.mal.failingEntries = mapOf(anime.id to DataError.ServerError)
            s.mal.unreadAnswers = 1
            s.mal.afterPut = { s.server.editOnWebsite(anime, null) }
            s.list.write(ListWrite.Save(anime, confirmed.copy(score = 3), setOf(ListField.Score)))
            settle()
            s.mal.afterPut = {}
            assertEquals(confirmed, s.shown(anime.id)?.values)
            assertEquals(1, s.mal.entryReads)

            s.server.editOnWebsite(anime, confirmed)
            assertTrue(s.list.write(ListWrite.Save(anime, confirmed, setOf(ListField.Score))) != null)
            settle()
            assertEquals(
                confirmed.carrying(ListField.Score),
                s.server.requests
                    .last()
                    .values,
            )
        }

    // A user who removed many titles on the website: each sync asks about a few, and none is asked twice.
    @Test
    fun `many titles removed on the website leave the list over a few syncs, a capped number each`() =
        runTest {
            val s = subject(checks = 3)
            val removed = fixtures.entries.take(7).map { it.anime }
            removed.forEach { s.editOnWebsite(it, null) }

            val left =
                (1..3).map {
                    assertEquals(Outcome.Success(Unit), s.list.sync())
                    removed.count { s.shown(it.id) != null }
                }

            assertEquals(listOf(4, 1, 0), left)
            assertEquals(7, s.mal.entryReads)
            assertEquals(
                s.server.entries().toSet(),
                s.list
                    .observeEntries()
                    .first()
                    .toSet(),
            )
        }

    // Titles whose check keeps failing are asked after the others, so they never use up every sync's checks.
    @Test
    fun `titles whose check keeps failing hold back no other title`() =
        runTest {
            val s = subject(checks = 2)
            val removed =
                fixtures.entries
                    .sortedBy { it.anime.id.value }
                    .take(4)
                    .map { it.anime }
            removed.forEach { s.editOnWebsite(it, null) }
            s.mal.failingEntries = removed.take(2).associate { it.id to DataError.ServerError }

            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(Outcome.Success(Unit), s.list.sync())

            removed.take(2).forEach { assertEquals(fixtures.entryFor(it.id), s.shown(it.id)) }
            removed.drop(2).forEach { assertNull(s.shown(it.id)) }
        }

    @Test
    fun `W4 a sync never reverts an edit made while it was running`() =
        runTest {
            val s = subject()
            val edited = FixtureAnime.exactToWatch
            val added = FixtureAnime.notOnListAiring
            val removed = FixtureAnime.droppedMovie
            val other = FixtureAnime.exactCaughtUp
            val values = checkNotNull(fixtures.entryFor(FixtureAnime.premiereDate.id)).values
            s.editOnWebsite(other, 9)

            val sync = async { s.list.sync() }
            advanceTimeBy(500.milliseconds)
            s.list.write(ListWrite.MarkNextWatched(edited))
            s.list.write(ListWrite.Save(added, values))
            s.list.write(ListWrite.Remove(removed))
            advanceTimeBy(1100.milliseconds)
            assertEquals(13, s.serverWatched(edited))

            assertEquals(Outcome.Success(Unit), sync.await())
            assertEquals(1, s.server.listDownloads)
            assertEquals(13, s.shownWatched(edited))
            assertEquals(
                values,
                s.list
                    .observeEntry(added.id)
                    .first()
                    ?.values,
            )
            assertNull(s.list.observeEntry(removed.id).first())
            assertEquals(9, s.shownWatched(other))
        }

    @Test
    fun `W4 a sync does not revert an earlier edit whose request completed while it ran`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.server.writeLatency = { 2.seconds }
            s.list.write(ListWrite.MarkNextWatched(anime))
            advanceTimeBy(100.milliseconds)

            val sync = async { s.list.sync() }
            settle()

            assertEquals(Outcome.Success(Unit), sync.await())
            assertEquals(13, s.serverWatched(anime))
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `W6 one list sync runs at a time, and calls made while one runs share one follow-up`() =
        runTest {
            val s = subject()
            val syncs = List(3) { async { s.list.sync() } }
            advanceTimeBy(2500.milliseconds)
            assertEquals(1, s.server.listDownloads)
            settle()
            syncs.forEach { assertEquals(Outcome.Success(Unit), it.await()) }
            assertEquals(2, s.server.listDownloads)

            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(3, s.server.listDownloads)
        }

    @Test
    fun `a sync requested while one runs shows a website change made after the running one downloaded`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val first = async { s.list.sync() }
            advanceTimeBy(1500.milliseconds)
            assertEquals(1, s.server.listDownloads)
            s.editOnWebsite(anime, 20)

            assertEquals(Outcome.Success(Unit), s.list.sync())

            assertEquals(Outcome.Success(Unit), first.await())
            assertEquals(20, s.shownWatched(anime))
        }

    // The scope's end reaches its children one at a time: the sync a caller of the same scope joined may end first.
    @OptIn(InternalCoroutinesApi::class)
    @Test
    fun `a sync in the engine's own scope ends cancelled with it, also when the sync it waits for has ended first`() =
        runTest {
            val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
            val s = subject(scope = scope)
            val before =
                scope.coroutineContext.job.children
                    .toSet()
            var work = emptyList<Job>()
            lateinit var sync: Deferred<Outcome<Unit>>
            var raced = false
            scope.coroutineContext.job.invokeOnCompletion(onCancelling = true) {
                work.forEach { it.cancel() }
                testScheduler.runCurrent()
                raced = sync.isCompleted
            }
            sync = scope.async { s.list.sync() }
            runCurrent()
            work =
                scope.coroutineContext.job.children
                    .filter { it !in before && it !== sync }
                    .toList()
            assertTrue(work.isNotEmpty())

            scope.cancel()
            runCurrent()

            assertTrue("the sync ended before the scope's end reached it", raced)
            assertTrue("${sync.getCompletionExceptionOrNull()}", sync.getCompletionExceptionOrNull() is CancellationException)
        }

    // The same for a write, whose store call the scope's end cuts while the write still waits for it.
    @OptIn(InternalCoroutinesApi::class)
    @Test
    fun `a write in the engine's own scope ends cancelled with it, also when its store call has ended first`() =
        runTest {
            val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
            val s = subject(scope = scope, scopedStore = true)
            val before =
                scope.coroutineContext.job.children
                    .toSet()
            var work = emptyList<Job>()
            lateinit var write: Deferred<ListChange?>
            var raced = false
            scope.coroutineContext.job.invokeOnCompletion(onCancelling = true) {
                work.forEach { it.cancel() }
                testScheduler.runCurrent()
                raced = write.isCompleted
            }
            write = scope.async { s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch)) }
            runCurrent()
            work =
                scope.coroutineContext.job.children
                    .filter { it !in before && it !== write }
                    .toList()
            assertTrue(work.isNotEmpty())

            scope.cancel()
            runCurrent()

            assertTrue("the write ended before the scope's end reached it", raced)
            assertTrue("${write.getCompletionExceptionOrNull()}", write.getCompletionExceptionOrNull() is CancellationException)
        }

    @Test
    fun `once the scope has ended, waiting calls fail and shown edits return to the server's state`() =
        runTest {
            val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
            val s = subject(scope = scope)
            val anime = FixtureAnime.exactToWatch
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactCaughtUp))
            s.list.write(ListWrite.MarkNextWatched(anime))
            val sent = async { runCatching { s.list.send(ListWrite.MarkWatched(anime, 14)) } }
            runCurrent()
            assertEquals(13, s.shownWatched(anime))

            scope.cancel()
            runCurrent()

            assertTrue(sent.await().exceptionOrNull() is IllegalStateException)
            assertEquals(12, s.shownWatched(anime))
            assertNull(s.local.state().syncedAt)
            assertEquals(fixtures.entryFor(FixtureAnime.exactCaughtUp.id), s.list.observeEntry(FixtureAnime.exactCaughtUp.id).first())
            assertTrue(runCatching { s.list.write(ListWrite.MarkNextWatched(anime)) }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { s.list.send(ListWrite.MarkWatched(anime, 13)) }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { s.list.sync() }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { s.engine(scope) }.exceptionOrNull() is IllegalStateException)
            assertEquals(emptyList<ListRequest>(), s.server.requests)
        }

    @Test
    fun `signed out, writes and sends reach no server`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.session.value = Session.SignedOut

            assertEquals(emptyList<ListEntry>(), s.list.observeEntries().first())
            assertNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertEquals(Outcome.Failure(DataError.SessionExpired), s.list.send(ListWrite.MarkWatched(anime, 13)))
            assertEquals(Outcome.Failure(DataError.SessionExpired), s.list.sync())
            settle()

            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(0, s.server.listDownloads)
            assertEquals(0, s.mal.entryReads)
            assertEquals(listOf(failed(DataError.SessionExpired, ListWrite.MarkNextWatched(anime), list = null)), failures)
        }

    @Test
    fun `an edit waiting when the user signs out is not sent and reports no failure`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            s.session.value = Session.SignedOut
            settle()
            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(emptyList<WriteFailure>(), failures)
        }

    @Test
    fun `a failed removal keeps the entry's place in the list`() =
        runTest {
            val s = subject()
            val before = s.list.observeEntries().first()
            s.server.offline.value = true
            s.list.write(ListWrite.Remove(FixtureAnime.exactCaughtUp))
            settle()
            assertEquals(before, s.list.observeEntries().first())
        }

    @Test
    fun `Undo of an edit whose request fails still reports the failure, with a Retry equal to the server's state`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val before = checkNotNull(fixtures.entryFor(anime.id))
            s.server.failingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.Save(anime, before.values))
            settle()

            assertEquals(
                listOf(
                    failed(
                        DataError.ServerError,
                        ListWrite.Save(anime, before.values, setOf(ListField.WatchedEpisodes)),
                        untouched = setOf(before.values, before.values.copy(watchedEpisodes = 13)),
                    ),
                ),
                failures,
            )
            assertEquals(12, s.shownWatched(anime))
            assertEquals(listOf(13), s.server.requests.map { it.values?.watchedEpisodes })
        }

    @Test
    fun `refused writes fail like any other`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            s.server.refusing.value = true
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            settle()
            assertEquals(DataError.Refused, failures.single().error)
            assertEquals(Outcome.Failure(DataError.Refused), s.list.sync())
        }

    @Test
    fun `an edit handed to an idle worker returns to the server's state when the scope ends`() =
        runTest {
            val scope = childScope()
            val s = subject(scope = scope)
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            runCurrent()

            s.list.write(ListWrite.MarkNextWatched(anime))
            scope.cancel()
            runCurrent()

            assertEquals(12, s.shownWatched(anime))
            assertEquals(12, s.serverWatched(anime))
            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(emptyList<WriteFailure>(), failures)
        }

    @Test
    fun `a send handed to an idle worker fails when the scope ends`() =
        runTest {
            val scope = childScope()
            val s = subject(scope = scope)
            runCurrent()

            val sent =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { s.list.send(ListWrite.MarkWatched(FixtureAnime.exactToWatch, 13)) }
                }
            scope.cancel()
            runCurrent()

            assertTrue(sent.isCompleted)
            assertTrue(sent.await().exceptionOrNull() is IllegalStateException)
            assertEquals(emptyList<ListRequest>(), s.server.requests)
        }

    @Test
    fun `W2 under an unconfined dispatcher a failed write returns to the server's state`() =
        runTest(UnconfinedTestDispatcher()) {
            val s = subject(latency = Duration.ZERO)
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.server.failingWrites.value = true

            s.list.write(ListWrite.MarkNextWatched(anime))

            assertEquals(12, s.shownWatched(anime))
            assertEquals(12, s.serverWatched(anime))
            assertEquals(DataError.ServerError, failures.single().error)
        }

    @Test
    fun `W5 under an unconfined dispatcher a successful write is not left out of later syncs`() =
        runTest(UnconfinedTestDispatcher()) {
            val s = subject(latency = Duration.ZERO)
            val anime = FixtureAnime.exactToWatch

            s.list.write(ListWrite.MarkNextWatched(anime))
            assertEquals(13, s.serverWatched(anime))
            s.editOnWebsite(anime, 20)

            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(20, s.shownWatched(anime))
        }

    @Test
    fun `N9 send fails for a title no longer on the list`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.editOnWebsite(anime, null)

            assertEquals(Outcome.Failure(DataError.NotFound), s.list.send(ListWrite.MarkWatched(anime, 13)))
            assertEquals(
                Outcome.Failure(DataError.NotFound),
                s.list.send(ListWrite.MarkWatched(FixtureAnime.notOnListAiring, 1)),
            )
            assertEquals(emptyList<ListRequest>(), s.server.requests)
        }

    @Test
    fun `N9 send fails rather than jump the count over unseen episodes`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch

            assertEquals(Outcome.Failure(DataError.InvalidRequest), s.list.send(ListWrite.MarkWatched(anime, 15)))

            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(12, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
        }

    @Test
    fun `a sync running when the user signs out does not report success`() =
        runTest {
            val s = subject()
            val sync = async { s.list.sync() }
            advanceTimeBy(1500.milliseconds)
            s.session.value = Session.SignedOut
            assertEquals(Outcome.Failure(DataError.SessionExpired), sync.await())
        }

    @Test
    fun `write returns the entry before and after a step, a save and a removal, and null when it changed nothing`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val before = checkNotNull(fixtures.entryFor(anime.id))

            val step = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertEquals(before, step.before)
            assertEquals(before.values.copy(watchedEpisodes = 13), step.after?.values)
            assertTrue(step.stepped)

            val onHold = before.values.copy(status = ListStatus.OnHold)
            val save = checkNotNull(s.list.write(ListWrite.Save(anime, onHold)))
            assertEquals(step.after, save.before)
            assertEquals(onHold, save.after?.values)
            assertEquals(s.shown(anime.id), save.after)
            assertFalse(save.stepped)
            assertNull(s.list.write(ListWrite.Save(anime, onHold)))

            val removal = checkNotNull(s.list.write(ListWrite.Remove(anime)))
            assertEquals(save.after, removal.before)
            assertNull(removal.after)
            assertNull(s.list.write(ListWrite.Remove(anime)))
            assertNull(s.list.write(ListWrite.MarkNextWatched(anime)))

            val added = checkNotNull(s.list.write(ListWrite.Save(anime, before.values)))
            assertNull(added.before)
            assertEquals(before.values, added.after?.values)
        }

    @Test
    fun `a write is applied whole and sent although its caller is cancelled meanwhile`() =
        runTest {
            val s = subject(slowStore = true)
            val anime = FixtureAnime.exactToWatch
            val caller = launch { s.list.write(ListWrite.MarkNextWatched(anime)) }
            advanceTimeBy(STORE_TIME * 1.5)

            caller.cancel()
            settle()

            assertEquals(13, s.shownWatched(anime))
            assertEquals(13, s.serverWatched(anime))
        }

    @Test
    fun `W5 an edit whose request died with its process is back at the confirmed values at the next start, and the list is synced`() =
        runTest {
            val process = childScope()
            val s = subject(scope = process)
            val confirmed = FixtureAnime.exactToWatch
            val added = FixtureAnime.notOnListAiring
            val removed = FixtureAnime.droppedMovie
            val values = checkNotNull(fixtures.entryFor(FixtureAnime.premiereDate.id)).values
            s.list.write(ListWrite.MarkNextWatched(confirmed))
            s.list.write(ListWrite.Save(added, values))
            s.list.write(ListWrite.Remove(removed))
            advanceTimeBy(1500.milliseconds)
            assertEquals(
                listOf(ListRequest(confirmed.id, s.shown(confirmed.id)?.values?.carrying(ListField.WatchedEpisodes))),
                s.server.requests,
            )

            // The store as the process left it, and MAL having taken the request whose answer never came.
            kill(s, process)
            s.server.editOnWebsite(added, values)
            val restarted = s.engine(backgroundScope)

            assertNull(restarted.observeEntry(added.id).first())
            assertEquals(fixtures.entryFor(removed.id), restarted.observeEntry(removed.id).first())
            assertEquals(
                13,
                restarted
                    .observeEntry(confirmed.id)
                    .first()
                    ?.values
                    ?.watchedEpisodes,
            )
            assertEquals(0, s.server.listDownloads)

            settle()
            assertEquals(1, s.server.listDownloads)
            assertEquals(
                values,
                restarted
                    .observeEntry(added.id)
                    .first()
                    ?.values,
            )
            assertEquals(s.server.entries().toSet(), restarted.observeEntries().first().toSet())
        }

    // Section 2.3: a sync the engine starts itself is work nobody asked for, in a process with no screen too.
    @Test
    fun `W5 the sync a start owes waits for the end of MAL's refusal, extended or not, and is not made after one that was asked for`() =
        runTest {
            for (asked in listOf(false, true)) {
                val process = childScope()
                val s = subject(scope = process)
                val anime = FixtureAnime.exactToWatch
                s.server.latency = 1.minutes
                s.list.write(ListWrite.MarkNextWatched(anime))
                runCurrent()
                kill(s, process)
                s.server.latency = 1.seconds
                s.server.leftAloneFor = 10.minutes
                val before = s.server.listDownloads

                val restarted = s.engine(backgroundScope)
                assertEquals(
                    12,
                    restarted
                        .observeEntry(anime.id)
                        .first()
                        ?.values
                        ?.watchedEpisodes,
                )
                advanceTimeBy(9.minutes)
                runCurrent()
                assertEquals(before, s.server.listDownloads)
                assertNull(restarted.observeSyncedAt().first())
                // MAL refused again meanwhile: the end the sync first waited for passes with nothing sent.
                advanceTimeBy(2.minutes)
                runCurrent()
                assertEquals(before, s.server.listDownloads)

                // What a screen asks for is sent during the refusal, and ends what was owed.
                if (asked) assertEquals(Outcome.Success(Unit), restarted.sync())
                s.server.leftAloneFor = Duration.ZERO
                advanceTimeBy(10.minutes)
                settle()
                assertEquals(before + 1, s.server.listDownloads)
                assertTrue(restarted.observeSyncedAt().first() != null)
            }
        }

    @Test
    fun `W5 a start after every request was answered changes nothing and syncs nothing`() =
        runTest {
            val process = childScope()
            val s = subject(scope = process)
            val anime = FixtureAnime.exactToWatch
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.Remove(FixtureAnime.droppedMovie))
            settle()
            s.server.failingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactCaughtUp))
            settle()

            val left = s.local.readAll() to s.local.state()
            val downloads = s.server.listDownloads
            process.cancel()
            runCurrent()
            assertEquals(left, s.local.readAll() to s.local.state())
            val restarted = s.engine(backgroundScope)
            val shown = restarted.observeEntries().first()
            settle()

            assertEquals(s.server.entries().toSet(), shown.toSet())
            assertEquals(shown, restarted.observeEntries().first())
            assertEquals(downloads, s.server.listDownloads)
        }

    @Test
    fun `W8 a write that failed offline is not sent when the connection is back`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.server.offline.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()

            s.server.offline.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            settle()

            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(12, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
        }

    @Test
    fun `W2 a failure after an answered request returns to the value MAL confirmed meanwhile`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.MarkNextWatched(anime))
            val shown = checkNotNull(s.shown(anime.id)).values
            advanceTimeBy(1500.milliseconds)
            assertEquals(13, s.serverWatched(anime))

            s.server.failingWrites.value = true
            settle()

            assertEquals(13, s.shownWatched(anime))
            val untouched = setOf(shown.copy(watchedEpisodes = 13), shown)
            assertEquals(
                listOf(
                    failed(DataError.ServerError, ListWrite.Save(anime, shown, setOf(ListField.WatchedEpisodes)), untouched = untouched),
                ),
                failures,
            )
        }

    @Test
    fun `a failed addition does not stay on the list, and Retry adds the title`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.notOnListAiring
            val values = checkNotNull(fixtures.entryFor(FixtureAnime.premiereDate.id)).values
            s.server.offline.value = true

            s.list.write(ListWrite.Save(anime, values))
            assertEquals(values, s.shown(anime.id)?.values)
            settle()

            assertNull(s.shown(anime.id))
            assertEquals(listOf(failed(DataError.NoConnection, ListWrite.Save(anime, values), untouched = setOf(null, values))), failures)
            s.server.offline.value = false
            s.list.write(failures.single().retry)
            settle()
            assertEquals(values, s.server.entry(anime.id)?.values)
            assertEquals(values, s.shown(anime.id)?.values)
        }

    @Test
    fun `W5 a title whose write failed is in the next sync`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.server.failingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()

            s.server.failingWrites.value = false
            s.editOnWebsite(anime, 20)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(20, s.shownWatched(anime))
        }

    @Test
    fun `a write MAL made whose answer could not be read returns to MAL's last confirmed values until a download that follows shows it`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.mal.unreadAnswers = 1
            s.list.write(ListWrite.MarkNextWatched(anime))
            val shown = checkNotNull(s.shown(anime.id)).values
            advanceTimeBy(1500.milliseconds)

            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
            assertNull(s.syncedAt())
            val untouched = setOf(fixtureValues(anime), shown)
            assertEquals(
                listOf(
                    failed(DataError.ServerError, ListWrite.Save(anime, shown, setOf(ListField.WatchedEpisodes)), untouched = untouched),
                ),
                failures,
            )
            settle()

            assertEquals(13, s.shownWatched(anime))
            assertEquals(1, s.server.listDownloads)
            assertEquals(fixtures.now, s.syncedAt())
            s.list.write(failures.single().retry)
            settle()
            assertEquals(1, s.server.requests.size)
        }

    @Test
    fun `ambiguous write read-back survives for its owner and drops on replacement`() =
        runTest {
            for (replace in listOf(false, true)) {
                val s = subject()
                val anime = FixtureAnime.exactToWatch
                val checking = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                s.mal.beforeRefusalCheck = {
                    checking.complete(Unit)
                    release.await()
                }
                s.mal.unreadAnswers = 1
                s.list.write(ListWrite.MarkNextWatched(anime, madeIn = a.signIn))
                advanceTimeBy(1500.milliseconds)
                assertTrue(checking.isCompleted)
                assertEquals(13, s.serverWatched(anime))
                assertEquals(12, s.shownWatched(anime))
                if (replace) {
                    s.session.value = b
                    runCurrent()
                    assertEquals(b.signIn, s.store.state().owner)
                }
                release.complete(Unit)
                settle()
                assertEquals(if (replace) emptyList() else listOf(a), s.mal.fetchesUnder)
                assertEquals(if (replace) null else 13, s.shownWatched(anime))
            }
        }

    @Test
    fun `a held title query cannot label replacement storage rows with its original owner`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val query = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            s.local.beforeOwnedQuery = {
                query.complete(Unit)
                release.await()
            }
            val seen = mutableListOf<OwnedEntries>()
            backgroundScope.launch { s.list.observeOwnedEntriesOf(setOf(anime.id)).collect { seen += it } }
            runCurrent()
            assertTrue(query.isCompleted)
            val other = checkNotNull(s.server.entry(anime.id)).let { it.copy(values = it.values.copy(watchedEpisodes = 5)) }
            s.store.clear(b.signIn)
            s.store.add(anime, StoredEntry.settled(other.record))
            release.complete(Unit)
            settle()
            assertTrue(seen.isEmpty())
            s.session.value = b
            settle()
            assertEquals(b.signIn, seen.single().owner)
            assertEquals(listOf(other), seen.single().entries)
        }

    @Test
    fun `the download owed after an unreadable answer stays owed, also in the store, until one succeeds`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.mal.unreadAnswers = 1
            s.mal.afterPut = { s.server.offline.value = true }
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()

            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
            assertNull(s.syncedAt())
            assertNull(s.local.state().syncedAt)
            s.server.offline.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `a write MAL refused asks for no download`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            s.server.refusingWrites.value = true
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            settle()

            assertEquals(listOf(DataError.Refused), failures.map { it.error })
            assertEquals(0, s.server.listDownloads)
            assertEquals(seededAt, s.syncedAt())
            assertEquals(seededAt, s.local.state().syncedAt)
        }

    @Test
    fun `a write that failed offline owes a download until one succeeds`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.server.offline.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()

            assertEquals(listOf(DataError.NoConnection), failures.map { it.error })
            assertNull(s.syncedAt())
            assertNull(s.local.state().syncedAt)
            s.server.offline.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(fixtures.now, s.local.state().syncedAt)
            assertEquals(12, s.shownWatched(anime))
        }

    @Test
    fun `a write MAL made before the connection dropped is shown by the download it owes`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.mal.unreadAnswers = 1
            s.mal.unreadAs = DataError.NoConnection
            s.mal.afterPut = { s.server.offline.value = true }
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()

            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
            assertNull(s.local.state().syncedAt)
            s.server.offline.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `a download that began before the write failed does not end the download it owes`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.server.writeLatency = { 500.milliseconds }
            s.mal.unreadAnswers = 1
            val running = async { s.list.sync() }
            runCurrent()
            s.list.write(ListWrite.MarkNextWatched(anime))
            // The running download ends at 2 s; the one the failure owes follows it and is still asking at 2.5 s.
            advanceTimeBy(2500.milliseconds)
            assertEquals(Outcome.Success(Unit), running.await())
            s.server.offline.value = true
            settle()

            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
            assertNull(s.syncedAt())
            assertNull(s.local.state().syncedAt)
            s.server.offline.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(13, s.shownWatched(anime))
            assertEquals(fixtures.now, s.local.state().syncedAt)
        }

    @Test
    fun `N9 a send whose answer cannot be read owes a download that shows what MAL made`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.mal.unreadAnswers = 1
            assertEquals(Outcome.Failure(DataError.ServerError), s.list.send(ListWrite.MarkWatched(anime, 13)))
            assertNull(s.local.state().syncedAt)
            settle()

            assertEquals(13, s.serverWatched(anime))
            assertEquals(13, s.shownWatched(anime))
            assertEquals(fixtures.now, s.syncedAt())
        }

    @Test
    fun `edits and sends waiting at a sign-out are never sent, also after the next sign-in`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            repeat(3) { s.list.write(ListWrite.MarkNextWatched(anime)) }
            val sent = async { s.list.send(ListWrite.MarkWatched(FixtureAnime.oneShortOfTotal, 12)) }
            advanceTimeBy(500.milliseconds)

            s.session.value = Session.SignedOut
            runCurrent()
            s.session.value = b
            settle()

            assertEquals(
                listOf(
                    ListRequest(
                        anime.id,
                        s.server
                            .entry(anime.id)
                            ?.values
                            ?.carrying(ListField.WatchedEpisodes),
                    ),
                ),
                s.server.requests,
            )
            assertEquals(Outcome.Failure(DataError.SessionExpired), sent.await())
            assertEquals(0, s.mal.entryReads)
            assertNull(s.shown(anime.id))
            assertEquals(emptyList<WriteFailure>(), failures)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `N9 a send whose read spans a sign-out and a sign-in writes nothing`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val sent = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
            advanceTimeBy(500.milliseconds)

            s.session.value = Session.SignedOut
            runCurrent()
            s.session.value = b
            settle()

            assertEquals(Outcome.Failure(DataError.SessionExpired), sent.await())
            assertEquals(emptyList<ListRequest>(), s.server.requests)
        }

    @Test
    fun `a sync across a sign-out and a sign-in stores nothing it downloaded`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.editOnWebsite(anime, 20)
            val sync = async { s.list.sync() }
            advanceTimeBy(1500.milliseconds)
            assertEquals(1, s.server.listDownloads)

            s.session.value = Session.SignedOut
            runCurrent()
            s.session.value = b

            assertEquals(Outcome.Failure(DataError.SessionExpired), sync.await())
            assertEquals(emptyList<ListEntry>(), s.list.observeEntries().first())
            assertEquals(emptyMap<AnimeId, StoredEntry>(), s.local.readAll())
        }

    @Test
    fun `a client of MAL that throws fails the one call as a server error, reports it, and the list goes on`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val bug = IllegalStateException("MAL's client failed")
            s.mal.throwing = bug

            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            assertEquals(12, s.shownWatched(anime))
            assertEquals(DataError.ServerError, failures.single().error)
            // The write and the download it owes.
            assertEquals(listOf(bug, bug), s.unexpected)
            assertEquals(Outcome.Failure(DataError.ServerError), s.list.sync())
            assertEquals(Outcome.Failure(DataError.ServerError), s.list.send(ListWrite.MarkWatched(anime, 13)))
            assertEquals(listOf(bug, bug, bug, bug), s.unexpected)

            s.mal.throwing = null
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            assertEquals(13, s.serverWatched(anime))
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `a client of MAL that lets a lost connection escape fails the call as no connection, unreported`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            s.mal.throwing = UnknownHostException("myanimelist.net")

            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            settle()
            assertEquals(DataError.NoConnection, failures.single().error)
            assertEquals(Outcome.Failure(DataError.NoConnection), s.list.sync())
            assertEquals(emptyList<Throwable>(), s.unexpected)
        }

    @Test
    fun `a client of MAL that throws once the user signed out fails the call as an expired session, unreported`() =
        runTest {
            val s = subject()
            val sync = async { s.list.sync() }
            advanceTimeBy(500.milliseconds)

            s.session.value = Session.SignedOut
            s.mal.throwing = IllegalStateException("No token")
            settle()

            assertEquals(Outcome.Failure(DataError.SessionExpired), sync.await())
            assertEquals(emptyList<Throwable>(), s.unexpected)
        }

    @Test
    fun `a store that throws fails the one call as a storage error, and the list goes on`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.local.throwing = true
            val seen = observe(s)

            assertNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            runCurrent()
            assertEquals(listOf(failed(DataError.StorageError, ListWrite.MarkNextWatched(anime))), failures)
            assertEquals(emptyList<List<ListEntry>>(), seen)

            s.local.throwing = false
            settle()
            assertEquals(12, seen.watched(anime))
            s.local.throwing = true
            assertEquals(Outcome.Failure(DataError.StorageError), s.list.sync())

            s.local.throwing = false
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            assertEquals(listOf(13), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(13, seen.watched(anime))
            assertTrue(s.unexpected.isNotEmpty())
            assertTrue(s.unexpected.all { it.message == "The store cannot be opened" })
        }

    @Test
    fun `a store that fails under an answer drops the waiting edits and offers Retry of the last one`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.MarkNextWatched(anime))
            val shown = checkNotNull(s.shown(anime.id)).values

            s.local.throwing = true
            advanceTimeBy(1500.milliseconds)
            s.local.throwing = false
            settle()

            assertEquals(listOf(13), s.server.requests.map { it.values?.watchedEpisodes })
            val untouched = setOf(fixtureValues(anime), shown.copy(watchedEpisodes = 13))
            assertEquals(
                listOf(
                    failed(DataError.StorageError, ListWrite.Save(anime, shown, setOf(ListField.WatchedEpisodes)), untouched = untouched),
                ),
                failures,
            )
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(13, s.shownWatched(anime))
        }

    // Without the store, the values the lost request found and sent stand in for what MAL confirmed.
    @Test
    fun `a Retry of a request lost while the store could not be read leaves a count a send wrote since`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.local.throwing = true
            advanceTimeBy(1500.milliseconds)
            s.local.throwing = false
            settle()
            assertEquals(Outcome.Success(Unit), s.list.sync())
            // Whether MAL made the lost request depends on the store, so the sends go on from what it holds.
            while (checkNotNull(s.serverWatched(anime)) < 15) {
                assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, checkNotNull(s.serverWatched(anime)) + 1)))
            }
            val requests = s.server.requests.size

            assertNull(s.list.write(failures.single().retry))
            settle()
            assertEquals(requests, s.server.requests.size)
            assertEquals(15, s.serverWatched(anime))
        }

    @Test
    fun `a store whose write fails under an answer owes a download that shows what MAL made, and Retry sends the last edit`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.MarkNextWatched(anime))
            val shown = checkNotNull(s.shown(anime.id)).values

            s.server.failingLoads.value = true
            s.local.writesToFail = 1
            settle()
            assertEquals(13, s.serverWatched(anime))
            assertEquals(12, s.shownWatched(anime))
            assertNull(s.syncedAt())

            s.server.failingLoads.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(13, s.shownWatched(anime))
            assertFalse(checkNotNull(s.local.read(anime.id)?.entry).unconfirmed)
            val untouched = setOf(fixtureValues(anime), shown.copy(watchedEpisodes = 13))
            assertEquals(
                listOf(
                    failed(DataError.StorageError, ListWrite.Save(anime, shown, setOf(ListField.WatchedEpisodes)), untouched = untouched),
                ),
                failures,
            )
            s.list.write(failures.single().retry)
            settle()
            assertEquals(listOf(13, 14), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(14, s.shownWatched(anime))
        }

    @Test
    fun `Retry after a rollback the store could not make sends the edit`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.MarkNextWatched(anime))
            runCurrent()

            s.local.throwing = true
            advanceTimeBy(1500.milliseconds)
            s.local.throwing = false
            settle()
            assertEquals(13, s.shownWatched(anime))

            s.list.write(failures.single().retry)
            settle()
            assertEquals(listOf(13, 14), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(14, s.shownWatched(anime))
            assertFalse(checkNotNull(s.local.read(anime.id)?.entry).unconfirmed)
        }

    @Test
    fun `on a full disk, where reads work and writes fail, a Retry that cannot be stored reports its failure again`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.MarkNextWatched(anime))

            s.local.failingWrites = true
            advanceTimeBy(1500.milliseconds)
            runCurrent()
            assertEquals(DataError.StorageError, failures.single().error)

            assertNull(s.list.write(failures.single().retry))
            runCurrent()
            assertEquals(listOf(DataError.StorageError, DataError.StorageError), failures.map { it.error })
            assertEquals(failures[0].retry, failures[1].retry)

            s.local.failingWrites = false
            s.list.write(failures.last().retry)
            settle()
            assertEquals(listOf(13, 14), s.server.requests.map { it.values?.watchedEpisodes })
        }

    @Test
    fun `W5 a restore the store failed at start is tried again at the next use, and the list is still synced`() =
        runTest {
            val process = childScope()
            val s = subject(scope = process)
            val anime = FixtureAnime.exactToWatch
            s.list.write(ListWrite.MarkNextWatched(anime))
            runCurrent()
            kill(s, process)

            s.local.throwing = true
            val restarted = s.engine(backgroundScope)
            val seen = mutableListOf<List<ListEntry>>()
            backgroundScope.launch { restarted.observeEntries().collect { seen += it } }
            runCurrent()
            s.local.throwing = false
            settle()

            assertEquals(12, seen.watched(anime))
            assertEquals(1, s.server.listDownloads)
        }

    @Test
    fun `N9 a send whose write spans a sign-out and a sign-in stores nothing`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val sent = async { s.list.send(ListWrite.MarkWatched(anime, 13)) }
            advanceTimeBy(1500.milliseconds)
            assertEquals(1, s.mal.entryReads)

            s.session.value = Session.SignedOut
            runCurrent()
            s.session.value = b
            settle()

            sent.await()
            assertEquals(13, s.serverWatched(anime))
            assertEquals(emptyMap<AnimeId, StoredEntry>(), s.local.readAll())
        }

    @Test
    fun `a store that cannot be read is tried three times, then the list ends with a storage error, and a new observer tries again`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.local.throwing = true
            var ended: DataException? = null
            backgroundScope.launch {
                try {
                    s.list.observeEntries().collect {}
                } catch (e: DataException) {
                    ended = e
                }
            }
            advanceTimeBy(10.minutes)
            runCurrent()

            assertEquals(3, s.local.subscriptions)
            assertEquals(DataError.StorageError, ended?.error)
            assertTrue(s.unexpected.isNotEmpty())

            s.local.throwing = false
            assertEquals(12, s.shownWatched(anime))
        }

    @Test
    fun `the engine's scope ending during a write is not a storage error, and nothing is reported`() =
        runTest {
            val process = childScope()
            val s = subject(scope = process)
            val failures = failures(s)
            val gate = CompletableDeferred<Unit>()
            s.local.writeGate = gate
            val written = async { runCatching { s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch)) } }
            runCurrent()

            process.cancel()
            gate.completeExceptionally(CancellationException("The database is closed"))
            runCurrent()

            assertTrue(written.await().exceptionOrNull() is IllegalStateException)
            assertEquals(emptyList<WriteFailure>(), failures)
            assertEquals(emptyList<Throwable>(), s.unexpected)
        }

    @Test
    fun `an exception of the engine's own in a write reaches its caller and is no storage error`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            s.clock.throwing = true

            val written = runCatching { s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch)) }
            runCurrent()

            assertEquals("The engine failed", written.exceptionOrNull()?.message)
            assertEquals(emptyList<WriteFailure>(), failures)
            assertEquals(emptyList<Throwable>(), s.unexpected)
        }

    @Test
    fun `an exception of the engine's own in its background work is reported, fails that call, and the list goes on`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.clock.throwing = true
            val sent = async { runCatching { s.list.send(ListWrite.MarkWatched(anime, 13)) } }
            advanceTimeBy(1500.milliseconds)
            s.clock.throwing = false

            assertEquals("The engine failed", sent.await().exceptionOrNull()?.message)
            assertEquals(listOf("The engine failed"), s.unexpected.map { it.message })
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            assertEquals(13, s.serverWatched(anime))
            assertEquals(13, s.shownWatched(anime))
        }

    @Test
    fun `before the session is known the engine reads nothing, sends nothing and answers no call`() =
        runTest {
            val s = subject(session = null)
            val anime = FixtureAnime.exactToWatch
            val seen = observe(s)
            val times = mutableListOf<Instant?>()
            backgroundScope.launch { s.list.observeSyncedAt().collect { times += it } }
            val written = async { s.list.write(ListWrite.MarkNextWatched(anime)) }
            val synced = async { s.list.sync() }
            val sent = async { s.list.send(ListWrite.MarkWatched(FixtureAnime.oneShortOfTotal, 12)) }
            settle()

            assertEquals(emptyList<String>(), s.local.calls)
            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(0, s.server.listDownloads)
            assertEquals(0, s.mal.entryReads)
            assertEquals(emptyList<List<ListEntry>>(), seen)
            assertEquals(emptyList<Instant?>(), times)
            assertFalse(written.isCompleted || synced.isCompleted || sent.isCompleted)

            s.session.value = a
            settle()

            assertEquals(13, seen.watched(anime))
            assertEquals(
                13,
                written
                    .await()
                    ?.after
                    ?.values
                    ?.watchedEpisodes,
            )
            assertEquals(Outcome.Success(Unit), synced.await())
            assertEquals(Outcome.Success(Unit), sent.await())
            assertEquals(13, s.serverWatched(anime))
        }

    @Test
    fun `S6 expired, the list stays readable, nothing is sent, and a write fails without Retry`() =
        runTest {
            val s = subject()
            val seen = observe(s)
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.session.value = expired
            runCurrent()

            assertNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertEquals(Outcome.Failure(DataError.SessionExpired), s.list.send(ListWrite.MarkWatched(anime, 13)))
            assertEquals(Outcome.Failure(DataError.SessionExpired), s.list.sync())
            settle()

            assertEquals(listOf(fixtures.entries.toSet()), seen.map { it.toSet() })
            assertEquals(seededAt, s.syncedAt())
            assertEquals(emptyList<String>(), s.local.writes)
            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(0, s.server.listDownloads)
            assertEquals(0, s.mal.entryReads)
            // The error the shell offers no Retry for.
            assertEquals(listOf(failed(DataError.SessionExpired, ListWrite.MarkNextWatched(anime))), failures)
        }

    @Test
    fun `S6 an edit waiting when the session expires is not sent, returns to MAL's state and fails without Retry`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val change = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            s.session.value = expired
            settle()

            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(fixtures.entryFor(anime.id), s.shown(anime.id))
            assertEquals(
                listOf(
                    failed(
                        DataError.SessionExpired,
                        ListWrite.Save(anime, checkNotNull(change.after).values, setOf(ListField.WatchedEpisodes)),
                        untouched = setOf(fixtureValues(anime)),
                    ),
                ),
                failures,
            )
        }

    @Test
    fun `S9 a sign-out clears the stored list, and the next sign-in starts from nothing`() =
        runTest {
            val s = subject()
            val seen = observe(s)
            s.session.value = Session.SignedOut
            runCurrent()

            assertEquals(emptyList<ListEntry>(), seen.last())
            assertNull(s.syncedAt())
            assertEquals(emptyMap<AnimeId, StoredEntry>(), s.local.readAll())
            assertEquals(StoredList(owner = null, syncedAt = null), s.local.state())

            s.session.value = b
            runCurrent()
            assertEquals(emptyList<ListEntry>(), seen.last())
            assertNull(s.syncedAt())
            assertEquals(StoredList(b.signIn, syncedAt = null), s.local.state())
            assertEquals(0, s.server.listDownloads)

            assertEquals(Outcome.Success(Unit), s.list.sync())
            runCurrent()
            assertEquals(s.server.entries().toSet(), seen.last().toSet())
        }

    @Test
    fun `a new sign-in is a new list, straight after another sign-in and after an expired session`() =
        runTest {
            val s = subject()
            val seen = observe(s)
            val failures = failures(s)
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            s.session.value = b
            settle()

            assertEquals(emptyList<ListEntry>(), seen.last())
            assertEquals(StoredList(b.signIn, syncedAt = null), s.local.state())
            assertEquals(emptyMap<AnimeId, StoredEntry>(), s.local.readAll())
            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(emptyList<WriteFailure>(), failures)

            assertEquals(Outcome.Success(Unit), s.list.sync())
            s.session.value = Session.Expired(b.signIn)
            runCurrent()
            assertEquals(s.server.entries().toSet(), seen.last().toSet())
            val c = Session.SignedIn(SignInId("c"))
            s.session.value = c
            runCurrent()
            assertEquals(emptyList<ListEntry>(), seen.last())
            assertEquals(StoredList(c.signIn, syncedAt = null), s.local.state())
        }

    @Test
    fun `a start shows the stored list to its own sign-in alone, signed in or expired`() =
        runTest {
            for (session in listOf(b, Session.Expired(b.signIn))) {
                val other = subject(session = session)
                assertEquals(emptyList<ListEntry>(), other.list.observeEntries().first())
                assertNull(other.list.observeEntry(FixtureAnime.exactToWatch.id).first())
                assertEquals(StoredList(b.signIn, syncedAt = null), other.local.state())
                assertEquals(emptyMap<AnimeId, StoredEntry>(), other.local.readAll())
            }

            for (session in listOf(a, expired)) {
                val same = subject(session = session)
                settle()
                assertEquals(
                    fixtures.entries.toSet(),
                    same.list
                        .observeEntries()
                        .first()
                        .toSet(),
                )
                assertEquals(StoredList(a.signIn, seededAt), same.local.state())
                assertEquals(emptyList<String>(), same.local.writes)
                assertEquals(0, same.server.listDownloads)
            }
        }

    @Test
    fun `S9 a start signed out clears a list that was left stored`() =
        runTest {
            val s = subject(session = Session.SignedOut)
            assertEquals(emptyMap<AnimeId, StoredEntry>(), s.local.readAll())
            assertEquals(StoredList(owner = null, syncedAt = null), s.local.state())
            assertEquals(emptyList<ListEntry>(), s.list.observeEntries().first())
        }

    @Test
    fun `the time of the last successful sync is stored, a failed sync leaves it, and the next start says it`() =
        runTest {
            val process = childScope()
            val s = subject(scope = process)
            val times = mutableListOf<Instant?>()
            backgroundScope.launch { s.list.observeSyncedAt().collect { times += it } }
            s.clock.ahead = java.time.Duration.ofHours(2)
            s.server.offline.value = true
            assertEquals(Outcome.Failure(DataError.NoConnection), s.list.sync())
            assertEquals(seededAt, s.syncedAt())

            s.server.offline.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            runCurrent()
            val synced = fixtures.now + s.clock.ahead
            assertEquals(listOf(seededAt, synced), times)
            assertEquals(synced, s.local.state().syncedAt)

            kill(s, process)
            val restarted = s.engine(backgroundScope)
            assertEquals(synced, restarted.observeSyncedAt().first())
            settle()
            assertEquals(1, s.server.listDownloads)
        }

    @Test
    fun `W5 the restore clears the time of the last sync, and the sync it owes stays owed until one succeeds`() =
        runTest {
            val process = childScope()
            val s = subject(scope = process)
            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
            runCurrent()
            kill(s, process)
            assertEquals(seededAt, s.local.state().syncedAt)

            s.server.offline.value = true
            val restarted = s.engine(backgroundScope)
            assertNull(restarted.observeSyncedAt().first())
            settle()
            assertNull(restarted.observeSyncedAt().first())
            assertNull(s.local.state().syncedAt)

            s.server.offline.value = false
            assertEquals(Outcome.Success(Unit), restarted.sync())
            assertEquals(fixtures.now, restarted.observeSyncedAt().first())
            assertEquals(fixtures.now, s.local.state().syncedAt)
        }

    @Test
    fun `an edit writes values alone, whatever data of the title it was made with`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val values = checkNotNull(fixtures.entryFor(anime.id)).values.copy(status = ListStatus.OnHold)
            s.local.calls.clear()

            val change = checkNotNull(s.list.write(ListWrite.Save(anime.renewed(), values)))
            assertEquals(anime, change.after?.anime)
            settle()

            assertEquals(listOf("write", "write"), s.local.writes)
            assertEquals(anime, s.shown(anime.id)?.anime)
            assertEquals(anime, s.local.read(anime.id)?.anime)
            assertEquals(values, s.server.entry(anime.id)?.values)
        }

    @Test
    fun `a title new to the store brings its data, and one the store knows keeps the data it has`() =
        runTest {
            val s = subject()
            val new = FixtureAnime.notOnListAiring
            val known = FixtureAnime.droppedMovie
            val values = checkNotNull(fixtures.entryFor(known.id)).values
            s.editOnWebsite(known, null)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(StoredTitle(known, entry = null), s.local.read(known.id))
            assertNull(s.local.read(new.id))
            s.local.calls.clear()

            s.list.write(ListWrite.Save(new, values))
            s.list.write(ListWrite.Save(known.renewed(), values))
            assertEquals(listOf("add", "write"), s.local.writes)
            assertEquals(new, s.shown(new.id)?.anime)
            assertEquals(known, s.shown(known.id)?.anime)
            settle()
            assertEquals(known, s.local.read(known.id)?.anime)
            assertEquals(values, s.server.entry(new.id)?.values)

            // The store's own guard, for a title it came to know after the engine read it.
            s.store.add(new.renewed(), StoredEntry.settled(ListRecord(values, fixtures.now)))
            assertEquals(new, s.store.read(new.id)?.anime)
        }

    @Test
    fun `a download brings a title's data while an edit of the title is on its way, and no answer takes it back`() =
        runTest {
            val s = subject()
            val answered = FixtureAnime.exactToWatch
            val failed = FixtureAnime.exactCaughtUp
            s.server.writeLatency = { 5.seconds }
            s.list.write(ListWrite.MarkNextWatched(answered))
            s.list.write(ListWrite.MarkNextWatched(failed))
            s.server.retitle(answered.renewed())
            s.server.retitle(failed.renewed())

            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(answered.renewed(), s.shown(answered.id)?.anime)
            assertEquals(13, s.shownWatched(answered))
            assertEquals(failed.renewed(), s.shown(failed.id)?.anime)

            advanceTimeBy(4.seconds)
            assertEquals(13, s.serverWatched(answered))
            s.server.failingWrites.value = true
            settle()

            assertEquals(answered.renewed(), s.shown(answered.id)?.anime)
            assertEquals(13, s.shownWatched(answered))
            assertEquals(checkNotNull(fixtures.entryFor(failed.id)).copy(anime = failed.renewed()), s.shown(failed.id))
        }

    @Test
    fun `the answers to a send and to a write bring no title data`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.mal.answering = { it.renewed() }

            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 13)))
            assertEquals(13, s.shownWatched(anime))
            assertEquals(anime, s.shown(anime.id)?.anime)

            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            assertEquals(14, s.serverWatched(anime))
            assertEquals(14, s.shownWatched(anime))
            assertEquals(anime, s.shown(anime.id)?.anime)
            assertEquals(anime, s.local.read(anime.id)?.anime)
        }

    @Test
    fun `a sync hands the store the entries MAL changed and no other, also when a title's data changed`() =
        runTest {
            val s = subject()
            val renewed = FixtureAnime.exactToWatch.renewed()
            val edited = FixtureAnime.exactCaughtUp
            s.server.retitle(renewed)

            assertEquals(Outcome.Success(Unit), s.list.sync())
            val first = s.local.downloads.single()
            assertEquals(emptyMap<AnimeId, StoredEntry?>(), first.entries)
            assertEquals(
                s.server
                    .entries()
                    .map { it.anime }
                    .toSet(),
                first.titles.toSet(),
            )
            assertEquals(checkNotNull(fixtures.entryFor(renewed.id)).copy(anime = renewed), s.shown(renewed.id))

            s.editOnWebsite(edited, 9)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(
                setOf(edited.id),
                s.local.downloads
                    .last()
                    .entries.keys,
            )
            assertEquals(listOf("download", "download"), s.local.writes)
        }

    @Test
    fun `a sync that changes nothing leaves the store's observers alone`() =
        runTest {
            val s = subject()
            val lists = mutableListOf<List<ListEntry>>()
            val entries = mutableListOf<ListEntry?>()
            backgroundScope.launch { s.store.observeEntries().collect { lists += it } }
            backgroundScope.launch { s.store.observeEntry(FixtureAnime.exactToWatch.id).collect { entries += it } }
            runCurrent()

            assertEquals(Outcome.Success(Unit), s.list.sync())
            runCurrent()

            assertEquals(1, lists.size)
            assertEquals(1, entries.size)
            assertEquals(
                emptyMap<AnimeId, StoredEntry?>(),
                s.local.downloads
                    .single()
                    .entries,
            )
            assertEquals(fixtures.now, s.syncedAt())
        }

    @Test
    fun `an entry that did not change stays the same object in the store's list`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val before = s.store.observeEntries().first()

            s.list.write(ListWrite.MarkNextWatched(anime))
            runCurrent()
            val after = s.store.observeEntries().first()

            assertEquals(13, after.single { it.anime.id == anime.id }.values.watchedEpisodes)
            assertEquals(before.size, after.size)
            for ((old, new) in before.zip(after)) if (old.anime.id != anime.id) assertTrue(old === new)
        }

    @Test
    fun `one entry is observed by itself, and a change to another title does not reach its observer`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val stored = mutableListOf<ListEntry?>()
            val seen = mutableListOf<ListEntry?>()
            backgroundScope.launch { s.store.observeEntry(anime.id).collect { stored += it } }
            backgroundScope.launch { s.list.observeEntry(anime.id).collect { seen += it } }
            runCurrent()

            s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactCaughtUp))
            settle()
            assertEquals(listOf(fixtures.entryFor(anime.id)), stored)
            assertEquals(listOf(fixtures.entryFor(anime.id)), seen)

            s.list.write(ListWrite.MarkNextWatched(anime))
            runCurrent()
            assertEquals(listOf(12, 13), seen.map { it?.values?.watchedEpisodes })
            assertEquals(listOf("observeEntry"), s.local.calls.filter { it.startsWith("observe") })
        }

    @Test
    fun `a store that cannot be read is tried three times in a row, not three times in all`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            var ended: DataException? = null
            val seen = mutableListOf<List<ListEntry>>()
            s.local.subscriptionsToFail = 2
            backgroundScope.launch {
                try {
                    s.list.observeEntries().collect { seen += it }
                } catch (e: DataException) {
                    ended = e
                }
            }
            settle()
            assertEquals(12, seen.watched(anime))

            s.local.subscriptionsToFail = 1
            s.local.close()
            settle()
            s.list.write(ListWrite.MarkNextWatched(anime))
            runCurrent()

            assertNull(ended)
            assertEquals(5, s.local.subscriptions)
            assertEquals(13, seen.watched(anime))
        }

    @Test
    fun `W5 an exception of the engine's own while a queued edit is sent fails the edit and keeps its title in later syncs`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.mal.answering = { FixtureAnime.exactCaughtUp }
            s.list.write(ListWrite.MarkNextWatched(anime))
            s.list.write(ListWrite.MarkNextWatched(anime))
            val shown = checkNotNull(s.shown(anime.id)).values
            settle()

            assertEquals(listOf(13), s.server.requests.map { it.values?.watchedEpisodes })
            assertEquals(13, s.shownWatched(anime))
            val untouched = setOf(fixtureValues(anime), shown.copy(watchedEpisodes = 13))
            assertEquals(
                listOf(
                    failed(DataError.ServerError, ListWrite.Save(anime, shown, setOf(ListField.WatchedEpisodes)), untouched = untouched),
                ),
                failures,
            )
            assertEquals(1, s.unexpected.size)

            s.mal.answering = { it }
            s.editOnWebsite(anime, 20)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(20, s.shownWatched(anime))
        }

    @Test
    fun `S6 a sync waiting behind a running one downloads nothing once the session expired or the user signed out`() =
        runTest {
            for (ended in listOf(expired, Session.SignedOut)) {
                val s = subject()
                val running = async { s.list.sync() }
                runCurrent()
                val waiting = async { s.list.sync() }
                advanceTimeBy(500.milliseconds)
                s.session.value = ended
                settle()

                assertEquals(Outcome.Failure(DataError.SessionExpired), running.await())
                assertEquals(Outcome.Failure(DataError.SessionExpired), waiting.await())
                assertEquals("after $ended", 1, s.server.listDownloads)
            }
        }

    @Test
    fun `a download queued by one sign-in does not read a replacement sign-in's list`() =
        runTest {
            val s = subject()
            val running = async { s.list.sync() }
            runCurrent()
            val waiting = async { s.list.sync() }
            runCurrent()
            assertEquals(listOf(a), s.mal.fetchesUnder)
            s.session.value = b
            settle()

            running.await()
            waiting.await()
            assertEquals(listOf(a), s.mal.fetchesUnder)
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertEquals(listOf(a, b), s.mal.fetchesUnder)
        }

    @Test
    fun `a replacement sign-in queues its own download behind an older sign-in's work`() =
        runTest {
            val s = subject()
            val running = async { s.list.sync() }
            runCurrent()
            val waiting = async { s.list.sync(a.signIn) }
            runCurrent()
            s.session.value = b
            val replacement = async { s.list.sync(b.signIn) }
            settle()

            assertEquals(Outcome.Failure(DataError.SessionExpired), running.await())
            assertEquals(Outcome.Failure(DataError.SessionExpired), waiting.await())
            assertEquals(Outcome.Success(Unit), replacement.await())
            assertEquals(listOf(a, b), s.mal.fetchesUnder)
        }

    @Test
    fun `a Retry made in one sign-in's list is refused once that list has ended, and changes and sends nothing`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            s.server.offline.value = true
            s.list.write(ListWrite.MarkNextWatched(anime))
            settle()
            val failure = failures.single()
            assertEquals(a.signIn, failure.list)
            val refused = failure.copy(error = DataError.ListEnded)
            s.local.calls.clear()

            s.session.value = Session.SignedOut
            runCurrent()
            assertNull(s.list.write(failure.retry))
            s.session.value = b
            s.server.offline.value = false
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertNull(s.list.write(failure.retry))
            assertEquals(Outcome.Failure(DataError.ListEnded), s.list.send(failure.retry))
            settle()

            assertEquals(emptyList<ListRequest>(), s.server.requests)
            assertEquals(0, s.mal.entryReads)
            assertEquals(12, s.shownWatched(anime))
            assertEquals(listOf(failure, refused, refused), failures)
            assertEquals(emptyList<String>(), s.local.writes.filter { it == "write" || it == "add" })
        }

    @Test
    fun `an Undo made in one sign-in's list is refused once that list has ended, and changes and sends nothing`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val change = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertEquals(a.signIn, change.list)
            settle()
            val sent = s.server.requests

            s.session.value = Session.SignedOut
            runCurrent()
            s.session.value = b
            assertEquals(Outcome.Success(Unit), s.list.sync())
            assertNull(s.list.write(change.undo!!))
            assertEquals(Outcome.Failure(DataError.ListEnded), s.list.send(change.undo!!))
            settle()

            assertEquals(sent, s.server.requests)
            assertEquals(13, s.shownWatched(anime))
            assertEquals(listOf(failed(DataError.ListEnded, change.undo!!)), failures)
        }

    @Test
    fun `an Undo and a Retry of the sign-in that expired fail as the session does, and work again in no other list`() =
        runTest {
            val s = subject()
            val failures = failures(s)
            val anime = FixtureAnime.exactToWatch
            val change = checkNotNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            settle()
            s.session.value = expired
            runCurrent()

            assertNull(s.list.write(change.undo!!))
            runCurrent()
            assertEquals(listOf(failed(DataError.SessionExpired, change.undo!!)), failures)
            s.session.value = b
            assertNull(s.list.write(failures.single().retry))
            runCurrent()
            assertEquals(failed(DataError.ListEnded, change.undo!!), failures.last())
            assertEquals(1, s.server.requests.size)
        }

    @Test
    fun `ordinary edits and both calls of a direct send require the initiating sign-in`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.list.write(ListWrite.MarkNextWatched(anime))
            assertEquals(Outcome.Success(Unit), s.list.send(ListWrite.MarkWatched(anime, 14)))
            assertEquals(listOf(a.signIn, a.signIn, a.signIn), s.mal.expectedOwners)
            assertEquals(14, s.serverWatched(anime))
        }

    @Test
    fun `a replacement before local admission cannot take over an ordinary save`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            val save = ListWrite.Save(anime, fixtureValues(anime).copy(score = 3))
            val failures = failures(s)
            s.readsUntilNext = 2
            assertNull(s.list.write(save))
            settle()
            assertEquals(listOf(failed(DataError.ListEnded, save)), failures)
            assertNull(s.shown(anime.id))
            assertTrue(s.mal.expectedOwners.isEmpty())
        }

    @Test
    fun `a replacement before direct admission cannot take over a mark`() =
        runTest {
            val s = subject()
            s.readsUntilNext = 2
            assertEquals(Outcome.Failure(DataError.ListEnded), s.list.send(ListWrite.MarkWatched(FixtureAnime.exactToWatch, 13)))
            assertTrue(s.mal.expectedOwners.isEmpty())
        }

    @Test
    fun `a queued edit is never sent under another session than the one it was decided in`() =
        runTest {
            val sentUnder = mutableSetOf<Session?>()
            for (reads in 1..8) {
                val s = subject()
                s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
                s.readsUntilNext = reads
                settle()
                assertEquals("the session changed at its read number $reads", emptyList<Session?>(), s.mal.putsUnder.filter { it != a })
                sentUnder += s.mal.putsUnder
            }
            assertEquals(setOf<Session?>(a), sentUnder)
        }

    @Test
    fun `N9 a send asks and writes under no other session than the one it was decided in`() =
        runTest {
            val sentUnder = mutableSetOf<Session?>()
            for (reads in 1..8) {
                val s = subject()
                val sent = async(start = CoroutineStart.UNDISPATCHED) { s.list.send(ListWrite.MarkWatched(FixtureAnime.exactToWatch, 13)) }
                s.readsUntilNext = reads
                settle()
                sent.await()
                val under = s.mal.readsUnder + s.mal.putsUnder
                assertEquals("the session changed at its read number $reads", emptyList<Session?>(), under.filter { it != a })
                sentUnder += s.mal.putsUnder
            }
            assertEquals(setOf<Session?>(a), sentUnder)
        }

    @Test
    fun `S6 a sync downloads under no session that is not signed in, whenever the session expires`() =
        runTest {
            val fetchedUnder = mutableSetOf<Session?>()
            for (reads in 1..8) {
                val s = subject()
                s.next = expired
                val synced = async(start = CoroutineStart.UNDISPATCHED) { s.list.sync() }
                s.readsUntilNext = reads
                settle()
                synced.await()
                assertEquals("the session expired at its read number $reads", emptyList<Session?>(), s.mal.fetchesUnder.filter { it != a })
                fetchedUnder += s.mal.fetchesUnder
            }
            assertEquals(setOf<Session?>(a), fetchedUnder)
        }

    @Test
    fun `a request that fails in the engine after its sign-in ended, unheard of yet, reports no failure to the next list`() =
        runTest {
            for (ended in listOf(Session.SignedOut, b)) {
                val s = subject()
                val failures = failures(s)
                s.mal.afterPut = { s.session.value = ended }
                s.mal.answering = { FixtureAnime.exactCaughtUp }
                s.local.calls.clear()

                s.list.write(ListWrite.MarkNextWatched(FixtureAnime.exactToWatch))
                settle()

                assertEquals("after $ended", 1, s.unexpected.size)
                assertEquals("after $ended", emptyList<WriteFailure>(), failures)
                assertEquals("after $ended", listOf("write", "clear"), s.local.writes)
            }
        }

    @Test
    fun `S9 a sign-out whose clear failed shows nothing, and the list is cleared at the next use`() =
        runTest {
            val anime = FixtureAnime.exactToWatch
            val uses =
                listOf<suspend (ListRepository) -> Unit>(
                    { it.observeEntries().first() },
                    { it.observeSyncedAt().first() },
                    { it.write(ListWrite.MarkNextWatched(anime)) },
                    { it.sync() },
                    { it.send(ListWrite.MarkWatched(anime, 13)) },
                )
            for ((index, use) in uses.withIndex()) {
                val s = subject()
                s.local.failingWrites = true
                s.session.value = Session.SignedOut
                runCurrent()

                assertEquals(emptyList<ListEntry>(), s.list.observeEntries().first())
                assertNull(s.list.observeEntry(anime.id).first())
                assertNull(s.syncedAt())
                assertEquals(fixtures.entries.size, s.local.readAll().size)

                s.local.failingWrites = false
                use(s.list)
                assertEquals("after use $index", emptyMap<AnimeId, StoredEntry>(), s.local.readAll())
                assertEquals(StoredList(owner = null, syncedAt = null), s.local.state())
            }
        }

    @Test
    fun `a store that stays broken is reported once, and again only after it worked`() =
        runTest {
            val s = subject()
            val anime = FixtureAnime.exactToWatch
            s.local.throwing = true
            backgroundScope.launch { runCatching { s.list.observeEntries().collect {} } }
            advanceTimeBy(10.minutes)
            assertEquals(3, s.local.subscriptions)
            assertNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertEquals(Outcome.Failure(DataError.StorageError), s.list.sync())
            assertEquals(listOf("The store cannot be opened"), s.unexpected.map { it.message })

            s.local.throwing = false
            assertEquals(12, s.shownWatched(anime))
            s.local.throwing = true
            assertEquals(Outcome.Failure(DataError.StorageError), s.list.sync())
            assertEquals(2, s.unexpected.size)

            s.local.throwing = false
            s.local.failingWrites = true
            assertNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertNull(s.list.write(ListWrite.MarkNextWatched(anime)))
            assertEquals(3, s.unexpected.size)
        }

    private companion object {
        val STORE_TIME = 10.milliseconds
    }
}
