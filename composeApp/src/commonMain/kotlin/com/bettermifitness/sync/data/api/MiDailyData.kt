package com.bettermifitness.sync.data.api

import com.bettermifitness.sync.health.HealthDataNormalizer
import com.mifitness.miclient.api.MiApiException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** The direct Mi service uses UTC midnight as a calendar label for aggregate rows. */
internal enum class MiDailyStream(val key: String, val tag: String?) {
    SLEEP("sleep", "daily_report"),
    GOALS("goal", "daily_fitness"),
    STAND("valid_stand", "daily_report"),
    CALORIES("calories", "daily_report"),
    STRESS("stress", "daily_report"),
    STRESS_POINTS("stress", null),
}

internal data class MiDailyRow(val time: Long, val value: JsonObject, val offsetSeconds: Int? = null)

// Mi can omit the entire first sample bucket. Only the request needs this extra day.
internal const val MI_SAMPLE_LOOKBACK_SECONDS = 86_400L

/** Null means unsupported or incomplete. Only a complete response can remove older local data. */
internal suspend fun readMiDailyRows(
    stream: MiDailyStream,
    startExclusive: Long,
    endInclusive: Long,
    request: suspend (String, Map<String, Any?>) -> JsonElement,
): List<MiDailyRow>? {
    val aggregated = stream.tag != null
    val path = if (aggregated) "/app/v1/data/get_aggregated_fitness_data_by_time" else "/app/v1/data/get_fitness_data_by_time"
    val params = mutableMapOf<String, Any?>(
        "key" to stream.key, "reverse" to true,
        "start_time" to if (aggregated) startExclusive else startExclusive + 1 - MI_SAMPLE_LOOKBACK_SECONDS,
        "end_time" to if (aggregated) endInclusive else endInclusive + 1,
    )
    if (aggregated) {
        params["tag"] = stream.tag
        params["limit"] = 50
    }
    val rows = mutableListOf<MiDailyRow>()
    val cursors = mutableSetOf<String>()
    while (true) {
        val page = miDataPage(request(path, params.toMap())) ?: return null
        // Some reverse queries continue into older history despite start_time.
        // Do not retain or follow pages beyond the requested range.
        var pastStart = false
        for (item in page.dataList) {
            val row = item as? JsonObject ?: return null
            val time = rowTime(stream, row) ?: return null
            if (time <= startExclusive) pastStart = true
            else if (time <= endInclusive) rows += parseRow(time, row) ?: return null
        }
        if (!page.hasMore || pastStart) return rows
        val cursor = page.nextKey
        if (cursor.isNullOrBlank() || !cursors.add(cursor)) return null
        params["next_key"] = cursor
    }
}

/** Only an explicit list with a paging flag can confirm that samples are gone. */
internal fun miDataPage(raw: JsonElement): FitnessResult<JsonElement>? {
    val response = raw as? JsonObject ?: return null
    val code = (response["code"] as? JsonPrimitive)?.intOrNull
    if (code != null && code != 0) throw MiApiException.Server(code, "Mi fitness data unavailable")
    val page = response["result"] as? JsonObject ?: return null
    return FitnessResult(
        dataList = page["data_list"] as? JsonArray ?: return null,
        hasMore = (page["has_more"] as? JsonPrimitive)?.booleanOrNull ?: return null,
        nextKey = (page["next_key"] as? JsonPrimitive)?.contentOrNull,
    )
}

private fun rowTime(stream: MiDailyStream, row: JsonObject): Long? {
    if ((row["key"] as? JsonPrimitive)?.content != stream.key) return null
    if (stream.tag != null && (row["tag"] as? JsonPrimitive)?.content != stream.tag) return null
    val time = (row["time"] as? JsonPrimitive)?.longOrNull ?: return null
    if (time <= 0) return null
    if (stream.tag == null) return HealthDataNormalizer.toEpochSeconds(time)
    return time.takeIf { it % 86_400L == 0L }
}

private fun parseRow(time: Long, row: JsonObject): MiDailyRow? {
    val value = when (val raw = row["value"]) {
        is JsonObject -> raw
        is JsonPrimitive -> runCatching { Json.parseToJsonElement(raw.content) as? JsonObject }.getOrNull()
        else -> null
    } ?: return null
    return MiDailyRow(time, value, (row["zone_offset"] as? JsonPrimitive)?.intOrNull)
}
