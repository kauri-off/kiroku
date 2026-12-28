package io.github.kauri_off.kiroku.title

import io.github.kauri_off.kiroku.core.airing.Airing
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.AnimeDetails
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.chainWalk
import io.github.kauri_off.kiroku.core.model.owner
import io.github.kauri_off.kiroku.core.repository.AiringRepository
import io.github.kauri_off.kiroku.core.repository.AnimeRepository
import io.github.kauri_off.kiroku.core.repository.ListSource
import io.github.kauri_off.kiroku.core.repository.OwnedEntries
import io.github.kauri_off.kiroku.core.repository.detailsStale
import io.github.kauri_off.kiroku.readAgainOnRetry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import java.time.Clock

internal data class TitleRead(
    val anime: Anime? = null,
    val opening: TitleSummary? = null,
)

internal class TitleEvidence(
    private val opened: TitleSummary?,
) {
    private val pending = MutableStateFlow(opened != null)
    private var heading = opened
    private var row = opened?.anime
    private var previous: Observation? = null

    private class Observation(
        val owner: SignInId?,
        stored: Anime?,
        val listed: Anime?,
    ) {
        val known = stored ?: listed
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun confirmation(
        repository: AnimeRepository,
        id: AnimeId,
        clock: Clock,
        retries: StateFlow<Int>,
    ): Flow<Anime?> =
        pending.flatMapLatest { needed ->
            if (!needed) return@flatMapLatest flowOf(null)
            repository
                .observeRefreshedAt(id)
                .mapLatest { at ->
                    if (at == null) return@mapLatest null
                    repository.observeAnime(id).first()?.takeUnless { detailsStale(it, at, clock.instant()) }
                }.readAgainOnRetry(retries) { null }
                .onStart { emit(null) }
        }

    fun read(
        stored: Anime?,
        fresh: Anime?,
        list: TitleEntries = TitleEntries(),
    ): TitleRead {
        if (opened == null) return TitleRead(stored)
        val entry = list.entries[opened.anime.id]
        val current = Observation(list.owner, stored, entry?.anime)
        val initial = opened.entry?.anime?.takeIf { previous == null && list.owner != null && list.owner == opened.session?.owner }
        val prior = previous?.takeIf { it.owner == current.owner }
        if (prior == null) {
            row =
                when {
                    initial != null -> opened.anime
                    pending.value && opened.row != opened.entry?.anime -> opened.row
                    else -> current.listed ?: stored
                }
        }
        val before = prior?.let { it.known ?: row } ?: initial
        if (stored != null && stored == fresh) {
            heading = null
            row = stored
            pending.value = false
        } else if (before != null) {
            if (current.known != null && current.known.heading(opened) != before.heading(opened)) heading = null
            if (current.owner != null) {
                row = row?.updatedBy(prior?.listed ?: before, current.listed, stored.takeIf { initial != null })
            }
            row = row?.updatedBy(before, stored, current.listed.takeIf { initial != null })
        }
        previous = current
        val anime = current.known.withRowData(row)?.withRowTitles(opened.row)
        if (heading == null && anime == stored) pending.value = false
        return TitleRead(anime, heading)
    }

    private fun Anime.heading(summary: TitleSummary) = titles.preferred(summary.language) to titles.shownLanguage(summary.language)
}

internal fun AnimeRepository.observeTitle(
    id: AnimeId,
    opened: TitleSummary?,
    clock: Clock,
    retries: StateFlow<Int>,
): Flow<TitleRead> {
    if (opened == null) return observeAnime(id).map { TitleRead(it) }
    val evidence = TitleEvidence(opened)
    return combine(observeAnime(id), evidence.confirmation(this, id, clock, retries)) { stored, fresh ->
        evidence.read(stored, fresh)
    }.distinctUntilChanged()
}

internal data class TitleEntries(
    val entries: Map<AnimeId, ListEntry> = emptyMap(),
    val owner: SignInId? = null,
    val failure: DataError? = null,
    val awaitingOwner: Boolean = false,
) {
    constructor(owned: OwnedEntries) : this(owned.entries.associateBy { it.anime.id }, owned.owner)

    fun forSession(session: Session?): TitleEntries =
        if (failure != null || owner == session?.owner) this else TitleEntries(awaitingOwner = true)
}

internal fun ListSource.entriesOf(
    ids: Set<AnimeId>,
    owner: SignInId?,
): Flow<TitleEntries> =
    if (ids.isEmpty()) {
        flowOf(TitleEntries())
    } else {
        observeOwnedEntriesOf(ids)
            .map { owned -> if (owner == null || owner == owned.owner) TitleEntries(owned) else TitleEntries() }
            .distinctUntilChanged()
    }

// The airing of [ids] alone, with [page]'s own result when given (A12); it ends when the list or the airing cannot be read.
fun AiringRepository.airingOf(
    ids: Set<AnimeId>,
    page: Anime? = null,
): Flow<Map<AnimeId, Airing>> =
    (
        if (page ==
            null
        ) {
            observeAiring()
        } else {
            observePageAiring(page)
        }
    ).map { airing -> airing.filterKeys(ids::contains) }.distinctUntilChanged()

// The titles a page about [id] shows: the title, its related titles and the titles of its chain of sequels.
fun shownTitles(
    id: AnimeId,
    details: AnimeDetails?,
    chainPages: Map<AnimeId, AnimeDetails> = emptyMap(),
): Set<AnimeId> = setOf(id) + details?.related.orEmpty().map { it.anime.id } + chainWalk(id, chainPages.related())

// The stored pages of the titles of the chain of sequels around [id], [id] included: read together, and read again
// whenever the chain the pages tell of differs from the titles read.
@OptIn(ExperimentalCoroutinesApi::class)
fun AnimeRepository.chainPagesOf(id: AnimeId): Flow<Map<AnimeId, AnimeDetails>> =
    channelFlow {
        val titles = MutableStateFlow(setOf(id))
        titles.flatMapLatest(::observeDetailsOf).collect { pages ->
            val chain = chainWalk(id, pages.related()).toSet()
            if (chain == titles.value) send(pages) else titles.value = chain
        }
    }

private fun Map<AnimeId, AnimeDetails>.related() = mapValues { it.value.related }

// Each value with what [read] gave for that value's own key; [read] starts again only when the key changes.
@OptIn(ExperimentalCoroutinesApi::class)
fun <T, K, R> Flow<T>.withRead(
    key: (T) -> K,
    read: (K) -> Flow<R>,
): Flow<Pair<T, R>> =
    channelFlow {
        val values = this@withRead.shareIn(this, SharingStarted.Eagerly, replay = 1)
        values
            .map(key)
            .distinctUntilChanged()
            .flatMapLatest { k -> combine(values.filter { key(it) == k }, read(k), ::Pair) }
            .collect { send(it) }
    }
