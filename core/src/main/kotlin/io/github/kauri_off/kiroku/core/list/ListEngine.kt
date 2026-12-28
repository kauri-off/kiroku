package io.github.kauri_off.kiroku.core.list

import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.error.StoreCalls
import io.github.kauri_off.kiroku.core.error.StoreFailure
import io.github.kauri_off.kiroku.core.error.endedCall
import io.github.kauri_off.kiroku.core.error.retriedOverStore
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.ListField
import io.github.kauri_off.kiroku.core.model.ListValues
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.changedFrom
import io.github.kauri_off.kiroku.core.model.over
import io.github.kauri_off.kiroku.core.model.owner
import io.github.kauri_off.kiroku.core.model.sameAsWritten
import io.github.kauri_off.kiroku.core.repository.ListChange
import io.github.kauri_off.kiroku.core.repository.ListRepository
import io.github.kauri_off.kiroku.core.repository.ListWrite
import io.github.kauri_off.kiroku.core.repository.OwnedEntries
import io.github.kauri_off.kiroku.core.repository.SaveRetry
import io.github.kauri_off.kiroku.core.repository.Untouched
import io.github.kauri_off.kiroku.core.repository.WriteFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.lang.ref.WeakReference
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.WeakHashMap
import kotlin.random.Random
import kotlin.time.Duration

// The user's list over a store and MAL: the one place with the rules of a write and of a sync (section 7.3, N9).
class ListEngine(
    remote: RemoteList,
    store: LocalList,
    // Replays the session to each collector; before it gives one, nothing is read, sent or answered.
    private val sessions: Flow<Session>,
    private val clock: Clock,
    private val scope: CoroutineScope,
    // How many titles a download missed MAL is asked about in one sync.
    private val checksPerSync: Int = CHECKS_PER_SYNC,
    // Where a sync's checks start among the titles never left unanswered, so a restart that forgot them moves on.
    private val random: Random = Random.Default,
    // Hears of what nobody expected: MAL's client's and the engine's own exceptions, and the first of a store's streak.
    private val unexpected: (Throwable) -> Unit,
) : ListRepository {
    private sealed interface Request {
        val id: AnimeId
        val list: Int
    }

    private enum class Condition { Always, Absent, Unchanged }

    private class Attempt(
        val sent: SentValues?,
    )

    private class Unverified(
        val progress: Boolean = false,
        val patches: Set<SentValues> = emptySet(),
    ) {
        val unanswered: Boolean get() = progress || patches.isNotEmpty()
    }

    // [from]: MAL's confirmed values with the waiting edits applied, as the edit found them; [named]: what it sets, null all.
    private class Put(
        val write: ListWrite,
        var from: ListValues?,
        var named: Set<ListField>?,
        val condition: Condition,
        val epoch: Int,
        override val list: Int,
        val change: ListChange,
        val preservePendingProgress: Boolean,
    ) : Request {
        val anime: Anime get() = change.anime
        override val id: AnimeId get() = anime.id

        var values = change.after?.values
        var recoveredDuringCheck: ListValues? = null

        var attempt: Attempt? = null

        val discarded: Boolean get() = !change.undoPending.value

        fun appliesTo(current: ListValues?): Boolean =
            when (condition) {
                Condition.Always -> true
                Condition.Absent -> current == null
                Condition.Unchanged -> !discarded && from.sameAsWritten(current)
            }
    }

    private class Direct(
        val write: ListWrite,
        val owner: SignInId,
        val result: CompletableDeferred<Outcome<Unit>>,
        override val list: Int,
    ) : Request {
        override val id: AnimeId get() = write.anime.id

        // Its write went out to MAL, which may have made it whatever follows.
        @Volatile
        var attempt: Attempt? = null
    }

    // MAL's client throwing fails the one call: an IOException as no connection, not signed in as expired, else reported.
    private val mal =
        object : RemoteList {
            override suspend fun fetch(expectedOwner: SignInId?) = remoteCall { remote.fetch(expectedOwner) }

            override suspend fun fetchEntry(
                id: AnimeId,
                expectedOwner: SignInId?,
            ) = remoteCall { remote.fetchEntry(id, expectedOwner) }.about(id)

            override suspend fun put(
                anime: Anime,
                values: SentValues?,
                expectedOwner: SignInId?,
            ) = remoteCall { remote.put(anime, values, expectedOwner) }.about(anime.id)

            // A refusal that cannot be asked about is none: the sync is made.
            override suspend fun refusedFor(): Duration =
                try {
                    remote.refusedFor()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    unexpected(e)
                    Duration.ZERO
                }

            // An answer about another title is the engine's own exception, and nothing of it is stored.
            private fun Outcome<ListEntry?>.about(id: AnimeId) =
                also { check(it !is Outcome.Success || it.value == null || it.value.anime.id == id) { WRONG_TITLE } }
        }

    private val local =
        object : LocalList {
            override fun observeEntries() = stores.observing(store.observeEntries())

            override fun observeEntry(id: AnimeId) = stores.observing(store.observeEntry(id))

            override fun observeEntriesOf(ids: Set<AnimeId>) = stores.observing(store.observeEntriesOf(ids))

            override suspend fun state() = stores.reading { store.state() }

            override suspend fun read(id: AnimeId) = stores.reading { store.read(id) }

            override suspend fun readAll() = stores.reading { store.readAll() }

            override suspend fun write(entries: Map<AnimeId, StoredEntry?>) = stores.writing { store.write(entries) }

            override suspend fun add(
                anime: Anime,
                entry: StoredEntry,
            ) = stores.writing { store.add(anime, entry) }

            override suspend fun download(
                titles: List<Anime>,
                entries: Map<AnimeId, StoredEntry?>,
                at: Instant?,
            ) = stores.writing { store.download(titles, entries, at) }

            override suspend fun restore(entries: Map<AnimeId, StoredEntry?>) = stores.writing { store.restore(entries) }

            override suspend fun clear(owner: SignInId?) = stores.writing { store.clear(owner) }
        }

    private val stores = StoreCalls(scope, unexpected)

    // Held for every change to the store and to the fields below it, never while MAL is asked.
    private val mutex = Mutex()

    private val cappedCompletions = mutableMapOf<AnimeId, WeakReference<ListChange>>()
    private val saves = WeakHashMap<SaveRetry, AnimeId>()
    private val removals = mutableMapOf<AnimeId, WeakReference<WriteFailure>>()

    // A failed request starts a new epoch of its title, which the requests still waiting from the old one are not in.
    private val epochs = mutableMapOf<AnimeId, Int>()

    // A sign-out and a new sign-in start a new list: nothing accepted for an earlier one is sent or stored.
    private var list = 0

    // The session the store was last made to agree with.
    @Volatile
    private var settled: Session? = null

    // The store's time of the last download, which only the engine changes.
    private val syncedAt = MutableStateFlow<Instant?>(null)

    // The requests of a title's current epoch that are not answered yet.
    private val pending = mutableMapOf<AnimeId, Int>()
    private val touched = mutableMapOf<AnimeId, Long>()
    private val changes = MutableStateFlow(0L)

    // The change count at the last write MAL may have made unseen; a download begun after it ends what is owed.
    private var owedSince: Long? = null

    // Titles MAL may have changed unseen, until its answer to a write or a download that takes them says what it has.
    private val unsure = mutableMapOf<AnimeId, Unverified>()
    private val accepted = mutableListOf<Request>()
    private var restored = false
    private var stopped = false

    private class Sync(
        val owner: SignInId,
        val job: Deferred<Outcome<Unit>>,
    )

    private val syncs = ArrayDeque<Sync>()

    // One lane: W1's order and N9's read before its write both rely on no other answer coming between.
    private val queue = Channel<Request>(Channel.UNLIMITED)
    private var dispatching: Put? = null

    // W2: each failure goes to a waiting collector, else waits for the next one; both guarded by [held] itself.
    private val held = ArrayDeque<WriteFailure>()
    private val collectors = ArrayDeque<CompletableDeferred<WriteFailure>>()

    // Titles whose check after a download went unanswered, the longest unanswered first; guarded by the mutex.
    private val unanswered = LinkedHashSet<AnimeId>()

    init {
        check(scope.isActive) { STOPPED }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                for (request in queue) {
                    try {
                        handle(request)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        unexpected(e)
                        when (request) {
                            is Put -> lost(request, DataError.ServerError)
                            is Direct -> {
                                if (request.attempt != null) madeUnseen(request)
                                request.result.completeExceptionally(e)
                            }
                        }
                    }
                    mutex.withLock {
                        accepted.remove(request)
                        if (request is Put) {
                            dispatching = null
                            request.change.settle()
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) { stop() }
            }
        }
        scope.launch { sessions.collect { follow() } }
    }

    // S9 and a new sign-in do not wait for the list's next use; a store that fails now is asked again then.
    private suspend fun follow() {
        try {
            mutex.withLock { settle() }
        } catch (_: StoreFailure) {
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            unexpected(e)
        }
    }

    private suspend fun handle(request: Request) {
        when (request) {
            is Put ->
                try {
                    send(request)
                } catch (_: StoreFailure) {
                    lost(request, DataError.StorageError)
                }
            is Direct ->
                request.result.complete(
                    try {
                        send(request)
                    } catch (_: StoreFailure) {
                        if (request.attempt != null) madeUnseen(request)
                        Outcome.Failure(DataError.StorageError)
                    },
                )
        }
    }

    override fun observeEntries(): Flow<List<ListEntry>> = shown(emptyList()) { local.observeEntries() }

    override fun observeOwnedEntries(): Flow<OwnedEntries> = ownedEntries { local.observeEntries() }

    override fun observeOwnedEntriesOf(ids: Set<AnimeId>): Flow<OwnedEntries> =
        ownedEntries { local.observeEntriesOf(ids).map { it.values.toList() } }

    private fun ownedEntries(rows: () -> Flow<List<ListEntry>>): Flow<OwnedEntries> =
        shown(OwnedEntries(null, emptyList())) { session ->
            flow {
                val generation = locked { list.takeIf { local.state().owner == session.owner } } ?: return@flow
                rows().collect { entries ->
                    val snapshot =
                        locked {
                            val owner = local.state().owner
                            if (generation == list && owner == session.owner) OwnedEntries(owner, entries) else null
                        }
                    if (snapshot != null) emit(snapshot)
                }
            }
        }

    override fun observeEntry(id: AnimeId): Flow<ListEntry?> = shown(null) { local.observeEntry(id) }

    override fun observeEntriesOf(ids: Set<AnimeId>): Flow<Map<AnimeId, ListEntry>> = shown(emptyMap()) { local.observeEntriesOf(ids) }

    override fun observeSyncedAt(): Flow<Instant?> = shown(null) { syncedAt }

    private fun StoredTitle.membership() = if (anime.id in pending) entry?.shown else entry?.confirmed

    override fun observeMembership(id: AnimeId): Flow<ListValues?> =
        shown(null) {
            changes.transform {
                val values =
                    locked {
                        if (id in unsure && id !in pending) return@transform
                        local.read(id)?.membership()?.values
                    }
                emit(values)
            }
        }

    private class EntryCheck(
        val since: Long,
        val removing: ListValues?,
        val answer: Outcome<ListEntry?>,
    )

    private suspend fun checkMembership(
        id: AnimeId,
        owner: SignInId,
        removing: Boolean = false,
    ): EntryCheck? {
        val (since, expected) =
            locked {
                if (stopped || settled != Session.SignedIn(owner) || id in pending || trusted(id)) return null
                val entry = local.read(id)?.entry
                if (entry?.confirmed != null && id !in unsure) return null
                val expected = if (removing) (entry?.shown ?: entry?.confirmed)?.values ?: return null else null
                changes.value to expected
            }
        return EntryCheck(since, expected, checkedEntry(id, owner))
    }

    private fun trusted(id: AnimeId) = syncedAt.value != null && id !in unsure

    private suspend fun resolveEntry(
        id: AnimeId,
        stored: StoredTitle?,
        check: EntryCheck?,
    ): Outcome<ListEntry?> {
        val current = stored?.asEntry(forAdd = true)
        if (id in pending || current != null && id !in unsure) return Outcome.Success(current)
        if (trusted(id) && check?.answer !is Outcome.Success) return Outcome.Success(null)
        if (settled !is Session.SignedIn) return expired
        if (check == null || (touched[id] ?: 0) > check.since) return Outcome.Failure(DataError.ServerError)
        val answer = check.answer
        if (answer is Outcome.Success) {
            (answer.value?.anime ?: stored?.anime)?.let { confirm(it, answer.value?.record) }
            observeSaves(id, answer.value?.values)
            verified(id)
        }
        return answer
    }

    override suspend fun entryForEdit(
        id: AnimeId,
        owner: SignInId,
    ): Outcome<ListEntry?> =
        try {
            val check = checkMembership(id, owner)
            locked {
                if (settled?.owner != owner) return@locked Outcome.Failure(DataError.ListEnded)
                resolveEntry(id, local.read(id), check)
            }
        } catch (_: StoreFailure) {
            Outcome.Failure(DataError.StorageError)
        }

    private fun StoredTitle.asEntry(forAdd: Boolean) =
        (membership() ?: entry?.shown?.takeUnless { forAdd })?.let { ListEntry(anime, it.values, it.updatedAt) }

    suspend fun settleForTitleRead() {
        scope
            .async {
                runCatching { flow { emit(mutex.withLock { settle() }) }.retriedOverStore().first() }
            }.await()
            .getOrThrow()
    }

    // Nothing signed out, else the store's own once it holds this sign-in's list; it is tried a few times in a row.
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> shown(
        nothing: T,
        stored: (Session) -> Flow<T>,
    ): Flow<T> =
        sessions
            .distinctUntilChanged()
            .flatMapLatest { session ->
                if (session == Session.SignedOut) {
                    return@flatMapLatest flow {
                        if (settled != session) follow()
                        emit(nothing)
                    }
                }
                flow {
                    val current =
                        mutex.withLock {
                            settle()
                            settled?.owner == session.owner
                        }
                    if (current) emitAll(stored(session))
                }.retriedOverStore()
            }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeWriteFailures(): Flow<WriteFailure> =
        flow {
            while (true) {
                val next = synchronized(held) { held.removeFirstOrNull()?.let(::CompletableDeferred) ?: waiting() }
                val failure =
                    try {
                        next.await()
                    } catch (e: CancellationException) {
                        // A failure handed to a collector cut off before it heard it waits for the next one.
                        synchronized(held) { collectors.remove(next) }
                        if (next.isCompleted) hold(next.getCompleted())
                        throw e
                    }
                if (!failure.superseded) emit(failure)
            }
        }

    private fun waiting() = CompletableDeferred<WriteFailure>().also { collectors += it }

    private fun hold(failure: WriteFailure) {
        synchronized(held) {
            if (failure.superseded) return
            collectors.removeFirstOrNull()?.let {
                it.complete(failure)
                return
            }
            held += failure
            if (held.size > HELD_FAILURES) held.removeFirst()
        }
    }

    private fun publish(failure: WriteFailure) {
        failure.saveRetry?.let { saves[it] = failure.write.anime.id }
        if (failure.write is ListWrite.Remove) {
            val id = failure.write.anime.id
            retireRemoval(id)
            removals.entries.removeAll { it.value.get() == null }
            removals[id] = WeakReference(failure)
            touch(id)
        }
        hold(failure)
    }

    private fun observeSaves(
        id: AnimeId,
        values: ListValues?,
        written: Set<ListField> = emptySet(),
    ) {
        saves.entries.removeAll { (retry, title) -> title == id && !retry.observe(values, written) }
    }

    private fun retireRemoval(
        id: AnimeId,
        before: ListValues? = null,
        after: ListValues? = null,
    ) {
        val failure = removals[id]?.get() ?: return
        if (before != null && before.sameAsWritten(after)) return
        removals.remove(id)
        failure.retireRemoval()
        synchronized(held) { held.removeAll { it === failure } }
    }

    private fun clearRemovals() {
        removals.values.forEach { it.get()?.retireRemoval() }
        removals.clear()
    }

    private fun observeRemoval(
        id: AnimeId,
        values: ListValues?,
    ) {
        if (removals[id]?.get()?.observeRemoval(values) == false) retireRemoval(id)
        for (put in waitingEdits(id)) {
            if (put.condition == Condition.Unchanged && !put.appliesTo(values)) put.change.discard()
        }
    }

    private inline fun checkRemovalBaseline(
        id: AnimeId,
        original: () -> ListValues?,
    ) {
        val failure = removals[id]?.get() ?: return
        if (failure.untouched != null) return
        val observed = failure.observedRemoval ?: return
        if (!observed.sameAsWritten(original())) retireRemoval(id)
    }

    // W2: a failure still held goes once a Retry over MAL's settled values of its title would change nothing.
    private fun settled(
        id: AnimeId,
        entry: StoredEntry?,
    ) {
        if (entry?.unconfirmed == true) return
        val values = entry?.confirmed?.values
        synchronized(held) {
            held.removeAll { failure ->
                val write = failure.write
                write.anime.id == id && (write is ListWrite.Save || write is ListWrite.Remove) && failure.settledBy(values)
            }
        }
    }

    // W6: one download at a time; calls from the same sign-in share its queued download.
    override suspend fun sync(expectedOwner: SignInId?): Outcome<Unit> {
        val owner = (session() as? Session.SignedIn)?.signIn ?: return expired
        if (expectedOwner != null && owner != expectedOwner) return Outcome.Failure(DataError.ListEnded)
        val sync =
            synchronized(syncs) {
                val previous = syncs.lastOrNull()
                if (syncs.size > 1 && previous?.owner == owner) {
                    previous.job
                } else {
                    val started =
                        scope.async(start = CoroutineStart.LAZY) {
                            previous?.job?.join()
                            download(owner)
                        }
                    val queued = Sync(owner, started)
                    syncs.addLast(queued)
                    started.invokeOnCompletion { synchronized(syncs) { syncs.remove(queued) } }
                    started.start()
                    started
                }
            }
        return try {
            sync.await()
        } catch (e: CancellationException) {
            scope.endedCall(IllegalStateException(STOPPED, e))
        }
    }

    // S6, W2: a refused write changes nothing, and its failure is one the shell offers no Retry for.
    override suspend fun write(write: ListWrite): ListChange? {
        val session = session()
        val owner = write.ownerIn(session)
        refusal(owner, session)?.let {
            hold(write.failed(it, owner))
            return null
        }
        var stoppedFirst = false
        val change =
            try {
                withContext(NonCancellable) {
                    val removing = write is ListWrite.Remove
                    val verify = removing || write.addOnly || write is ListWrite.Retry && write.failure.uncertainMembership
                    val check = if (verify && !write.obsolete) checkMembership(write.anime.id, checkNotNull(owner), removing) else null
                    mutex.withLock {
                        try {
                            settle()
                            stoppedFirst = stopped
                            if (stoppedFirst) return@withLock null
                            refusal(owner, checkNotNull(settled))?.let {
                                hold(write.failed(it, owner))
                                return@withLock null
                            }
                            if (write.obsolete && check?.answer !is Outcome.Success) return@withLock null
                            edit(write, check)
                        } catch (_: StoreFailure) {
                            if (!write.obsolete) publish(write.failed(DataError.StorageError, owner, check))
                            null
                        }
                    }
                }
            } catch (_: StoreFailure) {
                mutex.withLock {
                    if (!write.obsolete) publish(write.failed(DataError.StorageError, owner))
                }
                null
            } catch (e: CancellationException) {
                scope.endedCall(IllegalStateException(STOPPED, e))
            }
        // Out of the NonCancellable block, so that a caller cancelled while it waited behind the end hears its cancellation.
        if (stoppedFirst) scope.endedCall(IllegalStateException(STOPPED))
        currentCoroutineContext().ensureActive()
        return change
    }

    private fun ListWrite.ownerIn(session: Session): SignInId? = if (bound) list else session.owner

    private val ListWrite.obsolete: Boolean get() = actionPending?.value == false

    private fun refusal(
        owner: SignInId?,
        session: Session,
    ): DataError? =
        when {
            owner != session.owner -> DataError.ListEnded
            session !is Session.SignedIn -> DataError.SessionExpired
            else -> null
        }

    // A Retry that fails again is still the failure it came from, and still leaves what has changed since.
    private fun ListWrite.failed(
        error: DataError,
        list: SignInId?,
        check: EntryCheck? = null,
    ): WriteFailure =
        if (this is ListWrite.Retry) {
            failure.copy(error = error, list = list).also {
                it.observedRemoval = failure.observedRemoval
                it.saveRetry = failure.saveRetry
            }
        } else {
            WriteFailure(error, this, list, check?.removing?.let { Untouched(setOf(null, it)) })
        }

    // An unconfirmed title with nothing on its way to MAL, or one MAL may have changed unseen, is sent even unchanged.
    private suspend fun edit(
        write: ListWrite,
        check: EntryCheck?,
    ): ListChange? {
        val id = write.anime.id
        var stored = local.read(id)
        if (write.addOnly || check != null) {
            if (check != null && (touched[id] ?: 0) > check.since && (check.removing != null || stored?.membership() == null)) return null
            when (val entry = resolveEntry(id, stored, check)) {
                is Outcome.Success -> {
                    if (write.addOnly && entry.value != null) return null
                    if (check?.removing != null) {
                        if (!check.removing.sameAsWritten(entry.value?.values)) return null
                        val answer = check.answer
                        val changed = answer is Outcome.Success && !check.removing.sameAsWritten(answer.value?.values)
                        if (changed || answer == Outcome.Failure(DataError.NotFound)) {
                            syncUnasked(checkNotNull(settled?.owner))
                            return null
                        }
                    }
                    if (check != null) stored = local.read(id)
                }
                is Outcome.Failure -> {
                    if (!write.obsolete) publish(write.failed(entry.error, settled?.owner, check))
                    return null
                }
            }
        }
        val anime = stored?.anime ?: write.anime
        val current = stored?.asEntry(forAdd = write.addOnly)
        val from = stored?.membership()?.values
        val shown = stored?.entry?.shown?.values
        val plain = write.left(current?.values) ?: return null
        val cappedUndo = (plain as? ListWrite.Undo)?.change?.takeIf { it.canCapCompletion }
        val preservePendingProgress = cappedUndo != null && hasPendingProgressAfter(cappedUndo)
        val values =
            when {
                cappedUndo != null ->
                    cappedUndo.revert(current, progressUnsettled = preservePendingProgress || unsure[id]?.progress == true)
                write is ListWrite.Save && write.only == null && from != null && shown != null && shown != from ->
                    write.values.over(from, write.values.changedFrom(shown))
                else -> plain.applyTo(current, today())
            }
        if (current == null && values == null) return null
        val named = (plain as? ListWrite.Save)?.only ?: values?.let { v -> from?.let { v.changedFrom(it) } }
        val owed = stored?.entry?.unconfirmed == true && id !in pending || unsure[id]?.unanswered == true && named?.isEmpty() != true
        if (values == current?.values && !owed) return null
        val next = values?.let { ListEntry(anime, it, clock.instant()) }
        val change = ListChange(current, next, plain.steps, checkNotNull(settled?.owner))
        val entry = StoredEntry(next?.record, stored?.entry?.confirmed, unconfirmed = true)
        if (stored == null) local.add(anime, entry) else local.write(mapOf(id to entry))
        retireRemoval(id, from, values)
        touch(id)
        pending[id] = (pending[id] ?: 0) + 1
        val condition =
            when {
                plain.addOnly -> Condition.Absent
                plain is ListWrite.Remove && (write is ListWrite.Retry || check != null) -> Condition.Unchanged
                else -> Condition.Always
            }
        accept(Put(write, from, named, condition, epochs[id] ?: 0, list, change, preservePendingProgress))
        return change
    }

    private val ListChange.canCapCompletion: Boolean
        get() = !stepped && completed && anime.malEpisodes?.let { checkNotNull(after).values.watchedEpisodes > it } == true

    private fun ListValues?.sameProgressAs(other: ListValues?): Boolean =
        this?.watchedEpisodes == other?.watchedEpisodes && this?.status == other?.status

    private val Put.changesProgress: Boolean
        get() = !change.before?.values.sameProgressAs(change.after?.values)

    private fun waitingEdits(id: AnimeId): Sequence<Put> {
        val waiting = pending[id] ?: return emptySequence()
        val epoch = epochs[id] ?: 0
        return accepted
            .asReversed()
            .asSequence()
            .filterIsInstance<Put>()
            .filter { it.id == id && it.list == list && it.epoch == epoch }
            .take(waiting)
    }

    private fun hasPendingProgressAfter(change: ListChange): Boolean {
        val id = change.anime.id
        for (put in waitingEdits(id)) {
            if (put.change === change) return false
            if (put.changesProgress) return true
        }
        return false
    }

    private fun replaceCompletionProgress(id: AnimeId) {
        cappedCompletions.remove(id)?.get()?.completionProgressReplaced = true
    }

    override suspend fun send(write: ListWrite): Outcome<Unit> {
        val session = session()
        val owner = write.ownerIn(session)
        refusal(owner, session)?.let { return Outcome.Failure(it) }
        val result = CompletableDeferred<Outcome<Unit>>()
        val refusal =
            try {
                locked {
                    refusal(owner, checkNotNull(settled)) ?: null.also { accept(Direct(write, checkNotNull(owner), result, list)) }
                }
            } catch (_: StoreFailure) {
                DataError.StorageError
            }
        return refusal?.let { Outcome.Failure(it) } ?: result.await()
    }

    private fun accept(request: Request) {
        check(!stopped) { STOPPED }
        accepted += request
        queue.trySend(request)
    }

    // A sync nobody asked for waits for the end of MAL's refusal (section 2.3), and is left when a download came meanwhile.
    private fun syncUnasked(owner: SignInId) {
        scope.launch {
            var waited = false
            while (true) {
                val wait = mal.refusedFor()
                if (wait <= Duration.ZERO) break
                waited = true
                delay(wait)
            }
            if (!waited || syncedAt.value == null) sync(owner)
        }
    }

    // W4: a title edited since the download began keeps its values; every other one becomes what MAL has.
    private suspend fun download(owner: SignInId): Outcome<Unit> =
        try {
            val (since, began) =
                locked { if (settled == Session.SignedIn(owner)) changes.value to list else null } ?: return expired
            when (val outcome = mal.fetch(owner)) {
                is Outcome.Failure -> outcome
                is Outcome.Success -> {
                    val fetched = outcome.value.associateByTo(mutableMapOf()) { it.anime.id }
                    val missing =
                        locked {
                            if (list != began) return@locked emptySet()
                            val eligible = removals.keys.filter { canSync(it, since) && removals[it]?.get() != null }
                            for (id in eligible) fetched[id]?.let { observeRemoval(id, it.values) }
                            for (id in pending.keys) {
                                if ((touched[id] ?: 0) > since) continue
                                val entry = fetched[id] ?: continue
                                waitingEdits(id).lastOrNull()?.recoveredDuringCheck = entry.values
                                observeRemoval(id, entry.values)
                            }
                            val stored = local.readAll()
                            for (id in eligible) checkRemovalBaseline(id) { stored[id]?.confirmed?.values }
                            (stored.keys + eligible).filterTo(mutableSetOf()) { it !in fetched && canSync(it, since) }
                        }
                    val kept = missing - checked(missing, fetched, began, owner, since)
                    locked {
                        if (settled !is Session.SignedIn || list != began) return@locked expired
                        val stored = local.readAll()
                        val projection = Projection()

                        fun applies(id: AnimeId) =
                            id !in kept &&
                                (touched[id] ?: 0) <= since &&
                                (id !in pending || id in fetched && id != dispatching?.id)

                        val changed =
                            (stored.keys + fetched.keys)
                                .filter(::applies)
                                .associateWith { id ->
                                    val record = fetched[id]?.record
                                    if (id in pending) projection.entry(id, record) else record?.let { StoredEntry.settled(it) }
                                }.filter { (id, entry) -> entry != stored[id] }
                        val now = clock.instant().takeIf { owedSince.let { it == null || it <= since } }
                        local.download(fetched.values.map { it.anime }, changed, now)
                        projection.commit()
                        saves.entries.removeAll { (retry, id) -> applies(id) && !retry.observe(fetched[id]?.values) }
                        val verified = unsure.keys.removeAll { it !in pending && applies(it) }
                        for (id in pending.keys) {
                            if (id in unsure && applies(id)) unsure[id] = Unverified()
                        }
                        if (verified || changed.isNotEmpty()) changes.value++
                        changed.forEach { (id, entry) ->
                            if (!stored[id]?.shown?.values.sameProgressAs(entry?.shown?.values)) replaceCompletionProgress(id)
                            settled(id, entry)
                        }
                        if (now != null) owedSince = null
                        syncedAt.value = now
                        Outcome.Success(Unit)
                    }
                }
            }
        } catch (_: StoreFailure) {
            Outcome.Failure(DataError.StorageError)
        }

    private fun canSync(
        id: AnimeId,
        since: Long,
    ) = id !in pending && (touched[id] ?: 0) <= since

    // 2.2: only MAL's answer removes a title a paged download missed; the titles it answered, at most [checksPerSync].
    private suspend fun checked(
        missing: Set<AnimeId>,
        fetched: MutableMap<AnimeId, ListEntry>,
        began: Int,
        owner: SignInId,
        since: Long,
    ): Set<AnimeId> {
        val failed =
            mutex.withLock {
                unanswered.retainAll(missing)
                unanswered.toList()
            }
        val fresh = (missing - failed.toSet()).sortedBy { it.value }
        val start = if (fresh.isEmpty()) 0 else random.nextInt(fresh.size)
        val asked = (fresh.drop(start) + fresh.take(start) + failed).take(checksPerSync)
        val answered = mutableSetOf<AnimeId>()
        var inARow = 0
        for (id in asked) {
            if (mutex.withLock { list != began }) break
            val entry = checkedEntry(id, owner, since)
            val error = (entry as? Outcome.Failure)?.error
            if (error != null && error != DataError.NotFound) {
                mutex.withLock {
                    if (list == began) {
                        unanswered.remove(id)
                        unanswered += id
                    }
                }
                if (error in ENDS_CHECKS || ++inARow == FAILED_IN_A_ROW) break else continue
            }
            inARow = 0
            (entry as? Outcome.Success)?.value?.let { fetched[id] = it }
            answered += id
            mutex.withLock { unanswered.remove(id) }
        }
        return answered
    }

    private suspend fun fetchEntry(
        id: AnimeId,
        owner: SignInId,
    ): Outcome<ListEntry?> =
        try {
            mal.fetchEntry(id, owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            unexpected(e)
            Outcome.Failure(DataError.ServerError)
        }

    private suspend fun checkedEntry(
        id: AnimeId,
        owner: SignInId,
        since: Long? = null,
    ): Outcome<ListEntry?> {
        val answer = fetchEntry(id, owner)
        mutex.withLock {
            if (settled?.owner != owner || since != null && !canSync(id, since)) return@withLock
            when (answer) {
                is Outcome.Success -> {
                    observeRemoval(id, answer.value?.values)
                    checkRemovalBaseline(id) { local.read(id)?.membership()?.values }
                }
                is Outcome.Failure -> if (answer.error == DataError.NotFound) observeRemoval(id, null)
            }
        }
        return answer
    }

    private val Put.needsProgress: Boolean
        get() = change.stepped || (from != null && values != null && changesProgress)

    private suspend fun Put.verification(): Outcome<ListEntry?> {
        val answer = fetchEntry(id, change.list)
        return if (answer == Outcome.Failure(DataError.NotFound)) Outcome.Success(null) else answer
    }

    private suspend fun verifyBeforeSend(put: Put): Outcome<ListEntry?>? {
        if (put.condition != Condition.Unchanged && !put.needsProgress) return null
        val id = put.id
        locked {
            if (list != put.list || (epochs[id] ?: 0) != put.epoch || settled !is Session.SignedIn) return null
            val state = unsure[id] ?: return null
            if (put.condition != Condition.Unchanged && !state.progress) return null
            put.recoveredDuringCheck = null
        }
        repeat(MAX_VERIFICATIONS) { attempt ->
            val answer = put.verification()
            locked {
                if (list != put.list || (epochs[id] ?: 0) != put.epoch || settled !is Session.SignedIn) return null
                val recovered = put.recoveredDuringCheck
                if (answer is Outcome.Success && recovered != null && !recovered.sameAsWritten(answer.value?.values)) {
                    observeRemoval(id, answer.value?.values)
                    put.recoveredDuringCheck = null
                    unsure[id] = Unverified(progress = true, patches = unsure[id]?.patches.orEmpty())
                } else {
                    dispatching = put
                    if (attempt == 0 && answer is Outcome.Failure && unsure[id]?.unanswered == false) return null
                    return answer
                }
            }
        }
        return Outcome.Failure(DataError.ServerError)
    }

    private class Edit(
        val applied: ListChange.Application,
        val named: Set<ListField>?,
    )

    private inner class Projection(
        val capped: ListChange? = null,
        val cap: Int? = null,
    ) {
        private val edits = mutableMapOf<Put, Edit?>()

        fun entry(
            id: AnimeId,
            confirmed: ListRecord?,
            written: Set<ListField> = emptySet(),
        ): StoredEntry {
            var shown = confirmed
            for (put in waitingEdits(id).toList().asReversed()) {
                if (put.discarded || !put.appliesTo(shown?.values)) continue
                val rebase = put.from != shown?.values || put.write is ListWrite.Undo || put.write is ListWrite.Retry
                val values =
                    if (put.condition == Condition.Always && rebase) {
                        val edit = put.rebase(shown, written)
                        edits[put] = edit
                        if (edit == null) continue
                        edit.applied.after
                    } else {
                        put.values
                    }
                shown = values?.let { ListRecord(it, checkNotNull(put.change.after).updatedAt) }
            }
            return StoredEntry(shown, confirmed, unconfirmed = true)
        }

        private fun Put.rebase(
            current: ListRecord?,
            written: Set<ListField>,
        ): Edit? {
            val before = current?.values
            val retry = (write as? ListWrite.Retry)?.failure?.saveRetry
            val intent = (if (retry != null) retry.left(before, written) else write.left(before)) ?: return null
            if (current == null && intent !is ListWrite.Save && intent !is ListWrite.Remove) return null
            if (intent is ListWrite.Save && before != null) {
                val eligible = named ?: ListField.entries.toSet()
                val fields = intent.only?.intersect(eligible) ?: eligible
                if (fields.isEmpty()) return null
                return Edit(ListChange.Application(before, intent.values.over(before, fields)), fields)
            }
            val entry = current?.let { ListEntry(anime, it.values, it.updatedAt) }
            val next =
                when {
                    intent is ListWrite.Undo -> {
                        if (intent.obsolete) return null
                        val original = intent.change
                        val staged = edits.entries.firstOrNull { it.key.change === original }
                        val applied = if (staged == null) original.application else staged.value?.applied ?: return null
                        original.revert(
                            entry,
                            progressUnsettled = preservePendingProgress,
                            applied = applied,
                            capped = if (original === capped) cap else original.confirmedCappedWatched,
                        )
                    }
                    else -> intent.applyTo(entry, today())
                }
            val fields = (intent as? ListWrite.Save)?.only ?: if (before != null && next != null) next.changedFrom(before) else named
            return Edit(ListChange.Application(before, next), fields)
        }

        fun acceptedProgress(
            put: Put,
            sent: SentValues?,
            answer: ListRecord?,
        ): Boolean {
            if (!put.change.stepped || answer == null) return put.changesProgress
            val before = put.from ?: return put.changesProgress
            val applied = answer.values.over(before, sent?.fields.orEmpty())
            if (applied == before) {
                edits[put] = null
            } else if (applied != put.values) {
                edits[put] = Edit(ListChange.Application(before, applied), put.named)
            }
            return !before.sameProgressAs(applied)
        }

        fun commit() {
            if (capped != null) capped.confirmedCappedWatched = cap
            for ((put, edit) in edits) {
                if (edit == null) {
                    put.change.discard()
                } else {
                    put.from = edit.applied.before
                    put.values = edit.applied.after
                    put.named = edit.named
                    put.change.application = edit.applied
                }
            }
        }
    }

    private fun Put.sentTo(
        confirmed: ListValues?,
        unseen: Boolean,
    ): SentValues? {
        val next = values ?: return null
        val fields =
            when {
                unseen -> named ?: ListField.entries.toSet()
                from == null && confirmed != null -> named?.intersect(next.changedFrom(confirmed))
                else -> null
            }
        return next.sentOver(from, confirmed, fields)
    }

    // W1 and W2: one request at a time; a failure returns the title to the confirmed values and drops its waiting edits.
    private suspend fun send(put: Put) {
        val id = put.id
        val verified = verifyBeforeSend(put)
        val (failure, confirmed, unseen) =
            locked {
                if ((epochs[id] ?: 0) != put.epoch || list != put.list) return
                if (verified is Outcome.Success) {
                    confirm(verified.value?.anime ?: put.anime, verified.value?.record)
                    observeSaves(id, verified.value?.values)
                    verified(id)
                }
                val confirmed = local.read(id)?.entry?.confirmed
                if (put.discarded || !put.appliesTo(confirmed?.values)) {
                    put.change.discard()
                    finish(id)
                    confirm(put.anime, confirmed)
                    return
                }
                dispatching = put
                val failure = if (settled is Session.SignedIn) verified as? Outcome.Failure else expired
                Triple(failure, confirmed, unsure[id]?.unanswered == true)
            }
        val sent = put.sentTo(confirmed?.values, unseen)
        val outcome =
            when {
                failure != null -> failure
                put.values == null && confirmed == null -> Outcome.Success(null)
                put.values != null && sent == null -> Outcome.Success(confirmed)
                else -> {
                    put.attempt = Attempt(sent)
                    mal.put(put.anime, sent, put.change.list).recorded()
                }
            }
        if (outcome is Outcome.Failure && !outcome.error.unsure) put.attempt = null
        val recovery =
            locked {
                if (list != put.list) return@locked null
                when (outcome) {
                    is Outcome.Success -> {
                        finish(id)
                        val projection = Projection(put.cappedChange(sent, outcome.value), outcome.value?.values?.watchedEpisodes)
                        confirm(
                            put.anime,
                            outcome.value,
                            attempt = put.attempt,
                            projection = projection,
                            progressAccepted = projection.acceptedProgress(put, sent, outcome.value),
                        )
                        if (put.attempt != null) {
                            verified(id)
                        } else if (put.from == put.values) {
                            put.change.discard()
                        }
                        null
                    }
                    is Outcome.Failure -> {
                        val stored = local.read(id)?.entry
                        val back = mapOf(id to stored?.confirmed?.let { StoredEntry.settled(it) })
                        touch(id)
                        if (outcome.error.unsure) owe(back) else local.write(back)
                        val retry = discard(put)
                        put.reportFailure(retry, stored?.confirmed?.values, outcome.error)
                        settled?.owner.takeIf { outcome.error.unsure }
                    }
                }
            }
        recovery?.let(::syncUnasked)
    }

    private fun finish(id: AnimeId) {
        val waiting = (pending[id] ?: 1) - 1
        if (waiting > 0) pending[id] = waiting else endPending(id)
    }

    private fun endPending(id: AnimeId) {
        pending.remove(id)
        if (unsure[id]?.unanswered == false) verified(id)
    }

    private fun Put.cappedChange(
        sent: SentValues?,
        answer: ListRecord?,
    ): ListChange? {
        val total = anime.malEpisodes ?: return null
        val asked = sent?.watchedEpisodes ?: return null
        val confirmed = answer?.values ?: return null
        return change.takeIf {
            !it.stepped && it.completed && asked > total && confirmed.watchedEpisodes == total && confirmed.status == values?.status
        }
    }

    // MAL may have made a write whose answer was lost, could not be read, or was cut off: a download says what it has.
    private val DataError.unsure: Boolean get() = this == DataError.ServerError || this == DataError.NoConnection

    private fun Put.reportFailure(
        retry: ListWrite?,
        confirmed: ListValues?,
        error: DataError,
    ) {
        val dispatched = attempt
        if (dispatched != null) markUnseen(id, dispatched)
        if (retry == null) return
        val possible = mutableSetOf(confirmed)
        val patches = if (retry is ListWrite.Save) unsure[id]?.patches.orEmpty() else setOfNotNull(dispatched?.sent)
        for (patch in patches) {
            if (confirmed != null || patch.status != null) possible += patch.over(confirmed)
        }
        if (dispatched != null && dispatched.sent == null) possible += null
        publish(WriteFailure(error, retry, settled?.owner, Untouched(possible)))
    }

    private fun discard(failed: Put): ListWrite? {
        val edits =
            accepted.filterIsInstance<Put>().filter {
                it.id == failed.id && it.list == failed.list && it.epoch == failed.epoch && !it.discarded
            }
        epochs[failed.id] = failed.epoch + 1
        endPending(failed.id)
        edits.forEach { it.change.discard() }
        val first = edits.firstOrNull() ?: return null
        val shown = edits.last().values ?: return ListWrite.Remove(failed.anime)
        val named = edits.map { it.named }
        val only = if (null in named) null else named.flatMapTo(mutableSetOf()) { checkNotNull(it) }.takeIf { it.isNotEmpty() }
        return ListWrite.Save(failed.anime, shown, only, addOnly = first.condition == Condition.Absent && shown == first.values)
    }

    // The list counts as never downloaded until a download begun after now succeeds, also across a process death (W5).
    private suspend fun owe(entries: Map<AnimeId, StoredEntry?>) {
        local.restore(entries)
        syncedAt.value = null
        owedSince = ++changes.value
    }

    // A request the store or the engine failed under is a failed write (W2) MAL may have made; its Retry carries the last edit.
    private suspend fun lost(
        put: Put,
        error: DataError,
    ) {
        val id = put.id
        val owner =
            mutex.withLock {
                try {
                    settle()
                } catch (_: StoreFailure) {
                }
                if (list != put.list || (epochs[id] ?: 0) != put.epoch) return
                val retry = discard(put)
                touch(id)
                var baseline = put.from
                try {
                    val confirmed = local.read(id)?.entry?.confirmed
                    baseline = confirmed?.values
                    local.restore(mapOf(id to confirmed?.let { StoredEntry.settled(it) }))
                } catch (_: StoreFailure) {
                }
                syncedAt.value = null
                owedSince = ++changes.value
                put.reportFailure(retry, baseline, error)
                settled?.owner
            }
        owner?.let(::syncUnasked)
    }

    // N9: the write is applied to the entry as MAL has it now, and nothing is sent when that changes nothing.
    private suspend fun send(direct: Direct): Outcome<Unit> {
        val id = direct.id
        if (!current(direct)) return expired
        if (direct.write.obsolete) return Outcome.Success(Unit)
        val confirmed =
            when (val outcome = checkedEntry(id, direct.owner)) {
                is Outcome.Failure -> return outcome
                is Outcome.Success -> outcome.value
            }
        val write = direct.write.left(confirmed?.values) ?: return Outcome.Success(Unit)
        val values = write.applyTo(confirmed, today())
        val refusal =
            when {
                confirmed == null && write !is ListWrite.Save && write !is ListWrite.Remove -> DataError.NotFound
                write is ListWrite.MarkWatched && confirmed != null && confirmed.values.watchedEpisodes < write.episode - 1 ->
                    DataError.InvalidRequest
                else -> null
            }
        if (refusal != null) return Outcome.Failure(refusal)
        val sent = values?.sentOver(confirmed?.values, confirmed?.values)
        val entry =
            if (values == confirmed?.values || (values != null && sent == null)) {
                confirmed
            } else {
                if (!current(direct)) return expired
                if (direct.write.obsolete) return Outcome.Success(Unit)
                direct.attempt = Attempt(sent)
                when (val outcome = mal.put(confirmed?.anime ?: write.anime, sent, direct.owner)) {
                    is Outcome.Failure -> return outcome.also { failedUnseen(direct, it.error) }
                    is Outcome.Success -> outcome.value
                }
            }
        locked {
            if (list == direct.list) {
                confirm(entry?.anime ?: write.anime, entry?.record, attempt = direct.attempt, observed = confirmed?.values)
                if (direct.attempt == null) observeSaves(id, confirmed?.values)
                verified(id)
            }
        }
        return Outcome.Success(Unit)
    }

    // N9's write owes a download on the same rule.
    private suspend fun failedUnseen(
        direct: Direct,
        error: DataError,
    ) {
        if (error.unsure) madeUnseen(direct)
    }

    // A write MAL may have made unseen marks its title and owes a download; a store that fails to keep that still gets it.
    private suspend fun madeUnseen(direct: Direct) {
        val owes =
            try {
                locked {
                    (list == direct.list).also {
                        if (it) {
                            touch(direct.id)
                            markUnseen(direct.id, checkNotNull(direct.attempt))
                            syncedAt.value = null
                            owedSince = ++changes.value
                            local.restore(emptyMap())
                        }
                    }
                }
            } catch (_: StoreFailure) {
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                unexpected(e)
                true
            }
        if (owes) syncUnasked(direct.owner)
    }

    private fun SentValues?.canChangeProgress(): Boolean = this == null || ListField.WatchedEpisodes in fields || ListField.Status in fields

    private fun verified(id: AnimeId) {
        if (unsure.remove(id) != null) changes.value++
    }

    private fun markUnseen(
        id: AnimeId,
        attempt: Attempt,
    ) {
        val previous = unsure[id]
        val patches = previous?.patches.orEmpty()
        val sent = attempt.sent
        unsure[id] =
            Unverified(
                progress = previous?.progress == true || sent.canChangeProgress(),
                patches = if (sent == null) patches else patches + sent,
            )
    }

    private fun Outcome<ListEntry?>.recorded(): Outcome<ListRecord?> =
        when (this) {
            is Outcome.Success -> Outcome.Success(value?.record)
            is Outcome.Failure -> this
        }

    private suspend fun current(request: Request): Boolean = locked { settled is Session.SignedIn && list == request.list }

    // MAL's answer is the confirmed entry, and the shown one when no edit is waiting and its values differ from it.
    private suspend fun confirm(
        anime: Anime,
        answer: ListRecord?,
        attempt: Attempt? = null,
        projection: Projection = Projection(),
        observed: ListValues? = answer?.values,
        progressAccepted: Boolean = false,
    ) {
        val id = anime.id
        if (attempt != null) touch(id)
        val written = attempt?.sent?.fields.orEmpty()
        observeRemoval(id, observed)
        if (observed != answer?.values) observeRemoval(id, answer?.values)
        val title = local.read(id)
        val stored = title?.entry
        if (attempt != null) {
            retireRemoval(id, stored?.confirmed?.values, answer?.values)
        } else {
            checkRemovalBaseline(id) { stored?.confirmed?.values }
        }
        val shown = stored?.shown
        val next =
            when {
                id in pending -> projection.entry(id, answer, written)
                answer == null -> null
                shown?.values == answer.values -> StoredEntry.settled(shown)
                else -> StoredEntry.settled(answer)
            }
        if (next != stored) {
            if (title == null && next != null) local.add(anime, next) else local.write(mapOf(id to next))
            if (attempt == null) touch(id)
        }
        projection.commit()
        if (attempt != null) {
            if (observed != answer?.values) observeSaves(id, observed)
            observeSaves(id, answer?.values, written)
        }
        if (progressAccepted) {
            replaceCompletionProgress(id)
        } else if (cappedCompletions[id]?.get() != null) {
            val previous = stored?.confirmed?.values
            if (!previous.sameProgressAs(observed) || !previous.sameProgressAs(answer?.values)) replaceCompletionProgress(id)
        }
        projection.capped?.let {
            cappedCompletions.entries.removeAll { it.value.get() == null }
            cappedCompletions[id] = WeakReference(it)
        }
        settled(id, next)
    }

    // The store agrees with the session: nothing signed out (S9), else the list of its sign-in alone, expired too (S6).
    private suspend fun settle() {
        val session = sessions.first()
        if (session == settled) return
        val owner = session.owner
        val state = owner?.let { local.state() }
        if (state == null || state.owner != owner) {
            forget(owner)
        } else {
            syncedAt.value = state.syncedAt
            restore(checkNotNull(owner))
        }
        settled = session
    }

    private suspend fun forget(owner: SignInId?) {
        list++
        discardPending()
        clearRemovals()
        saves.clear()
        cappedCompletions.values.forEach { it.get()?.completionProgressReplaced = true }
        cappedCompletions.clear()
        epochs.clear()
        touched.clear()
        owedSince = null
        unsure.clear()
        syncedAt.value = null
        synchronized(held) { held.clear() }
        unanswered.clear()
        local.clear(owner)
        restored = true
    }

    // W5: an edit whose request died with an earlier process returns to the confirmed values, and the list is synced.
    private suspend fun restore(owner: SignInId) {
        if (restored) return
        val returned = returnToConfirmed()
        restored = true
        if (returned) syncUnasked(owner)
    }

    // The requests of these titles were cut off, so what MAL has of them is not known: a sync is owed.
    private suspend fun returnToConfirmed(): Boolean {
        val unconfirmed = local.readAll().filterValues { it.unconfirmed }
        if (unconfirmed.isEmpty()) return false
        local.restore(unconfirmed.mapValues { (_, stored) -> stored.confirmed?.let { StoredEntry.settled(it) } })
        syncedAt.value = null
        for (id in unconfirmed.keys) unsure[id] = Unverified(progress = true)
        return true
    }

    private fun discardPending() {
        accepted.filterIsInstance<Put>().forEach { it.change.discard() }
        pending.clear()
    }

    private suspend fun stop() {
        val directs =
            mutex.withLock {
                stopped = true
                restored = true
                queue.close()
                discardPending()
                clearRemovals()
                saves.clear()
                cappedCompletions.values.forEach { it.get()?.completionProgressReplaced = true }
                cappedCompletions.clear()
                try {
                    if (settled != null) returnToConfirmed()
                } catch (_: StoreFailure) {
                } catch (_: CancellationException) {
                }
                accepted.filterIsInstance<Direct>().also { accepted.clear() }
            }
        directs.forEach { it.result.completeExceptionally(IllegalStateException(STOPPED)) }
    }

    // The session as it is; a store that does not agree with it yet, as after a clear that failed, is asked again.
    private suspend fun session(): Session {
        val session = sessions.first()
        if (session != settled) follow()
        return session
    }

    // A Retry is what is left of its failed write over [current]; null when nothing is.
    private fun ListWrite.left(current: ListValues?): ListWrite? = if (this is ListWrite.Retry) failure.left(current) else this

    private suspend inline fun <T> locked(block: () -> T): T =
        mutex.withLock {
            settle()
            block()
        }

    private suspend inline fun <T> remoteCall(call: () -> Outcome<T>): Outcome<T> =
        try {
            call()
        } catch (e: Exception) {
            stores.ended(e)
            when {
                sessions.first() !is Session.SignedIn -> expired
                e is IOException -> Outcome.Failure(DataError.NoConnection)
                else -> Outcome.Failure(DataError.ServerError).also { unexpected(e) }
            }
        }

    private fun touch(id: AnimeId) {
        touched[id] = ++changes.value
    }

    private fun today(): LocalDate = LocalDate.now(clock)

    companion object {
        // Asked one after another; a user who removed more on the website sees them go over the next syncs.
        const val CHECKS_PER_SYNC = 20

        private const val STOPPED = "The list's scope has ended"
        private val expired = Outcome.Failure(DataError.SessionExpired)
        private const val WRONG_TITLE = "MAL's client answered about another title"
        private const val HELD_FAILURES = 16
        private const val MAX_VERIFICATIONS = 3

        // A failing entry endpoint costs this many checks, while one broken title holds back nothing.
        private const val FAILED_IN_A_ROW = 2

        // Answers that say MAL will not answer the next check either.
        private val ENDS_CHECKS = setOf(DataError.Refused, DataError.NoConnection, DataError.SessionExpired, DataError.ListEnded)
    }
}
