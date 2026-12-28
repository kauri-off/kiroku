package io.github.kauri_off.kiroku.data.list

import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.list.RemoteList
import io.github.kauri_off.kiroku.core.list.SentValues
import io.github.kauri_off.kiroku.core.model.Anime
import io.github.kauri_off.kiroku.core.model.AnimeId
import io.github.kauri_off.kiroku.core.model.ListEntry
import io.github.kauri_off.kiroku.core.model.ListField
import io.github.kauri_off.kiroku.core.model.Session
import io.github.kauri_off.kiroku.core.model.SignInId
import io.github.kauri_off.kiroku.core.model.owner
import io.github.kauri_off.kiroku.data.anime.AnimeNode
import io.github.kauri_off.kiroku.data.anime.Repairs
import io.github.kauri_off.kiroku.data.anime.toAnime
import io.github.kauri_off.kiroku.data.db.listStatuses
import io.github.kauri_off.kiroku.data.db.toColumn
import io.github.kauri_off.kiroku.data.network.AUTHORIZATION
import io.github.kauri_off.kiroku.data.network.AnotherTitleAnswer
import io.github.kauri_off.kiroku.data.network.MalFields
import io.github.kauri_off.kiroku.data.network.MalHttp
import io.github.kauri_off.kiroku.data.network.MalJson
import io.github.kauri_off.kiroku.data.network.NotAnAnswer
import io.github.kauri_off.kiroku.data.network.RepairedAnswer
import io.github.kauri_off.kiroku.data.network.checkUnredirected
import io.github.kauri_off.kiroku.data.network.isListJson
import io.github.kauri_off.kiroku.data.network.listBody
import io.github.kauri_off.kiroku.data.network.listObject
import io.github.kauri_off.kiroku.data.network.uniqueJsonObject
import io.github.kauri_off.kiroku.data.session.MalSession
import io.github.kauri_off.kiroku.data.session.authorised
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.ResponseBody
import retrofit2.HttpException
import retrofit2.Response
import retrofit2.http.DELETE
import retrofit2.http.FieldMap
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.PATCH
import retrofit2.http.Path
import retrofit2.http.Query
import kotlin.time.Duration
import kotlin.time.toKotlinDuration

// The signed-in user's list on MAL, as the engine uses it.
class MalRemoteList(
    private val http: MalHttp,
    private val session: MalSession,
) : RemoteList {
    private val lists = MalLists(http)
    private val api by http.api(EntryApi::class, followRedirects = false)

    override suspend fun fetch(expectedOwner: SignInId?): Outcome<List<ListEntry>> = lists.list(ListUser.SignedIn(session, expectedOwner))

    override suspend fun refusedFor(): Duration = http.refusedFor().toKotlinDuration()

    // A title MAL does not know is not found; one it knows gives no list values when it is not on the list.
    override suspend fun fetchEntry(
        id: AnimeId,
        expectedOwner: SignInId?,
    ): Outcome<ListEntry?> {
        if (notMal(id)) return Outcome.Failure(DataError.NotFound)
        val answer =
            read(expectedOwner) { repairs, token ->
                api.entry(id.value, MalFields.OWN_ENTRY, token).entryObject().toOwnEntry(repairs)
            }
        if (answer is Outcome.Success && answer.value.first != id) {
            http.unexpected(AnotherTitleAnswer())
            return Outcome.Failure(DataError.ServerError)
        }
        return answer.map { it.second }
    }

    override suspend fun put(
        anime: Anime,
        values: SentValues?,
        expectedOwner: SignInId?,
    ): Outcome<ListEntry?> {
        if (notMal(anime.id)) return if (values == null) Outcome.Success(null) else Outcome.Failure(DataError.NotFound)
        val current = session.currentSession() ?: return Outcome.Failure(DataError.StorageError)
        if (expectedOwner != null && expectedOwner != current.owner) return Outcome.Failure(DataError.ListEnded)
        if (current !is Session.SignedIn) return Outcome.Failure(DataError.SessionExpired)
        val owner = current.signIn
        val answer =
            when {
                !session.mayWriteAs(owner) -> Outcome.Failure(DataError.ListEnded)
                values == null -> remove(anime.id, owner)
                else -> set(anime, values, owner)
            }
        if (answer == Outcome.Failure(DataError.ListEnded) && session.currentSession() == Session.Expired(owner)) {
            return Outcome.Failure(DataError.SessionExpired)
        }
        return answer
    }

    // MAL answers a change with the entry's values afterwards, the same as a read of it gives.
    private suspend fun set(
        anime: Anime,
        values: SentValues,
        expectedOwner: SignInId,
    ): Outcome<ListEntry?> {
        val form = values.form()
        return read(expectedOwner) { repairs, token ->
            listEntryOf(anime, api.set(anime.id.value, form, token).entryObject(), repairs, requireProgress = true)
        }
    }

    private suspend fun remove(
        id: AnimeId,
        expectedOwner: SignInId,
    ): Outcome<ListEntry?> =
        session.authorised(http, expectedOwner) {
            val response = api.remove(id.value, it)
            if (!response.isNotFound()) {
                check(MalJson.parseToJsonElement(response.listBody()) == REMOVED) { "Not a removal" }
            }
            null
        }

    // MAL is not asked about a made-up title, and its answer is the one for a title it does not know.
    private fun notMal(id: AnimeId) = id.madeUp && http.reachesMal

    // An answer read with values left out or filled in is reported once it is read.
    private suspend fun <T> read(
        expectedOwner: SignInId? = null,
        request: suspend (Repairs, authorization: String) -> T,
    ): Outcome<T> {
        val repairs = Repairs()
        val answer = session.authorised(http, expectedOwner) { request(repairs, it) }
        if (answer is Outcome.Success && repairs.fields.isNotEmpty()) http.unexpected(RepairedAnswer(repairs.fields))
        return answer
    }
}

private fun Response<ResponseBody>.entryObject(): JsonObject {
    if (isNotFound()) throw HttpException(this)
    return listObject()
}

private fun Response<ResponseBody>.isNotFound(): Boolean {
    if (code() != 404) return false
    checkUnredirected()
    val error = errorBody()?.use { body -> body.string().uniqueJsonObject()?.get("error") }
    if (!headers().isListJson() || error != JsonPrimitive("not_found")) throw NotAnAnswer()
    return true
}

// Each value a write carries, in MAL's own form: no score is 0, and an empty date clears MAL's.
internal fun SentValues.form(): Map<String, String> =
    fields.associate { field ->
        when (field) {
            ListField.Status -> "status" to listStatuses.toColumn(checkNotNull(status))
            ListField.Score -> "score" to "${values.score ?: 0}"
            ListField.WatchedEpisodes -> "num_watched_episodes" to "${values.watchedEpisodes}"
            ListField.StartDate -> "start_date" to values.startDate?.toColumn().orEmpty()
            ListField.FinishDate -> "finish_date" to values.finishDate?.toColumn().orEmpty()
        }
    }

// A title's own answer: its id, and its entry when it is on the list, which MAL says by giving its list values.
private fun JsonObject.toOwnEntry(repairs: Repairs): Pair<AnimeId, ListEntry?> {
    val anime = MalJson.decodeFromJsonElement(AnimeNode.serializer(), this).toAnime(repairs.within("node"))
    val values = get(MY_LIST_STATUS)?.takeUnless { it is JsonNull } ?: return anime.id to null
    return anime.id to listEntryOf(anime, values, repairs, requireProgress = true)
}

private const val MY_LIST_STATUS = "my_list_status"

private val REMOVED = JsonArray(emptyList())

internal fun <T, R> Outcome<T>.map(transform: (T) -> R): Outcome<R> =
    when (this) {
        is Outcome.Success -> Outcome.Success(transform(value))
        is Outcome.Failure -> this
    }

private interface EntryApi {
    @GET("anime/{id}")
    suspend fun entry(
        @Path("id") id: Long,
        @Query("fields") fields: String,
        @Header(AUTHORIZATION) authorization: String,
    ): Response<ResponseBody>

    @FormUrlEncoded
    @PATCH("anime/{id}/my_list_status")
    suspend fun set(
        @Path("id") id: Long,
        @FieldMap form: Map<String, String>,
        @Header(AUTHORIZATION) authorization: String,
    ): Response<ResponseBody>

    @DELETE("anime/{id}/my_list_status")
    suspend fun remove(
        @Path("id") id: Long,
        @Header(AUTHORIZATION) authorization: String,
    ): Response<ResponseBody>
}
