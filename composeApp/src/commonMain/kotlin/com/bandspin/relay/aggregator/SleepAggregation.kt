package com.bandspin.relay.aggregator

import com.bandspin.relay.model.SleepStageSpan
import com.bandspin.relay.model.SleepSummary
import com.bandspin.relay.model.WearableSyncSchema
import com.bandspin.relay.util.LocalCalendarMath
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.health.HealthDataNormalizer
import com.bettermifitness.sync.health.HealthDataNormalizer.MiSleepStageKind
import kotlin.math.roundToInt

internal data class AttributedSleep(val session: SleepSession, val offsetSec: Int, val observedAt: Long) {
    // A short session ending in the afternoon or evening is an estimate, not a device classification.
    val nap = LocalCalendarMath.localHourOfDay(session.endTime, offsetSec) in 12..21 &&
        session.endTime - session.startTime < 180L * 60
    val bedStart = session.inBedStart.takeIf { it in 1L..session.startTime } ?: session.startTime
    val bedEnd = maxOf(session.endTime, session.inBedEnd)
}

/**
 * The store keys sleep by start time. Separate syncs may shift that start, even when
 * Mi's parser already deduplicated each individual response. Resolve those reports
 * before picking a wake date, so a revision across midnight cannot appear twice.
 */
internal fun resolveSleepReports(reports: List<AttributedSleep>): List<AttributedSleep> {
    val ranked = reports.sortedWith(
        compareByDescending<AttributedSleep> { it.session.stages.size }
            .thenByDescending { it.observedAt }
            .thenBy { it.session.startTime },
    )
    val kept = mutableListOf<AttributedSleep>()
    for (report in ranked) {
        val candidate = report.session
        val index = kept.indexOfFirst {
            val other = it.session
            val overlap = minOf(candidate.endTime, other.endTime) - maxOf(candidate.startTime, other.startTime)
            // Same half-of-the-shorter-session rule as MiFitnessParsers.
            overlap > 0 && (candidate.stages.isEmpty() ||
                overlap * 2 >= minOf(candidate.endTime - candidate.startTime, other.endTime - other.startTime))
        }
        if (index < 0) {
            kept += report
        } else {
            val winner = kept[index]
            val best = winner.session
            kept[index] = winner.copy(
                session = best.copy(
                    avgHrvMs = best.avgHrvMs ?: candidate.avgHrvMs,
                    minHrvMs = best.minHrvMs ?: candidate.minHrvMs,
                    maxHrvMs = best.maxHrvMs ?: candidate.maxHrvMs,
                ),
            )
        }
    }
    // Preserve both sides of a short overlap between otherwise separate sessions.
    val result = mutableListOf<AttributedSleep>()
    for (report in kept.sortedBy { it.session.startTime }) {
        val start = result.lastOrNull()?.session?.endTime
        val session = report.session
        if (start == null || start <= session.startTime) {
            result += report
        } else {
            val stages = session.stages.filter { it.endTime > start }
                .map { it.copy(startTime = maxOf(start, it.startTime)) }
            if (stages.isNotEmpty()) {
                result += report.copy(session = session.copy(startTime = start, inBedStart = start, stages = stages))
            }
        }
    }
    return result
}

internal data class DaySleep(
    val summary: SleepSummary? = null,
    val stages: List<SleepStageSpan> = emptyList(),
    val avgHrv: Int? = null,
    val minHrv: Int? = null,
    val maxHrv: Int? = null,
)

internal val SleepStageSpan.asleep: Boolean
    get() = stage == WearableSyncSchema.SLEEP_STAGE_REM ||
        stage == WearableSyncSchema.SLEEP_STAGE_LIGHT || stage == WearableSyncSchema.SLEEP_STAGE_DEEP

/** All sessions here already belong to the same local wake date. */
internal fun aggregateSleep(sessions: List<AttributedSleep>): DaySleep {
    if (sessions.isEmpty()) return DaySleep()
    val nights = sessions.filterNot { it.nap }
    val stages = sessions.flatMap { record ->
        record.session.stages.map { stage ->
            SleepStageSpan(stage.startTime, stage.endTime, mapStage(stage.stage), record.nap)
        }
    }.sortedBy { it.startSec }
    val main = stages.filterNot { it.nap }
    val nap = stages.filter { it.nap }
    val coarse = sessions.filter { it.session.stages.isEmpty() }
    val hrv = nights.mapNotNull { it.session.avgHrvMs }
    return DaySleep(
        summary = SleepSummary(
            totalMin = minutes(main.filter { it.asleep }.seconds() + coarse.filterNot { it.nap }.duration()),
            inBedMin = minutes(occupiedBedSeconds(nights)),
            deepMin = minutes(main.filter { it.stage == WearableSyncSchema.SLEEP_STAGE_DEEP }.seconds()),
            lightMin = minutes(main.filter { it.stage == WearableSyncSchema.SLEEP_STAGE_LIGHT }.seconds()),
            remMin = minutes(main.filter { it.stage == WearableSyncSchema.SLEEP_STAGE_REM }.seconds()),
            awakeMin = minutes(main.filter { it.stage == WearableSyncSchema.SLEEP_STAGE_AWAKE }.seconds()),
            bedTimeSec = nights.minOfOrNull { it.bedStart },
            wakeTimeSec = nights.maxOfOrNull { it.bedEnd },
            stageCount = main.size,
            napMin = minutes(nap.filter { it.asleep }.seconds() + coarse.filter { it.nap }.duration()),
            napCount = sessions.size - nights.size,
        ),
        stages = stages,
        avgHrv = hrv.takeIf { it.isNotEmpty() }?.average()?.roundToInt(),
        minHrv = nights.mapNotNull { it.session.minHrvMs }.minOrNull(),
        maxHrv = nights.mapNotNull { it.session.maxHrvMs }.maxOrNull(),
    )
}

// A gap between two separately recorded sessions does not imply time in bed.
private fun occupiedBedSeconds(records: List<AttributedSleep>): Long {
    var end = Long.MIN_VALUE
    var total = 0L
    for (record in records.sortedBy { it.bedStart }) {
        total += (record.bedEnd - maxOf(end, record.bedStart)).coerceAtLeast(0L)
        end = maxOf(end, record.bedEnd)
    }
    return total
}

private fun minutes(seconds: Long) = ((seconds + 30L) / 60L).toInt()

private fun List<SleepStageSpan>.seconds() = sumOf { (it.endSec - it.startSec).coerceAtLeast(0L) }

private fun List<AttributedSleep>.duration() = sumOf { it.session.endTime - it.session.startTime }

private fun mapStage(stage: Int): Int = when (HealthDataNormalizer.miSleepStageKind(stage)) {
    MiSleepStageKind.DEEP -> WearableSyncSchema.SLEEP_STAGE_DEEP
    MiSleepStageKind.LIGHT -> WearableSyncSchema.SLEEP_STAGE_LIGHT
    MiSleepStageKind.REM -> WearableSyncSchema.SLEEP_STAGE_REM
    MiSleepStageKind.AWAKE -> WearableSyncSchema.SLEEP_STAGE_AWAKE
    MiSleepStageKind.UNKNOWN -> WearableSyncSchema.SLEEP_STAGE_UNKNOWN
}
