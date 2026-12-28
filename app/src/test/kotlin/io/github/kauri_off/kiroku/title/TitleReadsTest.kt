package io.github.kauri_off.kiroku.title

import io.github.kauri_off.kiroku.core.fixtures.FixtureAnime
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TitleReadsTest {
    // A value whose key is new waits for its own key's read, though the previous read is still running.
    @Test
    fun `withRead pairs each value only with what was read for its own key`() =
        runTest {
            val values = MutableStateFlow(Keyed(1, "a"))
            val pairs = mutableListOf<Pair<Keyed, Int>>()
            val collecting =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    values
                        .withRead({ it.key }) { key ->
                            flow {
                                delay(READ_MILLIS)
                                emit(key)
                            }
                        }.collect { pairs += it }
                }
            advanceUntilIdle()
            values.value = Keyed(2, "b")
            advanceUntilIdle()
            values.value = Keyed(2, "c")
            advanceUntilIdle()
            collecting.cancel()
            assertEquals(listOf(Keyed(1, "a") to 1, Keyed(2, "b") to 2, Keyed(2, "c") to 2), pairs)
        }

    private val session = Fixtures.reference.session
    private val cached = FixtureAnime.exactToWatch.copy(malEpisodes = 12, safeForSearch = null)
    private val entry = checkNotNull(Fixtures.reference.entryFor(cached.id)).copy(anime = cached)
    private val row =
        cached.copy(
            titles = cached.titles.copy(english = null),
            meanScore = 9.0,
            posterUrl = "tapped",
            largePosterUrl = "tapped-large",
            safeForSearch = true,
        )
    private val opened = TitleSummary(row, entry, null, session, TitleLanguage.English)

    private fun list(
        anime: Anime,
        owner: SignInId = session.signIn,
    ) = TitleEntries(mapOf(anime.id to entry.copy(anime = anime)), owner)

    @Test
    fun `an early change to the total alone keeps the tapped fields when the list arrives first`() = earlyTotal(listFirst = true)

    @Test
    fun `an early change to the total alone keeps the tapped fields when the store arrives first`() = earlyTotal(listFirst = false)

    private fun earlyTotal(listFirst: Boolean) {
        val evidence = TitleEvidence(opened)
        val synced = cached.copy(malEpisodes = 24)

        fun check(read: TitleRead) {
            assertEquals(opened.title, read.opening?.title)
            assertEquals(TitleLanguage.Romaji, read.opening?.headingLanguage)
            assertEquals(opened.anime.copy(malEpisodes = 24), read.anime)
        }
        check(if (listFirst) evidence.read(cached, null, list(synced)) else evidence.read(synced, null, list(cached)))
        check(evidence.read(synced, null, list(synced)))
    }

    @Test
    fun `a score that disagreed at opening waits for the initial reads to agree while the total updates`() {
        val synced = cached.copy(malEpisodes = 24, meanScore = 8.0)
        for ((store, listed) in listOf(cached to synced, synced to cached)) {
            val evidence = TitleEvidence(opened)
            val split = evidence.read(store, null, list(listed))
            assertEquals(24, split.anime?.malEpisodes)
            assertEquals(row.meanScore, split.anime?.meanScore)
            val agreed = evidence.read(synced, null, list(synced))
            assertEquals(synced.meanScore, agreed.anime?.meanScore)
            assertEquals(opened.title, agreed.opening?.title)
        }
        val immediate = TitleEvidence(opened).read(synced, null, list(synced))
        assertEquals(synced.meanScore, immediate.anime?.meanScore)
    }

    @Test
    fun `a cached alternate and unchanged list values cannot replace the tapped row on a search safety change`() {
        val evidence = TitleEvidence(opened)
        for (safe in listOf(null, true, null)) {
            val unchanged = cached.copy(safeForSearch = safe)
            val read = evidence.read(unchanged, null, list(unchanged))
            assertEquals(opened.title, read.opening?.title)
            assertEquals(TitleLanguage.Romaji, read.opening?.headingLanguage)
            assertEquals(opened.anime, read.anime)
        }
    }

    @Test
    fun `confirmation retires the opening overlay even across an owner gap`() {
        val evidence = TitleEvidence(opened)
        val replacement = cached.copy(malEpisodes = 24, posterUrl = "replacement", largePosterUrl = null)
        assertEquals(cached, evidence.read(cached, cached, list(cached)).anime)
        evidence.read(null, null)
        val read = evidence.read(replacement, null, list(replacement, SignInId("replacement")))
        assertEquals(replacement, read.anime)
    }

    @Test
    fun `a stale opening cannot lend one list's poster to a different owner`() {
        val partial = row.copy(posterUrl = null, largePosterUrl = null)
        val evidence = TitleEvidence(TitleSummary(partial, entry, null, session, TitleLanguage.English))
        assertEquals(cached.posterUrl, evidence.read(cached, null, list(cached)).anime?.posterUrl)
        val replacement = cached.copy(posterUrl = "replacement", largePosterUrl = null)
        val read = evidence.read(replacement, null, list(replacement, SignInId("replacement")))
        assertEquals(replacement.posterUrl, read.anime?.posterUrl)
        assertEquals(partial.meanScore, read.anime?.meanScore)
    }

    @Test
    fun `a personal list row is no fallback for its replacement even before confirmation`() {
        val summary = TitleSummary(cached, entry, null, session, TitleLanguage.English)
        val evidence = TitleEvidence(summary)
        evidence.read(cached, null, list(cached))
        val replacement = cached.copy(malEpisodes = 24, posterUrl = "replacement", largePosterUrl = null)
        val read = evidence.read(replacement, null, list(replacement, SignInId("replacement")))
        assertEquals(replacement, read.anime)
    }

    @Test
    fun `an opening total below progress yields to a known list total until a fresh page confirms it`() {
        val listed = cached.copy(malEpisodes = 24)
        val progress = entry.copy(anime = listed, values = entry.values.copy(watchedEpisodes = 13))
        val summary = TitleSummary(row, progress, null, session, TitleLanguage.English)
        val evidence = TitleEvidence(summary)
        val entries = TitleEntries(mapOf(row.id to progress), session.signIn)
        assertEquals(24, summary.anime.malEpisodes)
        assertEquals(24, evidence.read(listed, null, entries).anime?.malEpisodes)
        assertEquals(12, evidence.read(cached, cached, entries).anime?.malEpisodes)
    }

    @Test
    fun `a different owner's first entry cannot confirm changes against the opener's list`() {
        val replacement = cached.copy(titles = cached.titles.copy(english = "Replacement"), malEpisodes = 24)
        val read = TitleEvidence(opened).read(replacement, null, list(replacement, SignInId("replacement")))
        assertEquals(opened.title, read.opening?.title)
        assertEquals(12, read.anime?.malEpisodes)
    }

    @Test
    fun `a new entry repeating a cached alternate only confirms fields that changed`() {
        val unlisted = TitleSummary(row, null, null, session, TitleLanguage.English)
        val evidence = TitleEvidence(unlisted)
        evidence.read(cached, null, TitleEntries(owner = session.signIn))
        val synced = cached.copy(malEpisodes = 24)
        val read = evidence.read(synced, null, list(synced))
        assertEquals(unlisted.title, read.opening?.title)
        assertEquals(row.meanScore, read.anime?.meanScore)
        assertEquals(row.posterUrl, read.anime?.posterUrl)
        assertEquals(24, read.anime?.malEpisodes)
    }

    @Test
    fun `observed absence belongs to the owner who saw it`() {
        val unlisted = TitleSummary(row, null, null, session, TitleLanguage.English)
        val evidence = TitleEvidence(unlisted)
        evidence.read(null, null, TitleEntries(owner = session.signIn))
        val replacement = cached.copy(malEpisodes = 24)
        val read = evidence.read(replacement, null, list(replacement, SignInId("replacement")))
        assertEquals(unlisted.title, read.opening?.title)
        assertEquals(12, read.anime?.malEpisodes)
    }

    @Test
    fun `an unlisted opener alone does not establish that the store and list were empty`() {
        val unlisted = TitleSummary(row, null, null, session, TitleLanguage.English)
        val stale = cached.copy(malEpisodes = 24)
        val read = TitleEvidence(unlisted).read(stale, null, list(stale))
        assertEquals(unlisted.title, read.opening?.title)
        assertEquals(12, read.anime?.malEpisodes)
    }

    private data class Keyed(
        val key: Int,
        val text: String,
    )

    private companion object {
        const val READ_MILLIS = 10L
    }
}
