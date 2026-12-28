package io.github.kauri_off.kiroku.data.manga

import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.error.Outcome
import io.github.kauri_off.kiroku.core.model.MangaId
import io.github.kauri_off.kiroku.core.model.MangaListEntry
import io.github.kauri_off.kiroku.core.user.RemoteMangaLists
import io.github.kauri_off.kiroku.data.list.isUserSegment
import io.github.kauri_off.kiroku.data.list.sameMalUser
import io.github.kauri_off.kiroku.data.network.MalHttp
import io.github.kauri_off.kiroku.data.network.RepairedAnswer
import io.github.kauri_off.kiroku.data.network.clientIdOutcome
import io.github.kauri_off.kiroku.data.network.isListJson
import io.github.kauri_off.kiroku.data.network.uniqueJsonObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Headers
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.QueryMap

class MalPublicMangaLists(
    private val http: MalHttp,
) : RemoteMangaLists {
    private val api by http.api(PublicMangaListApi::class, followRedirects = false)

    override suspend fun read(
        name: String,
        part: suspend (List<MangaListEntry>) -> Unit,
    ): Outcome<Unit> {
        if (!isUserSegment(name)) return Outcome.Failure(DataError.UnknownUser)
        val ids = mutableSetOf<MangaId>()
        val repairs = mutableSetOf<String>()
        var previousOffset: Int? = null
        var offset = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val page =
                when (val answer = page(name, offset, previousOffset, ids, repairs)) {
                    is Outcome.Failure -> return answer
                    is Outcome.Success -> answer.value
                }
            currentCoroutineContext().ensureActive()
            part(page.entries)
            currentCoroutineContext().ensureActive()
            previousOffset = offset
            offset = page.next ?: break
        }
        if (repairs.isNotEmpty()) http.unexpected(RepairedAnswer(repairs))
        return Outcome.Success(Unit)
    }

    override fun sameUser(
        a: String,
        b: String,
    ): Boolean = sameMalUser(a, b)

    private suspend fun page(
        name: String,
        offset: Int,
        previousOffset: Int?,
        seen: MutableSet<MangaId>,
        repairs: MutableSet<String>,
    ): Outcome<MangaListPage<MangaListEntry>> =
        http
            .call(listError = ::publicMangaListError) {
                val response = api.page(name, MangaListQuery + ("offset" to offset.toString()))
                response.mangaListPage(offset, previousOffset, seen, repairs)
            }.clientIdOutcome()
}

private fun publicMangaListError(
    status: Int,
    body: String,
    headers: Headers?,
): DataError? {
    if ((status != 403 && status != 404) || headers?.isListJson() != true) return null
    val values = body.uniqueJsonObject() ?: return null
    return when {
        status == 403 && values["error"] == JsonPrimitive("not_permitted") && (values["message"] as? JsonPrimitive)?.isString == true ->
            DataError.PrivateList
        status == 404 && values["error"] == JsonPrimitive("not_found") -> DataError.UnknownUser
        else -> null
    }
}

private interface PublicMangaListApi {
    @GET("users/{user}/mangalist")
    suspend fun page(
        @Path("user") user: String,
        @QueryMap query: Map<String, String>,
    ): Response<ResponseBody>
}
