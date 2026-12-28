package io.github.kauri_off.kiroku.data.network

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody
import retrofit2.HttpException
import retrofit2.Response

internal fun Response<ResponseBody>.listObject(): JsonObject {
    val result = listBody().uniqueJsonObject() ?: throw NotAnAnswer()
    check("error" !in result)
    return result
}

internal fun Response<ResponseBody>.listBody(): String {
    checkUnredirectedSuccess()
    return checkNotNull(body()).use {
        if (code() != 200 || !headers().isListJson()) throw NotAnAnswer()
        it.string()
    }
}

internal fun Response<ResponseBody>.checkUnredirectedSuccess() {
    checkUnredirected()
    if (!isSuccessful) throw HttpException(this)
}

internal fun Response<ResponseBody>.checkUnredirected() {
    if (generateSequence(raw().priorResponse) { it.priorResponse }.any { it.isRedirect }) {
        body()?.close()
        errorBody()?.close()
        error("Redirected list request")
    }
}

internal fun Headers.isListJson(): Boolean {
    val mediaType = values("Content-Type").singleOrNull()?.toMediaTypeOrNull()
    return mediaType?.type == "application" && mediaType.subtype == "json"
}

private const val INTEGER = "-?(?:0|[1-9][0-9]*)"
private val JsonInteger = Regex(INTEGER)

internal fun JsonElement?.integerText(): String? = (this as? JsonPrimitive)?.content?.takeIf(JsonInteger::matches)

private val JsonToken =
    Regex(
        """\G(?:[ \t\r\n]++|[{}\[\]:,]|"(?:[^"\\\x00-\x1F]++|\\(?:["\\/bfnrt]|u[0-9A-Fa-f]{4}))*+"""" +
            """|(?:true|false|null|$INTEGER(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)(?=$|[ \t\r\n,}\]]))""",
    )

private const val MAX_DEPTH = 64

private class JsonStructure(
    private val payload: String,
    private val uniqueNames: Boolean,
) {
    private var end = 0
    private val tokens = JsonToken.toPattern().matcher(payload)
    private var token = next()

    fun isObject(): Boolean = token == "{" && value(0) && token == null && end == payload.length

    private fun next(): String? {
        while (tokens.find() && tokens.start() == end) {
            end = tokens.end()
            val value = tokens.group()
            if (value[0] !in " \t\r\n") return value
        }
        return null
    }

    private fun take(expected: String): Boolean {
        if (token != expected) return false
        token = next()
        return true
    }

    private fun value(depth: Int): Boolean {
        if (depth == MAX_DEPTH) return false
        return when (token) {
            "{" -> {
                val names = if (uniqueNames) mutableSetOf<String>() else null
                collection("}", { takeMember(it, names) }, depth + 1)
            }
            "[" -> collection("]", ::value, depth + 1)
            null, "}", "]", ":", "," -> false
            else -> {
                token = next()
                true
            }
        }
    }

    private fun takeMember(
        depth: Int,
        names: MutableSet<String>?,
    ): Boolean {
        val name = token ?: return false
        if (name.first() != '"') return false
        if (names != null) {
            val key = if ('\\' in name) MalJson.decodeFromString<String>(name) else name.substring(1, name.lastIndex)
            if (!names.add(key)) return false
        }
        token = next()
        return take(":") && value(depth)
    }

    private fun collection(
        close: String,
        element: (Int) -> Boolean,
        depth: Int,
    ): Boolean {
        token = next()
        if (take(close)) return true
        do {
            if (!element(depth)) return false
        } while (take(","))
        return take(close)
    }
}

internal fun String.uniqueJsonObject(): JsonObject? = strictJsonObject(uniqueNames = true)

internal fun String.strictJsonObject(uniqueNames: Boolean = false): JsonObject? =
    try {
        if (JsonStructure(this, uniqueNames).isObject()) MalJson.parseToJsonElement(this) as? JsonObject else null
    } catch (_: SerializationException) {
        null
    }
