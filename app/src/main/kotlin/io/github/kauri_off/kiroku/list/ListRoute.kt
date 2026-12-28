package io.github.kauri_off.kiroku.list

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kauri_off.kiroku.CountAsShown
import io.github.kauri_off.kiroku.KeepSplash
import io.github.kauri_off.kiroku.collectAsScreenState
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.owner
import io.github.kauri_off.kiroku.edit.EditSheetRoute
import io.github.kauri_off.kiroku.edit.editSheetViewModel
import io.github.kauri_off.kiroku.manga.MangaTitleKey
import io.github.kauri_off.kiroku.manga.mangaListPane
import io.github.kauri_off.kiroku.shell.LocalActiveSession
import io.github.kauri_off.kiroku.shell.ShellMessages
import io.github.kauri_off.kiroku.title.TitleSummary
import io.github.kauri_off.kiroku.wiring.AppGraph

// The List with its edit sheet; the only place that knows the List's view model and where its rows lead.
@Composable
internal fun ListRoute(
    graph: AppGraph,
    messages: ShellMessages,
    snackbars: SnackbarHostState,
    onOpenTitle: (AnimeId, TitleSummary?) -> Unit,
    onSearch: () -> Unit,
    onSignIn: () -> Unit,
    mode: ListMode,
    onMode: (ListMode) -> Unit,
    onOpenMangaTitle: (MangaTitleKey) -> Unit,
) {
    val manga = graph.mangaList
    val pane =
        if (manga != null && mode == ListMode.Manga) {
            mangaListPane(manga, graph, messages, onSignIn, onOpenMangaTitle)
        } else {
            animeListPane(graph, messages, onOpenTitle, onSearch, onSignIn)
        }
    ListScreen(pane, snackbars, onMode = onMode.takeIf { manga != null })
}

@Composable
private fun animeListPane(
    graph: AppGraph,
    messages: ShellMessages,
    onOpenTitle: (AnimeId, TitleSummary?) -> Unit,
    onSearch: () -> Unit,
    onSignIn: () -> Unit,
): ListPane.Anime {
    val list =
        viewModel {
            ListViewModel(
                graph.list,
                graph.anime,
                graph.airing,
                graph.session,
                graph.connection,
                graph.preferences,
                graph.clock,
                graph.titleLanguage,
                createSavedStateHandle(),
                messages,
                graph.background,
            )
        }
    val editor = editSheetViewModel(graph, messages)
    val state by list.state.collectAsScreenState()
    val owner = state.listOwner
    CountAsShown(list.shown)
    val active = LocalActiveSession.current
    if (active != null && owner != null && owner != active.owner) {
        return ListPane.Anime(ListState(ListOwner.Me, ListContent.Loading, now = state.now)) {}
    }
    if (state.content == ListContent.Loading) KeepSplash()
    EditSheetRoute(editor, messages)
    return ListPane.Anime(
        state = state.copy(typed = list.filterInput),
        onEvent = { event ->
            when (event) {
                is ListEvent.Open -> onOpenTitle(event.id, list.summaryOf(event.id))
                is ListEvent.Edit -> owner?.let { editor.open(event.id, madeIn = it) }
                ListEvent.Search -> onSearch()
                ListEvent.SignIn -> onSignIn()
                else -> list.onEvent(event, owner)
            }
        },
    )
}
