package com.bandspin.relay.aggregator

import com.bandspin.relay.model.ActivitySummary
import com.bandspin.relay.model.BloodPressureSpot
import com.bandspin.relay.model.BodyCompositionSpot
import com.bandspin.relay.model.DailyPacket
import com.bandspin.relay.model.DailySeries
import com.bandspin.relay.model.DailySummary
import com.bandspin.relay.model.HeartSummary
import com.bandspin.relay.model.OxygenSummary
import com.bandspin.relay.model.SleepStageSpan
import com.bandspin.relay.model.Spo2Point
import com.bandspin.relay.model.StressPoint
import com.bandspin.relay.model.StressSummary
import com.bandspin.relay.model.TemperatureSummary
import com.bandspin.relay.model.WorkoutBrief
import com.bandspin.relay.util.LocalCalendarMath
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.localstore.DailyMetrics
import com.bettermifitness.sync.data.localstore.LocalHealthRecord
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.data.time.resolveOffsetSecondsFromMiUnits
import com.bettermifitness.sync.sync.MetricKeys
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 本地健康库只读按日聚合器。
 *
 * 直接从上游 [LocalHealthRecordStore] 读取已去重、已归一化的记录，不修改任何上游数据库表结构，
 * 按本地自然日（`YYYY-MM-DD`）生成预拆分为 `summary` 与 `series` 的 [DailyPacket] 列表。
 */
object DailyPacketAggregator {

    private val allMetrics = MetricKeys.ALL + DailyMetrics.forEnabled(MetricKeys.ALL)
    val ALL_STORE_METRICS = allMetrics.flatMap(CloudRecordMapper::familyMetrics).distinct()

    private const val QUERY_BACKWARD_MARGIN_SEC: Long = 48L * 3_600L
    private const val QUERY_FORWARD_MARGIN_SEC: Long = 24L * 3_600L

    /**
     * 从 [LocalHealthRecordStore] 按本地日期范围 `[fromDateInclusive, toDateInclusive]` 只读聚合每日数据包。
     * 查询自动向前预留 48 小时安全窗口，确保跨零点入睡的主睡眠（`startTime` 在前一日晚间）完整命中。
     */
    suspend fun aggregateFromStore(
        store: LocalHealthRecordStore,
        accountId: String,
        fromDateInclusive: String,
        toDateInclusive: String,
        fallbackTzOffsetMin: Int,
        enabledMetrics: Set<String> = allMetrics,
    ): List<DailyPacket> {
        val fromDay = LocalCalendarMath.parseIsoDateToEpochDay(fromDateInclusive) ?: return emptyList()
        val toDay = LocalCalendarMath.parseIsoDateToEpochDay(toDateInclusive) ?: return emptyList()
        if (toDay < fromDay) return emptyList()

        val fallbackOffsetSec = fallbackTzOffsetMin * LocalCalendarMath.SECONDS_PER_MINUTE
        val queryStartSec = LocalCalendarMath.localDayStartEpochSeconds(fromDay, fallbackOffsetSec) -
            QUERY_BACKWARD_MARGIN_SEC
        val queryEndSec = LocalCalendarMath.localDayStartEpochSeconds(toDay + 1L, fallbackOffsetSec) +
            QUERY_FORWARD_MARGIN_SEC

        val collected = ArrayList<LocalHealthRecord>()
        for (metric in ALL_STORE_METRICS) {
            if (CloudRecordMapper.familyOf(metric) !in enabledMetrics) continue
            collected.addAll(
                store.recordsInRange(
                    accountId = accountId,
                    metric = metric,
                    fromSeconds = queryStartSec,
                    toSeconds = queryEndSec,
                ),
            )
        }
        return aggregateRecords(
            records = collected,
            fromDateInclusive = fromDateInclusive,
            toDateInclusive = toDateInclusive,
            fallbackTzOffsetMin = fallbackTzOffsetMin,
            enabledMetrics = enabledMetrics,
        )
    }

    /**
     * 纯函数按日聚合入口（无 I/O，便于单元测试覆盖全部边界场景）。
     */
    fun aggregateRecords(
        records: List<LocalHealthRecord>,
        fromDateInclusive: String? = null,
        toDateInclusive: String? = null,
        fallbackTzOffsetMin: Int = 480,
        enabledMetrics: Set<String> = allMetrics,
    ): List<DailyPacket> {
        if (records.isEmpty()) return emptyList()
        val fallbackOffsetSec = fallbackTzOffsetMin * LocalCalendarMath.SECONDS_PER_MINUTE
        val buckets = HashMap<String, DayAccumulator>()

        fun bucketFor(date: String, tzOffsetSec: Int, observedAt: Long): DayAccumulator {
            val acc = buckets.getOrPut(date) { DayAccumulator(date, tzOffsetSec / 60) }
            acc.touch(tzOffsetSec / 60, observedAt)
            return acc
        }

        val byFamily = records.groupBy { CloudRecordMapper.familyOf(it.metric) }.filterKeys { it in enabledMetrics }

        // Process calendar labels first. A real measurement's timezone takes precedence.
        for (metric in DailyMetrics.forEnabled(enabledMetrics)) {
            for (record in byFamily[metric].orEmpty()) {
                val offset = if (metric == DailyMetrics.STRESS) {
                    resolveOffsetSecondsFromMiUnits(record.timezoneQuarterHours, fallbackOffsetSec)
                } else fallbackOffsetSec
                val date = LocalCalendarMath.epochSecondsToLocalDate(
                    record.timestampSeconds, if (metric == DailyMetrics.STRESS) offset else 0,
                )
                bucketFor(date, offset, record.observedAtSeconds).addDailyRecord(record, offset)
            }
        }
        ingestWorkouts(byFamily[MetricKeys.WORKOUTS].orEmpty(), fallbackOffsetSec, enabledMetrics, ::bucketFor)
        ingestSleep(byFamily[MetricKeys.SLEEP].orEmpty(), fallbackOffsetSec, MetricKeys.HRV in enabledMetrics, ::bucketFor)
        ingestHeartAndHrv(
            hrRecords = byFamily[MetricKeys.HEART_RATE].orEmpty(),
            rhrRecords = byFamily[MetricKeys.RESTING_HEART_RATE].orEmpty(),
            hrvRecords = byFamily[MetricKeys.HRV].orEmpty(),
            fallbackOffsetSec = fallbackOffsetSec,
            bucketFor = ::bucketFor,
        )
        ingestSpo2(byFamily[MetricKeys.SPO2].orEmpty(), fallbackOffsetSec, ::bucketFor)
        ingestActivity(
            stepsRecords = byFamily[MetricKeys.STEPS].orEmpty(),
            distanceRecords = byFamily[MetricKeys.DISTANCE].orEmpty(),
            calorieRecords = byFamily[MetricKeys.ACTIVE_CALORIES].orEmpty(),
            vo2Records = byFamily[MetricKeys.VO2_MAX].orEmpty(),
            fallbackOffsetSec = fallbackOffsetSec,
            bucketFor = ::bucketFor,
        )
        ingestTemperature(byFamily[MetricKeys.TEMPERATURE].orEmpty(), fallbackOffsetSec, ::bucketFor)
        ingestWeight(byFamily[MetricKeys.WEIGHT].orEmpty(), fallbackOffsetSec, ::bucketFor)
        ingestBloodPressure(byFamily[MetricKeys.BLOOD_PRESSURE].orEmpty(), fallbackOffsetSec, ::bucketFor)

        // The first night in a page can start before midnight, outside the requested calendar range.
        val oxygen = buckets.values.flatMap { it.spo2Samples }
        return buckets.values
            .filter { acc ->
                (fromDateInclusive == null || acc.date >= fromDateInclusive) &&
                    (toDateInclusive == null || acc.date <= toDateInclusive)
            }
            .mapNotNull { it.buildPacketOrNull(oxygen) }
            .sortedBy { it.date }
    }

    private fun ingestWorkouts(
        records: List<LocalHealthRecord>,
        fallbackOffsetSec: Int,
        enabledMetrics: Set<String>,
        bucketFor: (String, Int, Long) -> DayAccumulator,
    ) {
        for (record in records) {
            val payload = CloudRecordMapper.toWorkoutPayload(record) ?: continue
            val session = payload.session
            val offsetSec = resolveOffsetSecondsFromMiUnits(
                session.tzIn15Min ?: session.gpsTzIn15Min ?: record.timezoneQuarterHours,
                fallbackOffsetSec,
            )
            val date = LocalCalendarMath.epochSecondsToLocalDate(session.startTime, offsetSec)
            val acc = bucketFor(date, offsetSec, record.observedAtSeconds)
            acc.workouts += toWorkoutBrief(session, enabledMetrics)

            // Mi ingest carves these windows out of background buckets before storing them.
            // Workout end is exclusive, whereas the stored background intervals end inclusively.
            val interval = record.copy(endTimestampSeconds = session.endTime - 1, timezoneQuarterHours = null)
            if (MetricKeys.STEPS in enabledMetrics) {
                session.totalSteps?.takeIf { it > 0 }?.let {
                    distributeIntervalByHour(interval, it.toDouble(), offsetSec, bucketFor, true) { day, hour, share ->
                        day.stepsByHour[hour] += share
                    }
                }
            }
            if (MetricKeys.DISTANCE in enabledMetrics) {
                session.distanceMeters?.takeIf { it > 0 }?.let {
                    distributeIntervalByHour(interval, it, offsetSec, bucketFor) { day, _, share ->
                        day.distanceMetersTotal += share
                    }
                }
            }
            if (MetricKeys.ACTIVE_CALORIES in enabledMetrics) {
                session.caloriesKcal?.takeIf { it > 0 }?.let {
                    distributeIntervalByHour(interval, it, offsetSec, bucketFor) { day, hour, share ->
                        day.kcalByHour[hour] += share
                    }
                }
            }

            if (MetricKeys.HEART_RATE !in enabledMetrics) continue
            var minute = Long.MIN_VALUE
            var day = acc
            for (sample in session.heartRateSeries) {
                if (sample.value !in 20.0..250.0) continue
                if (minute != sample.timeSec / 60L) {
                    minute = sample.timeSec / 60L
                    val sampleDate = LocalCalendarMath.epochSecondsToLocalDate(sample.timeSec, offsetSec)
                    day = bucketFor(sampleDate, offsetSec, record.observedAtSeconds)
                }
                day.addHeartRateSample(sample.timeSec, sample.value, offsetSec, workout = true)
            }
        }
    }

    private fun toWorkoutBrief(session: WorkoutSession, enabledMetrics: Set<String>): WorkoutBrief {
        val includeHeart = MetricKeys.HEART_RATE in enabledMetrics
        val includeDistance = MetricKeys.DISTANCE in enabledMetrics
        val includeSteps = MetricKeys.STEPS in enabledMetrics
        val zones = listOf(
            session.hrZoneWarmupSec ?: 0,
            session.hrZoneFatBurnSec ?: 0,
            session.hrZoneAerobicSec ?: 0,
            session.hrZoneAnaerobicSec ?: 0,
            session.hrZoneExtremeSec ?: 0,
        )
        return WorkoutBrief(
            startSec = session.startTime,
            endSec = session.endTime,
            type = session.activityType,
            durationSec = (session.endTime - session.startTime).coerceAtLeast(0L).toInt(),
            distanceM = session.distanceMeters?.takeIf { includeDistance && it > 0.0 }?.roundToInt(),
            activeKcal = session.caloriesKcal?.takeIf { MetricKeys.ACTIVE_CALORIES in enabledMetrics && it > 0.0 }
                ?.roundToInt(),
            steps = session.totalSteps?.takeIf { includeSteps && it > 0 },
            avgHrBpm = session.avgHeartRateBpm?.takeIf { includeHeart && it > 0 },
            maxHrBpm = session.maxHeartRateBpm?.takeIf { includeHeart && it > 0 },
            minHrBpm = session.minHeartRateBpm?.takeIf { includeHeart && it > 0 },
            avgPaceSecKm = session.avgPaceSecPerKm?.takeIf { includeDistance && it > 0.0 }?.roundToInt(),
            avgCadenceSpm = session.avgCadenceSpm?.takeIf { includeSteps && it > 0.0 }?.roundToInt(),
            elevationGainM = session.elevationGainM?.takeIf { it > 0.0 }?.roundToInt(),
            vo2Max = session.vo2Max?.takeIf { MetricKeys.VO2_MAX in enabledMetrics && it > 0.0 }
                ?.let(LocalCalendarMath::round1),
            trainEffect = session.trainEffect?.takeIf { it > 0.0 }?.let(LocalCalendarMath::round1),
            trainLoad = session.trainLoad?.takeIf { it > 0.0 }?.roundToInt(),
            recoverMin = session.recoverMinutes?.takeIf { it > 0 },
            hrZonesSec = if (includeHeart && zones.any { it > 0 }) zones else emptyList(),
        )
    }

    private fun ingestSleep(
        records: List<LocalHealthRecord>,
        fallbackOffsetSec: Int,
        includeHrv: Boolean,
        bucketFor: (String, Int, Long) -> DayAccumulator,
    ) {
        val reports = records.mapNotNull { record ->
            val session = CloudRecordMapper.toSleepSessions(listOf(record)).singleOrNull() ?: return@mapNotNull null
            if (session.endTime <= session.startTime) return@mapNotNull null
            val offsetSec = resolveOffsetSecondsFromMiUnits(
                session.tzIn15Min ?: record.timezoneQuarterHours,
                fallbackOffsetSec,
            )
            val sleep = if (includeHrv) session else session.copy(avgHrvMs = null, minHrvMs = null, maxHrvMs = null)
            AttributedSleep(sleep, offsetSec, record.observedAtSeconds)
        }
        for (report in resolveSleepReports(reports)) {
            val wakeDate = LocalCalendarMath.epochSecondsToLocalDate(report.session.endTime, report.offsetSec)
            bucketFor(wakeDate, report.offsetSec, report.observedAt).sleepSessions += report
        }
    }

    private fun ingestHeartAndHrv(
        hrRecords: List<LocalHealthRecord>,
        rhrRecords: List<LocalHealthRecord>,
        hrvRecords: List<LocalHealthRecord>,
        fallbackOffsetSec: Int,
        bucketFor: (String, Int, Long) -> DayAccumulator,
    ) {
        for (record in hrRecords) {
            val isSuppressed = (record.flags and CloudRecordMapper.FLAG_SUPPRESSED_BY_WORKOUT_HR) != 0L
            if (isSuppressed) continue
            val bpm = record.value?.takeIf { it in 20.0..250.0 } ?: continue
            val offsetSec = resolveOffsetSecondsFromMiUnits(record.timezoneQuarterHours, fallbackOffsetSec)
            val date = LocalCalendarMath.epochSecondsToLocalDate(record.timestampSeconds, offsetSec)
            bucketFor(date, offsetSec, record.observedAtSeconds)
                .addHeartRateSample(record.timestampSeconds, bpm, offsetSec, workout = false)
        }

        for (record in rhrRecords) {
            val rhr = record.value?.roundToInt()?.takeIf { it in 20..250 } ?: continue
            val offsetSec = resolveOffsetSecondsFromMiUnits(record.timezoneQuarterHours, fallbackOffsetSec)
            val date = LocalCalendarMath.epochSecondsToLocalDate(record.timestampSeconds, offsetSec)
            val acc = bucketFor(date, offsetSec, record.observedAtSeconds)
            if (record.timestampSeconds >= acc.latestRhrTimestamp) {
                acc.latestRhrTimestamp = record.timestampSeconds
                acc.restingBpm = rhr
            }
        }

        for (record in hrvRecords) {
            val hrv = record.value?.takeIf { it in 1.0..300.0 } ?: continue
            val offsetSec = resolveOffsetSecondsFromMiUnits(record.timezoneQuarterHours, fallbackOffsetSec)
            val date = LocalCalendarMath.epochSecondsToLocalDate(record.timestampSeconds, offsetSec)
            bucketFor(date, offsetSec, record.observedAtSeconds).hrvSamples += hrv
        }
    }

    private fun ingestSpo2(
        records: List<LocalHealthRecord>,
        fallbackOffsetSec: Int,
        bucketFor: (String, Int, Long) -> DayAccumulator,
    ) {
        for (record in records) {
            val pct = record.value?.roundToInt()?.takeIf { it in 50..100 } ?: continue
            val offsetSec = resolveOffsetSecondsFromMiUnits(record.timezoneQuarterHours, fallbackOffsetSec)
            val date = LocalCalendarMath.epochSecondsToLocalDate(record.timestampSeconds, offsetSec)
            val minOfDay = LocalCalendarMath.localMinuteOfDay(record.timestampSeconds, offsetSec)
            bucketFor(date, offsetSec, record.observedAtSeconds)
                .spo2Samples += TimedSpo2(record.timestampSeconds, minOfDay, pct)
        }
    }

    private fun ingestActivity(
        stepsRecords: List<LocalHealthRecord>,
        distanceRecords: List<LocalHealthRecord>,
        calorieRecords: List<LocalHealthRecord>,
        vo2Records: List<LocalHealthRecord>,
        fallbackOffsetSec: Int,
        bucketFor: (String, Int, Long) -> DayAccumulator,
    ) {
        for (record in stepsRecords) {
            val total = record.value?.takeIf { it > 0.0 } ?: continue
            distributeIntervalByHour(record, total, fallbackOffsetSec, bucketFor, wholeUnits = true) { acc, hour, share ->
                acc.stepsByHour[hour] += share
            }
        }

        for (record in distanceRecords) {
            val meters = record.value?.takeIf { it > 0.0 } ?: continue
            distributeIntervalByHour(record, meters, fallbackOffsetSec, bucketFor) { acc, _, share ->
                acc.distanceMetersTotal += share
            }
        }

        for (record in calorieRecords) {
            val kcal = record.value?.takeIf { it > 0.0 } ?: continue
            distributeIntervalByHour(record, kcal, fallbackOffsetSec, bucketFor) { acc, hour, share ->
                acc.kcalByHour[hour] += share
            }
        }

        for (record in vo2Records) {
            val vo2 = record.value?.takeIf { it in 10.0..100.0 } ?: continue
            val offsetSec = resolveOffsetSecondsFromMiUnits(record.timezoneQuarterHours, fallbackOffsetSec)
            val date = LocalCalendarMath.epochSecondsToLocalDate(record.timestampSeconds, offsetSec)
            val acc = bucketFor(date, offsetSec, record.observedAtSeconds)
            if (record.timestampSeconds >= acc.latestVo2Timestamp) {
                acc.latestVo2Timestamp = record.timestampSeconds
                acc.vo2Max = LocalCalendarMath.round1(vo2)
            }
        }
    }

    /**
     * 将任意起止区间（如 15 分钟步数桶或跨小时运动切分片）按重叠时长精确分配到本地日期与 24 小时槽位。
     */
    private fun distributeIntervalByHour(
        record: LocalHealthRecord,
        amount: Double,
        fallbackOffsetSec: Int,
        bucketFor: (String, Int, Long) -> DayAccumulator,
        wholeUnits: Boolean = false,
        onSlice: (DayAccumulator, Int, Double) -> Unit,
    ) {
        val offsetSec = resolveOffsetSecondsFromMiUnits(record.timezoneQuarterHours, fallbackOffsetSec)
        val startSec = record.timestampSeconds
        val rawEnd = record.endTimestampSeconds ?: startSec
        val endExclusive = max(startSec + 1L, rawEnd + 1L)
        val totalSpan = (endExclusive - startSec).toDouble()

        var cursor = startSec
        while (cursor < endExclusive) {
            val localCursor = cursor + offsetSec.toLong()
            val localHourStart = localCursor.floorDiv(3_600L) * 3_600L
            val nextHourEpoch = (localHourStart + 3_600L) - offsetSec.toLong()
            val sliceEnd = min(endExclusive, max(cursor + 1L, nextHourEpoch))
            val share = if (wholeUnits) {
                val before = (amount * (cursor - startSec) / totalSpan).roundToInt()
                val after = (amount * (sliceEnd - startSec) / totalSpan).roundToInt()
                (after - before).toDouble()
            } else {
                amount * (sliceEnd - cursor) / totalSpan
            }
            val date = LocalCalendarMath.epochSecondsToLocalDate(cursor, offsetSec)
            val hour = LocalCalendarMath.localHourOfDay(cursor, offsetSec)
            val acc = bucketFor(date, offsetSec, record.observedAtSeconds)
            onSlice(acc, hour, share)
            cursor = sliceEnd
        }
    }

    private fun ingestTemperature(
        records: List<LocalHealthRecord>,
        fallbackOffsetSec: Int,
        bucketFor: (String, Int, Long) -> DayAccumulator,
    ) {
        val observedByTs = records.groupBy { it.timestampSeconds }.mapValues { (_, group) ->
            group.maxOf { it.observedAtSeconds }
        }
        for (sample in CloudRecordMapper.toTemperatureSamples(records)) {
            val offsetSec = resolveOffsetSecondsFromMiUnits(sample.tzIn15Min, fallbackOffsetSec)
            val date = LocalCalendarMath.epochSecondsToLocalDate(sample.timestamp, offsetSec)
            val acc = bucketFor(date, offsetSec, observedByTs[sample.timestamp] ?: 0L)
            sample.bodyCelsius?.takeIf { it in 30.0..45.0 }?.let { acc.bodyTemps += it }
            sample.skinCelsius?.takeIf { it in 15.0..45.0 }?.let { acc.skinTemps += it }
        }
    }

    private fun ingestWeight(
        records: List<LocalHealthRecord>,
        fallbackOffsetSec: Int,
        bucketFor: (String, Int, Long) -> DayAccumulator,
    ) {
        val observedByTs = records.groupBy { it.timestampSeconds }
            .mapValues { (_, list) -> list.maxOf { it.observedAtSeconds } }
        for (m in CloudRecordMapper.toWeightMeasurements(records)) {
            val offsetSec = resolveOffsetSecondsFromMiUnits(m.tzIn15Min, fallbackOffsetSec)
            val date = LocalCalendarMath.epochSecondsToLocalDate(m.timestamp, offsetSec)
            val acc = bucketFor(date, offsetSec, observedByTs[m.timestamp] ?: 0L)
            acc.bodySpots += BodyCompositionSpot(
                timeSec = m.timestamp,
                weightKg = LocalCalendarMath.round2(m.weightKg),
                bmi = m.bmi?.let(LocalCalendarMath::round2),
                bodyFatPct = m.bodyFatPercent?.let(LocalCalendarMath::round2),
                fatMassKg = m.fatMassKg?.let(LocalCalendarMath::round2),
                leanMassKg = m.leanBodyMassKg?.let(LocalCalendarMath::round2),
                muscleMassKg = m.muscleMassKg?.let(LocalCalendarMath::round2),
                musclePct = m.musclePercent?.let(LocalCalendarMath::round2),
                boneMassKg = m.boneMassKg?.let(LocalCalendarMath::round2),
                waterMassKg = m.bodyWaterMassKg?.let(LocalCalendarMath::round2),
                waterPct = m.bodyWaterPercent?.let(LocalCalendarMath::round2),
                visceralFat = m.visceralFat?.let(LocalCalendarMath::round2),
                bmrKcal = m.basalMetabolismKcal?.roundToInt(),
                proteinPct = m.proteinPercent?.let(LocalCalendarMath::round2),
                proteinMassKg = m.proteinMassKg?.let(LocalCalendarMath::round2),
            )
        }
    }

    private fun ingestBloodPressure(
        records: List<LocalHealthRecord>,
        fallbackOffsetSec: Int,
        bucketFor: (String, Int, Long) -> DayAccumulator,
    ) {
        val observedByTs = records.groupBy { it.timestampSeconds }
            .mapValues { (_, list) -> list.maxOf { it.observedAtSeconds } }
        for (bp in CloudRecordMapper.toBloodPressureSamples(records)) {
            val offsetSec = resolveOffsetSecondsFromMiUnits(bp.tzIn15Min, fallbackOffsetSec)
            val date = LocalCalendarMath.epochSecondsToLocalDate(bp.timestamp, offsetSec)
            val acc = bucketFor(date, offsetSec, observedByTs[bp.timestamp] ?: 0L)
            acc.bpSpots += BloodPressureSpot(
                timeSec = bp.timestamp,
                sysMmhg = bp.systolicMmhg,
                diaMmhg = bp.diastolicMmhg,
                pulseBpm = bp.pulseBpm,
            )
        }
    }

    private data class TimedSpo2(
        val timestampSec: Long,
        val minOfDay: Int,
        val pct: Int,
    )

    private class HeartMinute(val slot: Int, val workout: Boolean) {
        var sum = 0.0
        var count = 0
        val mean: Double get() = sum / count
    }

    private class DayAccumulator(
        val date: String,
        var tzOffsetMin: Int,
    ) {
        var maxObservedAtSec: Long = 0L

        val sleepSessions = ArrayList<AttributedSleep>()
        private var sleepScore: Int? = null
        private var stepsGoal: Int? = null
        private var kcalGoal: Int? = null
        private var standCount: Int? = null
        private var standGoal: Int? = null
        private var stressReport: StressSummary? = null
        private val stressSamples = mutableMapOf<Int, LocalHealthRecord>()
        private val hrByEpochMinute = HashMap<Long, HeartMinute>()
        private var minBpm = Int.MAX_VALUE
        private var maxBpm = Int.MIN_VALUE
        var restingBpm: Int? = null
        var latestRhrTimestamp: Long = Long.MIN_VALUE
        val hrvSamples = ArrayList<Double>()

        val spo2Samples = ArrayList<TimedSpo2>()

        var distanceMetersTotal: Double = 0.0
        val stepsByHour = DoubleArray(LocalCalendarMath.HOURS_PER_DAY)
        val kcalByHour = DoubleArray(LocalCalendarMath.HOURS_PER_DAY)
        var vo2Max: Double? = null
        var latestVo2Timestamp: Long = Long.MIN_VALUE

        val bodyTemps = ArrayList<Double>()
        val skinTemps = ArrayList<Double>()

        val workouts = ArrayList<WorkoutBrief>()
        val bodySpots = ArrayList<BodyCompositionSpot>()
        val bpSpots = ArrayList<BloodPressureSpot>()

        fun touch(newTzOffsetMin: Int, observedAtSec: Long) {
            tzOffsetMin = newTzOffsetMin
            if (observedAtSec > maxObservedAtSec) {
                maxObservedAtSec = observedAtSec
            }
        }

        fun addDailyRecord(record: LocalHealthRecord, offset: Int) {
            val value = record.value?.toInt() ?: return
            if (record.value != value.toDouble()) return
            when (record.metric) {
                DailyMetrics.SLEEP_SCORE -> sleepScore = value.takeIf { it in 0..100 }
                DailyMetrics.STEPS_GOAL -> stepsGoal = value.takeIf { it > 0 }
                DailyMetrics.KCAL_GOAL -> kcalGoal = value.takeIf { it > 0 }
                DailyMetrics.STAND -> if (value in 0..24) {
                    standCount = value
                    standGoal = DailyMetrics.optionalInt(record, 1..24)
                }
                DailyMetrics.STRESS_REPORT -> if (value in 1..100) {
                    val extra = DailyMetrics.report(record)
                    stressReport = StressSummary(
                        value, extra?.min, extra?.max, relaxMin = extra?.relax, mildMin = extra?.mild,
                        moderateMin = extra?.moderate, severeMin = extra?.severe,
                    )
                }
                DailyMetrics.STRESS -> if (value in 1..100) {
                    val minute = LocalCalendarMath.localMinuteOfDay(record.timestampSeconds, offset)
                    if (record.timestampSeconds > (stressSamples[minute]?.timestampSeconds ?: 0)) {
                        stressSamples[minute] = record
                    }
                }
            }
        }

        fun addHeartRateSample(timestampSec: Long, bpm: Double, offsetSec: Int, workout: Boolean) {
            // Workouts are ingested first. Preserve measured extrema without overweighting
            // a dense workout stream relative to one-minute background readings.
            val minute = hrByEpochMinute.getOrPut(timestampSec / 60L) {
                HeartMinute(LocalCalendarMath.localFiveMinSlot(timestampSec, offsetSec), workout)
            }
            if (minute.workout && !workout) return
            minute.sum += bpm
            minute.count++
            minBpm = minOf(minBpm, bpm.roundToInt())
            maxBpm = maxOf(maxBpm, bpm.roundToInt())
        }

        private fun heartRateCurve(): List<Int> {
            if (hrByEpochMinute.isEmpty()) return emptyList()
            val sums = DoubleArray(LocalCalendarMath.HR_SLOTS_PER_DAY)
            val counts = IntArray(sums.size)
            for (minute in hrByEpochMinute.values) {
                sums[minute.slot] += minute.mean
                counts[minute.slot]++
            }
            return List(sums.size) { if (counts[it] == 0) 0 else (sums[it] / counts[it]).roundToInt() }
        }

        fun buildPacketOrNull(oxygen: List<TimedSpo2>): DailyPacket? {
            val sleep = aggregateSleep(sleepSessions)
            val heartSummary = buildHeartSummary(sleep)
            val oxygenSummary = buildOxygenSummary(sleep.stages, oxygen)
            val activitySummary = buildActivitySummary()
            val temperatureSummary = buildTemperatureSummary()
            val stressPoints = stressSamples.map { (min, sample) ->
                StressPoint(min, requireNotNull(sample.value).toInt(), DailyMetrics.optionalInt(sample, 1..4))
            }.sortedBy { it.min }

            val spo2Points = spo2Samples
                .groupBy { it.minOfDay }
                .map { (minOfDay, list) -> Spo2Point(min = minOfDay, pct = list.minOf { it.pct }) }
                .sortedBy { it.min }

            val steps1hList = roundedHours(stepsByHour)
            val kcal1hList = roundedHours(kcalByHour)

            val packet = DailyPacket(
                date = date,
                tzOffsetMin = tzOffsetMin,
                updatedAt = maxObservedAtSec,
                summary = DailySummary(
                    sleep = sleep.summary?.let { if (it.wakeTimeSec != null) it.copy(score = sleepScore) else it },
                    heart = heartSummary,
                    oxygen = oxygenSummary,
                    stress = buildStressSummary(stressPoints),
                    activity = activitySummary,
                    temperature = temperatureSummary,
                    workouts = workouts.sortedBy { it.startSec },
                    body = bodySpots.sortedBy { it.timeSec },
                    bloodPressure = bpSpots.sortedBy { it.timeSec },
                ),
                series = DailySeries(
                    hr5m = heartRateCurve(),
                    spo2Pts = spo2Points,
                    stressPts = stressPoints,
                    steps1h = steps1hList,
                    kcal1h = kcal1hList,
                    sleepStages = sleep.stages,
                ),
            )
            return packet.takeIf { it.hasAnyData() }
        }

        private fun buildStressSummary(points: List<StressPoint>): StressSummary? {
            if (points.isEmpty()) return stressReport
            return stressReport?.copy(sampleCount = points.size) ?: StressSummary(
                avgScore = points.map { it.score }.average().roundToInt(),
                minScore = points.minOf { it.score },
                maxScore = points.maxOf { it.score },
                sampleCount = points.size,
            )
        }

        private fun buildHeartSummary(sleep: DaySleep): HeartSummary? {
            val bpms = hrByEpochMinute.values
            // Standalone HRV samples represent overnight averages, not measured extrema.
            val hrvAvg = sleep.avgHrv ?: hrvSamples.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
            val hrvMin = sleep.minHrv
            val hrvMax = sleep.maxHrv
            if (bpms.isEmpty() && restingBpm == null && hrvAvg == null && hrvMin == null && hrvMax == null) return null
            return HeartSummary(
                restingBpm = restingBpm,
                avgBpm = if (bpms.isEmpty()) null else (bpms.sumOf { it.mean } / bpms.size).roundToInt(),
                minBpm = minBpm.takeIf { bpms.isNotEmpty() },
                maxBpm = maxBpm.takeIf { bpms.isNotEmpty() },
                sampleCount = bpms.size,
                hrvAvgMs = hrvAvg,
                hrvMinMs = hrvMin,
                hrvMaxMs = hrvMax,
            )
        }

        private fun buildOxygenSummary(stages: List<SleepStageSpan>, all: List<TimedSpo2>): OxygenSummary? {
            val asleep = stages.filter { !it.nap && it.asleep }
            val sleepMin = if (asleep.isEmpty()) null else all.asSequence()
                .filter { it.timestampSec >= asleep.first().startSec && it.timestampSec < asleep.last().endSec }
                .filter { sample -> asleep.any { sample.timestampSec in it.startSec until it.endSec } }
                .minOfOrNull { it.pct }
            if (spo2Samples.isEmpty() && sleepMin == null) return null
            return OxygenSummary(
                avgPct = spo2Samples.takeIf { it.isNotEmpty() }?.map { it.pct }?.average()?.roundToInt(),
                minPct = spo2Samples.minOfOrNull { it.pct },
                maxPct = spo2Samples.maxOfOrNull { it.pct },
                sleepMinPct = sleepMin,
                sampleCount = spo2Samples.size,
            )
        }

        private fun roundedHours(hours: DoubleArray): List<Int> {
            if (hours.none { it > 0.0 }) return emptyList()
            var total = 0.0
            return hours.map { amount ->
                val before = total.roundToInt()
                total += amount
                total.roundToInt() - before
            }
        }

        private fun buildActivitySummary(): ActivitySummary? {
            val steps = stepsByHour.sum().takeIf { it > 0.0 }?.roundToInt()
            val distM = distanceMetersTotal.takeIf { it > 0.0 }?.roundToInt()
            val kcal = kcalByHour.sum().takeIf { it > 0.0 }?.roundToInt()
            if (steps == null && distM == null && kcal == null && vo2Max == null && standCount == null) return null
            return ActivitySummary(
                steps = steps,
                distanceM = distM,
                activeKcal = kcal,
                vo2Max = vo2Max,
                stepsGoal = stepsGoal.takeIf { steps != null },
                activeKcalGoal = kcalGoal.takeIf { kcal != null },
                standCount = standCount,
                standGoal = standGoal,
            )
        }

        private fun buildTemperatureSummary(): TemperatureSummary? {
            if (bodyTemps.isEmpty() && skinTemps.isEmpty()) return null
            return TemperatureSummary(
                bodyAvgC = bodyTemps.takeIf { it.isNotEmpty() }?.average()?.let(LocalCalendarMath::round2),
                bodyMaxC = bodyTemps.maxOrNull()?.let(LocalCalendarMath::round2),
                skinAvgC = skinTemps.takeIf { it.isNotEmpty() }?.average()?.let(LocalCalendarMath::round2),
                skinMinC = skinTemps.minOrNull()?.let(LocalCalendarMath::round2),
                skinMaxC = skinTemps.maxOrNull()?.let(LocalCalendarMath::round2),
            )
        }
    }
}
