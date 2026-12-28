package com.bettermifitness.sync.data.parse

import com.bettermifitness.sync.data.api.MiDailyRow
import com.bettermifitness.sync.data.localstore.DailyMetrics.StressReport
import com.bettermifitness.sync.data.time.resolveOffsetSecondsFromMiUnits
import com.bettermifitness.sync.health.HealthDataNormalizer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** Read native values only. A calendar label is already the UTC midnight of the named local date. */
internal object MiDailyParsers {
    private const val DAY = 86_400L

    private fun JsonObject.integer(key: String) = (get(key) as? JsonPrimitive)?.intOrNull

    fun sleepScore(row: MiDailyRow, fallbackOffsetSec: Int): Int? {
        val score = row.value.integer("sleep_score")?.takeIf { it in 0..100 } ?: return null
        if ((row.value["segment_details"] as? JsonArray).isNullOrEmpty() && "bedtime" !in row.value) return score
        // A labelled report carrying actual segments must agree with their main wake day.
        val entry = RawFitnessEntry("sleep", row.time, row.value.toString())
        return sleepScores(listOf(entry), fallbackOffsetSec)[row.time]
    }

    private fun rawSleepScore(row: RawFitnessEntry): Int? {
        val value = runCatching { Json.parseToJsonElement(row.value) as? JsonObject }.getOrNull() ?: return null
        if ("sleep_score" in value) return value.integer("sleep_score")
        if (row.key != MiFitnessParsers.OPEN_SLEEP_KEY) return null
        val fields = (value["value"] ?: value["dataPointValues"]) as? JsonArray ?: return null
        val field = fields.filterIsInstance<JsonObject>().singleOrNull {
            (it["fieldName"] as? JsonPrimitive)?.content == "sleep_score"
        } ?: return null
        return field.integer("integerValue") ?: field.integer("longValue")
    }

    // An existing latest/by-time row can also be a daily envelope. Assign its single score
    // only when all its main sleep segments agree on the wake date, independently of naps.
    fun sleepScores(entries: List<RawFitnessEntry>, fallbackOffsetSec: Int): Map<Long, Int> {
        if (entries.none { "sleep_score" in it.value }) return emptyMap()
        fun wakeDay(part: MiFitnessParsers.ParsedSleep): Long? {
            val session = part.session
            val offset = resolveOffsetSecondsFromMiUnits(session.tzIn15Min, fallbackOffsetSec)
            val localWake = session.endTime + offset
            val duration = session.endTime - session.startTime
            return if (duration <= 0 || isNap(localWake, duration)) null else localWake.floorDiv(DAY) * DAY
        }
        // Latest and by-time may both contain the retained sleep, with only one scored.
        // A different device can report exactly the same interval, so also match its source.
        val parts = MiFitnessParsers.sleepSegments(entries)
        val kept = MiFitnessParsers.dedupeSleepSessions(parts).associateBy { it.session.startTime }
        fun retained(part: MiFitnessParsers.ParsedSleep, day: Long): Boolean {
            val best = kept[part.session.startTime] ?: return false
            return best.session.endTime == part.session.endTime && best.source.key == part.source.key &&
                best.sid == part.sid && best.phone == part.phone && wakeDay(best) == day
        }
        val scores = mutableListOf<Pair<Long, Int>>()
        for ((row, segments) in parts.groupBy { it.source }) {
            if ("sleep_score" !in row.value || row.key == "watch_daytime_sleep") continue
            val day = segments.mapNotNull(::wakeDay).distinct().singleOrNull() ?: continue
            if (segments.none { retained(it, day) }) continue
            val score = rawSleepScore(row)?.takeIf { it in 0..100 } ?: continue
            scores += day to score
        }
        return scores.groupBy({ it.first }, { it.second }).mapNotNull { (day, values) ->
            values.distinct().singleOrNull()?.let { day to it }
        }.toMap()
    }

    fun isNap(localWake: Long, duration: Long) =
        localWake.mod(DAY) / 3600 in 12L..21L && duration < 180L * 60

    data class Goals(val steps: Int?, val kcal: Int?, val standGoal: Int? = null)

    fun standCount(value: JsonObject) = value.integer("count")?.takeIf { it in 0..24 }

    fun goals(row: MiDailyRow, activity: MiDailyRow?): Goals? {
        if ((row.value["date_time"] as? JsonPrimitive)?.longOrNull != row.time) return null
        val items = (row.value["goal_items"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        fun field(id: Int) = items.singleOrNull { it.integer("field") == id }
        fun target(item: JsonObject?) = item?.integer("target_value")?.takeIf { it in 1..10_000_000 }
        // The direct daily_fitness/goal row has stand_goal beside goal_items. Field 4 is minutes.
        val standItem = (row.value["stand_goal"] as? JsonObject)?.takeIf { it.integer("field") == 3 } ?: field(3)
        // achieved_value can stay at zero while valid_stand.count already has activity.
        val standGoal = target(standItem)?.takeIf { it <= 24 }
        val kcal = field(2)
        // Field 2 is the ring's calories. Require an independent match against that same
        // day's activity report, never total consumption, steps.calories or the current profile.
        val active = activity?.takeIf { it.time == row.time }?.value?.integer("calories")?.takeIf { it > 0 }
        val matchedKcal = target(kcal).takeIf { active != null && kcal?.integer("achieved_value") == active }
        return Goals(target(field(1)), matchedKcal, standGoal)
    }

    fun stressReport(value: JsonObject): Pair<Int, StressReport>? {
        val avg = value.integer("avg_stress")?.takeIf { it in 1..100 } ?: return null
        val min = value.integer("min_stress")?.takeIf { it in 1..avg }
        val max = value.integer("max_stress")?.takeIf { it in avg..100 }
        val scale = value["stress_scale"] as? JsonObject
        fun minutes(key: String) = scale?.integer(key)?.takeIf { it in 0..1440 }
        val bands = listOf("relax", "mild", "moderate", "severe").map(::minutes)
        val report = if (bands.filterNotNull().sum() <= 1440) {
            StressReport(min, max, bands[0], bands[1], bands[2], bands[3])
        } else StressReport(min, max)
        return avg to report
    }

    data class StressSample(val time: Long, val score: Int, val grade: Int?, val timezone: Int?)

    fun stressSample(row: MiDailyRow): StressSample? {
        val value = row.value
        val score = (value.integer("stress") ?: value.integer("stress_value"))?.takeIf { it in 1..100 } ?: return null
        val time = HealthDataNormalizer.toEpochSeconds((value["time"] as? JsonPrimitive)?.longOrNull ?: row.time)
        val grade = value.integer("grade")?.takeIf { it in 1..4 }
        val zone = row.offsetSeconds?.takeIf { it % 900 == 0 }?.div(900) ?: value.integer("timezone")
        return StressSample(time, score, grade, zone?.takeIf { it in -48..56 })
    }
}
