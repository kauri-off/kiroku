package io.github.kauri_off.kiroku.manga

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.github.kauri_off.kiroku.R
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.list.ListSort
import io.github.kauri_off.kiroku.core.list.SortDirection
import io.github.kauri_off.kiroku.core.list.TabSort
import io.github.kauri_off.kiroku.core.model.MangaListEntry
import io.github.kauri_off.kiroku.core.model.MangaReadingStatus
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import io.github.kauri_off.kiroku.core.model.malCodeAsText
import io.github.kauri_off.kiroku.design.component.Poster
import io.github.kauri_off.kiroku.design.component.PosterSize
import io.github.kauri_off.kiroku.design.component.RefreshBox
import io.github.kauri_off.kiroku.design.component.ScreenState
import io.github.kauri_off.kiroku.design.component.StateAction
import io.github.kauri_off.kiroku.design.component.TitleText
import io.github.kauri_off.kiroku.edit.MangaEditStatus
import io.github.kauri_off.kiroku.list.FilterResults
import io.github.kauri_off.kiroku.list.ListState
import io.github.kauri_off.kiroku.list.ListStatusPager
import io.github.kauri_off.kiroku.list.ListTabMotion
import io.github.kauri_off.kiroku.list.StatusTabs
import io.github.kauri_off.kiroku.list.belowBars
import io.github.kauri_off.kiroku.list.listScrollAnchor
import io.github.kauri_off.kiroku.list.listScrollSaver
import io.github.kauri_off.kiroku.list.rememberListTabMotion
import io.github.kauri_off.kiroku.title.countText
import io.github.kauri_off.kiroku.title.message
import io.github.kauri_off.kiroku.titlesub.SubScreenBody
import io.github.kauri_off.kiroku.titlesub.SubScreenList
import io.github.kauri_off.kiroku.titlesub.errorState

internal data class MangaListState(
    val owner: SignInId? = null,
    val content: MangaListContent = MangaListContent.Loading,
    val sessionExpired: Boolean = false,
    val tab: MangaReadingStatus = MangaEditStatus.Reading.readingStatus,
    val sorts: Map<MangaReadingStatus, TabSort> = emptyMap(),
    val sortTab: MangaReadingStatus? = null,
    val filter: ListState.Typed = ListState.Typed(null),
    val typed: ListState.Typed? = null,
    val matches: List<MangaListEntry>? = null,
) {
    val filterText get() = (typed ?: filter).text
    val activeFilterSession get() = (typed ?: filter).session

    fun sortFor(status: MangaReadingStatus): TabSort = sorts[status] ?: defaultMangaSort
}

internal sealed interface MangaListContent {
    data object Loading : MangaListContent

    data object SignedOut : MangaListContent

    data class Failed(
        val error: DataError,
    ) : MangaListContent

    data class Ready(
        val entries: List<MangaListEntry>,
        val language: TitleLanguage,
        val refreshing: Boolean = false,
        val canEdit: Boolean = false,
        val streaming: Boolean = false,
        val confirmedStatuses: Set<MangaReadingStatus> = emptySet(),
        val posterAttempt: Int = 0,
    ) : MangaListContent {
        val pages: Map<MangaReadingStatus, List<MangaListEntry>> = entries.groupBy(MangaListEntry::status)
        val statuses: List<MangaReadingStatus> =
            knownMangaStatuses + ((pages.keys + confirmedStatuses) - knownMangaStatuses.toSet()).sortedBy(MangaReadingStatus::code)

        fun pageIndex(tab: MangaReadingStatus): Int = statuses.indexOf(tab).coerceAtLeast(0)
    }
}

internal sealed interface MangaListEvent {
    data object Back : MangaListEvent

    data object SignIn : MangaListEvent

    data object Refresh : MangaListEvent

    data object Retry : MangaListEvent

    data object StartFilter : MangaListEvent

    data object EndFilter : MangaListEvent

    data class FilterChanged(
        val text: String,
    ) : MangaListEvent

    data class OpenSort(
        val tab: MangaReadingStatus,
    ) : MangaListEvent

    data object DismissSort : MangaListEvent

    data class SelectSort(
        val sort: ListSort,
    ) : MangaListEvent

    data class SelectDirection(
        val direction: SortDirection,
    ) : MangaListEvent

    data class SelectTab(
        val status: MangaReadingStatus,
    ) : MangaListEvent

    data class Edit(
        val entry: MangaListEntry,
    ) : MangaListEvent

    data class Open(
        val entry: MangaListEntry,
    ) : MangaListEvent
}

private val knownMangaStatuses = MangaEditStatus.entries.map(MangaEditStatus::readingStatus)

private class MangaPager {
    var statuses = emptyList<MangaReadingStatus>()
    var motion: ListTabMotion? = null

    fun reusable(next: List<MangaReadingStatus>): PagerState? {
        val active = motion ?: return null
        val pager = active.pager
        val last = maxOf(active.selected, pager.currentPage, pager.settledPage, pager.targetPage)
        return pager.takeIf { statuses.take(last + 1) == next.take(last + 1) }
    }
}

@Composable
internal fun rememberMangaListMotion(
    content: MangaListContent.Ready,
    tab: MangaReadingStatus,
): ListTabMotion {
    val statuses = content.statuses
    val previous = remember { MangaPager() }
    val index =
        remember(statuses, tab) {
            val tapped = previous.motion?.tapTarget?.let { previous.statuses.getOrNull(it) }
            content.pageIndex(tapped?.takeIf { it in statuses } ?: tab)
        }
    val count = rememberUpdatedState(statuses.size)
    val pager = remember(statuses) { previous.reusable(statuses) ?: PagerState(currentPage = index) { count.value } }
    val motion = key(pager) { rememberListTabMotion(pager) }
    LaunchedEffect(motion, index) { motion.show(index) }
    SideEffect {
        if (previous.motion === motion && statuses.size > previous.statuses.size) motion.composeAll()
        previous.statuses = statuses
        previous.motion = motion
    }
    return motion
}

@Composable
internal fun MangaListTabs(
    motion: ListTabMotion,
    statuses: List<MangaReadingStatus>,
) = StatusTabs(
    motion,
    statuses.size,
    label = { statuses[it].displayName() },
    onSelect = {},
)

@Composable
internal fun MangaListBody(
    state: MangaListState,
    onEvent: (MangaListEvent) -> Unit,
    motion: ListTabMotion?,
    padding: PaddingValues,
    publicList: Boolean = false,
) {
    val refresh = { onEvent(MangaListEvent.Refresh) }
    val body = Modifier.padding(padding)
    when (val content = state.content) {
        MangaListContent.Loading -> ScreenState(ScreenState.Loading, body)
        MangaListContent.SignedOut ->
            ScreenState(
                ScreenState.Empty(
                    stringResource(R.string.manga_list_signed_out),
                    StateAction(stringResource(R.string.list_sign_in)) { onEvent(MangaListEvent.SignIn) },
                ),
                body,
            )
        is MangaListContent.Failed ->
            ScreenState(
                when {
                    publicList && content.error == DataError.PrivateList -> ScreenState.Empty(stringResource(R.string.list_private))
                    publicList && content.error == DataError.UnknownUser -> ScreenState.Empty(stringResource(R.string.list_unknown_user))
                    publicList -> ScreenState.Error(stringResource(content.error.publicListMessage())) { onEvent(MangaListEvent.Retry) }
                    state.sessionExpired -> ScreenState.Empty(stringResource(content.error.message()))
                    else -> errorState(content.error) { onEvent(MangaListEvent.Retry) }
                },
                body,
            )
        is MangaListContent.Ready -> {
            val direction = LocalLayoutDirection.current
            val pagePadding =
                PaddingValues(
                    start = padding.calculateStartPadding(direction),
                    end = padding.calculateEndPadding(direction),
                    bottom = padding.calculateBottomPadding(),
                )
            val scrolls =
                content.statuses.associateWith { status ->
                    val rows = content.pages[status].orEmpty()
                    val choice = state.sortFor(status)
                    key(status.code, choice.sort.name, choice.direction?.name, content.language.name) {
                        rememberMangaScroll(rows, content.streaming, forgetWhenEmpty = publicList && !content.streaming)
                    }
                }
            val pages: @Composable () -> Unit = {
                if (motion == null) {
                    val matches = state.matches.takeIf { state.filter.session == state.activeFilterSession }
                    key(state.activeFilterSession, state.filter.text, content.language.name) {
                        val scroll =
                            rememberMangaScroll(
                                matches.orEmpty(),
                                content.streaming,
                                forgetWhenEmpty = publicList && matches != null && !content.streaming,
                            )
                        FilterResults(matches?.isNotEmpty()?.takeUnless { !it && content.streaming }, pagePadding) { bottom ->
                            val rows = checkNotNull(matches)
                            MangaRows(
                                rows,
                                content,
                                scroll,
                                onEvent,
                                PaddingValues(
                                    start = pagePadding.calculateStartPadding(direction),
                                    end = pagePadding.calculateEndPadding(direction),
                                    bottom = bottom.calculateBottomPadding(),
                                ),
                                publicList = publicList,
                                showStatus = true,
                            )
                        }
                    }
                } else {
                    MangaPages(state, content, motion, scrolls, onEvent, pagePadding, publicList)
                }
            }
            val pagerBody = Modifier.belowBars(padding).fillMaxSize()
            if (state.sessionExpired && !publicList) {
                Box(pagerBody) { pages() }
            } else {
                RefreshBox(content.refreshing, refresh, pagerBody) { pages() }
            }
        }
    }
}

private class MangaViewport(
    var saved: List<Long> = emptyList(),
) {
    var visible: LazyListState? = null

    fun anchor(): List<Long> = visible?.listScrollAnchor()?.takeIf { it.size == 3 } ?: saved
}

private val mangaViewportSaver =
    listSaver<MangaViewport, Long>(save = { it.anchor() }, restore = ::MangaViewport)

@Composable
private fun rememberMangaScroll(
    rows: List<MangaListEntry>,
    streaming: Boolean,
    forgetWhenEmpty: Boolean,
): LazyListState? {
    val viewport = rememberSaveable(saver = mangaViewportSaver) { MangaViewport() }
    if (rows.isEmpty()) {
        if (forgetWhenEmpty) SideEffect { viewport.saved = emptyList() }
        return null
    }
    val anchorId = viewport.saved.getOrNull(2)
    if (streaming && viewport.visible == null && anchorId != null && rows.none { it.id.value == anchorId }) {
        return remember(viewport) { LazyListState() }
    }
    val scroll =
        remember(viewport) {
            viewport.saved.takeIf { it.isNotEmpty() }?.let { anchor ->
                listScrollSaver(rows.lastIndex) { id -> rows.indexOfFirst { it.id.value == id } }.restore(anchor)
            } ?: LazyListState()
        }
    DisposableEffect(viewport, scroll) {
        viewport.visible = scroll
        onDispose {
            viewport.saved = viewport.anchor()
            viewport.visible = null
        }
    }
    return scroll
}

@Composable
private fun MangaPages(
    state: MangaListState,
    content: MangaListContent.Ready,
    motion: ListTabMotion,
    scrolls: Map<MangaReadingStatus, LazyListState?>,
    onEvent: (MangaListEvent) -> Unit,
    padding: PaddingValues,
    publicList: Boolean,
) {
    val selection = rememberUpdatedState(state.tab)
    val statuses = rememberUpdatedState(content.statuses)
    val events = rememberUpdatedState(onEvent)
    LaunchedEffect(motion) {
        motion.followRest { page ->
            val status = statuses.value.getOrNull(page) ?: return@followRest
            if (status != selection.value) events.value(MangaListEvent.SelectTab(status))
        }
    }
    // Compose can query the previous key map with the new page count.
    ListStatusPager(motion, key = { content.statuses.getOrNull(it)?.code ?: it }) { page ->
        val status = content.statuses.getOrNull(page) ?: return@ListStatusPager
        MangaListPage(
            content,
            status,
            scrolls.getValue(status),
            onEvent,
            padding,
            publicList,
            byChaptersRead = !publicList && state.sortFor(status).sort == ListSort.ChaptersRead,
        )
    }
}

@Composable
private fun MangaListPage(
    content: MangaListContent.Ready,
    status: MangaReadingStatus,
    scroll: LazyListState?,
    onEvent: (MangaListEvent) -> Unit,
    padding: PaddingValues,
    publicList: Boolean,
    byChaptersRead: Boolean,
) {
    val entries = content.pages[status].orEmpty()
    if (entries.isEmpty() && content.streaming) {
        ScreenState(ScreenState.Loading, Modifier.padding(padding))
        return
    }
    val empty =
        if (entries.isNotEmpty()) {
            null
        } else if (content.entries.isEmpty()) {
            stringResource(if (publicList) R.string.public_manga_list_empty else R.string.manga_list_empty)
        } else {
            stringResource(R.string.list_empty, status.displayName())
        }
    MangaRows(entries, content, scroll, onEvent, padding, publicList, empty, byChaptersRead = byChaptersRead)
}

@Composable
private fun MangaRows(
    entries: List<MangaListEntry>,
    content: MangaListContent.Ready,
    scroll: LazyListState?,
    onEvent: (MangaListEvent) -> Unit,
    padding: PaddingValues,
    publicList: Boolean,
    empty: String? = null,
    showStatus: Boolean = false,
    byChaptersRead: Boolean = false,
) {
    SubScreenList(
        SubScreenBody.List(scroll = scroll) {
            if (empty != null) {
                item {
                    ScreenState(ScreenState.Empty(empty), Modifier.fillParentMaxSize().padding(padding))
                }
            } else {
                items(entries, key = { it.id.value }) { entry ->
                    MangaListRow(
                        entry,
                        content.language,
                        showStatus,
                        publicList,
                        byChaptersRead,
                        posterAttempt = content.posterAttempt.takeUnless { publicList },
                        open = { onEvent(MangaListEvent.Open(entry)) },
                        edit = if (content.canEdit && !publicList) ({ onEvent(MangaListEvent.Edit(entry)) }) else null,
                    )
                }
            }
        },
        padding,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MangaListRow(
    entry: MangaListEntry,
    language: TitleLanguage,
    showStatus: Boolean,
    publicList: Boolean,
    byChaptersRead: Boolean,
    posterAttempt: Int?,
    open: () -> Unit,
    edit: (() -> Unit)?,
) {
    val progress = entry.progressParts(publicList, byChaptersRead)
    ListItem(
        onClick = open,
        onLongClick = edit,
        onLongClickLabel = edit?.let { stringResource(R.string.list_edit) },
        leadingContent = {
            Poster(entry.posterUrl, PosterSize.Row, retryKey = posterAttempt, rowKey = entry.id.value.takeUnless { publicList })
        },
        trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
        overlineContent = if (showStatus) ({ Text(entry.status.displayName()) }) else null,
        supportingContent =
            if (progress.isNotEmpty()) {
                { Text(progress.joinToString(stringResource(R.string.common_separator))) }
            } else {
                null
            },
        content = {
            TitleText(entry.titles.preferred(language), maxLines = Int.MAX_VALUE, style = MaterialTheme.typography.titleMedium)
        },
    )
}

@Composable
internal fun MangaReadingStatus.displayName(): String =
    MangaEditStatus.entries.find { it.readingStatus == this }?.let { stringResource(it.label) } ?: malCodeAsText(code).ifBlank { code }

@Composable
internal fun MangaListEntry.progressParts(
    publicList: Boolean = false,
    byChaptersRead: Boolean = false,
): List<String> {
    val count = if (byChaptersRead) recordedChaptersRead else chaptersRead
    val chapters =
        count?.let { pluralStringResource(R.plurals.manga_chapters, it, countText(it)) }
            ?: if (byChaptersRead) stringResource(R.string.manga_chapters_read_unknown) else null
    val volumes = volumesRead?.let { pluralStringResource(R.plurals.manga_volumes, it, countText(it)) }
    val scoreLabel =
        score?.let {
            stringResource(
                if (publicList) R.string.list_score else R.string.title_your_score_spoken,
                it,
            )
        }
    return listOfNotNull(chapters, volumes, scoreLabel)
}

private fun DataError.publicListMessage(): Int =
    when (this) {
        DataError.NoConnection, DataError.Refused, DataError.NoClientId -> message()
        else -> R.string.list_failed
    }
