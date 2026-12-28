package io.github.kauri_off.kiroku.title

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import io.github.kauri_off.kiroku.CountAsShown
import io.github.kauri_off.kiroku.collectAsScreenState
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.owner
import io.github.kauri_off.kiroku.core.repository.RecentTitle
import io.github.kauri_off.kiroku.core.repository.RecentTitleId
import io.github.kauri_off.kiroku.edit.EditSheetRoute
import io.github.kauri_off.kiroku.edit.editSheetViewModel
import io.github.kauri_off.kiroku.notShown
import io.github.kauri_off.kiroku.search.RecordTitleVisit
import io.github.kauri_off.kiroku.search.recentOpeningIsCurrent
import io.github.kauri_off.kiroku.shell.LocalActiveSession
import io.github.kauri_off.kiroku.shell.LocalSuggestionsOwner
import io.github.kauri_off.kiroku.shell.ShellMessages
import io.github.kauri_off.kiroku.shell.TitleImages
import io.github.kauri_off.kiroku.wiring.AppGraph
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class TitleKey(
    val id: Long,
    val suggestionsOwner: String? = null,
    val recentOwner: String? = null,
) : NavKey {
    // Not saved: a page restored after process death starts from the store.
    @Transient
    var opened: TitleSummary? = null
        private set

    constructor(id: Long, opened: TitleSummary?, recentOwner: String? = null) : this(id, recentOwner = recentOwner) {
        this.opened = opened
    }
}

// Where the title page's links lead; the shell decides.
class TitleLinks(
    val back: () -> Unit,
    val openTitle: (AnimeId, TitleSummary?) -> Unit,
    val seeAllRelated: (AnimeId, TitleSummary?) -> Unit,
    val details: (AnimeId, TitleSummary?) -> Unit,
    val scores: (AnimeId) -> Unit,
    val recommendations: (AnimeId, TitleSummary?) -> Unit,
    val signIn: () -> Unit,
)

@Composable
internal fun titleSession(graph: AppGraph): Session? =
    LocalActiveSession.current ?: remember(graph) { graph.session.observeSession() }.collectAsScreenState(initial = null).value

@Composable
fun TitleRoute(
    key: TitleKey,
    graph: AppGraph,
    messages: ShellMessages,
    snackbars: SnackbarHostState,
    links: TitleLinks,
) {
    if (!recentOpeningIsCurrent(graph, key.recentOwner)) return
    val id = AnimeId(key.id)
    val owner = LocalSuggestionsOwner.current
    val title =
        viewModel {
            TitleViewModel(
                id,
                graph.anime,
                graph.list,
                graph.airing,
                graph.session,
                graph.connection,
                graph.clock,
                graph.titleLanguage,
                createSavedStateHandle(),
                messages,
                key.opened,
                adultSearchChoice = graph.adultSearchChoice,
                owner = owner,
            )
        }
    val editor =
        editSheetViewModel(graph, messages) { change ->
            if (change.before?.values?.watchedEpisodes != change.after?.values?.watchedEpisodes) completionMessage(change) else null
        }
    val context = LocalContext.current
    val source = title.state.collectAsScreenState().value
    val verified = title.forSession(source, titleSession(graph))
    val state =
        if (verified is TitleState.Shown && LocalActiveSession.current == null) verified.copy(listOwner = null) else verified
    val recordableOwner = owner ?: key.opened?.session?.owner
    val shown = state as? TitleState.Shown
    val anime =
        shown
            ?.page
            ?.anime
            ?.takeIf { !shown.awaitingOwner && (recordableOwner == null || state.session?.owner == recordableOwner) }
    RecordTitleVisit(
        graph,
        messages.viewedTitles,
        RecentTitleId.Anime(id.value),
        state.session,
        anime?.let {
            RecentTitle(RecentTitleId.Anime(id.value), it.titles, it.safeForSearch ?: key.opened?.row?.safeForSearch)
        },
    )
    var coverOpen by rememberSaveable(key.id) { mutableStateOf(false) }
    CountAsShown(title.shown)
    val onEvent: (TitleEvent) -> Unit =
        { event ->
            when (event) {
                TitleEvent.Back -> links.back()
                TitleEvent.OpenCover -> coverOpen = true
                TitleEvent.CloseCover -> coverOpen = false
                TitleEvent.OpenOnMal -> context.open(Intent(Intent.ACTION_VIEW, malUrl(id).toUri()))
                TitleEvent.Share ->
                    context.open(
                        Intent.createChooser(
                            Intent(Intent.ACTION_SEND).setType(notShown("text/plain")).putExtra(Intent.EXTRA_TEXT, malUrl(id)),
                            null,
                        ),
                    )
                TitleEvent.Edit -> (state as? TitleState.Shown)?.listOwner?.let { editor.open(id, madeIn = it) }
                is TitleEvent.OpenRelated -> links.openTitle(event.id, title.summaryOf(event.id))
                TitleEvent.SeeAllRelated -> links.seeAllRelated(id, title.summaryOf(id))
                TitleEvent.OpenDetails -> links.details(id, title.summaryOf(id))
                TitleEvent.OpenScores -> links.scores(id)
                TitleEvent.OpenRecommendations -> links.recommendations(id, title.summaryOf(id))
                TitleEvent.SignIn -> links.signIn()
                else -> title.onEvent(event, state)
            }
        }
    val unowned = source is TitleState.Shown && source.session == null && source.page.entry == null
    TitleImages(unowned, key.recentOwner, awaitingOwner = shown?.awaitingOwner == true) {
        TitleScreen(shown?.copy(coverOpen = coverOpen) ?: state, onEvent, snackbars)
    }
    EditSheetRoute(editor, messages, takes = { it == id })
}

fun malUrl(id: AnimeId): String = notShown("https://myanimelist.net/anime/${id.value}")

private fun Context.open(intent: Intent) {
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Unit
    }
}
