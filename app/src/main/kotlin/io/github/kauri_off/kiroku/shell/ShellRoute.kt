package io.github.kauri_off.kiroku.shell

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import coil3.ImageLoader
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.repository.BrowseList
import io.github.kauri_off.kiroku.design.component.LocalAwaitingImageSession
import io.github.kauri_off.kiroku.design.component.LocalOnTop
import io.github.kauri_off.kiroku.design.component.routeImages
import io.github.kauri_off.kiroku.design.theme.Spacing
import io.github.kauri_off.kiroku.notShown
import io.github.kauri_off.kiroku.profile.ProfileNotBuilt
import io.github.kauri_off.kiroku.profile.ProfileNotBuiltKey
import io.github.kauri_off.kiroku.search.BrowseKey
import io.github.kauri_off.kiroku.search.MangaRankingKey
import io.github.kauri_off.kiroku.search.MangaSearchKey
import io.github.kauri_off.kiroku.title.TitleKey

internal val LocalSuggestionsOwner = staticCompositionLocalOf<SignInId?> { null }

// What each key shows. Every screen gets the shell's one snackbar host and draws it in its own scaffold.
typealias ShellEntries = EntryProviderScope<NavKey>.(navigator: ShellNavigator, snackbars: SnackbarHostState) -> Unit

fun placeholderEntries(
    sessionExpired: Boolean = false,
    onSignIn: () -> Unit = {},
): ShellEntries =
    { _, snackbars ->
        entry<ListRoot> { Placeholder(Destination.List, sessionExpired, onSignIn, snackbars) }
        entry<SearchRoot> { Placeholder(Destination.Search, sessionExpired, onSignIn, snackbars) }
        entry<ProfileRoot> { Placeholder(Destination.Profile, sessionExpired, onSignIn, snackbars) }
    }

@Composable
private fun Placeholder(
    destination: Destination,
    sessionExpired: Boolean,
    onSignIn: () -> Unit,
    snackbars: SnackbarHostState,
) = PlaceholderScreen(PlaceholderState(destination, sessionExpired), { onSignIn() }, snackbars)

// One NavDisplay over the List's stack and the current destination's, so Back from another root shows the List.
@Composable
fun ShellRoute(
    navigator: ShellNavigator = rememberShellNavigator(),
    snackbars: SnackbarHostState = remember { SnackbarHostState() },
    entries: ShellEntries = remember { placeholderEntries() },
    images: ImageLoader? = null,
    awaitingSession: Boolean = false,
) {
    ShellContent(navigator, snackbars, entries, rememberUpdatedState(ImageSession(images, awaitingSession)))
}

private data class ImageSession(
    val loader: ImageLoader?,
    val awaiting: Boolean,
)

@Composable
private fun ShellContent(
    navigator: ShellNavigator,
    snackbars: SnackbarHostState,
    entries: ShellEntries,
    images: State<ImageSession>,
) {
    val decorators =
        listOf(
            rememberSaveableStateHolderNavEntryDecorator<NavKey>(),
            rememberViewModelStoreNavEntryDecorator<NavKey>(),
        )
    val provider = entryProvider { entries(navigator, snackbars) }
    val decorated =
        Destination.entries.associateWith { destination ->
            var suggestionsOwner: SignInId? = null
            val stack =
                navigator.stackOf(destination).mapIndexed { depth, key ->
                    if (key is TitleKey && key.suggestionsOwner != null) suggestionsOwner = SignInId(key.suggestionsOwner)
                    val entry = provider(key).scopedTo(key, destination, depth, navigator, images, suggestionsOwner)
                    if (key is BrowseKey && key.list == BrowseList.Suggestions) suggestionsOwner = key.owner?.let(::SignInId)
                    entry
                }
            rememberDecoratedNavEntries(stack, decorators)
        }
    val motionScheme = MaterialTheme.motionScheme
    val step = with(LocalDensity.current) { Spacing.xxl.roundToPx() }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    ShellScreen(
        state = ShellState(navigator.current),
        onEvent = { event ->
            when (event) {
                is ShellEvent.Select -> navigator.select(event.destination)
            }
        },
    ) {
        NavDisplayWithoutPreview(
            entries = navigator.visible.flatMap { decorated.getValue(it) },
            transition = { screenChange(navigator.way, motionScheme, step, rtl) },
            onBack = { navigator.back() },
        )
    }
}

private fun NavKey.hasPublicImages(): Boolean =
    when (this) {
        SearchRoot, MangaSearchKey, MangaRankingKey -> true
        is BrowseKey -> list != BrowseList.Suggestions
        is ProfileNotBuiltKey -> screen == ProfileNotBuilt.UserList && name != null
        else -> false
    }

@Composable
internal fun TitleImages(
    unowned: Boolean,
    recentOwner: String?,
    awaitingOwner: Boolean = false,
    content: @Composable () -> Unit,
) {
    val allowFallback = unowned && recentOwner == null && LocalSuggestionsOwner.current == null
    val wait = (LocalAwaitingImageSession.current && !allowFallback) || (awaitingOwner && LocalOnTop.current)
    CompositionLocalProvider(LocalAwaitingImageSession provides wait, content = content)
}

// Each entry's saved state and view models belong to its place in one stack since the last restart, never to its key alone.
// Only the entry on top draws the snackbar host, also while Back's transition shows the one under it.
private fun NavEntry<NavKey>.scopedTo(
    key: NavKey,
    destination: Destination,
    depth: Int,
    navigator: ShellNavigator,
    images: State<ImageSession>,
    suggestionsOwner: SignInId?,
): NavEntry<NavKey> {
    val entry = this
    val generation = navigator.restarts
    val scopedKey = notShown("$generation/${destination.name}/$depth/$contentKey")
    val identity = suggestionsOwner?.let { notShown("$scopedKey/${it.value}") } ?: scopedKey
    return NavEntry(key, identity, metadata) {
        if (navigator.restarts != generation) return@NavEntry
        val stack = navigator.stackOf(destination)
        val inStack = destination in navigator.visible && stack.getOrNull(depth) == key
        val onTop = inStack && navigator.visible.last() == destination && stack.lastIndex == depth
        var displayed by remember { mutableStateOf(images.value) }
        if (onTop) displayed = images.value
        val waitForImages = displayed.awaiting && (suggestionsOwner != null || !key.hasPublicImages())
        CompositionLocalProvider(
            LocalOnTop provides onTop,
            routeImages(displayed.loader),
            LocalAwaitingImageSession provides waitForImages,
            LocalSuggestionsOwner provides suggestionsOwner,
        ) {
            NoInputWhileLeaving(inStack) { entry.Content() }
        }
    }
}
