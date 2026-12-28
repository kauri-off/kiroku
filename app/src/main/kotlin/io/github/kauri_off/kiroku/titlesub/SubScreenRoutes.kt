package io.github.kauri_off.kiroku.titlesub

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import io.github.kauri_off.kiroku.CountAsShown
import io.github.kauri_off.kiroku.collectAsScreenState
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.owner
import io.github.kauri_off.kiroku.shell.LocalSuggestionsOwner
import io.github.kauri_off.kiroku.title.TitleSummary
import io.github.kauri_off.kiroku.title.titleSession
import io.github.kauri_off.kiroku.wiring.AppGraph
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class RelatedKey(
    val id: Long,
) : NavKey {
    @Transient
    var opened: TitleSummary? = null
        private set

    constructor(id: Long, opened: TitleSummary?) : this(id) {
        this.opened = opened
    }
}

@Serializable
data class DetailsKey(
    val id: Long,
) : NavKey {
    @Transient
    var opened: TitleSummary? = null
        private set

    constructor(id: Long, opened: TitleSummary?) : this(id) {
        this.opened = opened
    }
}

@Serializable
data class ScoresKey(
    val id: Long,
) : NavKey

@Composable
fun RelatedRoute(
    key: RelatedKey,
    graph: AppGraph,
    snackbars: SnackbarHostState,
    onBack: () -> Unit,
    onOpenTitle: (AnimeId, TitleSummary?) -> Unit,
    onSignIn: () -> Unit,
) {
    val owner = LocalSuggestionsOwner.current
    val related =
        viewModel {
            RelatedViewModel(
                AnimeId(key.id),
                graph.anime,
                graph.list,
                graph.airing,
                graph.session,
                graph.connection,
                graph.clock,
                graph.titleLanguage,
                key.opened,
                owner,
            )
        }
    val active = titleSession(graph)
    val current = related.state.collectAsScreenState().value
    val state =
        if (current is RelatedState.Shown && current.session?.owner != active?.owner) {
            val groups = current.groups.map { group -> group.copy(rows = group.rows.map { it.copy(entry = null) }) }
            current.copy(groups = groups, session = null)
        } else {
            current
        }
    CountAsShown(related.shown)
    RelatedScreen(
        state = state,
        onEvent = { event ->
            when (event) {
                RelatedEvent.Back -> onBack()
                RelatedEvent.SignIn -> onSignIn()
                is RelatedEvent.Open -> onOpenTitle(event.id, related.summaryOf(event.id))
                RelatedEvent.Retry -> related.onEvent(event)
            }
        },
        snackbars = snackbars,
    )
}

@Composable
fun DetailsRoute(
    key: DetailsKey,
    graph: AppGraph,
    snackbars: SnackbarHostState,
    onBack: () -> Unit,
    onSignIn: () -> Unit,
) {
    val details =
        viewModel {
            DetailsViewModel(AnimeId(key.id), graph.anime, graph.session, graph.connection, graph.titleLanguage, graph.clock, key.opened)
        }
    val state by details.state.collectAsScreenState()
    CountAsShown(details.shown)
    DetailsScreen(
        state = state,
        onEvent = { event ->
            when (event) {
                DetailsEvent.Back -> onBack()
                DetailsEvent.SignIn -> onSignIn()
                DetailsEvent.Retry -> details.onEvent(event)
            }
        },
        snackbars = snackbars,
    )
}

@Composable
fun ScoresRoute(
    key: ScoresKey,
    graph: AppGraph,
    snackbars: SnackbarHostState,
    onBack: () -> Unit,
    onSignIn: () -> Unit,
) {
    val scores = viewModel { ScoresViewModel(AnimeId(key.id), graph.scores, graph.session) }
    val state by scores.state.collectAsScreenState()
    ScoresScreen(
        state = state,
        onEvent = { event ->
            when (event) {
                ScoresEvent.Back -> onBack()
                ScoresEvent.SignIn -> onSignIn()
                ScoresEvent.Retry -> scores.onEvent(event)
            }
        },
        snackbars = snackbars,
    )
}
