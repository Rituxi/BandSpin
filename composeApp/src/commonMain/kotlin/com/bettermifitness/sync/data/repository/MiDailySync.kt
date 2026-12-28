package com.bettermifitness.sync.data.repository

import com.bettermifitness.sync.data.api.MiDailyRow
import com.bettermifitness.sync.data.api.MiDailyStream
import com.bettermifitness.sync.data.localstore.DailyMetrics
import com.bettermifitness.sync.data.localstore.LocalHealthRecord
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.data.localstore.RecordPayloads
import com.bettermifitness.sync.data.localstore.storeDailyPoints
import com.bettermifitness.sync.data.parse.MiDailyParsers
import com.bettermifitness.sync.data.parse.RawFitnessEntry
import com.bettermifitness.sync.health.HealthTimePolicy
import com.mifitness.miclient.api.MiApiException
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.serializer

/** Optional native reports. Runs after the regular Mi fetches under their account and request budget. */
class MiDailySync(
    private val store: LocalHealthRecordStore,
    private val offsetMinutes: () -> Int,
) {
    private class Reports(val byDate: Map<Long, MiDailyRow>, val confirmed: Set<Long>)

    internal suspend fun sync(
        run: SyncRunState,
        from: String,
        to: String,
        enabled: Set<String>,
        sleepRows: List<RawFitnessEntry>,
        fetch: suspend (MiDailyStream, Long, Long) -> List<MiDailyRow>? = { stream, start, end ->
            run.api.dailyRows(stream, start, end)
        },
    ): Int {
        val account = run.boundUserId ?: return 0
        val selected = DailyMetrics.forEnabled(enabled)
        val offset = offsetMinutes() * 60
        val startSec = Instant.parse(from).epochSeconds
        val endSec = Instant.parse(to).epochSeconds
        fun dayLabel(time: Long) = (time + offset).floorDiv(DAY) * DAY
        val first = dayLabel(startSec)
        val last = dayLabel(endSec)
        val dates = (first..last step DAY).toSet()
        val observed = HealthTimePolicy.nowEpochSeconds()
        var count = 0
        suspend fun rows(stream: MiDailyStream): List<MiDailyRow>? {
            run.requireSessionCurrent()
            return try {
                if (stream == MiDailyStream.STRESS_POINTS) {
                    fetch(stream, startSec - 1, endSec)
                } else {
                    fetch(stream, first - DAY, last)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MiApiException.AuthExpired) {
                throw e
            } catch (e: MiApiException.RateLimited) {
                throw e
            } catch (_: Exception) {
                // Missing optional endpoint or interrupted stream. Keep the last confirmed local rows.
                null
            }
        }
        suspend fun reports(stream: MiDailyStream, valid: (MiDailyRow) -> Boolean = { true }): Reports {
            val data = rows(stream) ?: return Reports(emptyMap(), emptySet())
            val confirmed = dates.toMutableSet()
            val byDate = mutableMapOf<Long, MiDailyRow>()
            // Identical copies can straddle pages. A conflict affects only that date,
            // leaving other days free to receive corrections and confirmed withdrawals.
            for (row in data) {
                if (row.time !in confirmed) continue
                if (!valid(row) || (row.time in byDate && byDate[row.time] != row)) {
                    confirmed.remove(row.time)
                    byDate.remove(row.time)
                } else byDate[row.time] = row
            }
            return Reports(byDate, confirmed)
        }
        fun record(metric: String, time: Long, value: Int, payload: String = "", zone: Int? = 0) =
            LocalHealthRecord(
                fingerprint = "mi-$metric-$time", metric = metric, timestampSeconds = time,
                timezoneQuarterHours = zone, value = value.toDouble(), source = run.source,
                payloadJson = payload, observedAtSeconds = observed, ingestRunId = run.logContext?.id,
            )
        fun payload(value: Int?) = value?.let { RecordPayloads.encodePayload(Int.serializer(), it) }.orEmpty()
        suspend fun replace(
            metric: String,
            records: List<LocalHealthRecord>,
            confirmedDates: Set<Long>,
            preservePayloadDates: Set<Long> = emptySet(),
        ) {
            if (confirmedDates.isEmpty() && records.isEmpty()) return
            run.requireSessionCurrent()
            val samples = metric == DailyMetrics.STRESS
            val result = store.storeDailyPoints(
                accountId = account, metric = metric, records = records,
                fromSeconds = if (samples) startSec else first,
                toSeconds = if (samples) endSec else last,
                canRetire = { time -> (if (samples) dayLabel(time) else time) in confirmedDates },
                preservePayloadDates = preservePayloadDates,
            )
            run.logContext?.let { context ->
                context.mutex.withLock {
                    context.inserted += result.inserted
                    context.duplicates += result.duplicatesSkipped
                    context.corrected += result.corrected
                }
            }
            if (metric !in DailyMetrics.requiresMeasurement) count += records.size
        }
        if (DailyMetrics.SLEEP_SCORE in selected) {
            val sleep = reports(MiDailyStream.SLEEP)
            val scores = MiDailyParsers.sleepScores(sleepRows, offset).filterKeys { it in first..last }.toMutableMap()
            for (row in sleep.byDate.values) MiDailyParsers.sleepScore(row, offset)?.let { scores[row.time] = it }
            val records = scores.map { (time, value) -> record(DailyMetrics.SLEEP_SCORE, time, value) }
            replace(DailyMetrics.SLEEP_SCORE, records, sleep.confirmed)
        }
        if (DailyMetrics.STEPS_GOAL in selected || DailyMetrics.KCAL_GOAL in selected) {
            val goals = reports(MiDailyStream.GOALS)
            val kcal = if (DailyMetrics.KCAL_GOAL in selected && goals.byDate.isNotEmpty()) {
                reports(MiDailyStream.CALORIES) { "calories" in it.value }
            } else Reports(emptyMap(), dates)
            val targets = goals.byDate.mapValues { (time, row) ->
                MiDailyParsers.goals(row, kcal.byDate[time])
            }
            val confirmedGoals = goals.confirmed - targets.filterValues { it == null }.keys
            if (DailyMetrics.STEPS_GOAL in selected) {
                replace(DailyMetrics.STEPS_GOAL, targets.mapNotNull { (time, goal) ->
                    goal?.steps?.let { record(DailyMetrics.STEPS_GOAL, time, it) }
                }, confirmedGoals)
            }
            if (DailyMetrics.KCAL_GOAL in selected) {
                replace(DailyMetrics.KCAL_GOAL, targets.mapNotNull { (time, goal) ->
                    goal?.kcal?.let { record(DailyMetrics.KCAL_GOAL, time, it) }
                }, confirmedGoals intersect kcal.confirmed)
            }
            if (DailyMetrics.STAND in selected) {
                // Activity count comes from valid_stand. The goal row only supplies the target.
                val activity = reports(MiDailyStream.STAND)
                val counts = activity.byDate.mapValues { (_, row) -> MiDailyParsers.standCount(row.value) }
                val confirmedCounts = activity.confirmed - counts.filterValues { it == null }.keys
                replace(DailyMetrics.STAND, counts.mapNotNull { (time, count) ->
                    count?.let { record(DailyMetrics.STAND, time, it, payload(targets[time]?.standGoal)) }
                }, confirmedCounts intersect confirmedGoals, preservePayloadDates = dates - confirmedGoals)
            }
        }
        if (DailyMetrics.STRESS in selected) {
            val stress = reports(MiDailyStream.STRESS)
            val summaries = stress.byDate.mapValues { (_, row) -> MiDailyParsers.stressReport(row.value) }
            val confirmedReports = stress.confirmed - summaries.filterValues { it == null }.keys
            replace(DailyMetrics.STRESS_REPORT, summaries.mapNotNull { (time, summary) ->
                val (avg, extra) = summary ?: return@mapNotNull null
                val payload = RecordPayloads.encodePayload(DailyMetrics.StressReport.serializer(), extra)
                record(DailyMetrics.STRESS_REPORT, time, avg, payload)
            }, confirmedReports)
            rows(MiDailyStream.STRESS_POINTS)?.let { points ->
                val confirmed = dates.toMutableSet()
                val samples = points.mapNotNull { row ->
                    if (row.time !in startSec..endSec) return@mapNotNull null
                    val sample = MiDailyParsers.stressSample(row)?.takeIf { it.time in startSec..endSec }
                    if (sample == null) confirmed.remove(dayLabel(row.time))
                    sample
                }
                replace(DailyMetrics.STRESS, samples.distinctBy { it.time }.map { p ->
                    record(DailyMetrics.STRESS, p.time, p.score, payload(p.grade), p.timezone)
                }, confirmed)
            }
        }
        return count
    }

    private companion object {
        const val DAY = 86_400L
    }
}
