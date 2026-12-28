package io.github.kauri_off.kiroku.core.repository

import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.fixtures.FixtureAnime
import io.github.kauri_off.kiroku.core.list.sent
import io.github.kauri_off.kiroku.core.model.EntryStatus
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.ListField
import io.github.kauri_off.kiroku.core.model.ListStatus
import io.github.kauri_off.kiroku.core.model.ListValues
import io.github.kauri_off.kiroku.core.model.PartialDate
import io.github.kauri_off.kiroku.core.model.SignInId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class ListWriteTest {
    private val anime = FixtureAnime.oneShortOfTotal.copy(malEpisodes = 12)
    private val today = LocalDate.of(2026, 1, 14)
    private val day = PartialDate.Day(today)
    private val earlier = PartialDate.Day(LocalDate.of(2025, 12, 1))

    private fun entry(values: ListValues) = ListEntry(anime, values, Instant.EPOCH)

    private fun watching(watched: Int) = ListValues(ListStatus.Watching, watched, 8, earlier, null)

    // The owner's rule: a status code the app does not know is never sent to MAL, which keeps it.
    @Test
    fun `values are sent as they are, except a status the app does not know, which is left out`() {
        for (status in ListStatus.entries) {
            assertEquals(ListField.entries.toSet(), ListValues(status, 9, 8, earlier, day).sent.fields)
        }
        val unknown = ListValues(EntryStatus.Unrecognized("rewatching"), 9, 8, earlier, day).sent
        assertEquals(ListField.entries.toSet() - ListField.Status, unknown.fields)
        assertNull(unknown.status)
    }

    @Test
    fun `a save of some values sets those alone, over the entry as it is when sent`() {
        val website = watching(9).copy(score = 3, finishDate = day)
        val values = watching(10).copy(startDate = null)
        val save = ListWrite.Save(anime, values, setOf(ListField.WatchedEpisodes, ListField.StartDate))
        assertEquals(website.copy(watchedEpisodes = 10, startDate = null), save.applyTo(entry(website), today))
        assertEquals(values, save.applyTo(null, today))
        assertEquals(values, ListWrite.Save(anime, values).applyTo(entry(website), today))
    }

    @Test
    fun `only an explicit save can replace existing list values`() {
        val original = watching(9).copy(finishDate = day)
        val planned = ListValues(ListStatus.Planned, 0, null, null, null)
        val add = ListWrite.Save(anime, planned, madeIn = list, addOnly = true)
        assertEquals(planned, add.applyTo(null, today))
        assertEquals(original, add.applyTo(entry(original), today))
        assertEquals(planned, add.copy(addOnly = false).applyTo(entry(original), today))
    }

    @Test
    fun `a save of no values at all is refused`() {
        assertTrue(runCatching { ListWrite.Save(anime, watching(9), emptySet()) }.isFailure)
    }

    @Test
    fun `mark watched applies to the entry as it is when sent`() {
        val write = ListWrite.MarkWatched(anime, 10)
        assertEquals(watching(10), write.applyTo(entry(watching(9)), today))
    }

    @Test
    fun `mark watched never lowers the count or touches other values`() {
        val write = ListWrite.MarkWatched(anime, 10)
        val newer = watching(11).copy(score = 9)
        assertEquals(newer, write.applyTo(entry(newer), today))
        assertEquals(watching(10), write.applyTo(entry(watching(10)), today))
    }

    @Test
    fun `mark watched does nothing for an entry that is gone`() {
        assertNull(ListWrite.MarkWatched(anime, 10).applyTo(null, today))
        assertNull(ListWrite.MarkNextWatched(anime).applyTo(null, today))
    }

    @Test
    fun `mark watched follows W7 and goes past MAL's total`() {
        val completed = ListValues(ListStatus.Completed, 12, 8, earlier, day)
        assertEquals(completed, ListWrite.MarkWatched(anime, 12).applyTo(entry(watching(11)), today))
        assertEquals(completed.copy(watchedEpisodes = 13), ListWrite.MarkWatched(anime, 13).applyTo(entry(watching(12)), today))
    }

    @Test
    fun `N9 mark watched never jumps over an unwatched episode`() {
        assertEquals(watching(8), ListWrite.MarkWatched(anime, 10).applyTo(entry(watching(8)), today))
        assertEquals(watching(11), ListWrite.MarkWatched(anime, 13).applyTo(entry(watching(11)), today))
    }

    @Test
    fun `two increments sent before either is applied both count`() {
        val write = ListWrite.MarkNextWatched(anime)
        val first = checkNotNull(write.applyTo(entry(watching(9)), today))
        assertEquals(watching(11), write.applyTo(entry(first), today))
    }

    @Test
    fun `an increment has no ceiling`() {
        val completed = ListValues(ListStatus.Completed, 12, 8, earlier, earlier)
        var values = completed
        repeat(20) { values = checkNotNull(ListWrite.MarkNextWatched(anime).applyTo(entry(values), today)) }
        assertEquals(completed.copy(watchedEpisodes = 32), values)
    }

    @Test
    fun `an increment on a planned title starts it`() {
        val planned = ListValues(ListStatus.Planned, 0, null, null, null)
        assertEquals(
            ListValues(ListStatus.Watching, 1, null, day, null),
            ListWrite.MarkNextWatched(anime).applyTo(entry(planned), today),
        )
    }

    @Test
    fun `save and remove ignore the current values`() {
        assertEquals(watching(3), ListWrite.Save(anime, watching(3)).applyTo(entry(watching(9)), today))
        assertNull(ListWrite.Remove(anime).applyTo(entry(watching(9)), today))
    }

    @Test
    fun `a typed count keeps every other value as it is when sent, and follows W7 and W9`() {
        val newer = watching(9).copy(score = 6)
        assertEquals(newer.copy(watchedEpisodes = 10), ListWrite.SetWatched(anime, 10).applyTo(entry(newer), today))
        val completed = ListValues(ListStatus.Completed, 30, 8, earlier, day)
        assertEquals(completed, ListWrite.SetWatched(anime, 30).applyTo(entry(watching(9)), today))
        assertNull(ListWrite.SetWatched(anime, 10).applyTo(null, today))
    }

    @Test
    fun `steps sent before either is applied both count, and a step down stops at zero`() {
        val up = ListWrite.StepWatched(anime, 1)
        val first = checkNotNull(up.applyTo(entry(watching(9)), today))
        assertEquals(watching(11), up.applyTo(entry(first), today))
        val down = ListWrite.StepWatched(anime, -1)
        assertEquals(watching(8), down.applyTo(entry(watching(9)), today))
        assertEquals(watching(0), down.applyTo(entry(watching(0)), today))
    }

    @Test
    fun `W9 a row increment and a step cross five digits and stop at the largest count`() {
        for (write in listOf(ListWrite.MarkNextWatched(anime), ListWrite.StepWatched(anime, 1))) {
            val completed = watching(100_000).copy(status = ListStatus.Completed, finishDate = day)
            assertEquals(completed, write.applyTo(entry(watching(99_999)), today))
            assertEquals(completed.copy(watchedEpisodes = Int.MAX_VALUE), write.applyTo(entry(watching(Int.MAX_VALUE - 1)), today))
            assertEquals(watching(Int.MAX_VALUE), write.applyTo(entry(watching(Int.MAX_VALUE)), today))
        }
    }

    @Test
    fun `W9 a step rebased near the limit uses only the remaining range`() {
        val completed = watching(Int.MAX_VALUE).copy(status = ListStatus.Completed, finishDate = day)
        assertEquals(completed, ListWrite.StepWatched(anime, 3).applyTo(entry(watching(Int.MAX_VALUE - 1)), today))
        assertEquals(watching(0), ListWrite.StepWatched(anime, Int.MIN_VALUE).applyTo(entry(watching(1)), today))
    }

    @Test
    fun `W3 undoing a decrease after later increases cannot overflow`() {
        val change = ListChange(entry(watching(9)), entry(watching(7)), stepped = true, list)
        assertEquals(watching(Int.MAX_VALUE), undo(change, watching(Int.MAX_VALUE - 1)))
        assertEquals(watching(Int.MAX_VALUE), undo(change, watching(Int.MAX_VALUE)))
    }

    private fun undo(
        change: ListChange,
        now: ListValues?,
    ) = change.undo!!.applyTo(now?.let(::entry), today)

    private val list = SignInId("a")

    private val completing =
        ListChange(entry(watching(11)), entry(ListValues(ListStatus.Completed, 12, 8, earlier, day)), stepped = true, list)

    @Test
    fun `W3 Undo of a step takes back that step only, after later steps`() {
        val change = ListChange(entry(watching(12)), entry(watching(13)), stepped = true, list)
        assertEquals(watching(14), undo(change, watching(15)))
        assertEquals(watching(12), undo(change, watching(13)))
        assertEquals(watching(0), undo(ListChange(entry(watching(0)), entry(watching(3)), stepped = true, list), watching(1)))
    }

    @Test
    fun `W3 Undo of a completing step keeps a score set afterwards and puts back the status and the date it filled`() {
        assertTrue(completing.completed)
        val scored = ListValues(ListStatus.Completed, 12, 9, earlier, day)
        assertEquals(watching(11).copy(score = 9), undo(completing, scored))
        assertEquals(watching(12), undo(completing, scored.copy(watchedEpisodes = 13, score = 8)))
    }

    @Test
    fun `W3 a value changed since the undone edit is kept`() {
        val onHold = ListValues(ListStatus.OnHold, 12, 8, earlier, earlier)
        assertEquals(onHold.copy(watchedEpisodes = 11), undo(completing, onHold))
    }

    @Test
    fun `W3 a typed count goes back only while it is still the count`() {
        val typed = ListChange(entry(watching(9)), entry(watching(20)), stepped = false, list)
        assertEquals(watching(9).copy(score = 6), undo(typed, watching(20).copy(score = 6)))
        assertEquals(watching(21), undo(typed, watching(21)))
    }

    @Test
    fun `W3 Undo removes an entry the change added and brings back one it removed`() {
        val added = ListChange(null, entry(watching(0)), stepped = false, list)
        assertNull(undo(added, watching(2)))
        val removed = ListChange(entry(watching(4)), null, stepped = false, list)
        assertEquals(watching(4), undo(removed, null))
        assertEquals(watching(1), undo(removed, watching(1)))
        assertNull(undo(completing, null))
    }

    // MAL's to set: every write takes it from the entry as it is when applied.
    @Test
    fun `every write keeps the entry's rewatch count as it is when applied`() {
        val rewatched = entry(watching(9).copy(timesRewatched = 3))
        val writes =
            listOf(
                ListWrite.Save(anime, watching(4)),
                ListWrite.Save(anime, watching(4), setOf(ListField.Score)),
                ListWrite.MarkWatched(anime, 10),
                ListWrite.MarkNextWatched(anime),
                ListWrite.SetWatched(anime, 12),
                ListWrite.StepWatched(anime, -1),
                ListChange(entry(watching(8)), entry(watching(9)), stepped = true, list).undo!!,
                ListChange(entry(watching(8).copy(score = 5)), entry(watching(9)), stepped = false, list).undo!!,
                WriteFailure(DataError.ServerError, ListWrite.Save(anime, watching(4)), list).retry,
            )
        for (write in writes) assertEquals("$write", 3, write.applyTo(rewatched, today)?.timesRewatched)
    }

    // W2: MAL's count changes with no edit, as at the first download that brings it.
    @Test
    fun `a removal's Retry survives a change of the rewatch count alone, and not a change of a value a write sets`() {
        val confirmed = watching(9)
        val failure = WriteFailure(DataError.ServerError, ListWrite.Remove(anime), list, Untouched(setOf(confirmed)))
        assertEquals(ListWrite.Remove(anime), failure.left(confirmed.copy(timesRewatched = 3)))
        assertTrue(!failure.settledBy(confirmed.copy(timesRewatched = 3)))
        assertNull(failure.left(confirmed.copy(score = 2, timesRewatched = 3)))
    }

    @Test
    fun `only plus one, the stepper and mark watched are steps`() {
        assertEquals(
            listOf(true, true, true, false, false, false),
            listOf(
                ListWrite.MarkNextWatched(anime),
                ListWrite.MarkWatched(anime, 3),
                ListWrite.StepWatched(anime, -1),
                ListWrite.SetWatched(anime, 3),
                ListWrite.Save(anime, watching(3)),
                ListWrite.Remove(anime),
            ).map { it.steps },
        )
    }
}
