package io.github.kauri_off.kiroku.search

import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import io.github.kauri_off.kiroku.CountAsShown
import io.github.kauri_off.kiroku.collectAsScreenState
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.AnimeSeason
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.Season
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import io.github.kauri_off.kiroku.core.model.owner
import io.github.kauri_off.kiroku.core.repository.BrowseList
import io.github.kauri_off.kiroku.core.repository.RecentTitleRemoval
import io.github.kauri_off.kiroku.design.component.LocalOnTop
import io.github.kauri_off.kiroku.edit.EditSheetRoute
import io.github.kauri_off.kiroku.edit.editSheetViewModel
import io.github.kauri_off.kiroku.shell.ShellMessages
import io.github.kauri_off.kiroku.title.TitleSummary
import io.github.kauri_off.kiroku.wiring.AppGraph
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.time.LocalDate

@Serializable
data class BrowseKey(
    val list: BrowseList,
    val owner: String? = null,
) : NavKey

@Composable
fun SearchRoute(
    standIn: SearchStandIn?,
    graph: AppGraph,
    messages: ShellMessages,
    snackbars: SnackbarHostState,
    onOpenTitle: (AnimeId, TitleSummary?) -> Unit,
    onBrowse: (BrowseKey) -> Unit,
    onSignIn: () -> Unit,
    onManga: () -> Unit = {},
    onOpenRecent: (RecentTitleOpening) -> Unit = {},
) {
    val language by remember(graph) { graph.titleLanguage }.collectAsScreenState(TitleLanguage.Romaji)
    val search = viewModel { SearchViewModel(graph.search, graph.connection, createSavedStateHandle(), graph.showAdultInSearch) }
    CountAsShown(search.shown)
    val query = search.query
    var recent by rememberSaveable(saver = recentSaver) { mutableStateOf(standIn?.recent.orEmpty().take(MAX_RECENT_SEARCHES)) }
    val session = remember(graph) { graph.session.observeSession() }.collectAsScreenState(initial = null).value
    val listed by listedEntries(graph)
    val editor = editSheetViewModel(graph, messages)
    val text = search.text
    val resultState = if (LocalOnTop.current) search.state else search.cachedState
    val results by resultState.collectAsScreenState()
    val adult by remember(graph) { graph.showAdultInSearch }.collectAsScreenState(initial = null)
    val historyScope = recentScope(graph)?.takeIf { session != null && it.owner == session.owner }
    val visits = if (text.isEmpty()) recentTitles(graph, historyScope, adult) else emptyList()
    val scope = rememberCoroutineScope()
    val writes = messages.viewedTitles
    val pending by writes.pending.collectAsScreenState()
    val viewed = historyScope?.let { owner -> visits.map { it.row(owner, language, pending) } }.orEmpty()
    val shown = results.takeIf { it.query == text && it.adult == adult }
    val linkId = search.linkId
    val content =
        when {
            text.isEmpty() ->
                SearchContent.Start(
                    recent,
                    suggestions = session is Session.SignedIn,
                    mangaAvailable = graph.mangaCatalogue != null,
                    viewed = viewed,
                )
            linkId != null -> SearchContent.AnimeLink(linkId)
            shown == null -> SearchContent.Results(text, Paged.Loading)
            else -> {
                val rows =
                    remember(shown, listed, language) {
                        shown.rows { resultRow(it, listed?.get(it.id)?.values, language) }
                    }
                SearchContent.Results(text, rows)
            }
        }

    fun keep(searched: String) {
        if (searched.isNotEmpty()) recent = (listOf(searched) + recent).distinct().take(MAX_RECENT_SEARCHES)
    }
    SearchScreen(
        SearchState(query, expanded = false, content, sessionExpired = session is Session.Expired, editable = session.hasList()),
        onEvent = { event ->
            when (event) {
                SearchEvent.Submit -> keep(search.text)
                SearchEvent.Clear -> query.clearText()
                is SearchEvent.RemoveRecent -> recent = recent - event.query
                is SearchEvent.RemoveViewed -> {
                    val target = historyScope?.let { RecentTitleRemoval(it, event.key, event.order) }
                    if (target == null || visits.none(target::matches)) {
                        event.restore()
                    } else {
                        writes.remove(graph.recentTitles, target, event.restore)
                    }
                }
                is SearchEvent.OpenRecent -> {
                    val current = session ?: return@SearchScreen
                    val openingScope = historyScope ?: return@SearchScreen
                    if (writes.isRemoving(openingScope, event.key)) return@SearchScreen
                    val title = visits.firstOrNull { it.key == event.key }?.title ?: return@SearchScreen
                    scope.launch { graph.openRecent(RecentTitleOpening(title, current, language, openingScope), onOpenRecent) }
                }
                is SearchEvent.SearchAgain -> {
                    query.setTextAndPlaceCursorAtEnd(event.query)
                    keep(event.query)
                }
                is SearchEvent.Browse ->
                    if (event.list == BrowseList.Suggestions) {
                        (session as? Session.SignedIn)?.let { onBrowse(BrowseKey(event.list, it.signIn.value)) }
                    } else {
                        onBrowse(BrowseKey(event.list))
                    }
                is SearchEvent.Open -> {
                    keep(text)
                    val anime = shown?.titles?.firstOrNull { it.id == event.id }
                    onOpenTitle(event.id, anime?.let { TitleSummary(it, listed?.get(it.id), airing = null, session = session) })
                }
                is SearchEvent.Edit -> {
                    val madeIn = session?.owner ?: return@SearchScreen
                    editor.open(event.id, shown?.titles?.firstOrNull { it.id == event.id }, madeIn)
                }
                SearchEvent.LoadMore -> search.loadMore()
                SearchEvent.Retry -> search.retry()
                SearchEvent.SignIn -> onSignIn()
                SearchEvent.Manga -> onManga()
                SearchEvent.Back, SearchEvent.BrowseManga, is SearchEvent.OpenManga -> Unit
            }
        },
        snackbars = snackbars,
    )
    EditSheetRoute(editor, messages, takes = { false })
}

@Composable
fun BrowseRoute(
    key: BrowseKey,
    graph: AppGraph,
    messages: ShellMessages,
    snackbars: SnackbarHostState,
    onBack: () -> Unit,
    onOpenTitle: (AnimeId, TitleSummary?) -> Unit,
    onSignIn: () -> Unit,
) {
    val currentPeriod =
        remember(graph, key.list) {
            if (key.list == BrowseList.ThisSeason) AnimeSeason.of(LocalDate.now(graph.clock)) else null
        }
    var selectedPeriod by rememberSaveable(currentPeriod, stateSaver = seasonSaver) { mutableStateOf(currentPeriod) }
    val period = selectedPeriod
    var seasonMenu by remember { mutableStateOf<SeasonMenu?>(null) }
    val suggestions = key.list == BrowseList.Suggestions
    val owner = key.owner?.let(::SignInId).takeIf { suggestions }
    val sessionFlow = remember(graph) { graph.session.observeSession() }
    val session = sessionFlow.collectAsScreenState(initial = null).value
    val belongsToSession = !suggestions || (owner != null && session == Session.SignedIn(owner))
    val browse =
        viewModel {
            val filter =
                if (suggestions) {
                    combine(graph.showAdultInSearch, sessionFlow) { adult, current ->
                        adult.takeIf { owner != null && current == Session.SignedIn(owner) }
                    }
                } else {
                    graph.showAdultInSearch
                }
            if (period == null) {
                BrowseViewModel(key.list, graph.search, graph.connection, filter, owner)
            } else {
                BrowseViewModel(
                    browseRead { graph.search.openSeason(period) },
                    Anime::id,
                    graph.connection,
                    filter,
                    period = period,
                )
            }
        }
    CountAsShown(browse.shown)
    val loaded by browse.state.collectAsScreenState()
    val results = if (belongsToSession && loaded.period == period) loaded else BrowseResults()
    val listed by listedEntries(graph, owner)
    val editor = if (suggestions) null else editSheetViewModel(graph, messages)
    val language by remember(graph) { graph.titleLanguage }.collectAsScreenState(TitleLanguage.Romaji)
    val rows =
        remember(results, listed, language) {
            results.rows { resultRow(it.item, listed?.get(it.item.id)?.values, language, it.position) }
        }
    BrowseScreen(
        BrowseState(
            key.list,
            rows,
            sessionExpired = session is Session.Expired,
            editable = !suggestions && session.hasList(),
            available = belongsToSession || session == null,
            season = period?.let { SeasonPickerState(it, maxOf(it.year, checkNotNull(currentPeriod).year), seasonMenu) },
        ),
        onEvent = { event ->
            when (event) {
                BrowseEvent.Back -> onBack()
                is BrowseEvent.Open -> {
                    val anime = results.titles.firstOrNull { it.item.id == event.id }?.item ?: return@BrowseScreen
                    onOpenTitle(event.id, TitleSummary(anime, listed?.get(event.id), airing = null, session = session))
                }
                is BrowseEvent.Edit -> {
                    if (editor == null) return@BrowseScreen
                    val anime = results.titles.firstOrNull { it.item.id == event.id }?.item ?: return@BrowseScreen
                    editor.open(event.id, anime, session?.owner ?: return@BrowseScreen)
                }
                is BrowseEvent.SelectPeriod -> {
                    selectedPeriod = event.period
                    browse.selectPeriod(event.period, browseRead { graph.search.openSeason(event.period) })
                }
                is BrowseEvent.ShowSeasonMenu -> seasonMenu = event.menu
                BrowseEvent.LoadMore -> browse.loadMore()
                BrowseEvent.Retry -> browse.retry()
                BrowseEvent.SignIn -> onSignIn()
            }
        },
        snackbars = snackbars,
        autoLoadMore = LocalOnTop.current,
    )
    if (editor != null) EditSheetRoute(editor, messages, takes = { false })
}

// A signed-in or expired session has a list to edit; signed out there is none, and nothing a save could reach.
private fun Session?.hasList(): Boolean = this is Session.SignedIn || this is Session.Expired

// The user's list as it is now, so a status changed elsewhere in the app shows here; null until it is read.
@Composable
private fun listedEntries(
    graph: AppGraph,
    owner: SignInId? = null,
): State<Map<AnimeId, ListEntry>?> =
    remember(graph, owner) {
        val entries =
            if (owner == null) {
                graph.list.observeEntries()
            } else {
                graph.list.observeOwnedEntries().map { owned ->
                    owned.entries.takeIf { owned.owner == owner }.orEmpty()
                }
            }
        entries
            .map<List<ListEntry>, Map<AnimeId, ListEntry>?> { entries -> entries.associateBy { it.anime.id } }
            .catch { emit(null) }
    }.collectAsScreenState(initial = null)

private val seasonSaver =
    listSaver<AnimeSeason?, Int>(
        save = { period -> period?.let { listOf(it.year, it.season.ordinal) }.orEmpty() },
        restore = { values -> if (values.isEmpty()) null else AnimeSeason(values[0], Season.entries[values[1]]) },
    )

internal val recentSaver =
    Saver<MutableState<List<String>>, ArrayList<String>>(save = { ArrayList(it.value) }, restore = { mutableStateOf(it) })
