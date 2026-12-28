package io.github.kauri_off.kiroku.title

import io.github.kauri_off.kiroku.core.airing.AiredCount
import io.github.kauri_off.kiroku.core.airing.Airing
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.AnimeDetails
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.TitleLanguage

// What a row or a page shows of one title, handed to the screen it opens, which starts from it and falls back to it.
class TitleSummary(
    val row: Anime,
    // Null when the opener's list holds no entry for the title.
    val entry: ListEntry?,
    val airing: Airing?,
    val session: Session?,
    val language: TitleLanguage,
    // Only when the opener is the title's own page.
    val page: PageSummary? = null,
    // The title's page was read before, so a value its title lacks is one MAL gives none of.
    val pageRead: Boolean = page != null,
    val title: String = row.titles.preferred(language),
    val anime: Anime = (entry?.anime.withRowData(row) ?: row).withListTotal(entry, airing),
    val headingLanguage: TitleLanguage = row.titles.shownLanguage(language),
)

// What a title page shows below its header: the details, and the list entries and airing of the related titles.
class PageSummary(
    val details: AnimeDetails,
    val related: Map<AnimeId, ListEntry>,
    val relatedAiring: Map<AnimeId, Airing>,
)

internal fun Anime?.withRowData(row: Anime?): Anime? {
    if (this == null) return row
    if (row == null || row.id != id || this == row) return this
    return copy(
        titles = titles.copy(english = titles.english ?: row.titles.english, japanese = titles.japanese ?: row.titles.japanese),
        posterUrl = row.posterUrl ?: posterUrl,
        largePosterUrl =
            when {
                row.posterUrl == posterUrl -> row.largePosterUrl ?: largePosterUrl
                row.posterUrl != null -> row.largePosterUrl
                else -> largePosterUrl
            },
        mediaType = row.mediaType ?: mediaType,
        malEpisodes = row.malEpisodes ?: malEpisodes,
        startDate = row.startDate ?: startDate,
        broadcast = broadcast ?: row.broadcast,
        meanScore = row.meanScore ?: meanScore,
        rank = rank ?: row.rank,
        genres = genres ?: row.genres,
        averageEpisodeDuration = averageEpisodeDuration ?: row.averageEpisodeDuration,
        safeForSearch = safeForSearch ?: row.safeForSearch,
    )
}

internal fun Anime.withListTotal(
    entry: ListEntry?,
    airing: Airing?,
): Anime {
    val total = malEpisodes ?: return this
    val known = entry?.anime?.malEpisodes ?: return this
    if (known <= total) return this
    return if (entry.values.watchedEpisodes > total || airing?.exceeds(total) == true) copy(malEpisodes = known) else this
}

internal fun Airing.exceeds(total: Int?): Boolean =
    total != null && (((aired as? AiredCount.Known)?.value ?: 0) > total || (nextEpisode?.number ?: 0) > total)

internal fun Anime.updatedBy(
    previous: Anime,
    current: Anime?,
    otherInitialRead: Anime?,
): Anime {
    if (current == null || previous == current) return this

    fun <T> changed(field: (Anime) -> T): Boolean =
        field(current) != field(previous) &&
            (otherInitialRead == null || field(this) == field(previous) || field(otherInitialRead) == field(current))

    val posterChanged = current.posterUrl != null && changed(Anime::posterUrl)
    return copy(
        posterUrl = if (posterChanged) current.posterUrl else posterUrl,
        largePosterUrl =
            when {
                posterChanged -> current.largePosterUrl
                current.posterUrl == posterUrl && changed(Anime::largePosterUrl) -> current.largePosterUrl
                else -> largePosterUrl
            },
        mediaType = current.mediaType?.takeIf { changed(Anime::mediaType) } ?: mediaType,
        malEpisodes = current.malEpisodes?.takeIf { changed(Anime::malEpisodes) } ?: malEpisodes,
        startDate = current.startDate?.takeIf { changed(Anime::startDate) } ?: startDate,
        meanScore = current.meanScore?.takeIf { changed(Anime::meanScore) } ?: meanScore,
    )
}

internal fun Anime?.withRowTitles(row: Anime?): Anime? {
    if (this == null) return row
    if (row == null || row.id != id) return this
    val english = titles.english ?: row.titles.english
    val japanese = titles.japanese ?: row.titles.japanese
    if (english == titles.english && japanese == titles.japanese) return this
    return copy(titles = titles.copy(english = english, japanese = japanese))
}

// The list entries and airing the summary knows, for a screen's first frame.
internal fun TitleSummary.knownEntries(): Map<AnimeId, ListEntry> =
    page?.related.orEmpty() + listOfNotNull(entry).associateBy { it.anime.id }

internal fun TitleSummary.knownAiring(): Map<AnimeId, Airing> =
    page?.relatedAiring.orEmpty() + listOfNotNull(airing?.let { anime.id to it })

// A page's summary, with what the page knows of the titles related to it.
fun pageSummary(
    details: AnimeDetails,
    entries: Map<AnimeId, ListEntry>,
    airing: Map<AnimeId, Airing>,
): PageSummary {
    val ids = details.related.map { it.anime.id }.toSet()
    return PageSummary(details, entries.filterKeys(ids::contains), airing.filterKeys(ids::contains))
}
