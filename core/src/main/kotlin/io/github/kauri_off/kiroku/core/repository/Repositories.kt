package io.github.kauri_off.kiroku.core.repository

import io.github.kauri_off.kiroku.core.airing.Airing
import io.github.kauri_off.kiroku.core.airing.AiringSchedule
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.list.TabSort
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.AnimeDetails
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.AnimeSeason
import io.github.kauri_off.kiroku.core.model.DisplayPreferences
import io.github.kauri_off.kiroku.core.model.EntryStatus
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.ListField
import io.github.kauri_off.kiroku.core.model.ListStatus
import io.github.kauri_off.kiroku.core.model.ListValues
import io.github.kauri_off.kiroku.core.model.MangaReadingStatus
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.StartupTab
import io.github.kauri_off.kiroku.core.model.ThemeMode
import io.github.kauri_off.kiroku.core.model.TitleLanguage
import io.github.kauri_off.kiroku.core.model.UserProfile
import io.github.kauri_off.kiroku.core.model.over
import io.github.kauri_off.kiroku.core.model.sameAsWritten
import io.github.kauri_off.kiroku.core.notify.Coming
import io.github.kauri_off.kiroku.core.notify.NotificationSettings
import io.github.kauri_off.kiroku.core.notify.SentNotification
import io.github.kauri_off.kiroku.core.user.UserListRead
import io.github.kauri_off.kiroku.core.user.UserListState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformWhile
import java.time.Instant
import java.time.LocalDate

interface SessionRepository {
    // Emits nothing until the token store was read.
    fun observeSession(): Flow<Session>

    suspend fun signOut()
}

sealed interface ListWrite {
    val anime: Anime
    val madeIn: SignInId? get() = null
    val addOnly: Boolean get() = false

    // Sets [only] these values over the entry as it is when sent, or all of them.
    data class Save(
        override val anime: Anime,
        val values: ListValues,
        val only: Set<ListField>? = null,
        override val madeIn: SignInId? = null,
        override val addOnly: Boolean = false,
    ) : ListWrite {
        init {
            require(only == null || only.isNotEmpty())
        }

        fun over(current: ListValues?): ListValues =
            when {
                current == null -> values
                addOnly -> current
                else -> values.over(current, only ?: ListField.entries.toSet())
            }
    }

    data class Remove(
        override val anime: Anime,
        override val madeIn: SignInId? = null,
    ) : ListWrite

    data class MarkWatched(
        override val anime: Anime,
        val episode: Int,
        // A notification's action marks in the list it was made in alone; a screen's, in the list it shows.
        override val madeIn: SignInId? = null,
    ) : ListWrite {
        init {
            require(episode > 0)
        }
    }

    data class MarkNextWatched(
        override val anime: Anime,
        override val madeIn: SignInId? = null,
    ) : ListWrite

    // A count the user typed, applied to the entry's other values as they are when sent (W7, W9).
    data class SetWatched(
        override val anime: Anime,
        val watched: Int,
        override val madeIn: SignInId? = null,
    ) : ListWrite {
        init {
            require(watched >= 0)
        }
    }

    // A stepper's plus or minus, applied to the count as it is when sent; never below zero.
    data class StepWatched(
        override val anime: Anime,
        val by: Int,
        override val madeIn: SignInId? = null,
    ) : ListWrite

    // W3: takes back [change] alone, from the entry's values as they are when sent.
    data class Undo(
        val change: ListChange,
    ) : ListWrite {
        override val anime: Anime get() = change.anime
    }

    // Applies again, as a new edit, what the failed write set that nothing has changed since (W2).
    data class Retry(
        val failure: WriteFailure,
    ) : ListWrite {
        override val anime: Anime get() = failure.write.anime
        override val addOnly: Boolean get() = failure.write.addOnly
    }

    // "+1", the stepper and "Mark watched" move the count by a step rather than set it (section 7.3).
    val steps: Boolean
        get() = this is MarkWatched || this is MarkNextWatched || this is StepWatched || (this is Retry && failure.write.steps)

    val actionPending: StateFlow<Boolean>?
        get() =
            when (this) {
                is Undo -> change.undoPending
                is Retry -> failure.actionPending
                else -> null
            }

    // An owner-bound write belongs to the list that initiated it.
    val bound: Boolean get() = this is Undo || this is Retry || madeIn != null

    val list: SignInId?
        get() =
            when (this) {
                is Undo -> change.list
                is Retry -> failure.list
                else -> madeIn
            }

    fun applyTo(
        current: ListEntry?,
        today: LocalDate,
    ): ListValues? =
        when (this) {
            is Save -> over(current?.values)
            is Remove -> null
            is MarkWatched ->
                current?.let {
                    if (it.values.watchedEpisodes == episode - 1) {
                        it.values.markWatched(episode, it.anime.malEpisodes, today)
                    } else {
                        it.values
                    }
                }
            is MarkNextWatched -> current?.stepWatched(1, today)
            is SetWatched -> current?.let { it.values.withWatched(watched, it.anime.malEpisodes, today) }
            is StepWatched -> current?.stepWatched(by, today)
            is Undo -> change.revert(current)
            is Retry -> failure.left(current?.values)?.applyTo(current, today) ?: current?.values
        }
}

private fun ListValues.steppedCount(by: Int): Int = (watchedEpisodes.toLong() + by).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

private fun ListEntry.stepWatched(
    by: Int,
    today: LocalDate,
): ListValues {
    val count = values.steppedCount(by)
    return if (count == values.watchedEpisodes) values else values.withWatched(count, anime.malEpisodes, today)
}

// What one write did to its entry in the list of one sign-in, read and applied as one step (W3).
data class ListChange(
    val before: ListEntry?,
    val after: ListEntry?,
    val stepped: Boolean,
    val list: SignInId,
) {
    init {
        require(before != null || after != null)
    }

    private val pending = MutableStateFlow(true)
    internal val undoPending = pending.asStateFlow()

    @ConsistentCopyVisibility
    data class Application internal constructor(
        val before: ListValues?,
        val after: ListValues?,
        internal val settled: Boolean = false,
    ) {
        val completed: Boolean get() = after?.status == ListStatus.Completed && before?.status != ListStatus.Completed
    }

    private val projection = MutableStateFlow(Application(before?.values, after?.values))

    val applications: Flow<Application> =
        projection.transformWhile {
            emit(it)
            !it.settled
        }

    internal var application: Application
        get() = projection.value
        set(value) {
            projection.value = value
        }

    internal fun settle() {
        projection.value = projection.value.copy(settled = true)
    }

    internal fun discard() {
        pending.value = false
        settle()
    }

    @Volatile
    internal var confirmedCappedWatched: Int? = null

    @Volatile
    internal var completionProgressReplaced = false

    fun matchesAfter(values: ListValues?): Boolean {
        if (!pending.value) return false
        val applied = projection.value.after
        val capped = confirmedCappedWatched
        val matchesCap = !completionProgressReplaced && capped != null && values.sameAsWritten(applied?.copy(watchedEpisodes = capped))
        return values.sameAsWritten(applied) || matchesCap
    }

    val anime: Anime get() = (after ?: before)!!.anime

    // None for a change off a status the app does not know: that status is never sent, so it cannot be put back.
    val undo: ListWrite?
        get() {
            val (from, to) = projection.value
            return if (from?.status is EntryStatus.Unrecognized && to?.status != from.status) null else ListWrite.Undo(this)
        }

    // W7 moved the title to Completed.
    val completed: Boolean get() = projection.value.completed

    // A stepped count steps back; any other value goes back only while it still holds what this change put there.
    internal fun revert(
        current: ListEntry?,
        progressUnsettled: Boolean = false,
        applied: Application = application,
        capped: Int? = confirmedCappedWatched,
    ): ListValues? {
        if (!pending.value) return current?.values
        val before = applied.before ?: return null
        val after = applied.after ?: return current?.values ?: before
        val now = current?.values ?: return null

        fun <T> back(field: (ListValues) -> T): T = if (field(now) == field(after)) field(before) else field(now)
        val watched =
            if (stepped) {
                now.steppedCount(before.watchedEpisodes - after.watchedEpisodes)
            } else if (completionProgressReplaced || progressUnsettled) {
                now.watchedEpisodes
            } else if (now.watchedEpisodes == capped && now.status == after.status) {
                before.watchedEpisodes
            } else {
                back { it.watchedEpisodes }
            }
        return ListValues(back { it.status }, watched, back { it.score }, back { it.startDate }, back { it.finishDate }, now.timesRewatched)
    }
}

// A write that failed in the list of one sign-in; no sign-in when it was refused signed out.
data class WriteFailure(
    val error: DataError,
    val write: ListWrite,
    val list: SignInId?,
    // Null for a write that was never applied; its Retry then sets all it carries.
    val untouched: Untouched? = null,
) {
    val retry: ListWrite.Retry get() = ListWrite.Retry(this)

    private val pending = if (write is ListWrite.Remove) MutableStateFlow(true) else null
    internal var saveRetry = if (write is ListWrite.Save && untouched != null) SaveRetry(write, untouched) else null
    private val removalPending = pending?.asStateFlow()
    internal val actionPending: StateFlow<Boolean>? get() = removalPending ?: saveRetry?.pending ?: write.actionPending
    internal val superseded: Boolean get() = pending?.value == false || saveRetry?.pending?.value == false

    @Volatile
    internal var observedRemoval: ListValues? = null

    internal val uncertainMembership: Boolean
        get() = write is ListWrite.Remove && untouched != null && null in untouched.values && untouched.values.size > 1

    internal fun observeRemoval(values: ListValues?): Boolean {
        if (values == null || left(values) == null || observedRemoval?.sameAsWritten(values) == false) return false
        observedRemoval = values
        return true
    }

    internal fun retireRemoval() {
        pending?.value = false
    }

    // W2: what a Retry over [current] still sets, each unit changed since the failure left out; null when none is left.
    fun left(current: ListValues?): ListWrite? {
        if (actionPending?.value == false) return null
        if (write.addOnly && current != null) return null
        if (write is ListWrite.Remove && untouched == null && observedRemoval?.sameAsWritten(current) == false) return null
        val untouched = untouched ?: return write
        return when (write) {
            is ListWrite.Save -> checkNotNull(saveRetry).left(current)
            is ListWrite.Remove -> write.takeIf { current == null || untouched.values.any { it.sameAsWritten(current) } }
            else -> write
        }
    }

    // A Retry over [current] would change nothing: what it sets is there, or what was there changed since.
    fun settledBy(current: ListValues?): Boolean =
        when (val left = left(current)) {
            null -> true
            is ListWrite.Save -> current != null && left.over(current) == current
            is ListWrite.Remove -> current == null && !uncertainMembership
            else -> false
        }
}

internal class SaveRetry(
    write: ListWrite.Save,
    untouched: Untouched,
) {
    private class Remaining(
        val write: ListWrite.Save,
        val possible: Set<ListValues?>,
    )

    @Volatile
    private var remaining = Remaining(write, untouched.values + write.values)
    private val active = MutableStateFlow(true)
    val pending = active.asStateFlow()

    fun observe(
        current: ListValues?,
        written: Set<ListField> = emptySet(),
    ): Boolean {
        val left = left(current, written)
        if (left == null) {
            active.value = false
            return false
        }
        remaining = Remaining(left, setOf(current))
        return true
    }

    fun left(
        current: ListValues?,
        written: Set<ListField> = emptySet(),
    ): ListWrite.Save? {
        val state = remaining
        val write = state.write
        if (!active.value || write.addOnly && current != null) return null
        val named = write.only ?: ListField.entries.toSet()
        val kept =
            ListField.units.flatMapTo(mutableSetOf()) { unit ->
                val set = unit.intersect(named)
                val judged = if (ListField.Status in unit) set + ListField.Status else set
                if (judged.any { it in written }) return@flatMapTo emptySet()
                if (set.isNotEmpty() && state.possible.any { it.agrees(current, judged) }) set else emptySet()
            }
        return when {
            kept.isEmpty() -> null
            kept == named -> write
            else -> write.copy(only = kept)
        }
    }
}

// Both are no entry, or both hold the same value in each of [fields].
private fun ListValues?.agrees(
    other: ListValues?,
    fields: Set<ListField>,
): Boolean = if (this == null || other == null) this == other else fields.all { it.of(this) == it.of(other) }

// What a title may hold that nobody changed since a write failed: MAL's confirmed values, and the request's if made.
data class Untouched(
    // Null is no entry.
    val values: Set<ListValues?>,
)

// The list as a screen sees it: read and synced, never written, so a write can only go through the shell.
data class OwnedEntries(
    val owner: SignInId?,
    val entries: List<ListEntry>,
)

interface ListSource {
    fun observeOwnedEntries(): Flow<OwnedEntries> = observeEntries().map { OwnedEntries(null, it) }

    fun observeOwnedEntriesOf(ids: Set<AnimeId>): Flow<OwnedEntries> =
        observeOwnedEntries().map { owned -> owned.copy(entries = owned.entries.filter { it.anime.id in ids }) }

    // Ends with a DataException when the list cannot be read; a new collection tries again.
    fun observeEntries(): Flow<List<ListEntry>>

    fun observeEntry(id: AnimeId): Flow<ListEntry?>

    // The entries of [ids] that exist, in one read of the store however many there are.
    fun observeEntriesOf(ids: Set<AnimeId>): Flow<Map<AnimeId, ListEntry>>

    // When the whole list was last downloaded; null when it never was, or when a sync is owed (W5).
    fun observeSyncedAt(): Flow<Instant?>

    suspend fun sync(expectedOwner: SignInId? = null): Outcome<Unit>
}

interface ListEditSource : ListSource {
    suspend fun entryForEdit(
        id: AnimeId,
        owner: SignInId,
    ): Outcome<ListEntry?>
}

interface ListRepository : ListEditSource {
    fun observeMembership(id: AnimeId): Flow<ListValues?>

    // One collector hears each failure; one made with none waits for the next, until its list ends or MAL holds its values.
    fun observeWriteFailures(): Flow<WriteFailure>

    // Applies the write locally, whole even when its caller is cancelled; null when it changed nothing or was refused.
    // A refusal is a write failure: `SessionExpired`, or `ListEnded` for a write bound to another list.
    suspend fun write(write: ListWrite): ListChange?

    suspend fun send(write: ListWrite): Outcome<Unit>
}

interface AnimeRepository {
    fun observeAnime(id: AnimeId): Flow<Anime?>

    fun observeDetails(id: AnimeId): Flow<AnimeDetails?>

    // The stored details of those of [ids] that have them, in one read of the store however many there are.
    fun observeDetailsOf(ids: Set<AnimeId>): Flow<Map<AnimeId, AnimeDetails>>

    // When the details were last fetched; null when they never were.
    fun observeRefreshedAt(id: AnimeId): Flow<Instant?>

    // The titles whose page is stored.
    fun observePagesRead(): Flow<Set<AnimeId>>

    suspend fun refresh(id: AnimeId): Outcome<Unit>
}

// Reading asks the source of episode times nothing: only a refresh does, and a change of the list (A11, a sync's end).
interface AiringRepository {
    // The result of each title of the list that can still air (A1), given again to every observer when one changes (A2).
    fun observeAiring(): Flow<Map<AnimeId, Airing>>

    // For the page of [page] alone, never for a notification: the same with [page]'s own result, also from what the page fetched (A12).
    fun observePageAiring(page: Anime): Flow<Map<AnimeId, Airing>>

    // The stored schedules whose numbering the source does not doubt, which are all a notification may read.
    fun observeSchedules(): Flow<Map<AnimeId, AiringSchedule>>

    // Every stored schedule, a doubted one too: for the debug menu, never for a notification.
    fun observeStoredSchedules(): Flow<Map<AnimeId, AiringSchedule>>

    // Asks for the tracked titles whose data is stale, as a screen does when it is shown.
    suspend fun refreshStale(): Outcome<Unit>

    // Asks for every tracked title, as a person's pull does.
    suspend fun refresh(): Outcome<Unit>

    // A page that is shown: asks for [page]'s title when what is held of it is stale; never for a finished one.
    suspend fun refreshStale(page: Anime): Outcome<Unit>

    // A pull on a page.
    suspend fun refresh(page: Anime): Outcome<Unit>

    // N3: asks for those of [titles] that are tracked and for no other, and returns once the store holds each answer.
    suspend fun refresh(titles: Set<AnimeId>): Outcome<Unit>
}

// Notifications as a screen sees them: the person's choices, what comes next and what was sent.
interface NotificationsRepository {
    fun observeSettings(): Flow<NotificationSettings>

    // Stores the change at once, whatever run is under way, and returns once the run that follows it has ended (N5, N8).
    suspend fun changeSettings(change: (NotificationSettings) -> NotificationSettings): Outcome<Unit>

    // Each title's next notification as the last run found it, the soonest first; null while no run has ended, so no reader waits.
    fun observeComing(): Flow<List<Coming>?>

    // What was posted, the latest first.
    fun observeSent(): Flow<List<SentNotification>>
}

enum class BrowseList { ThisSeason, TopAiring, TopRated, MostPopular, Suggestions }

data class Page<out T>(
    val items: List<T>,
    val nextOffset: Int?,
)

data class Ranked<out T>(
    val position: Int?,
    val item: T,
)

interface SearchRepository {
    suspend fun search(
        query: String,
        offset: Int,
        includeAdult: Boolean,
    ): Outcome<Page<Anime>>

    fun openBrowse(list: BrowseList): BrowseSession

    fun openSeason(period: AnimeSeason): BrowseSession

    fun openSuggestions(owner: SignInId): BrowseSession
}

fun interface BrowseSession {
    suspend fun load(
        offset: Int,
        includeAdult: Boolean,
    ): Outcome<Page<Ranked<Anime>>>
}

interface OwnProfile {
    fun observeOwnProfile(): Flow<UserProfile?>

    // When the profile shown was read; none while none is shown.
    fun observeOwnProfileFetchedAt(): Flow<Instant?>

    suspend fun refreshOwnProfile(expectedOwner: SignInId? = null): Outcome<Unit>
}

// Other users' lists as a screen sees them; whose list it is, is the name the person gave.
interface UserLists {
    // The last read that returned a whole list, a private list or an unknown user, if any. Never starts a read.
    fun lastListRead(name: String): UserListRead?

    // Read once however many observe it, a part at a time while one does; a failed read is tried again when one comes.
    fun observeList(name: String): Flow<UserListState>

    // Starts or joins a read and reports [lastListRead] as it was when that read began.
    suspend fun refreshList(
        name: String,
        onRead: (UserListRead?) -> Unit = {},
    ): Outcome<Unit>

    fun sameUser(
        a: String,
        b: String,
    ): Boolean
}

interface UserRepository :
    OwnProfile,
    UserLists

// The person's choices, kept across restarts. A choice that cannot be read counts as never made, and is reported.
data class AdultSearchChoice(
    val enabled: Boolean = false,
    val revision: Long = 0,
)

interface PreferencesRepository {
    fun observeDisplayPreferences(): Flow<DisplayPreferences>

    suspend fun setTheme(mode: ThemeMode): Outcome<Unit>

    suspend fun setStartupTab(tab: StartupTab): Outcome<Unit>

    fun observeTitleLanguage(): Flow<TitleLanguage>

    fun observeAdultInSearch(): Flow<Boolean> = observeAdultSearchChoice().map { it.enabled }.distinctUntilChanged()

    fun observeAdultSearchChoice(): Flow<AdultSearchChoice>

    suspend fun setTitleLanguage(language: TitleLanguage): Outcome<Unit>

    suspend fun setAdultInSearch(show: Boolean): Outcome<Unit> = changeAdultInSearch { show }

    suspend fun changeAdultInSearch(change: (Boolean) -> Boolean): Outcome<Unit>

    // Every tab of the user's own list with its sort: the one chosen, or the tab's default.
    fun observeListSorts(): Flow<Map<ListStatus, TabSort>>

    suspend fun setListSort(
        status: ListStatus,
        sort: TabSort,
    )

    suspend fun mangaSorts(owner: SignInId): Map<MangaReadingStatus, TabSort>

    suspend fun setMangaListSort(
        owner: SignInId,
        status: MangaReadingStatus,
        sort: TabSort,
        canWrite: suspend () -> Boolean = { true },
    )

    // The other users' profiles the person opened, newest first; a sign-out forgets them with the user's other choices.
    fun observeOpenedProfiles(): Flow<List<String>>

    // [change] takes the names kept and gives the names to keep, one change at a time.
    suspend fun updateOpenedProfiles(change: (List<String>) -> List<String>)
}
