package io.github.kauri_off.kiroku.shell

import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.DataException
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.ListValues
import io.github.kauri_off.kiroku.core.model.MangaId
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.sameAsWritten
import io.github.kauri_off.kiroku.core.repository.ListChange
import io.github.kauri_off.kiroku.core.repository.ListRepository
import io.github.kauri_off.kiroku.core.repository.ListWrite
import io.github.kauri_off.kiroku.core.repository.RecentTitleRemoval
import io.github.kauri_off.kiroku.core.repository.WriteFailure
import io.github.kauri_off.kiroku.edit.MangaEditTotals
import io.github.kauri_off.kiroku.search.ViewedTitleWrites
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlin.math.pow
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// A snackbar a screen posts and the shell shows, so it outlives the screen and its view model (ARCHITECTURE 6.2).
data class ShellMessage(
    val text: Text,
    val action: Action? = null,
    val mangaOwner: SignInId? = null,
) {
    sealed interface Text {
        data class EpisodeWatched(
            val episode: Int,
        ) : Text

        data object MovedToCompleted : Text

        data object AddedToPlanned : Text

        data class RefreshFailed(
            val error: DataError,
        ) : Text

        data object CouldNotSave : Text

        data object CouldNotRemoveViewedTitle : Text

        data object MangaUnconfirmed : Text

        data object MangaRemovalUnconfirmed : Text

        data class MangaCouldNotRemove(
            val title: String,
        ) : Text
    }

    sealed interface Action {
        data class Undo(
            val write: ListWrite,
        ) : Action

        data class Retry(
            val write: ListWrite.Retry,
        ) : Action

        class RetryViewedTitle(
            val target: RecentTitleRemoval,
            val applicable: Flow<Boolean>,
            val run: () -> Unit,
        ) : Action

        data class MangaRecovery(
            val readOnly: Boolean,
            val run: () -> Unit,
        ) : Action

        // Opens the title's edit sheet on the screen on top.
        data class Change(
            val id: AnimeId,
            val owner: SignInId? = null,
            val madeIn: SignInId? = owner,
        ) : Action
    }

    // The only way back from what happened: the Undo of a title that left its tab, or the Retry of a failed save.
    val mustStay: Boolean get() =
        text == Text.MovedToCompleted &&
            action is Action.Undo ||
            action is Action.Retry ||
            action is Action.RetryViewedTitle ||
            action is Action.MangaRecovery

    // The title an Undo or a Retry writes.
    val title: AnimeId? get() = write?.anime?.id

    internal val obsolete: Boolean get() = write?.actionPending?.value == false

    internal val write: ListWrite?
        get() =
            when (action) {
                is Action.Undo -> action.write
                is Action.Retry -> action.write
                else -> null
            }
}

internal data class MangaChange(
    val id: MangaId,
    val owner: SignInId,
    val title: String,
    val totals: MangaEditTotals,
) : ShellMessage.Action

// One message at a time; one that must stay is never replaced, and an ordinary one posted meanwhile is dropped.
class ShellMessages(
    private val scope: CoroutineScope,
    private val list: ListRepository,
) {
    // [serial] tells two equal messages in a row apart.
    data class Posted(
        val message: ShellMessage,
        val serial: Long,
    )

    internal val viewedTitles = ViewedTitleWrites(scope, ::post)

    private val shown = MutableStateFlow<Posted?>(null)
    val current: StateFlow<Posted?> = shown.asStateFlow()

    private val requested = MutableStateFlow<ShellMessage.Action.Change?>(null)

    // A title whose edit sheet "Change" asked for, until a screen with an edit sheet takes it.
    val editRequest: StateFlow<ShellMessage.Action.Change?> = requested.asStateFlow()

    private val mangaRequested = MutableStateFlow<MangaChange?>(null)
    internal val mangaEditRequest = mangaRequested.asStateFlow()

    internal fun editTaken(request: MangaChange) {
        mangaRequested.compareAndSet(request, null)
    }

    private class Waiting(
        val posted: Posted,
        val watch: Job?,
    )

    // The values an Undo or a Retry would write over.
    private class Start(
        val values: ListValues?,
    )

    private val waiting = mutableListOf<Waiting>()

    private class Steps(
        val owner: SignInId?,
        val serial: Long,
    ) {
        var pending = 0
        var latest = 0L
        var completion: ListChange? = null
    }

    private var serial = 0L
    private val steps = mutableMapOf<AnimeId, Steps>()

    // Ends the shown failure once its Retry would change nothing: MAL made it, or each value it sets changed since.
    private var made: Job? = null

    fun post(message: ShellMessage) {
        if (message.obsolete) return
        val showing = shown.value
        val retry = message.action as? ShellMessage.Action.RetryViewedTitle
        if (retry != null &&
            (showing.hasViewedRetry(retry.target) || waiting.any { it.posted.hasViewedRetry(retry.target) })
        ) {
            return
        }
        offer(Posted(message, ++serial))
    }

    private fun offer(posted: Posted) {
        val showing = shown.value
        when {
            showing == null || !showing.message.mustStay -> show(posted)
            posted.message.mustStay -> {
                val watch = watch(posted, queued = true)
                waiting += Waiting(posted, watch)
                watch?.start()
            }
        }
    }

    private fun Posted?.hasViewedRetry(target: RecentTitleRemoval): Boolean =
        (this?.message?.action as? ShellMessage.Action.RetryViewedTitle)?.target == target

    // A screen's write runs in the shell's scope, so the write and the message about it outlive the screen.
    fun write(
        write: ListWrite,
        message: (ListChange) -> ShellMessage? = { null },
    ) {
        forget(write.anime.id)
        scope.launch { list.write(write)?.let(message)?.let(::post) }
    }

    fun plusOne(write: ListWrite.MarkNextWatched) {
        val id = write.anime.id
        val number = ++serial
        val burst =
            steps[id]?.takeIf { it.owner == write.madeIn } ?: run {
                forget(id)
                Steps(write.madeIn, number).also { steps[id] = it }
            }
        burst.pending++
        burst.latest = number
        scope.launch {
            try {
                val change = list.write(write) ?: return@launch
                var first = true
                change.applications.collect { application ->
                    if (steps[id] !== burst && shown.value?.serial != burst.serial) return@collect
                    if (application.completed) burst.completion = change
                    val completing = burst.completion?.takeIf { it.completed && it.undo?.actionPending?.value == true }
                    if (completing == null && burst.latest != number) return@collect
                    val count = application.after?.watchedEpisodes ?: return@collect
                    val text = if (completing != null) ShellMessage.Text.MovedToCompleted else ShellMessage.Text.EpisodeWatched(count)
                    val message = ShellMessage(text, (completing ?: change).undo?.let(ShellMessage.Action::Undo))
                    if (!message.obsolete) updateStep(Posted(message, burst.serial), first)
                    first = false
                }
            } finally {
                if (--burst.pending == 0 && steps.remove(id, burst)) {
                    val queued = waiting.indexOfFirst { it.posted.serial == burst.serial }
                    if (queued >= 0) replaceWaiting(queued, waiting[queued].posted)
                }
            }
        }
    }

    private fun updateStep(
        posted: Posted,
        first: Boolean,
    ) {
        val queued = waiting.indexOfFirst { it.posted.serial == posted.serial }
        when {
            shown.value?.serial == posted.serial -> if (shown.value != posted) show(posted)
            queued >= 0 -> {
                if (!posted.message.mustStay) {
                    waiting.removeAt(queued).watch?.cancel()
                } else if (waiting[queued].posted != posted) {
                    replaceWaiting(queued, posted)
                }
            }
            first || posted.message.mustStay -> offer(posted)
        }
    }

    private fun replaceWaiting(
        index: Int,
        posted: Posted,
    ) {
        waiting[index].watch?.cancel()
        val watch = watch(posted, queued = true)
        waiting[index] = Waiting(posted, watch)
        watch?.start()
    }

    // A waiting Undo of a title the shell writes would act on values it did not see; a Retry judges what is left itself.
    private fun forget(id: AnimeId) {
        steps.remove(id)
        val stale = waiting.filter { it.posted.message.title == id && it.posted.message.action !is ShellMessage.Action.Retry }
        stale.forEach { it.watch?.cancel() }
        waiting -= stale.toSet()
    }

    // A waiting Undo is dropped once its title's values differ from those it would write over, a Retry as a shown one is.
    private fun watch(
        posted: Posted,
        queued: Boolean,
    ): Job? {
        val action = posted.message.action
        if (action is ShellMessage.Action.RetryViewedTitle) return watchWhile(posted, action.applicable)
        val write = posted.message.write ?: return null
        val id = write.anime.id
        val pending = write.actionPending
        val failure = (write as? ListWrite.Retry)?.failure
        if (!(failure?.judged ?: queued) || steps[id]?.serial == posted.serial) return pending?.let { watchWhile(posted, it) }
        val undone = (write as? ListWrite.Undo)?.change
        var start: Start? = null
        val applicable =
            values(id, failure)
                .onStart { undone?.applications?.last() }
                .retryWhen { cause, attempt ->
                    if (!queued || cause !is DataException) return@retryWhen false
                    delay(minOf(REREAD * 2.0.pow(attempt.toDouble()), REREAD_LONGEST))
                    true
                }.catch { if (it !is DataException) throw it }
                .map { now ->
                    val from = start ?: Start(now).also { start = it }
                    if (failure != null) !failure.ends(from, now) else undone?.matchesAfter(now) ?: now.sameAsWritten(from.values)
                }
        return watchWhile(posted, if (pending == null) applicable else merge(applicable, pending))
    }

    private fun values(
        id: AnimeId,
        failure: WriteFailure?,
    ): Flow<ListValues?> {
        val write = failure?.write
        if (write is ListWrite.Remove || write?.addOnly == true) return list.observeMembership(id)
        return list.observeEntry(id).map { it?.values }
    }

    // A failed save or removal can be judged against the title; a step or a typed count applies to whatever it holds.
    private val WriteFailure.judged: Boolean get() = write is ListWrite.Save || write is ListWrite.Remove

    // W2: nothing is left to set, or the title changed to what it sets; the values first seen may be the rollback's.
    private fun WriteFailure.ends(
        start: Start,
        now: ListValues?,
    ): Boolean {
        if (write is ListWrite.Remove) return settledBy(now)
        return left(now) == null || !now.sameAsWritten(start.values) && settledBy(now)
    }

    // The snackbar ended by itself, by a swipe or by its action; not when a newer message or a recreation cut it short.
    fun ended(
        posted: Posted,
        actionPerformed: Boolean,
    ) {
        val title = posted.message.title
        if (shown.value == posted && title != null && steps[title]?.serial == posted.serial) steps.remove(title)
        if (actionPerformed) {
            when (val action = posted.message.action) {
                is ShellMessage.Action.Undo -> dispatch(posted, action.write)
                is ShellMessage.Action.Retry -> dispatch(posted, action.write)
                is ShellMessage.Action.Change -> requested.value = action
                is ShellMessage.Action.RetryViewedTitle ->
                    if (shown.value == posted) {
                        showNext()
                        action.run()
                    }
                is ShellMessage.Action.MangaRecovery -> action.run()
                is MangaChange -> if (shown.value == posted) mangaRequested.value = action
                null -> Unit
            }
        }
        if (shown.value == posted) showNext()
    }

    private fun dispatch(
        posted: Posted,
        write: ListWrite,
    ) {
        if (shown.value == posted && !posted.message.obsolete) write(write)
    }

    internal fun remove(action: ShellMessage.Action.MangaRecovery) {
        waiting.removeAll { it.posted.message.action == action }
        if (shown.value?.message?.action == action) showNext()
    }

    internal fun retireMangaChange(
        owner: SignInId,
        id: MangaId,
    ) = retireMangaChanges(owner) { it == id }

    internal fun retireMangaChanges(
        owner: SignInId,
        shouldRetire: (MangaId) -> Boolean,
    ) {
        fun matches(change: MangaChange?) = change?.owner == owner && shouldRetire(change.id)

        mangaRequested.value?.takeIf(::matches)?.let(::editTaken)
        if (matches(shown.value?.message?.action as? MangaChange)) showNext()
    }

    internal fun retireManga(owner: SignInId) {
        mangaRequested.value?.takeIf { it.owner == owner }?.let(::editTaken)
        waiting.removeAll { it.posted.message.mangaOwner == owner }
        if (shown.value?.message?.mangaOwner == owner) showNext()
    }

    private fun showNext() {
        while (true) {
            val next = waiting.removeFirstOrNull() ?: return show(null)
            next.watch?.cancel()
            if (!next.posted.message.obsolete) return show(next.posted)
        }
    }

    private fun show(posted: Posted?) {
        made?.cancel()
        shown.value = posted
        made = posted?.let { watch(it, queued = false) }
        made?.start()
    }

    private fun watchWhile(
        posted: Posted,
        applicable: Flow<Boolean>,
    ): Job =
        scope.launch(start = CoroutineStart.LAZY) {
            applicable.firstOrNull { !it } ?: return@launch
            if (shown.value == posted) showNext() else waiting.removeAll { it.posted == posted }
        }

    fun editTaken(request: ShellMessage.Action.Change) {
        requested.compareAndSet(request, null)
    }

    // No message shown, waiting or asking for an edit sheet, as at a start.
    fun clear() {
        steps.clear()
        waiting.forEach { it.watch?.cancel() }
        waiting.clear()
        requested.value = null
        mangaRequested.value = null
        show(null)
    }

    internal companion object {
        // Past the engine's own read attempts and within a Long snackbar, so a waiting message is read before its turn.
        val REREAD = 5.seconds

        // Each failed read is logged, so a store that stays broken is read this seldom at most.
        val REREAD_LONGEST = 5.minutes
    }
}
