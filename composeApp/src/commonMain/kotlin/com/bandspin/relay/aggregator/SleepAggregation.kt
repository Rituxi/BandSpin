package com.bandspin.relay.aggregator

import com.bandspin.relay.model.SleepStageSpan
import com.bandspin.relay.model.SleepSummary
import com.bandspin.relay.model.WearableSyncSchema
import com.bandspin.relay.util.LocalCalendarMath
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.health.HealthDataNormalizer
import com.bettermifitness.sync.health.HealthDataNormalizer.MiSleepStageKind
import kotlin.math.roundToInt

internal data class AttributedSleep(val session: SleepSession, val offsetSec: Int) {
    // A short session ending in the afternoon or evening is an estimate, not a device classification.
    val nap = LocalCalendarMath.localHourOfDay(session.endTime, offsetSec) in 12..21 &&
        session.endTime - session.startTime < 180L * 60
    val bedStart = session.inBedStart.takeIf { it in 1L..session.startTime } ?: session.startTime
    val bedEnd = maxOf(session.endTime, session.inBedEnd)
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
internal fun aggregateSleep(records: List<AttributedSleep>): DaySleep {
    if (records.isEmpty()) return DaySleep()
    val sessions = records.distinctBy { it.session.startTime to it.session.endTime }
        .sortedBy { it.session.startTime }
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
