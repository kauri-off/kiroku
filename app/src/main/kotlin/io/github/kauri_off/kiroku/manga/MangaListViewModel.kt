package io.github.kauri_off.kiroku.manga

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.kauri_off.kiroku.ShownLoads
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.list.TabSort
import io.github.kauri_off.kiroku.core.model.MangaListEntry
import io.github.kauri_off.kiroku.core.model.MangaListSnapshot
import io.github.kauri_off.kiroku.core.model.MangaReadingStatus
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import io.github.kauri_off.kiroku.core.model.owner
import io.github.kauri_off.kiroku.core.repository.Connection
import io.github.kauri_off.kiroku.core.repository.MangaListReader
import io.github.kauri_off.kiroku.core.repository.PreferencesRepository
import io.github.kauri_off.kiroku.core.repository.listStale
import io.github.kauri_off.kiroku.list.TitleFilter
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Clock

internal class MangaListViewModel(
    private val lists: MangaListReader,
    private val clock: Clock,
    connection: Connection,
    private val sessions: Flow<Session>,
    language: Flow<TitleLanguage>,
    private val preferences: PreferencesRepository,
    private val saved: SavedStateHandle = SavedStateHandle(),
    edits: Flow<MangaEditingState> = flowOf(MangaEditingState()),
    private val onRefreshed: (MangaListSnapshot) -> Unit = {},
    private val onRefreshFailed: (DataError) -> Unit,
) : ViewModel() {
    private data class Page(
        val snapshot: MangaListSnapshot? = null,
        val error: DataError? = null,
        val refreshing: Boolean = false,
        val orderPass: Int = 0,
        val posterAttempt: Int = 0,
    )

    private data class ReadyInputs(
        val page: Page,
        val editing: MangaEditingState?,
        val language: TitleLanguage,
        val tab: MangaReadingStatus,
        val sorts: Map<MangaReadingStatus, TabSort>,
        val awaitingRefresh: Boolean,
        val canEdit: Boolean,
    )

    private var built: Pair<ReadyInputs, MangaListContent.Ready>? = null
    private val controls = mutableStateOf(saved.restoreMangaControls())
    private var ordering = MangaListOrdering()
    private var listFilter = mangaTitleFilter()
    private val page = MutableStateFlow(Page())
    private val session = MutableStateFlow<Session?>(null)
    private var load: Job? = null
    private var watch: Job? = null
    private var sortsOwner: SignInId? = null
    private var refreshPending = false
    private var recoveryPending = false
    private var coveredDuringRefresh = false
    private val loads =
        ShownLoads(
            viewModelScope,
            connection,
            whenShown = {
                watchSession()
                read()
            },
            again = {
                recoveryPending = true
                read()
            },
            shownAgain = { read() },
            hidden = {
                coveredDuringRefresh = true
                page.value = page.value.copy(refreshing = false)
            },
            trackOutagesWhileShown = true,
        )

    val shown = loads.shown
    val state =
        combine(page, session, language, snapshotFlow { controls.value }, edits) { current, account, titles, _, editing ->
            present(current, account, titles, editing)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), MangaListState())

    private fun present(
        current: Page,
        account: Session?,
        titles: TitleLanguage,
        edits: MangaEditingState,
    ): MangaListState {
        val owner = account?.owner
        val active = controls.value.takeIf { it.owner == owner } ?: MangaListControls(owner)
        val snapshot = current.snapshot?.takeIf { it.owner == owner }
        val editing = edits.takeIf { it.owner == owner && it.snapshot?.owner == owner }
        val error = current.error
        val content =
            when {
                account == Session.SignedOut -> MangaListContent.SignedOut
                snapshot != null ->
                    ReadyInputs(
                        current,
                        editing,
                        titles,
                        active.tab,
                        active.sorts,
                        awaitingRefresh = listStale(snapshot.syncedAt, clock.instant()) && account !is Session.Expired,
                        canEdit = editing?.signedIn == true && account is Session.SignedIn,
                    ).ready(snapshot)
                error != null -> MangaListContent.Failed(error)
                else -> MangaListContent.Loading
            }
        val ready = content as? MangaListContent.Ready
        if (ready == null) built = null
        val filter = active.filter
        return MangaListState(
            owner = owner,
            content = content,
            sessionExpired = account is Session.Expired,
            tab = active.tab,
            sorts = active.sorts,
            sortTab = active.sortTab,
            filter = filter,
            matches = listFilter.rows(ready, filter.text, filter.session),
        )
    }

    private fun ReadyInputs.ready(snapshot: MangaListSnapshot): MangaListContent.Ready {
        built?.let { (inputs, content) -> if (inputs == this) return content }
        val confirmed = editing?.snapshot ?: snapshot
        val displayed = confirmed.entries.map { editing?.displayed(it) ?: it }
        val awaitingEditor = snapshot.syncedAt != confirmed.syncedAt && snapshot.entries.any { it.status == tab }
        val statuses = confirmed.entries.mapTo(mutableSetOf(), MangaListEntry::status)
        if (awaitingRefresh || awaitingEditor) statuses += tab
        val ready =
            MangaListContent.Ready(
                entries = ordering.entries(displayed, language, sorts, page.orderPass, snapshot.entries, editing),
                language = language,
                refreshing = page.refreshing,
                posterAttempt = page.posterAttempt,
                canEdit = canEdit,
                confirmedStatuses = statuses,
            )
        built = this to ready
        return ready
    }

    fun forDisplay(state: MangaListState): MangaListState =
        if (state.owner == controls.value.owner) state.copy(typed = controls.value.filter) else state

    fun refresh() {
        if (loads.isShowing && session.value is Session.SignedIn) {
            page.value = page.value.copy(refreshing = true)
        }
        read(force = true)
    }

    fun retry() = read(force = true)

    fun control(
        owner: SignInId,
        event: MangaListEvent,
    ) {
        val current = controls.value
        val displayed = state.value
        val content = displayed.content as? MangaListContent.Ready
        if (session.value?.owner != owner || current.owner != owner || displayed.owner != owner) return
        val tab = current.sortTab
        val next = current.after(event, content)
        if (next != current) {
            controls.value = next
            saved.saveMangaControls(next)
            val sort = tab?.let(next.sorts::get)
            if (tab != null && sort != null && next.sorts != current.sorts) {
                viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    withContext(NonCancellable) {
                        preferences.setMangaListSort(owner, tab, sort) { sessions.first().owner == owner }
                    }
                }
            }
        }
    }

    private fun watchSession() {
        if (watch != null) return
        watch =
            viewModelScope.launch {
                sessions.collectLatest { next ->
                    val previous = session.value
                    if (previous?.owner != next.owner) {
                        load?.cancel()
                        load = null
                        refreshPending = false
                        recoveryPending = false
                        loads.started()
                        page.value = Page()
                        session.value = null
                    }
                    if (controls.value.owner != next.owner) {
                        sortsOwner = null
                        built = null
                        ordering = MangaListOrdering()
                        listFilter = mangaTitleFilter()
                        controls.value = MangaListControls(next.owner)
                        saved.saveMangaControls(controls.value)
                    }
                    val owner = next.owner
                    if (owner != null && sortsOwner != owner) {
                        val sorts = preferences.mangaSorts(owner)
                        controls.value = controls.value.copy(sorts = sorts)
                        sortsOwner = owner
                    }
                    session.value = next
                    if (previous != next) read()
                }
            }
    }

    private fun read(force: Boolean = false) {
        refreshPending = refreshPending || force
        if (!loads.isShowing || load?.isActive == true) return
        val owner = session.value?.owner ?: return
        load =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val stored = lists.stored(owner)
                ensureActive()
                val snapshot =
                    when (stored) {
                        is Outcome.Success -> stored.value?.takeIf { it.owner == owner }
                        is Outcome.Failure -> page.value.snapshot?.takeIf { it.owner == owner && stored.error != DataError.ListEnded }
                    }
                if (stored is Outcome.Failure && stored.error == DataError.ListEnded) {
                    page.value = Page(error = stored.error)
                    return@launch
                }
                page.value = page.value.copy(snapshot = snapshot, error = null)
                if (!loads.isShowing) return@launch
                if (session.value is Session.Expired) {
                    page.value =
                        if (snapshot == null) Page(error = DataError.SessionExpired) else page.value.copy(refreshing = false)
                    return@launch
                }
                val forced = refreshPending
                val recovering = recoveryPending
                if (!forced && !recovering && !listStale(snapshot?.syncedAt, clock.instant())) return@launch
                refreshPending = false
                recoveryPending = false
                coveredDuringRefresh = false
                val result = lists.refresh(owner) { loads.isShowing }
                ensureActive()
                if (sessions.first().owner != owner || session.value?.owner != owner) return@launch
                load = null
                if (result == null) {
                    refreshPending = refreshPending || forced
                    recoveryPending = recoveryPending || recovering
                    read()
                    return@launch
                }
                val retryPosters = forced || refreshPending
                refreshPending = false
                when (result) {
                    is Outcome.Success -> {
                        recoveryPending = false
                        val updated = result.value.takeIf { it.owner == owner }
                        page.value =
                            if (updated != null) {
                                Page(
                                    updated,
                                    orderPass = page.value.orderPass + if (forced) 1 else 0,
                                    posterAttempt = page.value.posterAttempt + if (retryPosters) 1 else 0,
                                )
                            } else {
                                Page(error = DataError.ListEnded)
                            }
                        if (updated != null) onRefreshed(updated)
                        loads.ended(null)
                    }
                    is Outcome.Failure -> {
                        if (result.error != DataError.NoConnection) recoveryPending = false
                        val kept = snapshot.takeUnless { result.error == DataError.ListEnded }
                        page.value = page.value.copy(snapshot = kept, error = result.error, refreshing = false)
                        if (kept != null) onRefreshFailed(result.error)
                        loads.ended(
                            result.error.takeUnless { recoveryPending },
                            retryAfterHiddenFailure = !recovering && (coveredDuringRefresh || !loads.isShowing),
                        )
                        if (recoveryPending) read()
                    }
                }
            }
        load?.start()
    }
}

internal fun mangaTitleFilter() =
    TitleFilter(
        rows = { content: MangaListContent.Ready -> content.statuses.flatMap { content.pages[it].orEmpty() } },
        id = MangaListEntry::id,
        title = { entry, content -> entry.titles.preferred(content.language) },
    )
