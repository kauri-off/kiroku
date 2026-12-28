package io.github.kauri_off.kiroku.data.list

import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.data.anime.Repairs
import io.github.kauri_off.kiroku.data.network.AUTHORIZATION
import io.github.kauri_off.kiroku.data.network.MalFields
import io.github.kauri_off.kiroku.data.network.MalHttp
import io.github.kauri_off.kiroku.data.network.RepairedAnswer
import io.github.kauri_off.kiroku.data.network.anotherUsersListError
import io.github.kauri_off.kiroku.data.network.clientIdOutcome
import io.github.kauri_off.kiroku.data.network.listObject
import io.github.kauri_off.kiroku.data.session.MalSession
import io.github.kauri_off.kiroku.data.session.authorised
import kotlinx.serialization.json.JsonObject
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Path
import retrofit2.http.QueryMap

// Whose list is read: the signed-in user's, as the session, or a named user's public one, with the client id alone.
sealed interface ListUser {
    class SignedIn(
        val session: MalSession,
        val expectedOwner: SignInId? = null,
    ) : ListUser

    data class Named(
        val name: String,
    ) : ListUser
}

// A user's list from MAL, page after page, or the failure of the first page that failed; a page's repairs are
// reported once the whole list is read.
class MalLists internal constructor(
    private val http: MalHttp,
    private val maxEntries: Int,
) {
    constructor(http: MalHttp) : this(http, MAX_ENTRIES)

    private val publicLists by http.api(ListApi::class)
    private val ownList by http.api(ListApi::class, followRedirects = false)

    suspend fun list(user: ListUser): Outcome<List<ListEntry>> {
        val entries = mutableListOf<ListEntry>()
        return pages(user) { entries += it }.map { entries }
    }

    // Each page's entries once its answer is read and closed, the next page asked only when [each] has returned.
    suspend fun pages(
        user: ListUser,
        each: suspend (List<ListEntry>) -> Unit,
    ): Outcome<Unit> {
        if (user is ListUser.Named && !isUserSegment(user.name)) return Outcome.Failure(DataError.UnknownUser)
        val repaired = mutableListOf<Set<String>>()
        val seen = if (user is ListUser.SignedIn) mutableSetOf<AnimeId>() else null
        var previousOffset: Int? = null
        var offset = 0
        while (true) {
            val read =
                when (val outcome = page(user, offset, previousOffset, seen)) {
                    is Outcome.Failure -> return outcome
                    is Outcome.Success -> outcome.value
                }
            if (read.repaired.isNotEmpty()) repaired += read.repaired
            each(read.entries)
            previousOffset = offset
            offset = read.next ?: break
        }
        for (fields in repaired) http.unexpected(RepairedAnswer(fields))
        return Outcome.Success(Unit)
    }

    // The next page must start where this one ended, below the bound; anything else fails rather than end the list early.
    private suspend fun page(
        user: ListUser,
        offset: Int,
        previousOffset: Int?,
        seen: MutableSet<AnimeId>?,
    ): Outcome<ListPage> {
        val query = Asked + ("offset" to "$offset")

        fun read(answer: JsonObject): ListPage {
            val page = answer.toListPage(Repairs(), personal = user is ListUser.SignedIn, previousOffset = previousOffset)
            if (seen != null) {
                check(page.entries.size <= maxEntries - offset) { "The personal list exceeds its bound" }
                check(page.entries.all { seen.add(it.anime.id) }) { "Duplicate anime in personal list" }
            }
            val next = page.next ?: return page
            check(page.entries.isNotEmpty() && next == offset + page.entries.size) { "The next page is not after this one" }
            check(next < maxEntries) { "The list does not end" }
            return page
        }
        return when (user) {
            is ListUser.SignedIn -> user.session.authorised(http, user.expectedOwner) { read(ownList.ownPage(query, it).listObject()) }
            is ListUser.Named ->
                http
                    .call(listError = { status, body, _ -> anotherUsersListError(status, body) }) {
                        read(publicLists.page(user.name, query))
                    }.clientIdOutcome()
        }
    }

    private companion object {
        // In the titles' order, which no edit changes, with adult titles, so that none leaves the list.
        val Asked = mapOf("fields" to MalFields.LIST_ENTRY, "nsfw" to "true", "sort" to "anime_title", "limit" to "1000")

        // Several times the titles MAL has: a list cannot hold more, whatever size MAL makes its pages.
        const val MAX_ENTRIES = 100_000
    }
}

// MAL's word for the signed-in user in place of a name.
private const val ME = "@me"

// A name nobody can have is not asked: one that is no segment of an address, or MAL's word for the signed-in user.
internal fun isUserSegment(name: String): Boolean = name != "" && name != "." && name != ".." && !name.equals(ME, ignoreCase = true)

private interface ListApi {
    @GET("users/{user}/animelist")
    suspend fun page(
        @Path("user") user: String,
        @QueryMap query: Map<String, String>,
    ): JsonObject

    @GET("users/@me/animelist")
    suspend fun ownPage(
        @QueryMap query: Map<String, String>,
        @Header(AUTHORIZATION) authorization: String,
    ): Response<ResponseBody>
}
