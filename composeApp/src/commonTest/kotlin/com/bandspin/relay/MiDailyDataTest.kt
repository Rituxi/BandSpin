package com.bandspin.relay

import com.bettermifitness.sync.data.api.MiDailyRow
import com.bettermifitness.sync.data.api.MiDailyStream
import com.bettermifitness.sync.data.api.readMiDailyRows
import com.bettermifitness.sync.data.parse.MiDailyParsers
import com.bettermifitness.sync.data.parse.RawFitnessEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class MiDailyDataTest {
    private val label = 1_778_371_200L
    private val midnight = label - 8 * 3600
    private fun row(json: String, day: Long = label) = MiDailyRow(day, Json.parseToJsonElement(json).jsonObject)

    @Test
    fun dailyReportUsesTheDirectKeyAndFollowsEveryPage() = runTest {
        val calls = mutableListOf<Map<String, Any?>>()
        val rows = readMiDailyRows(MiDailyStream.STRESS, label - 172800, label) { path, params ->
            assertEquals("/app/v1/data/get_aggregated_fitness_data_by_time", path)
            calls += params
            val first = calls.size == 1
            val value = if (first) """"{\"avg_stress\":35}"""" else """{"avg_stress":46}"""
            val day = if (first) label else label - 86400
            Json.parseToJsonElement(
                """{"code":0,"result":{"data_list":[{"key":"stress","tag":"daily_report","time":$day,"value":$value}],
                    "has_more":$first,"next_key":"n"}}""",
            )
        }
        assertEquals(listOf(label, label - 86400), rows?.map { it.time })
        assertEquals(listOf(35, 46), rows?.map { MiDailyParsers.stressReport(it.value)?.first })
        assertEquals("daily_report", calls.first()["tag"])
        assertEquals("stress", calls.first()["key"])
        assertEquals(label - 172800, calls.first()["start_time"])
        assertEquals(label, calls.first()["end_time"])
        assertEquals("n", calls.last()["next_key"])
    }

    @Test
    fun reversePagingStopsWhenTheServiceReturnsHistoryOutsideTheRequestedWindow() = runTest {
        var calls = 0
        val rows = readMiDailyRows(MiDailyStream.STRESS, label - 86400, label) { _, params ->
            assertEquals(true, params["reverse"])
            check(++calls == 1)
            Json.parseToJsonElement(
                """{"result":{"data_list":[
                    {"key":"stress","tag":"daily_report","time":$label,"value":{"avg_stress":35}},
                    {"key":"stress","tag":"daily_report","time":${label - 86400},"value":{"avg_stress":41}}
                    ],"has_more":true,"next_key":"older"}}""",
            )
        }
        assertEquals(listOf(label), rows?.map { it.time })
    }

    @Test
    fun aBrokenCursorOrWrongDailyStreamCannotAuthorizeRemoval() = runTest {
        var calls = 0
        val stalled = readMiDailyRows(MiDailyStream.GOALS, label - 86400, label) { _, params ->
            assertEquals("daily_fitness", params["tag"])
            assertTrue(++calls <= 2)
            Json.parseToJsonElement("""{"result":{"data_list":[],"has_more":true,"next_key":"n"}}""")
        }
        assertNull(stalled)
        for (invalid in listOf(
            """{"result":{}}""",
            """{"result":{"data_list":[],"has_more":true}}""",
            """{"result":{"data_list":[],"has_more":true,"next_key":null}}""",
            """{"result":{"data_list":[{"tag":"daily_fitness","key":"sleep","time":$label,"value":{}}],"has_more":false}}""",
            """{"result":{"data_list":[{"tag":"daily_report","key":"sleep","time":$midnight,"value":{}}],"has_more":false}}""",
        )) {
            assertNull(readMiDailyRows(MiDailyStream.SLEEP, label - 86400, label) { _, _ -> Json.parseToJsonElement(invalid) })
        }
    }

    @Test
    fun stressSamplesKeepTheirActualClockAndDirectOffset() = runTest {
        val result = readMiDailyRows(MiDailyStream.STRESS_POINTS, midnight - 1, midnight + 1) { path, params ->
            assertEquals("/app/v1/data/get_fitness_data_by_time", path)
            assertEquals("stress", params["key"])
            assertTrue("tag" !in params)
            Json.parseToJsonElement(
                """{"result":{"data_list":[{"key":"stress","time":$midnight,"zone_offset":28800,
                "value":"{\"time\":$midnight,\"stress\":27}"}],"has_more":false}}""",
            )
        }
        val sample = result?.single()?.let(MiDailyParsers::stressSample)
        assertEquals(MiDailyParsers.StressSample(midnight, 27, null, 32), sample)
    }

    @Test
    fun oneEnvelopeScoreForTwoMainSleepsAndANapNeverMovesToAnotherWakeDay() {
        fun segment(start: Int, end: Int) =
            """{"bedtime":${midnight + start * 3600},"wake_up_time":${midnight + end * 3600},"timezone":32}"""
        fun entry(segments: String, score: String = "76") =
            RawFitnessEntry("sleep", midnight, """{"sleep_score":$score,"segment_details":[$segments]}""")
        val first = segment(-1, 3)
        val second = segment(4, 8)
        val nap = segment(13, 14)
        fun scores(vararg rows: RawFitnessEntry) = MiDailyParsers.sleepScores(rows.toList(), -3600)
        assertEquals(mapOf(label to 76), scores(entry("$nap,$first,$second"), entry(first)))
        assertEquals(mapOf(label to 0), scores(entry(first, "0")))
        assertEquals(mapOf(label to 100), scores(entry(first, "100")))
        assertTrue(scores(entry(nap)).isEmpty())
        assertTrue(scores(entry("$first,${segment(24, 28)}")).isEmpty())
        assertTrue(scores(entry(first), entry(second, "80")).isEmpty())
        assertEquals(76, MiDailyParsers.sleepScore(row(entry("$first,$nap").value), 0))
        assertEquals(82, MiDailyParsers.sleepScore(row("""{"sleep_score":82,"segment_details":[]}"""), 0))
        assertNull(MiDailyParsers.sleepScore(row(entry(first).value, label + 86400), 0))
        assertNull(MiDailyParsers.sleepScore(row(entry(nap).value), 0))
        val phone = entry(segment(-2, 4), "20").copy(sid = "hlth.gen_test")
        val watch = entry(first, "90")
        assertEquals(mapOf(label to 90), scores(phone, watch))
        assertTrue(scores(phone, watch.copy(value = first)).isEmpty())
        val exactPhone = entry(first, "20").copy(sid = "hlth.gen_test")
        assertEquals(mapOf(label to 90), scores(exactPhone, watch))
        assertTrue(scores(exactPhone, watch.copy(value = first)).isEmpty())
        for (v in listOf("-1", "101", "88.6", "null", "{}")) assertTrue(scores(entry(first, v)).isEmpty())
    }

    @Test
    fun latestAndByTimeCopiesOfTheSameSleepMustAgreeRegardlessOfFetchOrder() {
        val fields = """"bedtime":$midnight,"wake_up_time":${midnight + 25200},"timezone":32"""
        val flat = RawFitnessEntry("sleep", midnight, "{$fields}", sid = "watch")
        fun scored(n: Int, part: String = flat.value) = flat.copy(value = """{"sleep_score":$n,"segment_details":[$part]}""")
        for (pair in listOf(listOf(flat, scored(80)), listOf(scored(80), flat))) {
            assertEquals(mapOf(label to 80), MiDailyParsers.sleepScores(pair, 0))
        }
        assertTrue(MiDailyParsers.sleepScores(listOf(scored(80), scored(81)), 0).isEmpty())
        assertTrue(MiDailyParsers.sleepScores(listOf(flat, scored(80).copy(sid = "other-watch")), 0).isEmpty())
        val other = scored(80, """{"sid":"other",$fields}""")
        assertTrue(MiDailyParsers.sleepScores(listOf(flat, other), 0).isEmpty())
    }

    @Test
    fun openSleepRowsPreserveAnExplicitIntegerScoreOnly() {
        fun scores(field: String) = MiDailyParsers.sleepScores(listOf(RawFitnessEntry(
            "com.xiaomi.sleep.health", midnight,
            """{"timezone":32,"dataPointValues":[{"fieldName":"bedtime","longValue":${midnight * 1000}},
                {"fieldName":"wakeup_time","longValue":${(midnight + 7 * 3600) * 1000}},
                {"fieldName":"sleep_score",$field}]}""",
        )), 0)
        assertEquals(mapOf(label to 82), scores(""""integerValue":82"""))
        assertTrue(scores(""""integerValue":101""").isEmpty())
        assertTrue(scores(""""floatValue":82.9""").isEmpty())
    }

    @Test
    fun goalsRequireTheSameCalendarLabelAndConfirmedActiveCalories() {
        val goals = row(
            """{"date_time":$label,"goal_items":[{"field":1,"target_value":6800},{"field":2,"target_value":350,"achieved_value":220},
                {"field":4,"target_value":60}]}""",
        )
        val calories = row("""{"calories":220}""")
        assertEquals(MiDailyParsers.Goals(6800, 350), MiDailyParsers.goals(goals, calories))
        assertNull(MiDailyParsers.goals(goals.copy(time = label + 86400), calories))
        for (v in listOf(calories.copy(time = label - 86400), row("""{"calories":1890}"""), null)) {
            assertEquals(MiDailyParsers.Goals(6800, null), MiDailyParsers.goals(goals, v))
        }
        val invalid = row("""{"date_time":$label,"goal_items":[{"field":1,"target_value":0},{"field":2,"target_value":2.5}]}""")
        assertEquals(MiDailyParsers.Goals(null, null), MiDailyParsers.goals(invalid, calories))
        assertNull(MiDailyParsers.goals(row("""{"daily_step_goal":8000,"daily_cal_goal":400}"""), calories))
    }

    @Test
    fun nativeStandIsIndependentOfStepsAndMinutesAndNeverUsesADefault() {
        fun stand(json: String) = MiDailyParsers.goals(row("""{"date_time":$label,$json}"""), null)?.stand
        val zero = """"stand_goal":{"field":3,"achieved_value":0,"target_value":12}"""
        val items = """"goal_items":[{"field":2,"achieved_value":428,"target_value":600},
            {"field":1,"achieved_value":5478,"target_value":10000},{"field":4,"achieved_value":12,"target_value":30}]"""
        assertEquals(MiDailyParsers.Stand(0, 12), stand("$items,$zero"))
        assertEquals(MiDailyParsers.Stand(0, 12), stand(zero))
        assertNull(stand(items))
        assertNull(stand(""""stand_goal":{"field":4,"achieved_value":5,"target_value":12}"""))
        assertNull(stand(""""stand_goal":{"field":3,"target_value":12}"""))
        assertEquals(MiDailyParsers.Stand(24, 24), stand(""""goal_items":[{"field":3,"achieved_value":24,"target_value":24}]"""))
        assertEquals(MiDailyParsers.Stand(0), MiDailyParsers.standReport(row("""{"count":0}""").value))
        assertNull(MiDailyParsers.standReport(row("""{"active_duration":7,"duration":9}""").value))
        for (bad in listOf("25", "-1", "2.5", "null")) {
            assertNull(stand(""""stand_goal":{"field":3,"achieved_value":$bad,"target_value":8}"""))
            assertNull(MiDailyParsers.standReport(row("""{"count":$bad}""").value))
            assertEquals(MiDailyParsers.Stand(3), stand(""""stand_goal":{"field":3,"achieved_value":3,"target_value":$bad}"""))
        }
        assertEquals(MiDailyParsers.Stand(3), stand(""""stand_goal":{"field":3,"achieved_value":3,"target_value":0}"""))
    }

    @Test
    fun missingGradesAndDurationsAreNeverEstimated() {
        assertNull(MiDailyParsers.stressSample(row("""{"bpm":80,"grade":1}""")))
        for (score in listOf("0", "101", "-9", "32.1", "null")) {
            assertNull(MiDailyParsers.stressSample(row("""{"stress":$score}""")))
            assertNull(MiDailyParsers.stressReport(row("""{"avg_stress":$score}""").value))
        }
        assertNull(MiDailyParsers.stressSample(row("""{"stress":100,"grade":0}"""))?.grade)
        assertNull(MiDailyParsers.stressSample(row("""{"stress":1}"""))?.grade)
        val extra = MiDailyParsers.stressReport(
            row("""{"avg_stress":9,"min_stress":10,"max_stress":8,"stress_scale":{"mild":0,"moderate":-1}}""").value,
        )!!.second
        assertNull(extra.min)
        assertNull(extra.max)
        assertNull(extra.relax)
        assertEquals(0, extra.mild)
        assertNull(extra.moderate)
    }
}
