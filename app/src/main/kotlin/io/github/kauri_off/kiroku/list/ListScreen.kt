package io.github.kauri_off.kiroku.list

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerScope
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.offset
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.kauri_off.kiroku.R
import io.github.kauri_off.kiroku.core.list.ListSort
import io.github.kauri_off.kiroku.core.list.SortDirection
import io.github.kauri_off.kiroku.core.list.TabSort
import io.github.kauri_off.kiroku.core.list.mangaListSorts
import io.github.kauri_off.kiroku.core.list.publicMangaListSorts
import io.github.kauri_off.kiroku.core.model.EntryStatus
import io.github.kauri_off.kiroku.core.model.ListStatus
import io.github.kauri_off.kiroku.design.component.AnimeRow
import io.github.kauri_off.kiroku.design.component.ConnectedChoice
import io.github.kauri_off.kiroku.design.component.CoversMessages
import io.github.kauri_off.kiroku.design.component.RefreshBox
import io.github.kauri_off.kiroku.design.component.RowLine
import io.github.kauri_off.kiroku.design.component.RowLongPress
import io.github.kauri_off.kiroku.design.component.RowTrailing
import io.github.kauri_off.kiroku.design.component.ScreenState
import io.github.kauri_off.kiroku.design.component.StateAction
import io.github.kauri_off.kiroku.design.component.WaitIndicator
import io.github.kauri_off.kiroku.design.component.WindowWithoutAutofill
import io.github.kauri_off.kiroku.design.component.withoutAutofill
import io.github.kauri_off.kiroku.design.theme.Sizes
import io.github.kauri_off.kiroku.design.theme.Spacing
import io.github.kauri_off.kiroku.design.theme.settleMillis
import io.github.kauri_off.kiroku.manga.MangaListBody
import io.github.kauri_off.kiroku.manga.MangaListContent
import io.github.kauri_off.kiroku.manga.MangaListEvent
import io.github.kauri_off.kiroku.manga.MangaListState
import io.github.kauri_off.kiroku.manga.MangaListTabs
import io.github.kauri_off.kiroku.manga.rememberMangaListMotion
import io.github.kauri_off.kiroku.notShown
import io.github.kauri_off.kiroku.text.statusName
import io.github.kauri_off.kiroku.title.countText
import kotlinx.coroutines.flow.first
import java.time.Instant
import kotlin.math.roundToInt

internal sealed interface ListPane {
    data class Anime(
        val state: ListState,
        val onEvent: (ListEvent) -> Unit,
    ) : ListPane

    data class Manga(
        val state: MangaListState,
        val onEvent: (MangaListEvent) -> Unit,
        val publicName: String? = null,
    ) : ListPane
}

@Composable
internal fun ListScreen(
    state: ListState,
    onEvent: (ListEvent) -> Unit,
    snackbars: SnackbarHostState,
    modifier: Modifier = Modifier,
) = ListScreen(ListPane.Anime(state, onEvent), snackbars, modifier)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ListScreen(
    pane: ListPane,
    snackbars: SnackbarHostState,
    modifier: Modifier = Modifier,
    onMode: ((ListMode) -> Unit)? = null,
) {
    val anime = pane as? ListPane.Anime
    val manga = pane as? ListPane.Manga
    val mode = if (anime != null) ListMode.Anime else ListMode.Manga
    val state = anime?.state
    val filtering = state?.filterText != null || manga?.state?.filterText != null
    val closeFilter: () -> Unit = {
        when (pane) {
            is ListPane.Anime -> pane.onEvent(ListEvent.EndFilter)
            is ListPane.Manga -> pane.onEvent(MangaListEvent.EndFilter)
        }
    }
    BackHandler(enabled = filtering, onBack = closeFilter)
    val tabs = state?.content as? ListContent.Tabs
    val motion =
        if (state != null && !filtering) {
            val statuses = tabs?.statuses ?: tabOrder(listOf(state.tab))
            rememberListTabMotion(rememberPagerState(initialPage = statuses.indexOf(state.tab)) { statuses.size })
        } else {
            null
        }
    val mangaContent = manga?.state?.content as? MangaListContent.Ready
    val mangaMotion =
        if (manga != null && mangaContent != null && !filtering) {
            key(manga.state.owner) { rememberMangaListMotion(mangaContent, manga.state.tab) }
        } else {
            null
        }
    val positions = rememberSaveableStateHolder()
    ListFrame(
        sessionExpired = state?.sessionExpired ?: (manga?.state?.sessionExpired == true),
        onSignIn = {
            when (pane) {
                is ListPane.Anime -> pane.onEvent(ListEvent.SignIn)
                is ListPane.Manga -> pane.onEvent(MangaListEvent.SignIn)
            }
        },
        snackbars,
        modifier = if (anime != null || mangaContent != null) modifier.withoutTravelledTaps() else modifier,
        ime = if (anime != null || filtering) WindowInsets.ime else null,
        topBar = {
            ListTopBar(anime, manga, mode, onMode, closeFilter) {
                val status = mangaMotion?.selected?.let { mangaContent?.statuses?.getOrNull(it) }
                if (status != null) manga?.onEvent?.invoke(MangaListEvent.OpenSort(status))
            }
        },
        statusTabs = {
            if (anime != null && motion != null && tabs != null) ListTabs(motion, tabs.statuses, anime.onEvent)
            if (manga != null && mangaMotion != null && mangaContent != null) {
                MangaListTabs(mangaMotion, mangaContent.statuses)
            }
        },
    ) { padding ->
        if (manga?.publicName != null && mangaContent == null) {
            MangaListBody(manga.state, manga.onEvent, null, padding, publicList = true)
        } else {
            positions.SaveableStateProvider(mode.name) {
                when (pane) {
                    is ListPane.Anime -> AnimeListBody(pane.state, pane.onEvent, motion, padding)
                    is ListPane.Manga ->
                        key(pane.state.owner) {
                            MangaListBody(pane.state, pane.onEvent, mangaMotion, padding, publicList = pane.publicName != null)
                        }
                }
            }
        }
    }
    val page = state?.page
    if (anime != null && !filtering && anime.state.sortSheetOpen && page != null) {
        SortSheet(
            TabSort(page.sort, page.direction),
            page.sorts,
            onDismiss = { anime.onEvent(ListEvent.DismissSort) },
            onSort = { anime.onEvent(ListEvent.SelectSort(it)) },
            onDirection = { anime.onEvent(ListEvent.SelectDirection(it)) },
        )
    }
    val mangaSortTab = manga?.state?.sortTab
    if (manga != null && !filtering && mangaSortTab != null && mangaContent != null) {
        SortSheet(
            manga.state.sortFor(mangaSortTab),
            if (manga.publicName == null) mangaListSorts else publicMangaListSorts,
            onDismiss = { manga.onEvent(MangaListEvent.DismissSort) },
            onSort = { manga.onEvent(MangaListEvent.SelectSort(it)) },
            onDirection = { manga.onEvent(MangaListEvent.SelectDirection(it)) },
        )
    }
}

@Composable
private fun AnimeListBody(
    state: ListState,
    onEvent: (ListEvent) -> Unit,
    motion: ListTabMotion?,
    padding: PaddingValues,
) {
    val positions = rememberSaveableStateHolder()
    val body = Modifier.belowBars(padding)
    when (val content = state.content) {
        ListContent.Loading -> ScreenState(ScreenState.Loading, body)
        ListContent.SignedOut ->
            ScreenState(
                ScreenState.Empty(
                    stringResource(R.string.list_signed_out),
                    StateAction(stringResource(R.string.list_sign_in)) { onEvent(ListEvent.SignIn) },
                ),
                body,
            )
        is ListContent.Failed -> ScreenState(failedState(content.failure, onEvent), body)
        is ListContent.Tabs ->
            RefreshBox(
                isRefreshing = state.refreshing,
                onRefresh = { onEvent(ListEvent.Refresh) },
                modifier = body.fillMaxSize(),
            ) {
                val bottomPadding = PaddingValues(bottom = padding.calculateBottomPadding())
                if (motion != null) {
                    positions.SaveableStateProvider(TAB_POSITIONS) {
                        Pages(content.statuses, state.tab, Shown(content, state.owner, state.now), motion, bottomPadding, onEvent)
                    }
                } else {
                    val matches = state.matches.takeIf { state.activeFilterSession == state.filterSession }
                    val waitingForMatches = matches.isNullOrEmpty() && state.reading != null && !state.readingAgain
                    key(state.activeFilterSession, state.filter) {
                        FilterResults(matches.takeUnless { waitingForMatches }?.isNotEmpty(), bottomPadding) { bottom ->
                            Rows(
                                checkNotNull(matches),
                                state.owner,
                                state.now,
                                bottom,
                                onEvent,
                                showStatus = true,
                                posterRetryKey = remember(state.posterAttempt) { Any() },
                            )
                        }
                    }
                }
            }
    }
}

// What every page shows besides its own rows; a tab switch changes none of it, so no page or row is composed again.
@Immutable
private data class Shown(
    val tabs: ListContent.Tabs,
    val owner: ListOwner,
    val now: Instant,
)

// One page per tab, each with its own scroll position; once the screen has settled all are composed.
@Composable
private fun Pages(
    statuses: List<EntryStatus>,
    tab: EntryStatus,
    shown: Shown,
    motion: ListTabMotion,
    padding: PaddingValues,
    onEvent: (ListEvent) -> Unit,
) {
    val events = rememberUpdatedState(onEvent)
    val selected = rememberUpdatedState(tab)
    val tabs = rememberUpdatedState(statuses)
    LaunchedEffect(motion) {
        motion.followRest { index ->
            val status = tabs.value.getOrNull(index) ?: return@followRest
            if (status != selected.value) events.value(ListEvent.SelectTab(status))
        }
    }
    val index = statuses.indexOf(tab)
    LaunchedEffect(index) { if (index >= 0) motion.show(index) }
    ListStatusPager(motion, key = { statuses[it].pageKey }) { index ->
        Page(
            statuses[index],
            shown.tabs.pages.getValue(statuses[index]),
            shown.owner,
            shown.now,
            padding,
            onEvent,
        )
    }
}

@Composable
internal fun ListStatusPager(
    motion: ListTabMotion,
    key: (Int) -> Any,
    content: @Composable PagerScope.(Int) -> Unit,
) {
    val pager = motion.pager
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(motion) {
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        motion.composeAhead()
    }
    HorizontalPager(
        pager,
        Modifier
            .fillMaxSize()
            .pointerInput(motion) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    motion.composeAll()
                    motion.touching = true
                    try {
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                        } while (event.changes.any { it.pressed })
                    } finally {
                        motion.touching = false
                    }
                }
            }.nestedScroll(motion.gate),
        beyondViewportPageCount = motion.ahead,
        key = key,
        flingBehavior =
            PagerDefaults.flingBehavior(
                pager,
                snapAnimationSpec = motion.settleSpec,
                snapPositionalThreshold = PAGE_TURN,
            ),
        pageContent = content,
    )
}

// A page's key is saved in a Bundle, which takes MAL's code but not the status that holds it.
private val EntryStatus.pageKey: Any
    get() =
        when (this) {
            is ListStatus -> this
            is EntryStatus.Unrecognized -> malCode
        }

// The bars' height read in layout, since the tab row arrives in the frame that composes the rows.
internal fun Modifier.belowBars(padding: PaddingValues): Modifier =
    layout { measurable, constraints ->
        val top = padding.calculateTopPadding().roundToPx()
        val placeable = measurable.measure(constraints.offset(vertical = -top))
        layout(placeable.width, placeable.height + top) { placeable.place(0, top) }
    }

// A pointer lifted beyond touch slop from its down is no tap, moves seen or not, unless a scroll took it.
private fun Modifier.withoutTravelledTaps(): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            val downs = mutableMapOf<PointerId, Offset>()
            val travelled = mutableSetOf<PointerId>()
            val taken = mutableSetOf<PointerId>()
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                for (change in event.changes) {
                    if (change.changedToDownIgnoreConsumed()) downs[change.id] = change.position
                    val down = downs[change.id] ?: continue
                    if ((change.position - down).getDistance() > viewConfiguration.touchSlop) travelled += change.id
                    if (change.changedToUpIgnoreConsumed() && change.id in travelled && change.id !in taken) change.consume()
                }
                val pressed = event.changes.any { it.pressed }
                if (pressed) {
                    awaitPointerEvent(PointerEventPass.Final).changes.forEach {
                        if (it.isConsumed && !it.changedToDownIgnoreConsumed()) taken += it.id
                    }
                }
            } while (pressed)
        }
    }

@Composable
private fun Page(
    status: EntryStatus,
    page: ListPage,
    owner: ListOwner,
    now: Instant,
    padding: PaddingValues,
    onEvent: (ListEvent) -> Unit,
) {
    if (page.rows.isEmpty()) {
        val search = StateAction(stringResource(R.string.list_empty_action)) { onEvent(ListEvent.Search) }
        val empty = ScreenState.Empty(stringResource(R.string.list_empty, statusName(status)), search.takeIf { owner == ListOwner.Me })
        EmptyRows(empty)
    } else {
        val scroll = key(page.sort, page.ordering) { rememberRowScroll(page.rows) }
        Rows(page.rows, owner, now, padding, onEvent, scroll = scroll)
    }
}

@Composable
internal fun FilterResults(
    hasMatches: Boolean?,
    padding: PaddingValues,
    results: @Composable (PaddingValues) -> Unit,
) {
    val belowResults = remember { mutableIntStateOf(0) }
    val insets =
        remember {
            object : WindowInsets by WindowInsets() {
                override fun getBottom(density: Density): Int = belowResults.intValue
            }
        }
    val overlap = WindowInsets.ime.only(WindowInsetsSides.Bottom).exclude(insets)
    Box(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned { coordinates ->
                val bottom = coordinates.positionInRoot().y.roundToInt() + coordinates.size.height
                val windowBottom = coordinates.findRootCoordinates().size.height
                belowResults.intValue = (windowBottom - bottom).coerceAtLeast(0)
            },
    ) {
        val keyboardPadding = overlap.asPaddingValues()
        when {
            hasMatches == null -> {
                val loading = stringResource(R.string.design_loading)
                Box(Modifier.fillMaxSize().padding(keyboardPadding), contentAlignment = Alignment.Center) {
                    WaitIndicator(Modifier.semantics { contentDescription = loading })
                }
            }
            !hasMatches -> EmptyRows(ScreenState.Empty(stringResource(R.string.list_no_matches)), keyboardPadding)
            else -> {
                val bottom = WindowInsets(bottom = padding.calculateBottomPadding()).exclude(overlap).asPaddingValues()
                Box(Modifier.padding(keyboardPadding)) {
                    results(bottom)
                }
            }
        }
    }
}

@Composable
private fun EmptyRows(
    state: ScreenState,
    padding: PaddingValues = PaddingValues(),
) {
    LazyColumn(Modifier.fillMaxSize()) {
        item { ScreenState(state, Modifier.fillParentMaxSize().padding(padding)) }
    }
}

// Another user's own answer about their list is no failure to retry.
@Composable
private fun failedState(
    failure: ListFailure,
    onEvent: (ListEvent) -> Unit,
): ScreenState {
    val retry = { onEvent(ListEvent.Retry) }
    return when (failure) {
        ListFailure.NoConnection -> ScreenState.Error(stringResource(R.string.common_no_connection), retry)
        ListFailure.Refused -> ScreenState.Error(stringResource(R.string.common_refused), retry)
        ListFailure.NoClientId -> ScreenState.Error(stringResource(R.string.common_no_client_id), retry)
        ListFailure.Other -> ScreenState.Error(stringResource(R.string.list_failed), retry)
        ListFailure.PrivateList -> ScreenState.Empty(stringResource(R.string.list_private))
        ListFailure.UnknownUser -> ScreenState.Empty(stringResource(R.string.list_unknown_user))
    }
}

// Under another user's name while the rows show, the only sign of a read: how far it is ("Loading 1,200 of 4,306",
// "1,200 titles loaded"; a read again says so from its start, apart from the list it will replace), else the list's
// size. None on the own List, before the rows and while filtering.
@Composable
private fun subtitleOf(state: ListState): String? {
    if (state.owner !is ListOwner.Other || state.content !is ListContent.Tabs || state.filterText != null) return null
    val reading = state.reading ?: return state.listSize?.let { pluralStringResource(R.plurals.list_size, it, countText(it)) }.orEmpty()
    val loaded = countText(reading.loaded)
    val total = reading.total?.takeIf { it > 0 }
    return when {
        state.readingAgain && reading.loaded == 0 -> stringResource(R.string.list_reading_again)
        state.readingAgain && total != null -> stringResource(R.string.list_reading_again_count, loaded, countText(total))
        state.readingAgain -> stringResource(R.string.list_reading_again_so_far, loaded)
        total != null -> stringResource(R.string.design_list_loading, loaded, countText(total))
        else -> pluralStringResource(R.plurals.design_list_loading_unknown_total, reading.loaded, loaded)
    }
}

// The subtitle keeps the room of its longest form, so the rows never move when a read starts or ends.
@Composable
private fun Subtitle(text: String) {
    val longest = stringResource(R.string.list_reading_again_count, countText(LONGEST_COUNT), countText(LONGEST_COUNT))
    Box {
        Text(longest, Modifier.alpha(0f).clearAndSetSemantics {})
        Text(text)
    }
}

private const val LONGEST_COUNT = 99_999

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ListTopBar(
    anime: ListPane.Anime?,
    manga: ListPane.Manga?,
    mode: ListMode,
    onMode: ((ListMode) -> Unit)?,
    closeFilter: () -> Unit,
    openMangaSort: () -> Unit,
) {
    val state = anime?.state
    val filter = state?.filterText ?: manga?.state?.filterText
    val title: @Composable () -> Unit = {
        val owner = state?.owner
        when {
            filter != null && anime != null ->
                key(anime.state.activeFilterSession) {
                    FilterField(filter, onChange = { anime.onEvent(ListEvent.FilterChanged(it)) }, onClose = closeFilter)
                }
            filter != null && manga != null ->
                key(manga.state.owner, manga.state.activeFilterSession) {
                    FilterField(filter, onChange = { manga.onEvent(MangaListEvent.FilterChanged(it)) }, onClose = closeFilter)
                }
            owner is ListOwner.Other -> Text(stringResource(R.string.list_title_other, owner.name))
            manga?.publicName != null -> Text(stringResource(R.string.public_manga_list_title, manga.publicName))
            onMode != null -> ListModeSwitch(mode, onMode)
            else -> Text(stringResource(R.string.list_title))
        }
    }
    val navigationIcon: @Composable () -> Unit = {
        when {
            filter != null -> BackButton(closeFilter)
            state?.owner is ListOwner.Other -> BackButton { anime.onEvent(ListEvent.Back) }
            manga?.publicName != null -> BackButton { manga.onEvent(MangaListEvent.Back) }
        }
    }
    val actions: @Composable RowScope.() -> Unit = {
        if (filter == null) {
            when {
                anime != null && state?.content is ListContent.Tabs ->
                    ListToolbarActions(
                        onFilter = { anime.onEvent(ListEvent.StartFilter) },
                        onSort = { anime.onEvent(ListEvent.OpenSort) },
                    )
                manga != null && manga.state.content is MangaListContent.Ready ->
                    ListToolbarActions(
                        onFilter = { manga.onEvent(MangaListEvent.StartFilter) },
                        onSort = openMangaSort,
                    )
            }
        }
    }
    val subtitle = state?.let { subtitleOf(it) }
    if (subtitle != null) {
        TopAppBar(title = title, subtitle = { Subtitle(subtitle) }, navigationIcon = navigationIcon, actions = actions)
    } else {
        TopAppBar(title = title, navigationIcon = navigationIcon, actions = actions)
    }
}

@Composable
private fun ListToolbarActions(
    onFilter: () -> Unit,
    onSort: () -> Unit,
) {
    IconButton(onClick = onFilter, shapes = IconButtonDefaults.shapes()) {
        Icon(painterResource(R.drawable.ic_filter), contentDescription = stringResource(R.string.list_filter))
    }
    IconButton(onClick = onSort, shapes = IconButtonDefaults.shapes()) {
        Icon(painterResource(R.drawable.ic_sort), contentDescription = stringResource(R.string.list_sort))
    }
}

@Composable
private fun BackButton(onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.common_back))
    }
}

// The top app bar's title becomes this field, on the bar's own surface with no rule of its own.
@Composable
private fun FilterField(
    text: String,
    onChange: (String) -> Unit,
    onClose: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    val surface = MaterialTheme.colorScheme.surface
    TextField(
        value = text,
        onValueChange = onChange,
        placeholder = { Text(stringResource(R.string.list_filter)) },
        singleLine = true,
        trailingIcon =
            if (text.isNotEmpty()) {
                {
                    IconButton(onClick = onClose) {
                        Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.list_filter_clear))
                    }
                }
            } else {
                null
            },
        colors =
            TextFieldDefaults.colors(
                focusedContainerColor = surface,
                unfocusedContainerColor = surface,
                disabledContainerColor = surface,
                focusedIndicatorColor = surface,
                unfocusedIndicatorColor = surface,
            ),
        modifier = Modifier.withoutAutofill().fillMaxWidth().focusRequester(focus),
    )
    val focusedOnce = rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!focusedOnce.value) {
            focus.requestFocus()
            focusedOnce.value = true
        }
    }
}

@Composable
private fun Rows(
    rows: List<ListRow>,
    owner: ListOwner,
    now: Instant,
    padding: PaddingValues,
    onEvent: (ListEvent) -> Unit,
    showStatus: Boolean = false,
    scroll: LazyListState = rememberRowScroll(rows),
    posterRetryKey: Any = scroll,
) {
    val context = LocalContext.current
    val text = remember(context, now) { ListText(context, now) }
    val edit = stringResource(R.string.list_edit)
    val motionScheme = MaterialTheme.motionScheme
    // The rows close up on the fast effects spring; across the window is the longest that takes.
    val moveMillis =
        motionScheme.fastEffectsSpec<Float>().settleMillis(
            LocalWindowInfo.current.containerSize.height
                .toFloat(),
        )
    val guard = if (owner == ListOwner.Me) remember(scroll) { PlusOneGuard(moveMillis) } else null
    val ids =
        if (guard != null) {
            remember(rows) { rows.map { it.id } }.also { ids ->
                val eligible = remember(rows) { buildSet { rows.forEach { if (it.plusOne) add(it.id) } } }
                val thirdLines = remember(rows) { buildSet { rows.forEach { if (it.line3 != null) add(it.id) } } }
                SideEffect {
                    guard.moveMillis = moveMillis
                    guard.shown(ids, SystemClock.uptimeMillis(), eligible, thirdLines)
                }
            }
        } else {
            emptyList()
        }
    val shownIds = rememberUpdatedState(ids)
    val activeScroll = rememberUpdatedState(scroll)
    val pressedScroll = remember { mutableStateOf<LazyListState?>(null) }

    fun pressIsCurrent() = pressedScroll.value.let { it == null || it === activeScroll.value }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            Modifier.widthIn(max = Sizes.contentMaxWidth).fillMaxSize().pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    pressedScroll.value = activeScroll.value
                    try {
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Final)
                        } while (event.changes.any { it.pressed })
                    } finally {
                        pressedScroll.value = null
                    }
                }
            },
            state = scroll,
            contentPadding = padding,
        ) {
            // Reusing a row for another form crashes the screenshot render (RectList), so rows are reused by form.
            items(rows, key = { it.id.value }, contentType = { Triple(it.line3 != null, it.line3 is Line3.ToWatch, it.plusOne) }) { row ->
                AnimeRow(
                    title = row.title,
                    posterUrl = row.posterUrl,
                    posterRetryKey = posterRetryKey,
                    posterRowKey = row.id.value.takeIf { owner == ListOwner.Me },
                    onClick = { if (pressIsCurrent()) onEvent(ListEvent.Open(row.id)) },
                    overline = if (showStatus) statusName(row.status) else null,
                    lines =
                        listOfNotNull(
                            text.line2(row.line2, row.sortedBy),
                            row.line3?.let { RowLine(text.line3(it), highlighted = it is Line3.ToWatch) },
                        ),
                    trailing =
                        if (row.plusOne && guard != null) {
                            RowTrailing.PlusOne(prominent = row.line3 is Line3.ToWatch) {
                                if (pressIsCurrent() && guard.accept(row.id, shownIds.value, SystemClock.uptimeMillis())) {
                                    onEvent(ListEvent.PlusOne(row.id))
                                }
                            }
                        } else {
                            null
                        },
                    longPress =
                        RowLongPress(
                            edit,
                        ) { if (pressIsCurrent()) onEvent(ListEvent.Edit(row.id)) }.takeIf { owner == ListOwner.Me },
                    modifier =
                        Modifier.animateItem(
                            fadeInSpec = motionScheme.defaultEffectsSpec(),
                            placementSpec = motionScheme.fastEffectsSpec(),
                            fadeOutSpec = motionScheme.fastEffectsSpec(),
                        ),
                )
            }
        }
    }
}

@Composable
private fun rememberRowScroll(rows: List<ListRow>) =
    rememberSaveable(saver = listScrollSaver(rows.lastIndex) { id -> rows.indexOfFirst { it.id.value == id } }) { LazyListState() }

internal fun listScrollSaver(
    lastIndex: Int,
    indexOfId: (Long) -> Int,
) = listSaver<LazyListState, Long>(
    save = { it.listScrollAnchor() },
    restore = { saved ->
        val title = saved.getOrNull(2)
        val index = title?.let(indexOfId) ?: -1
        val fallback = saved[0].toInt().coerceIn(0, lastIndex.coerceAtLeast(0))
        LazyListState(if (index >= 0) index else fallback, saved[1].toInt())
    },
)

internal fun LazyListState.listScrollAnchor(): List<Long> {
    val first = firstVisibleItemIndex
    val title = layoutInfo.visibleItemsInfo.firstOrNull { it.index == first }?.key as? Long
    return listOfNotNull(first.toLong(), firstVisibleItemScrollOffset.toLong(), title)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SortSheet(
    choice: TabSort,
    sorts: List<ListSort>,
    onDismiss: () -> Unit,
    onSort: (ListSort) -> Unit,
    onDirection: (SortDirection) -> Unit,
) {
    CoversMessages()
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        WindowWithoutAutofill()
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            SortChoices(choice, sorts, onSort, onDirection)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SortChoices(
    choice: TabSort,
    sorts: List<ListSort>,
    onSort: (ListSort) -> Unit,
    onDirection: (SortDirection) -> Unit,
) {
    val selected = choice.sort
    Text(
        stringResource(R.string.list_sort_by),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s).semantics { heading() },
    )
    Column(Modifier.selectableGroup().padding(bottom = Spacing.s)) {
        sorts.forEach { sort ->
            ListItem(
                selected = sort == selected,
                onClick = { onSort(sort) },
                leadingContent = { RadioButton(selected = sort == selected, onClick = null) },
                // The radio button states the choice; the row keeps the sheet's colour.
                colors =
                    ListItemDefaults.colors(
                        containerColor = BottomSheetDefaults.ContainerColor,
                        selectedContainerColor = BottomSheetDefaults.ContainerColor,
                        selectedContentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                content = { Text(stringResource(sort.labelRes())) },
            )
        }
    }
    // "Up next" is a grouping, not a scale: with it chosen there is no direction to choose.
    val directions = selected.directions()
    if (directions.isNotEmpty()) {
        ConnectedChoice(
            labels = directions.map { stringResource(it.second) },
            chosen = directions.indexOfFirst { it.first == choice.direction },
            onChoose = { onDirection(directions[it].first) },
            modifier = Modifier.padding(start = Spacing.l, end = Spacing.l, bottom = Spacing.l),
        )
    }
}

// The share of a page's width a released drag must pass to turn the page; the stock half asks for a long drag.
private const val PAGE_TURN = 0.3f

private val TAB_POSITIONS = notShown("list.tabPositions")
