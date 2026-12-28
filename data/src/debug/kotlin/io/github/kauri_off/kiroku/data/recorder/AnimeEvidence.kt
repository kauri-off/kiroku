package io.github.kauri_off.kiroku.data.recorder

import io.github.kauri_off.kiroku.data.anime.dateOf
import io.github.kauri_off.kiroku.data.db.listStatuses
import io.github.kauri_off.kiroku.data.list.updatedAtOf
import io.github.kauri_off.kiroku.data.network.integerText
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest
import java.time.Instant

internal fun String.recorderDigest(): String =
    MessageDigest.getInstance("SHA-256").digest(toByteArray()).joinToString("") { "%02x".format(it) }

internal data class AnimeRow(
    val updated: Instant,
    val status: String = "plan_to_watch",
    val watched: Int = 0,
    val score: Int = 0,
    val start: String? = null,
    val finish: String? = null,
) {
    fun proof(left: Journal.Left): String =
        listOf(left.user, left.title.id, updated, status, watched, score, start, finish).joinToString("|").recorderDigest()

    fun confirms(
        before: AnimeRow?,
        form: Map<String, String>,
        total: Int,
    ): Boolean {
        if (before == null) return this == AnimeRow(updated)
        val count = form["num_watched_episodes"]?.toInt()
        val expected =
            before.copy(
                updated = updated,
                status = form["status"] ?: before.status,
                watched = count ?: before.watched,
                score = form["score"]?.toInt() ?: before.score,
                start = (form["start_date"] ?: before.start).asDate(),
                finish = (form["finish_date"] ?: before.finish).asDate(),
            )
        return this == expected || (count != null && count > total && this == expected.copy(watched = total))
    }
}

private fun String?.asDate() = this?.takeUnless { it.isEmpty() || it == "0000-00-00" }

internal fun JsonObject.animeRow(): AnimeRow? {
    fun number(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }.integerText()?.toIntOrNull()

    fun date(key: String): String? {
        val value = get(key)?.takeUnless { it is JsonNull } ?: return null
        require(value is JsonPrimitive && value.isString)
        return value.content.asDate()?.also { require(dateOf(it) != null) }
    }
    if ("num_times_rewatched" in this && number("num_times_rewatched") != 0) return null
    if ("is_rewatching" in this && get("is_rewatching") != JsonPrimitive(false)) return null
    return runCatching {
        AnimeRow(
            updated = recorderText("updated_at")?.let(::updatedAtOf) ?: return null,
            status = recorderText("status")?.takeIf { it in listStatuses.values } ?: return null,
            watched = number("num_episodes_watched")?.takeIf { it >= 0 } ?: return null,
            score = number("score")?.takeIf { it in 0..10 } ?: return null,
            start = date("start_date"),
            finish = date("finish_date"),
        )
    }.getOrNull()
}
