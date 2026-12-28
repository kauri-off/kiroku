package io.github.kauri_off.kiroku.data.recorder

import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SessionOwner
import io.github.kauri_off.kiroku.data.manga.MangaListQuery
import io.github.kauri_off.kiroku.data.manga.mangaListPage
import io.github.kauri_off.kiroku.data.network.AUTHORIZATION
import io.github.kauri_off.kiroku.data.network.MalFields
import io.github.kauri_off.kiroku.data.network.MalHttp
import io.github.kauri_off.kiroku.data.network.NotSentAgain
import io.github.kauri_off.kiroku.data.network.RequestOwnerEnded
import io.github.kauri_off.kiroku.data.network.Sends
import io.github.kauri_off.kiroku.data.network.bearer
import io.github.kauri_off.kiroku.data.network.checkListContinuation
import io.github.kauri_off.kiroku.data.network.integerText
import io.github.kauri_off.kiroku.data.network.isListJson
import io.github.kauri_off.kiroku.data.network.listOffset
import io.github.kauri_off.kiroku.data.network.uniqueJsonObject
import io.github.kauri_off.kiroku.data.session.Attempt
import io.github.kauri_off.kiroku.data.session.MalSession
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

// The title a recording is made on, as MAL names it.
data class RecordedTitle(
    val id: Long,
    val name: String,
    val episodes: Int,
    val media: RecorderMedia = RecorderMedia.Anime,
)

enum class RecorderMedia { Anime, Manga }

// Why the recorder did not start, stopped, or could not take its title off the list.
sealed interface Halt {
    data object OnTheList : Halt

    data object NotFinished : Halt

    data object TooFewEpisodes : Halt

    data object NoSuchTitle : Halt

    data object NotSignedIn : Halt

    data object NoAnswer : Halt

    data object Interrupted : Halt

    data object Unconfirmed : Halt

    data object JournalUnreadable : Halt

    data object JournalRetained : Halt

    data object BackingOff : Halt

    // The device's own store failed.
    data object Storage : Halt

    // Another user is signed in than the one whose list the title was put on.
    data object AnotherAccount : Halt

    // MAL answered the removal, and still shows the title on the list.
    data object StillOnTheList : Halt

    // MAL limits requests.
    data class Refused(
        val status: Int,
    ) : Halt

    data class Unexpected(
        val status: Int,
    ) : Halt
}

// What became of the user's list.
enum class ListAfter {
    // Nothing was written.
    Untouched,

    // The recorder's title is off the list, which holds the titles it held before the recording.
    Same,

    // The title is off the list, which holds other titles than before the recording.
    Differs,

    // The title is off the list, which was not compared.
    Removed,

    // The title may still be on the list.
    Left,

    Unresolved,

    Absent,
    ;

    val needsRecovery: Boolean get() = this == Left || this == Unresolved
}

sealed interface Recording {
    data object Idle : Recording

    data class Checking(
        val title: Long,
    ) : Recording

    // A recording may be made on the title: nothing is written before [SignedInRecorder.record] is called with it.
    data class Checked(
        val title: RecordedTitle,
    ) : Recording

    data class Running(
        val title: RecordedTitle,
        val answers: Int,
        val of: Int,
    ) : Recording

    data class Removing(
        val title: RecordedTitle,
        val checking: Boolean = false,
    ) : Recording

    data object Reading : Recording

    data class ReadRecorded(
        val answers: Int,
        val folder: File,
    ) : Recording

    data class ReadStopped(
        val at: String,
        val halt: Halt,
        val answers: Int,
        val folder: File?,
    ) : Recording

    data class NotStarted(
        val halt: Halt,
    ) : Recording

    data class Recorded(
        val title: RecordedTitle,
        val answers: Int,
        val folder: File,
        val list: ListAfter,
    ) : Recording

    // The run ended at the request [at]; its answers wait in [folder] and replaced none.
    data class Stopped(
        val title: RecordedTitle,
        val at: String,
        val halt: Halt,
        val answers: Int,
        val folder: File?,
        val list: ListAfter,
        val cleanupHalt: Halt? = null,
    ) : Recording

    // The title of a recording that did not take it off the list, and whether it is off now.
    data class Leftover(
        val title: RecordedTitle,
        val list: ListAfter,
        val halt: Halt?,
    ) : Recording
}

// Where the answers go, each as MAL sent it: those of a run that ended, and those of the run in hand.
class RecorderFolders(
    val recorded: File,
    val run: File,
)

// The recorder of a source; [journal] and [folders] are asked for off the main thread, the folders only by a run.
fun signedInRecorder(
    session: Lazy<MalSession>,
    http: MalHttp,
    journal: () -> File,
    folders: () -> RecorderFolders,
    privateReads: () -> File,
    scope: CoroutineScope,
    privateMutations: (() -> File)? = null,
): SignedInRecorder = SignedInRecorder(session, http, journal, folders, privateReads, scope, privateMutations = privateMutations)

class SignedInRecorder internal constructor(
    private val session: Lazy<MalSession>,
    private val http: MalHttp,
    journalFile: () -> File,
    folders: () -> RecorderFolders,
    privateReads: () -> File,
    scope: CoroutineScope,
    private val pause: suspend () -> Unit = { delay(PAUSE_MILLIS) },
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val writePrivateFile: (File, String) -> Unit = { file, text -> file.writeText(text) },
    privateMutations: (() -> File)? = null,
) {
    private val journal by lazy { Journal(journalFile()) }
    private val files by lazy(folders)
    private val privateRoot by lazy(privateReads)
    private val work = scope + dispatcher
    private val busy = Mutex()
    private val shown = MutableStateFlow<Recording>(Recording.Idle)
    val state: StateFlow<Recording> = shown.asStateFlow()
    private val mangaFiles = privateMutations?.let { MangaRecordingFiles(it, work) }
    val canRecordManga: Boolean get() = mangaFiles != null
    private var checkedOwner: SessionOwner? = null
    private var watchingMangaOwner = false

    fun forgetMangaCaptures() {
        mangaFiles?.forget(::clearMangaReport)
    }

    private fun clearMangaReport() =
        shown.update {
            when {
                it is Recording.Recorded && it.title.media == RecorderMedia.Manga -> Recording.Idle
                it is Recording.Stopped && it.title.media == RecorderMedia.Manga ->
                    if (it.list.needsRecovery) it.copy(folder = null, answers = 0) else Recording.Idle
                else -> it
            }
        }

    private fun watchMangaOwner(files: MangaRecordingFiles) {
        if (watchingMangaOwner) return
        watchingMangaOwner = true
        work.launch {
            session.value.observeSession().collect { sessionState ->
                files.forgetRetired(session.value::isCurrentOwner, ::clearMangaReport)
                if (sessionState is Session.Expired) {
                    files.discardPartial()
                    shown.update {
                        if (it is Recording.Stopped && it.title.media == RecorderMedia.Manga) it.copy(folder = null, answers = 0) else it
                    }
                }
            }
        }
    }

    // Of the work in hand, which holds [busy].
    private var sent = 0
    private var stored = 0
    private var running: RecordedTitle? = null
    private var mangaRequest = RUN

    internal val started: Job =
        work.launch {
            busy.withLock {
                mangaFiles?.forget()
                guardingJournal { journal.read()?.let { shown.value = leftover(it, readOnly = it.mangaExplicitRemoval) } }
            }
        }

    fun check(
        title: Long,
        media: RecorderMedia = RecorderMedia.Anime,
    ): Job {
        val owner = if (session.isInitialized()) session.value.signedInOwner() else null
        return act {
            val left = journal.read()
            if (left == null) shown.value = Recording.Checking(title)
            checkedOwner = owner
            shown.value =
                when {
                    left != null -> Recording.Leftover(left.title, left.recoveryStatus, null)
                    owner == null -> Recording.NotStarted(Halt.NotSignedIn)
                    media == RecorderMedia.Anime -> owner.checked(title)
                    canRecordManga -> checkedManga(title, owner)
                    else -> Recording.NotStarted(Halt.NotSignedIn)
                }
        }
    }

    fun record(title: RecordedTitle): Job =
        act {
            val checked = shown.value as? Recording.Checked ?: return@act
            if (checked.title !== title) return@act
            val owner = checkedOwner ?: return@act
            journal.read()?.let { left ->
                shown.value = Recording.Leftover(left.title, left.recoveryStatus, null)
                return@act
            }
            when (title.media) {
                RecorderMedia.Anime -> shown.value = owner.ran(title)
                RecorderMedia.Manga -> runManga(title, owner, checkNotNull(mangaFiles))
            }
        }

    fun recordReads(capture: ReadCapture): Job {
        val owner = if (session.isInitialized()) session.value.signedInOwner() else null
        return act {
            val left = journal.read()
            shown.value =
                if (left == null) {
                    shown.value = Recording.Reading
                    readCapture(capture, owner)
                } else {
                    Recording.Leftover(left.title, left.recoveryStatus, null)
                }
        }
    }

    // One more try at taking off the list what a recording left there.
    fun remove(): Job = recover(readOnly = false)

    fun recheck(): Job = recover(readOnly = true)

    private fun recover(readOnly: Boolean): Job =
        act {
            val left =
                try {
                    journal.read()
                } catch (error: Journal.Unreadable) {
                    shown.update { current ->
                        when (current) {
                            is Recording.Stopped ->
                                current
                                    .takeIf { it.title.media == RecorderMedia.Manga && it.list.needsRecovery }
                                    ?.copy(list = ListAfter.Unresolved, cleanupHalt = Halt.JournalUnreadable)
                            is Recording.Leftover ->
                                current
                                    .takeIf { it.title.media == RecorderMedia.Manga && it.list.needsRecovery }
                                    ?.copy(list = ListAfter.Unresolved, halt = Halt.JournalUnreadable)
                            else -> null
                        } ?: throw error
                    }
                    return@act
                } ?: return@act
            if (left.title.media == RecorderMedia.Manga) {
                val list =
                    when (val current = shown.value) {
                        is Recording.Stopped -> current.list
                        is Recording.Leftover -> current.list
                        else -> return@act
                    }
                val expected = if (readOnly) ListAfter.Unresolved else ListAfter.Left
                if (list != expected) return@act
            } else if (readOnly != (left.animeProof == null)) {
                return@act
            }
            val stopped = (shown.value as? Recording.Stopped)?.takeIf { it.title == left.title && left.title.media == RecorderMedia.Manga }
            val recovered = leftover(left, readOnly)
            val owner = if (stopped != null) session.value.signedInOwner() else null
            if (stopped != null && owner != null && mangaFiles != null) {
                mangaFiles.report(owner, stopped.folder) { folder ->
                    shown.value = if (folder == null) recovered else stopped.copy(list = recovered.list, cleanupHalt = recovered.halt)
                }
            } else {
                shown.value = recovered
            }
        }

    private val Journal.Left.recoveryStatus: ListAfter
        get() =
            when (title.media) {
                RecorderMedia.Anime -> if (animeProof == null) ListAfter.Unresolved else ListAfter.Left
                RecorderMedia.Manga -> if (removableMangaProof == null || mangaExplicitRemoval) ListAfter.Unresolved else ListAfter.Left
            }

    // Back to the start, unless work is running or a title may still be on the list.
    fun dismiss() = shown.update { if (it.settled) Recording.Idle else it }

    private val Recording.settled: Boolean
        get() =
            when (this) {
                is Recording.Checked, is Recording.NotStarted, is Recording.ReadRecorded, is Recording.ReadStopped -> true
                is Recording.Recorded -> !list.needsRecovery
                is Recording.Stopped -> !list.needsRecovery
                is Recording.Leftover -> !list.needsRecovery
                else -> false
            }

    // One piece of work at a time; a call made while another runs does nothing.
    private fun act(block: suspend () -> Unit): Job =
        work.launch {
            if (!busy.tryLock()) return@launch
            try {
                guardingJournal(block)
            } finally {
                busy.unlock()
            }
        }

    private suspend fun guardingJournal(block: suspend () -> Unit) {
        try {
            block()
        } catch (_: Journal.Unreadable) {
            shown.value = Recording.NotStarted(Halt.JournalUnreadable)
        }
    }

    private fun begin(title: RecordedTitle?) {
        sent = 0
        stored = 0
        running = title
        mangaRequest = RUN
    }

    private suspend fun SessionOwner.checked(id: Long): Recording =
        try {
            begin(null)
            Recording.Checked(recordable(ask(CHECK, entry(id, MalFields.OWN_ENTRY), kept = false, expected = ::knownOrNot), id))
        } catch (halted: Halted) {
            Recording.NotStarted(halted.halt)
        }

    private suspend fun readCapture(
        capture: ReadCapture,
        owner: SessionOwner?,
    ): Recording {
        if (owner == null) return Recording.NotStarted(Halt.NotSignedIn)
        begin(null)
        val pending =
            try {
                session.value.withOwner(owner) {
                    val directory = Files.createDirectories(File(privateRoot, capture.key).toPath())
                    Files.createDirectory(directory.resolve("run-${UUID.randomUUID()}")).toFile()
                } ?: return Recording.NotStarted(Halt.AnotherAccount)
            } catch (_: IOException) {
                return Recording.ReadStopped(RUN, Halt.Storage, 0, null)
            }
        return try {
            capturePages(capture, owner, pending)
            val finished = File(pending.parentFile, "capture-${pending.name.removePrefix("run-")}")
            val kept =
                session.value.withOwner(owner) {
                    filed(RUN) { Files.move(pending.toPath(), finished.toPath(), StandardCopyOption.ATOMIC_MOVE) }
                }
            if (kept == null) throw Halted(Halt.AnotherAccount, RUN)
            Recording.ReadRecorded(stored, finished)
        } catch (halted: Halted) {
            Recording.ReadStopped(halted.at, halted.halt, stored, pending)
        }
    }

    private suspend fun capturePages(
        capture: ReadCapture,
        owner: SessionOwner,
        pending: File,
    ) {
        var previousOffset: Int? = null
        var offset = 0
        repeat(capture.pages) { index ->
            val name = capture.answer(index)
            val answer = send(name, get("${capture.request}&offset=$offset"), owner, RequestKind.PrivateRead)
            storePrivate(name, answer.kept, pending)
            expect(name, answer, ::ok)
            val next = nextReadOffset(capture, name, answer, offset, previousOffset) ?: return
            if (index == capture.pages - 1) {
                if (capture == ReadCapture.Suggestions) return
                throw Halted(Halt.Unexpected(answer.status), name)
            }
            previousOffset = offset
            offset = next
        }
    }

    private fun nextReadOffset(
        capture: ReadCapture,
        name: String,
        answer: Answer,
        offset: Int,
        previousOffset: Int?,
    ): Int? =
        runCatching {
            val page = checkNotNull(answer.page)
            val entries = page.getValue("data") as JsonArray
            val paging = page["paging"]?.takeUnless { it is JsonNull }?.jsonObject
            if (capture == ReadCapture.MangaList) {
                check("error" !in page)
                checkNotNull(paging).checkListContinuation(previousOffset, entries.size)
            }
            val next = paging?.listOffset("next")
            check(next == null || (next > offset && (capture != ReadCapture.MangaList || next - offset == entries.size)))
            next
        }.getOrElse { throw Halted(Halt.Unexpected(answer.status), name) }

    private suspend fun checkedManga(
        id: Long,
        owner: SessionOwner,
    ): Recording =
        try {
            begin(null)
            val answer = askManga(CHECK, get("manga/$id?fields=id,title"), owner, ::knownOrNot)
            if (answer.status == NOT_FOUND) throw Halted(Halt.NoSuchTitle, CHECK)
            val page = answer.result ?: throw Halted(Halt.Unexpected(answer.status), CHECK)
            val name = page.recorderText("title")
            if (page.positiveId() != id || name == null) throw Halted(Halt.Unexpected(answer.status), CHECK)
            val title = RecordedTitle(id, name, 0, RecorderMedia.Manga)
            if (mangaMembership(title, owner, ABSENT).present) throw Halted(Halt.OnTheList, ABSENT)
            Recording.Checked(title)
        } catch (halted: Halted) {
            Recording.NotStarted(halted.halt)
        }

    private suspend fun runManga(
        title: RecordedTitle,
        owner: SessionOwner,
        files: MangaRecordingFiles,
    ) {
        begin(title)
        shown.value = Recording.Running(title, 0, MangaRecordingAnswers)
        val first = PatchAttempt()
        val edit = PatchAttempt()
        var pending: File? = null
        var left: Journal.Left? = null
        var priorToEdit: Journal.Left? = null
        var continuityMatched = false
        var list = ListAfter.Untouched
        var failure: Halted? = null
        var cleanupHalt: Halt? = null
        var published = false
        try {
            val user = mangaUser(owner)
            watchMangaOwner(files)
            val directory = asOwner(owner, RUN) { filed(RUN) { files.start(owner) } }
            pending = directory
            val before = mangaMembership(title, owner, ABSENT)
            if (before.present) throw Halted(Halt.OnTheList, ABSENT)
            saveManga(MANGA_ABSENT, before.kept(MANGA_ABSENT), directory)
            val intent = Journal.Left(title, user)
            asOwner(owner, JOURNAL) {
                filed(JOURNAL) { journal.write(intent) }
                left = intent
                list = ListAfter.Unresolved
            }
            for ((index, write) in MangaWrites.withIndex()) {
                val (name, form) = write
                val attempt = if (index == 0) first else edit
                if (index != 0) {
                    val verified = checkNotNull(left)
                    val guard = verified.copy(mangaPendingEdit = true)
                    asOwner(owner, JOURNAL) {
                        filed(JOURNAL) { journal.write(guard) }
                        left = guard
                        priorToEdit = verified
                        list = ListAfter.Unresolved
                    }
                    val current = mangaMembership(title, owner, MANGA_BEFORE_EDIT)
                    continuityMatched = current.proof == verified.mangaProof
                    saveManga(MANGA_BEFORE_EDIT, current.kept(MANGA_BEFORE_EDIT), directory)
                    if (!continuityMatched) throw Halted(Halt.Unconfirmed, MANGA_BEFORE_EDIT)
                }
                val reply = send(name, patch(title.id, form, title.media), owner, RequestKind.Manga, attempt = attempt)
                val values = reply.checkpoint?.takeIf { it.keys.any { key -> key != MANGA_VERSION } }
                val kept = mangaReply(name, reply.status, values)
                verifyMangaReply(name, reply, kept, directory, ::ok)
                if (values == null || !values.agreeWith(form)) {
                    saveManga(name, kept, directory)
                    throw Halted(Halt.Unconfirmed, name)
                }
                val at = "${name}_read"
                val read = mangaMembership(title, owner, at)
                val proof = read.proof?.takeIf { it.matches(form) && values.agreesWithReadBack(it) }
                if (proof != null) {
                    asOwner(owner, JOURNAL) {
                        val confirmed = intent.copy(mangaProof = proof)
                        filed(JOURNAL) { journal.write(confirmed) }
                        left = confirmed
                        list = ListAfter.Left
                    }
                }
                saveManga(name, kept, directory)
                saveManga(at, read.kept(at), directory)
                if (proof == null) throw Halted(Halt.Unconfirmed, at)
            }
            val reply = send(MANGA_REMOVED, delete(title.id, title.media), owner, RequestKind.Manga)
            val body =
                when {
                    reply.status != OK -> null
                    reply.literalNull -> JsonNull
                    else -> reply.values
                }
            val kept = mangaReply(MANGA_REMOVED, reply.status, body)
            verifyMangaReply(MANGA_REMOVED, reply, kept, directory, ::mangaDeleted)
            saveManga(MANGA_REMOVED, kept, directory)
            val after = mangaMembership(title, owner, MANGA_REMOVED_READ)
            if (after.present) throw Halted(Halt.StillOnTheList, MANGA_REMOVED_READ)
            filed(JOURNAL) { journal.deleteConfirmed() }
            left = null
            list = ListAfter.Removed
            saveManga(MANGA_REMOVED_READ, after.kept(MANGA_REMOVED_READ), directory)
            asOwner(owner, RUN) {
                val complete = filed(RUN) { files.complete(directory) }
                published = true
                shown.value = Recording.Recorded(title, stored, complete, list)
            }
        } catch (halted: Halted) {
            failure = halted
            val reservation = left
            if (reservation?.removableMangaProof != null &&
                mangaRequest != MANGA_REMOVED &&
                mangaRequest != MANGA_REMOVED_READ &&
                (halted.halt == Halt.Storage || halted.halt == Halt.Unconfirmed || halted.halt is Halt.Unexpected)
            ) {
                val recovered = removeManga(reservation, owner, verifiedUser = true)
                list = recovered.list
                cleanupHalt = recovered.halt
            }
        } finally {
            val previous = priorToEdit
            if (left?.mangaPendingEdit == true && previous != null && !edit.uncertain && continuityMatched) {
                try {
                    filed(JOURNAL) { journal.write(previous) }
                    list = ListAfter.Left
                } catch (_: Halted) {
                    cleanupHalt = Halt.Storage
                }
            }
            if (left?.let { it.mangaProof == null } == true && !first.uncertain) {
                try {
                    filed(JOURNAL) { journal.deleteConfirmed() }
                    list = ListAfter.Untouched
                } catch (_: Halted) {
                    cleanupHalt = Halt.JournalRetained
                }
            }
            val interrupted = !published && !currentCoroutineContext().isActive
            if (interrupted || failure?.halt == Halt.NotSignedIn || cleanupHalt == Halt.NotSignedIn) {
                pending?.let(files::discard)
                pending = null
            }
            val halt = failure
            if (interrupted || halt != null) {
                files.report(owner, pending) { folder ->
                    shown.value =
                        Recording.Stopped(
                            title,
                            if (interrupted) mangaRequest else checkNotNull(halt).at,
                            if (interrupted) Halt.Interrupted else checkNotNull(halt).halt,
                            if (folder == null) 0 else stored,
                            folder,
                            list,
                            cleanupHalt,
                        )
                }
            }
        }
    }

    private class PatchAttempt {
        var uncertain = false
    }

    private fun verifyMangaReply(
        name: String,
        reply: Answer,
        kept: Kept,
        directory: File,
        expected: (Int) -> Boolean,
    ) {
        val halt =
            when {
                reply.refused -> Halt.Refused(reply.status)
                !expected(reply.status) -> Halt.Unexpected(reply.status)
                else -> return
            }
        try {
            saveManga(name, kept, directory)
        } catch (_: Halted) {
            if (!reply.refused) throw Halted(Halt.Storage, name)
        }
        throw Halted(halt, name)
    }

    private suspend fun removeManga(
        left: Journal.Left,
        owner: SessionOwner? = null,
        verifiedUser: Boolean = false,
        readOnly: Boolean = false,
    ): Recording.Leftover {
        var list = if (readOnly) ListAfter.Unresolved else left.recoveryStatus
        return try {
            val initiating = owner ?: recoveryOwner() ?: throw Halted(Halt.NotSignedIn, USER)
            if (!verifiedUser && mangaUser(initiating) != left.user) throw Halted(Halt.AnotherAccount, USER)
            val proof = left.removableMangaProof
            if (proof != null && !left.mangaExplicitRemoval) {
                filed(JOURNAL) { journal.write(left.copy(mangaExplicitRemoval = true)) }
                list = ListAfter.Unresolved
            }
            val current = mangaMembership(left.title, initiating, READ)
            if (current.present) {
                if (proof == null || current.proof != proof) {
                    return Recording.Leftover(left.title, ListAfter.Unresolved, null)
                }
                if (readOnly) return Recording.Leftover(left.title, ListAfter.Left, null)
                list = ListAfter.Left
                askManga(REMOVED, delete(left.title.id, left.title.media), initiating) { mangaDeleted(it) || it == NOT_FOUND }
                if (mangaMembership(left.title, initiating, READ).present) throw Halted(Halt.StillOnTheList, READ)
            }
            filed(JOURNAL) { journal.deleteConfirmed() }
            list = if (left.removableMangaProof != null) ListAfter.Removed else ListAfter.Absent
            Recording.Leftover(left.title, list, null)
        } catch (halted: Halted) {
            Recording.Leftover(left.title, list, halted.halt)
        }
    }

    private suspend fun mangaUser(owner: SessionOwner): String {
        val answer = askManga(USER, get("users/@me?fields=id"), owner)
        return userOf(answer, USER)
    }

    private suspend fun <T : Any> asOwner(
        owner: SessionOwner,
        at: String,
        action: () -> T,
    ): T {
        val caller = currentCoroutineContext()
        val accepted =
            session.value.withOwner(owner) {
                caller.ensureActive()
                if (owner.id?.let(session.value::mayWriteAs) != true) throw Halted(Halt.NotSignedIn, at)
                action()
            }
        return accepted ?: throw Halted(Halt.AnotherAccount, at)
    }

    private suspend fun mangaMembership(
        title: RecordedTitle,
        owner: SessionOwner,
        at: String,
    ): MangaMembership {
        val seen = mutableSetOf<Long>()
        var previousOffset: Int? = null
        var offset = 0
        var pages = 0
        var present = false
        var values: JsonObject? = null
        var proof: JsonObject? = null
        do {
            val url = address("users/@me/mangalist").newBuilder().addQueryParameter("offset", offset.toString())
            MangaListQuery.forEach { (key, value) -> url.addQueryParameter(key, value) }
            val answer = askManga(at, Request.Builder().url(url.build()), owner)
            val page =
                runCatching { answer.result?.mangaListPage(offset, previousOffset) }.getOrNull()
                    ?: throw Halted(Halt.Unexpected(answer.status), at)
            for (row in page.entries) {
                if (!seen.add(row.id.value)) throw Halted(Halt.Unexpected(answer.status), at)
                if (row.id.value == title.id) {
                    present = true
                    val fields = row.fields.getValue("list_status").jsonObject
                    values = fields.projectMangaCheckpoint()?.takeUnless(answer.hasSecret)
                    proof = values?.takeIf { MANGA_VERSION in it }
                }
            }
            pages++
            previousOffset = offset
            offset = page.next ?: return MangaMembership(pages, present, values, proof)
        } while (pages < MOST_PAGES)
        throw Halted(Halt.Unexpected(OK), at)
    }

    private suspend fun askManga(
        name: String,
        request: Request.Builder,
        owner: SessionOwner,
        expected: (Int) -> Boolean = ::ok,
    ): Answer {
        val answer = send(name, request, owner, RequestKind.Manga)
        if (answer.refused) throw Halted(Halt.Refused(answer.status), name)
        if (!expected(answer.status)) throw Halted(Halt.Unexpected(answer.status), name)
        return answer
    }

    private fun saveManga(
        at: String,
        reply: Kept,
        directory: File,
    ) {
        filed(at) { storePrivateAnswer(directory, reply, writePrivateFile, tempDirectory = directory) }
        stored++
        running?.let { shown.value = Recording.Running(it, stored, MangaRecordingAnswers) }
    }

    private class MangaMembership(
        val pages: Int,
        val present: Boolean,
        val values: JsonObject?,
        val proof: JsonObject?,
    ) {
        fun kept(name: String): Kept =
            mangaReply(
                name,
                OK,
                buildJsonObject {
                    put("pages", pages)
                    put("complete", true)
                    put("present", present)
                    values?.let { put("list_status", it) }
                },
            )
    }

    private suspend fun SessionOwner.ran(checked: RecordedTitle): Recording {
        begin(checked)
        shown.value = Recording.Running(checked, 0, SignedInAnswers.size)
        val first = PatchAttempt()
        var written = false
        try {
            asOwner(this, RUN) {
                if (!emptied(files.run)) throw Halted(Halt.Storage, RUN)
            }
            lifetime()
            val user = profile()
            val before = ownList(checked.id)
            val absent = ask(ABSENT, entry(checked.id, MalFields.OWN_ENTRY), expected = ::knownOrNot)
            val title = recordable(absent, checked.id)
            val intent = Journal.Left(title, user)
            asOwner(this, JOURNAL) {
                filed(JOURNAL) { journal.write(intent) }
                written = true
            }
            try {
                changes(intent, first)
            } finally {
                if (!first.uncertain) {
                    filed(JOURNAL) { journal.deleteConfirmed() }
                    written = false
                }
            }
            val list = compared(title, before)
            filed(RUN) { keep(files.run, files.recorded) }
            return Recording.Recorded(title, stored, files.recorded, list)
        } catch (halted: Halted) {
            val left = if (written) journal.read() else null
            val canRecover = halted.halt is Halt.Storage || (halted.halt is Halt.Unexpected && halted.halt.status !in REFUSALS)
            val recovered =
                if (left != null && first.uncertain && canRecover) {
                    removeAnime(left)
                } else {
                    null
                }
            val list = recovered?.list ?: left?.recoveryStatus ?: if (written) ListAfter.Removed else ListAfter.Untouched
            return Recording.Stopped(checked, halted.at, halted.halt, stored, files.run, list, recovered?.halt)
        }
    }

    private suspend fun SessionOwner.changes(
        intent: Journal.Left,
        first: PatchAttempt,
    ) {
        val title = intent.title
        var row: AnimeRow? = null
        for ((index, write) in OwnTitleWrites.withIndex()) {
            val adds = index == 0
            if (!adds) verifyAnime(intent, checkNotNull(row), READ, kept = false)
            val form = write.form(title.episodes)
            val reply = send(write.name, patch(title.id, form), this, RequestKind.Anime, first.takeIf { adds })
            if (reply.status == OK) {
                val next = reply.result?.animeRow()?.takeIf { it.confirms(row, form, title.episodes) }
                filed(JOURNAL) { journal.write(intent.copy(animeProof = next?.proof(intent))) }
                row = next
            }
            storeAnime(write.name, reply)
            expect(write.name, reply, if (adds) ::ok else ::answered)
            verifyAnime(intent, row ?: throw Halted(Halt.Unexpected(reply.status), write.name), "${write.name}_read")
        }
        val last = checkNotNull(row)
        verifyAnime(intent, last, "entry_full", fields = MalFields.OWN_ENTRY)
        ask(REMOVED, delete(title.id))
        val after = ask("removed_read", entry(title.id, READ_BACK), expected = ::knownOrNot).animeStatus(title.id, "removed_read")
        if ((after as? JsonObject)?.animeRow() != last) filed(JOURNAL) { journal.write(intent) }
        if (after != null) throw Halted(Halt.StillOnTheList, "removed_read")
        if (title.id in titlesOnTheList()) throw Halted(Halt.StillOnTheList, COUNT)
        if (currentAnimeStatus(title.id) != null) throw Halted(Halt.StillOnTheList, READ)
        ask("removed_again", delete(title.id), expected = ::knownOrNot)
    }

    private suspend fun SessionOwner.verifyAnime(
        intent: Journal.Left,
        row: AnimeRow,
        at: String,
        kept: Boolean = true,
        fields: String = READ_BACK,
    ) {
        val read = ask(at, entry(intent.title.id, fields), kept)
        if (read.result?.positiveId() != intent.title.id || (read.result?.get("my_list_status") as? JsonObject)?.animeRow() != row) {
            filed(JOURNAL) { journal.write(intent) }
            throw Halted(Halt.Unexpected(read.status), at)
        }
    }

    private suspend fun recoveryOwner(): SessionOwner? {
        session.value.currentSession()
        return session.value.signedInOwner()
    }

    private suspend fun leftover(
        left: Journal.Left,
        readOnly: Boolean = false,
    ): Recording.Leftover {
        begin(null)
        val manga = left.title.media == RecorderMedia.Manga
        shown.value =
            if (!manga && left.animeProof == null) Recording.Checking(left.title.id) else Recording.Removing(left.title, checking = manga)
        try {
            if (manga) return removeManga(left, readOnly = readOnly)
            val owner = recoveryOwner() ?: return Recording.Leftover(left.title, left.recoveryStatus, Halt.NotSignedIn)
            return owner.removeAnime(left)
        } finally {
            if (!currentCoroutineContext().isActive) {
                shown.value = Recording.Leftover(left.title, if (manga) ListAfter.Unresolved else left.recoveryStatus, Halt.Interrupted)
            }
        }
    }

    private suspend fun SessionOwner.removeAnime(left: Journal.Left): Recording.Leftover {
        val title = left.title
        var list = left.recoveryStatus
        return try {
            val user = ask(USER, get("users/@me?fields=id"), kept = false)
            if (userOf(user, USER) != left.user) throw Halted(Halt.AnotherAccount, USER)
            var current = currentAnimeStatus(title.id)
            if (left.matchesAnime(current)) {
                ask(REMOVED, delete(title.id), kept = false, expected = ::knownOrNot)
                current = currentAnimeStatus(title.id)
                if (left.matchesAnime(current)) throw Halted(Halt.StillOnTheList, READ)
            }
            if (left.animeProof != null) filed(JOURNAL) { journal.write(left.copy(animeProof = null)) }
            list = ListAfter.Unresolved
            if (current != null || title.id in titlesOnTheList()) return Recording.Leftover(title, list, null)
            filed(JOURNAL) { journal.deleteConfirmed() }
            Recording.Leftover(title, if (left.animeProof == null) ListAfter.Absent else ListAfter.Removed, null)
        } catch (halted: Halted) {
            Recording.Leftover(title, list, halted.halt)
        }
    }

    private fun Answer.animeStatus(
        id: Long,
        at: String,
    ): JsonElement? {
        if (status == NOT_FOUND && page?.recorderText("error") == UNKNOWN_TITLE) return null
        val title = result
        if (status != OK || title?.positiveId() != id) throw Halted(Halt.Unexpected(status), at)
        return title["my_list_status"]?.takeUnless { it is JsonNull }
    }

    private suspend fun SessionOwner.currentAnimeStatus(id: Long): JsonElement? =
        ask(READ, entry(id, READ_BACK), kept = false, expected = ::knownOrNot).animeStatus(id, READ)

    private fun Journal.Left.matchesAnime(current: JsonElement?): Boolean =
        animeProof != null && (current as? JsonObject)?.animeRow()?.proof(this) == animeProof

    private suspend fun lifetime() {
        val seconds = session.value.accessTokenLifetime() ?: return
        val sanitiser = Sanitiser(emptyMap())
        store(TOKEN_GRANTED, sanitiser.kept(TOKEN_GRANTED, OK, null, sanitiser.json("""{"expires_in":$seconds}""")))
    }

    // Who is signed in, as the journal names them.
    private suspend fun SessionOwner.profile(): String {
        val answer = ask(PROFILE, get("users/@me?fields=${MalFields.PROFILE}"))
        return userOf(answer, PROFILE)
    }

    private fun userOf(
        answer: Answer,
        at: String,
    ): String {
        val id = answer.result?.positiveId() ?: throw Halted(Halt.Unexpected(answer.status), at)
        return id.toString().recorderDigest()
    }

    private suspend fun SessionOwner.ownList(id: Long): Set<Long> {
        val titles = titlesOnTheList()
        if (id in titles) throw Halted(Halt.OnTheList, ABSENT)
        val size = ((titles.size + PAGES - 1) / PAGES).coerceIn(1, LARGEST_PAGE)
        val captured = mutableSetOf<Long>()
        repeat(PAGES) { page ->
            val offset = page * size
            val name = "own_list_${page + 1}"
            val answer = ask(name, get("$OWN_LIST&sort=anime_title&limit=$size&offset=$offset"))
            val previous = (offset - size).takeIf { it >= 0 }
            val next = answer.collectTitles(name, offset, previous, captured, trailing = offset >= titles.size)
            if (id in captured) throw Halted(Halt.OnTheList, ABSENT)
            val end = offset + size
            val expectedNext = end.takeIf { it < titles.size }
            if (captured.size != minOf(titles.size, end) || next != expectedNext || !titles.containsAll(captured)) {
                throw Halted(Halt.Unexpected(answer.status), name)
            }
        }
        return titles
    }

    // Read whole, adult titles included, and not stored: page after page until MAL names no next one.
    private suspend fun SessionOwner.titlesOnTheList(): Set<Long> {
        val titles = mutableSetOf<Long>()
        var previousOffset: Int? = null
        var offset = 0
        repeat(MOST_PAGES) {
            val request = get("users/@me/animelist?nsfw=true&limit=$LARGEST_PAGE&offset=$offset")
            val answer = send(COUNT, request, this, RequestKind.AnimeCount)
            expect(COUNT, answer, ::ok)
            val next = answer.collectTitles(COUNT, offset, previousOffset, titles)
            previousOffset = offset
            offset = next ?: return titles
        }
        throw Halted(Halt.Unexpected(OK), COUNT)
    }

    private fun Answer.collectTitles(
        at: String,
        offset: Int,
        previousOffset: Int?,
        titles: MutableSet<Long>,
        trailing: Boolean = false,
    ): Int? =
        runCatching {
            val page = checkNotNull(result)
            val entries = page.getValue("data") as JsonArray
            check(entries.size <= LARGEST_PAGE)
            val paging = page.getValue("paging").jsonObject
            if (trailing) {
                check(entries.isEmpty())
                check("previous" !in paging || paging.listOffset("previous") == previousOffset)
            } else {
                paging.checkListContinuation(previousOffset, entries.size)
            }
            val next = paging.listOffset("next")
            check(next == null || (entries.isNotEmpty() && next == offset + entries.size))
            for (entry in entries) {
                val node = entry.jsonObject.getValue("node").jsonObject
                check(titles.add(checkNotNull(node.positiveId())))
            }
            next
        }.getOrElse { throw Halted(Halt.Unexpected(status), at) }

    private suspend fun SessionOwner.compared(
        title: RecordedTitle,
        before: Set<Long>,
    ): ListAfter {
        val after =
            try {
                titlesOnTheList()
            } catch (_: Halted) {
                return ListAfter.Unresolved
            }
        if (title.id in after) return ListAfter.Unresolved
        filed(JOURNAL) { journal.deleteConfirmed() }
        return if (after == before) ListAfter.Same else ListAfter.Differs
    }

    // The title of [answer] when a recording may be made on it: MAL knows it, it has ended, and it is not on the list.
    private fun recordable(
        answer: Answer,
        id: Long,
    ): RecordedTitle {
        if (answer.status == NOT_FOUND) throw Halted(Halt.NoSuchTitle, ABSENT)
        val title = answer.result
        val name = title?.recorderText("title")
        val episodes = title?.integer("num_episodes")?.toIntOrNull()
        if (title?.positiveId() != id || name == null || episodes == null) throw Halted(Halt.Unexpected(answer.status), ABSENT)
        val halt =
            when {
                answer.animeStatus(id, ABSENT) != null -> Halt.OnTheList
                title.recorderText("status") != FINISHED -> Halt.NotFinished
                episodes < FEWEST_EPISODES -> Halt.TooFewEpisodes
                else -> return RecordedTitle(id, name, episodes)
            }
        throw Halted(halt, ABSENT)
    }

    private fun JsonObject.integer(key: String): String? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }.integerText()

    private fun JsonObject.positiveId(): Long? = integer("id")?.toLongOrNull()?.takeIf { it > 0 }

    private fun address(path: String) = (http.hosts.api + path).toHttpUrl()

    private fun get(path: String) = Request.Builder().url(address(path))

    private fun entry(
        id: Long,
        fields: String,
    ) = get("anime/$id?fields=$fields")

    private fun patch(
        id: Long,
        form: Map<String, String>,
        media: RecorderMedia = RecorderMedia.Anime,
    ) = Request.Builder().url(address("${media.name.lowercase()}/$id/my_list_status")).patch(
        FormBody
            .Builder()
            .apply {
                form.forEach(::add)
            }.build(),
    )

    private fun delete(
        id: Long,
        media: RecorderMedia = RecorderMedia.Anime,
    ) = Request.Builder().url(address("${media.name.lowercase()}/$id/my_list_status")).delete()

    private class Answer(
        val status: Int,
        val kept: Kept,
        val page: JsonObject? = null,
        val jsonType: Boolean = false,
        val empty: Boolean = false,
        val literalNull: Boolean = false,
        val refused: Boolean = status in REFUSALS,
        val hasSecret: (JsonObject?) -> Boolean = { false },
    ) {
        val result: JsonObject? get() = page?.takeIf { jsonType && "error" !in it }
        val values: JsonObject? get() = result?.projectMangaValues()?.takeUnless(hasSecret)
        val checkpoint: JsonObject? get() = result?.projectMangaCheckpoint()?.takeUnless(hasSecret)
        val hasDeletionAcknowledgment: Boolean get() {
            val projected = values
            return empty ||
                (status == OK && jsonType && (literalNull || (projected != null && (page?.isEmpty() == true || projected.isNotEmpty()))))
        }
    }

    // The run ends here, at the request [at].
    private class Halted(
        val halt: Halt,
        val at: String,
    ) : Exception()

    // Stores the answer first, so a run that stops holds what stopped it; MAL's refusal and an answer not [expected] stop it.
    private suspend fun SessionOwner.ask(
        name: String,
        request: Request.Builder,
        kept: Boolean = true,
        expected: (Int) -> Boolean = ::ok,
    ): Answer {
        val answer = send(name, request, this, RequestKind.Anime)
        if (kept) storeAnime(name, answer)
        expect(name, answer, expected)
        return answer
    }

    private fun storeAnime(
        name: String,
        answer: Answer,
    ) {
        try {
            store(name, answer.kept)
        } catch (halted: Halted) {
            if (answer.refused) throw Halted(Halt.Refused(answer.status), name)
            throw halted
        }
    }

    private fun expect(
        name: String,
        answer: Answer,
        expected: (Int) -> Boolean,
    ) {
        if (answer.refused) throw Halted(Halt.Refused(answer.status), name)
        if (answer.status in REFUSALS || !expected(answer.status)) throw Halted(Halt.Unexpected(answer.status), name)
    }

    private enum class RequestKind { Anime, AnimeCount, Manga, PrivateRead }

    // One request at a time, a pause between two. The session gives the token, and a rejected one goes back to it.
    private suspend fun send(
        name: String,
        request: Request.Builder,
        owner: SessionOwner,
        kind: RequestKind,
        attempt: PatchAttempt? = null,
    ): Answer {
        val manga = kind == RequestKind.Manga
        if (manga) mangaRequest = name
        if (sent++ > 0) pause()
        val caller = currentCoroutineContext()
        caller.ensureActive()

        fun maySend(): Boolean =
            caller.isActive &&
                session.value.isCurrentOwner(owner) &&
                (kind == RequestKind.PrivateRead || owner.id?.let(session.value::mayWriteAs) == true)

        fun backingOff() = kind != RequestKind.PrivateRead && !http.backOff.remaining().isZero

        fun mayDispatch() = maySend() && !backingOff()
        val outcome =
            session.value.authorised(owner.id) { accessToken ->
                try {
                    val mark = http.backOff.mark()
                    if (backingOff()) {
                        return@authorised Attempt.Answered(Outcome.Failure(DataError.Refused))
                    }
                    request.header(AUTHORIZATION, bearer(accessToken))
                    request.tag(
                        Sends::class.java,
                        Sends(
                            1,
                            maySendRead = ::mayDispatch,
                            maySendWrite = ::mayDispatch,
                            onWriteDispatch = attempt?.let { { it.uncertain = true } },
                        ),
                    )
                    http.newCallWithoutRedirects(request.build()).execute().use { response ->
                        if (manga) return@use mangaAnswer(name, response, accessToken, mark, ::maySend, attempt)
                        attempt?.uncertain = response.code != UNAUTHORIZED
                        val checkRefusal = kind != RequestKind.PrivateRead && response.code in REFUSALS
                        if (!checkRefusal && !maySend()) return@use Attempt.Answered(Outcome.Failure(DataError.ListEnded))
                        if (response.code in 300..399) return@use keepStatusOnly(name, response.code)
                        if (response.code == UNAUTHORIZED) return@use Attempt.Rejected
                        if (kind != RequestKind.PrivateRead) {
                            return@use response.animeAnswer(name, accessToken, kind == RequestKind.AnimeCount, mark, ::maySend)
                        }
                        val body =
                            try {
                                response.body.string()
                            } catch (_: IOException) {
                                return@use keepStatusOnly(name, response.code)
                            }
                        val sanitiser = Sanitiser(mapOf(accessToken to "access-token", http.clientId to "client-id"))
                        val content = privateReadJson(body)
                        val answer = Answer(response.code, sanitiser.privateAnswer(name, response.code, content), content as? JsonObject)
                        Attempt.Answered(Outcome.Success(answer))
                    }
                } catch (_: RequestOwnerEnded) {
                    Attempt.Answered(Outcome.Failure(if (backingOff()) DataError.Refused else DataError.ListEnded))
                } catch (limited: NotSentAgain) {
                    val status = limited.status
                    if (kind != RequestKind.Anime && status != null) {
                        keepStatusOnly(name, status)
                    } else {
                        Attempt.Answered(Outcome.Failure(DataError.NoConnection))
                    }
                } catch (_: IOException) {
                    Attempt.Answered(Outcome.Failure(DataError.NoConnection))
                }
            }
        caller.ensureActive()
        return when (outcome) {
            is Outcome.Success -> outcome.value
            is Outcome.Failure ->
                throw Halted(
                    when (outcome.error) {
                        DataError.SessionExpired -> Halt.NotSignedIn
                        DataError.StorageError -> Halt.Storage
                        DataError.Refused -> Halt.BackingOff
                        DataError.ListEnded ->
                            if (session.value.isCurrentOwner(owner)) Halt.NotSignedIn else Halt.AnotherAccount
                        else -> Halt.NoAnswer
                    },
                    name,
                )
        }
    }

    private fun Response.animeAnswer(
        name: String,
        accessToken: String,
        count: Boolean,
        mark: Long,
        maySend: () -> Boolean,
    ): Attempt<Answer> {
        val jsonType = headers.isListJson()
        val text =
            try {
                if (request.method == "GET" && body.source().request(MAX_LIST_PAGE + 1L)) null else body.string()
            } catch (error: IOException) {
                if (code !in REFUSALS) throw error
                null
            }
        val page = if (jsonType) text?.uniqueJsonObject() else null
        val errorBody = text.takeIf { page?.recorderText("error") != null }
        val refused = http.recordRefusal(code, headers, errorBody)
        if (!maySend()) return Attempt.Answered(Outcome.Failure(DataError.ListEnded))
        if (code == OK && page != null && "error" !in page) http.backOff.answered(mark)
        if (count || text == null) return keepStatusOnly(name, code, page, refused)
        val sanitiser = Sanitiser(mapOf(accessToken to "access-token", http.clientId to "client-id"))
        val answer = Answer(code, sanitiser.asSent(name, code, text), page, jsonType, refused = refused)
        return Attempt.Answered(Outcome.Success(answer))
    }

    private fun mangaAnswer(
        name: String,
        response: Response,
        accessToken: String,
        mark: Long,
        maySend: () -> Boolean,
        attempt: PatchAttempt?,
    ): Attempt<Answer> {
        val status = response.code
        if (status == UNAUTHORIZED) {
            attempt?.uncertain = false
            return if (maySend()) Attempt.Rejected else Attempt.Answered(Outcome.Failure(DataError.ListEnded))
        }
        if (status in 300..399) return keepStatusOnly(name, status)
        val limit = if (response.request.method == "GET") MAX_LIST_PAGE else MAX_MANGA_ACK
        val body =
            try {
                if (response.body.source().request(limit + 1L)) null else response.body.string()
            } catch (_: IOException) {
                null
            }
        val jsonType = response.headers.isListJson()
        val objectBody = if (jsonType) body?.uniqueJsonObject() else null
        val errorBody = body.takeIf { objectBody?.recorderText("error") != null }
        val refused = http.recordRefusal(status, response.headers, errorBody)
        if (refused || (status in DefinitiveMangaRejections && errorBody != null)) attempt?.uncertain = false
        if (!maySend()) return Attempt.Answered(Outcome.Failure(DataError.ListEnded))
        val sanitiser = Sanitiser(mapOf(accessToken to "access-token", http.clientId to "client-id"))
        val answer =
            Answer(
                status = status,
                kept = mangaReply(name, status, null),
                page = objectBody,
                jsonType = jsonType,
                empty = body == "",
                literalNull = jsonType && body?.trim() == "null",
                refused = refused,
                hasSecret = { values -> values != null && sanitiser.asSent(values.toString()) != values.toString() },
            )
        if ((status == OK && answer.result != null) ||
            (response.request.method == "DELETE" && mangaDeleted(status) && answer.hasDeletionAcknowledgment)
        ) {
            http.backOff.answered(mark)
        }
        return Attempt.Answered(Outcome.Success(answer))
    }

    private fun keepStatusOnly(
        name: String,
        status: Int,
        page: JsonObject? = null,
        refused: Boolean = status in REFUSALS,
    ): Attempt<Answer> {
        val kept = Kept("$name.$status.txt", "$status\n")
        return Attempt.Answered(Outcome.Success(Answer(status, kept, page, jsonType = page != null, refused = refused)))
    }

    private fun store(
        name: String,
        kept: Kept,
    ) {
        filed(name) { File(files.run, kept.file).writeText(kept.text) }
        stored++
        running?.let { shown.value = Recording.Running(it, stored, SignedInAnswers.size) }
    }

    private fun storePrivate(
        name: String,
        kept: Kept,
        pending: File,
    ) {
        filed(name) {
            storePrivateAnswer(pending, kept, writePrivateFile)
        }
        stored++
    }

    private inline fun <T> filed(
        at: String,
        write: () -> T,
    ): T =
        try {
            write()
        } catch (_: IOException) {
            throw Halted(Halt.Storage, at)
        } catch (_: SecurityException) {
            throw Halted(Halt.Storage, at)
        }

    private companion object {
        const val MAX_MANGA_ACK = 16_384
        const val MAX_LIST_PAGE = 4 * 1024 * 1024
        const val OK = 200
        const val UNAUTHORIZED = 401
        const val NOT_FOUND = 404
        val REFUSALS = setOf(403, 429)
        val DefinitiveMangaRejections = setOf(400, 404, 422)
        const val PAGES = 3
        const val LARGEST_PAGE = 1000
        const val MOST_PAGES = 50
        const val FEWEST_EPISODES = 3
        const val FINISHED = "finished_airing"
        const val UNKNOWN_TITLE = "not_found"
        const val OWN_LIST = "users/@me/animelist?fields=${MalFields.LIST_ENTRY}&nsfw=true"
        const val READ_BACK = "id,num_episodes,my_list_status{${MalFields.LIST_VALUES}}"
        const val PROFILE = "profile"
        const val ABSENT = "entry_absent"
        const val REMOVED = "removed"

        // Requests and steps that are not stored, as a stop names them.
        const val CHECK = "check"
        const val COUNT = "count"
        const val USER = "user"
        const val READ = "read"
        const val JOURNAL = "journal"
        const val RUN = "files"
    }
}

private fun ok(status: Int) = status == 200

private fun knownOrNot(status: Int) = status == 200 || status == 404

// MAL may refuse the value: its refusal is what the request records.
private fun answered(status: Int) = status == 200 || status in 400..499
