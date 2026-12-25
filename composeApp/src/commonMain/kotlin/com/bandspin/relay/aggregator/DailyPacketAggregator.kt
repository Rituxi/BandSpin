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
import com.bandspin.relay.model.SleepSummary
import com.bandspin.relay.model.Spo2Point
import com.bandspin.relay.model.TemperatureSummary
import com.bandspin.relay.model.WearableSyncSchema
import com.bandspin.relay.model.WorkoutBrief
import com.bandspin.relay.util.LocalCalendarMath
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SleepStage
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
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

    /** 上游 `health_record` 表中可能出现的全部 29 个细分存储指标键。 */
    val ALL_STORE_METRICS: List<String> = buildList {
        add(MetricKeys.HEART_RATE)
        add(MetricKeys.RESTING_HEART_RATE)
        add(MetricKeys.SLEEP)
        add(MetricKeys.HRV)
        add(MetricKeys.STEPS)
        add(MetricKeys.DISTANCE)
        add(MetricKeys.ACTIVE_CALORIES)
        add(MetricKeys.SPO2)
        add(MetricKeys.WORKOUTS)
        add(MetricKeys.VO2_MAX)
        addAll(CloudRecordMapper.familyMetrics(MetricKeys.TEMPERATURE))
        addAll(CloudRecordMapper.familyMetrics(MetricKeys.BLOOD_PRESSURE))
        addAll(CloudRecordMapper.familyMetrics(MetricKeys.WEIGHT))
    }.distinct()

    private const val QUERY_BACKWARD_MARGIN_SEC: Long = 48L * 3_600L
    private const val QUERY_FORWARD_MARGIN_SEC: Long = 24L * 3_600L
    private const val NAP_MAX_DURATION_MIN: Int = 180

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
    ): List<DailyPacket> {
        if (records.isEmpty()) return emptyList()
        val fallbackOffsetSec = fallbackTzOffsetMin * LocalCalendarMath.SECONDS_PER_MINUTE
        val buckets = HashMap<String, DayAccumulator>()

        fun bucketFor(date: String, tzOffsetSec: Int, observedAt: Long): DayAccumulator {
            val acc = buckets.getOrPut(date) { DayAccumulator(date, tzOffsetSec / 60) }
            acc.touch(tzOffsetSec / 60, observedAt)
            return acc
        }

        val byFamily = records.groupBy { CloudRecordMapper.familyOf(it.metric) }

        ingestWorkouts(byFamily[MetricKeys.WORKOUTS].orEmpty(), fallbackOffsetSec, ::bucketFor)
        ingestSleep(byFamily[MetricKeys.SLEEP].orEmpty(), fallbackOffsetSec, ::bucketFor)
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

        return buckets.values
            .filter { acc ->
                (fromDateInclusive == null || acc.date >= fromDateInclusive) &&
                    (toDateInclusive == null || acc.date <= toDateInclusive)
            }
            .mapNotNull { it.buildPacketOrNull() }
            .sortedBy { it.date }
    }

    private fun ingestWorkouts(
        records: List<LocalHealthRecord>,
        fallbackOffsetSec: Int,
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
            acc.workouts += toWorkoutBrief(session)

            // 将锻炼期间的逐秒心率按分钟降采样合入对应自然日的分钟级心率池（支持跨零点夜跑无缝归属）
            val perMinuteBpm = HashMap<Long, MutableList<Double>>()
            for (sample in session.heartRateSeries) {
                if (sample.value in 30.0..250.0) {
                    perMinuteBpm.getOrPut(sample.timeSec / 60L) { ArrayList() }.add(sample.value)
                }
            }
            for ((minuteEpoch, values) in perMinuteBpm) {
                val minuteSec = minuteEpoch * 60L
                val sampleDate = LocalCalendarMath.epochSecondsToLocalDate(minuteSec, offsetSec)
                val bpm = values.average().roundToInt()
                bucketFor(sampleDate, offsetSec, record.observedAtSeconds)
                    .addHeartRateMinuteSample(minuteSec, bpm, offsetSec)
            }
        }
    }

    private fun toWorkoutBrief(session: WorkoutSession): WorkoutBrief {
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
            distanceM = session.distanceMeters?.takeIf { it > 0.0 }?.roundToInt(),
            activeKcal = session.caloriesKcal?.takeIf { it > 0.0 }?.roundToInt(),
            steps = session.totalSteps?.takeIf { it > 0 },
            avgHrBpm = session.avgHeartRateBpm?.takeIf { it > 0 },
            maxHrBpm = session.maxHeartRateBpm?.takeIf { it > 0 },
            minHrBpm = session.minHeartRateBpm?.takeIf { it > 0 },
            avgPaceSecKm = session.avgPaceSecPerKm?.takeIf { it > 0.0 }?.roundToInt(),
            avgCadenceSpm = session.avgCadenceSpm?.takeIf { it > 0.0 }?.roundToInt(),
            elevationGainM = session.elevationGainM?.takeIf { it > 0.0 }?.roundToInt(),
            vo2Max = session.vo2Max?.takeIf { it > 0.0 }?.let(LocalCalendarMath::round1),
            trainEffect = session.trainEffect?.takeIf { it > 0.0 }?.let(LocalCalendarMath::round1),
            trainLoad = session.trainLoad?.takeIf { it > 0.0 }?.roundToInt(),
            recoverMin = session.recoverMinutes?.takeIf { it > 0 },
            hrZonesSec = if (zones.any { it > 0 }) zones else emptyList(),
        )
    }

    private fun ingestSleep(
        records: List<LocalHealthRecord>,
        fallbackOffsetSec: Int,
        bucketFor: (String, Int, Long) -> DayAccumulator,
    ) {
        for (record in records) {
            val session = CloudRecordMapper.toSleepSessions(listOf(record)).singleOrNull() ?: continue
            if (session.endTime <= session.startTime) continue
            val offsetSec = resolveOffsetSecondsFromMiUnits(
                session.tzIn15Min ?: record.timezoneQuarterHours,
                fallbackOffsetSec,
            )
            // 睡眠统一归属到醒来时刻（endTime）所在的本地自然日
            val wakeDate = LocalCalendarMath.epochSecondsToLocalDate(session.endTime, offsetSec)
            val acc = bucketFor(wakeDate, offsetSec, record.observedAtSeconds)
            acc.sleepSessions += AttributedSleep(session, offsetSec)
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
            val bpm = record.value?.roundToInt()?.takeIf { it in 30..250 } ?: continue
            val offsetSec = resolveOffsetSecondsFromMiUnits(record.timezoneQuarterHours, fallbackOffsetSec)
            val date = LocalCalendarMath.epochSecondsToLocalDate(record.timestampSeconds, offsetSec)
            bucketFor(date, offsetSec, record.observedAtSeconds)
                .addHeartRateMinuteSample(record.timestampSeconds, bpm, offsetSec)
        }

        for (record in rhrRecords) {
            val rhr = record.value?.roundToInt()?.takeIf { it in 30..200 } ?: continue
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
            distributeIntervalByHour(record, total, fallbackOffsetSec, bucketFor) { acc, hour, share ->
                acc.stepsTotal += share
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
                acc.activeKcalTotal += share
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
            val ratio = (sliceEnd - cursor).toDouble() / totalSpan
            val date = LocalCalendarMath.epochSecondsToLocalDate(cursor, offsetSec)
            val hour = LocalCalendarMath.localHourOfDay(cursor, offsetSec)
            val acc = bucketFor(date, offsetSec, record.observedAtSeconds)
            onSlice(acc, hour, amount * ratio)
            cursor = sliceEnd
        }
    }

    private fun ingestTemperature(
        records: List<LocalHealthRecord>,
        fallbackOffsetSec: Int,
        bucketFor: (String, Int, Long) -> DayAccumulator,
    ) {
        for (sample in CloudRecordMapper.toTemperatureSamples(records)) {
            val offsetSec = resolveOffsetSecondsFromMiUnits(sample.tzIn15Min, fallbackOffsetSec)
            val date = LocalCalendarMath.epochSecondsToLocalDate(sample.timestamp, offsetSec)
            val acc = bucketFor(date, offsetSec, 0L)
            sample.bodyCelsius?.takeIf { it in 30.0..45.0 }?.let { acc.bodyTemps += it }
            sample.skinCelsius?.takeIf { it in 15.0..45.0 }?.let { acc.skinTemps += it }
        }
        for (record in records) {
            val offsetSec = resolveOffsetSecondsFromMiUnits(record.timezoneQuarterHours, fallbackOffsetSec)
            val date = LocalCalendarMath.epochSecondsToLocalDate(record.timestampSeconds, offsetSec)
            bucketFor(date, offsetSec, record.observedAtSeconds)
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

    private data class AttributedSleep(
        val session: SleepSession,
        val offsetSec: Int,
    )

    private data class TimedSpo2(
        val timestampSec: Long,
        val minOfDay: Int,
        val pct: Int,
    )

    private class DayAccumulator(
        val date: String,
        var tzOffsetMin: Int,
    ) {
        var maxObservedAtSec: Long = 0L

        val sleepSessions = ArrayList<AttributedSleep>()
        val hrByEpochMinute = HashMap<Long, Int>()
        val hr5mSum = IntArray(LocalCalendarMath.HR_SLOTS_PER_DAY)
        val hr5mCount = IntArray(LocalCalendarMath.HR_SLOTS_PER_DAY)
        var restingBpm: Int? = null
        var latestRhrTimestamp: Long = Long.MIN_VALUE
        val hrvSamples = ArrayList<Double>()

        val spo2Samples = ArrayList<TimedSpo2>()

        var stepsTotal: Double = 0.0
        var distanceMetersTotal: Double = 0.0
        var activeKcalTotal: Double = 0.0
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

        fun addHeartRateMinuteSample(timestampSec: Long, bpm: Int, offsetSec: Int) {
            val epochMinute = timestampSec / 60L
            // 若同一分钟既有背景心率又有锻炼降采样心率，保留最新/首次写入并同步更新 5 分钟分桶
            if (epochMinute in hrByEpochMinute) return
            hrByEpochMinute[epochMinute] = bpm
            val slot = LocalCalendarMath.localFiveMinSlot(timestampSec, offsetSec)
            hr5mSum[slot] += bpm
            hr5mCount[slot] += 1
        }

        fun buildPacketOrNull(): DailyPacket? {
            val (sleepSummary, sleepStageSpans, sleepHrvTriple) = buildSleepOutputs()
            val heartSummary = buildHeartSummary(sleepHrvTriple)
            val oxygenSummary = buildOxygenSummary(sleepSummary)
            val activitySummary = buildActivitySummary()
            val temperatureSummary = buildTemperatureSummary()

            val hr5mList = if (hrByEpochMinute.isEmpty()) {
                emptyList()
            } else {
                List(LocalCalendarMath.HR_SLOTS_PER_DAY) { idx ->
                    val cnt = hr5mCount[idx]
                    if (cnt == 0) 0 else (hr5mSum[idx].toDouble() / cnt).roundToInt()
                }
            }

            val spo2Points = spo2Samples
                .groupBy { it.minOfDay }
                .map { (minOfDay, list) -> Spo2Point(min = minOfDay, pct = list.minOf { it.pct }) }
                .sortedBy { it.min }

            val roundedSteps = stepsTotal.roundToInt()
            val steps1hList = if (roundedSteps <= 0) {
                emptyList()
            } else {
                stepsByHour.map { it.roundToInt() }
            }

            val roundedKcal = activeKcalTotal.roundToInt()
            val kcal1hList = if (roundedKcal <= 0) {
                emptyList()
            } else {
                kcalByHour.map { it.roundToInt() }
            }

            val packet = DailyPacket(
                date = date,
                tzOffsetMin = tzOffsetMin,
                updatedAt = maxObservedAtSec,
                summary = DailySummary(
                    sleep = sleepSummary,
                    heart = heartSummary,
                    oxygen = oxygenSummary,
                    activity = activitySummary,
                    temperature = temperatureSummary,
                    workouts = workouts.sortedBy { it.startSec },
                    body = bodySpots.sortedBy { it.timeSec },
                    bloodPressure = bpSpots.sortedBy { it.timeSec },
                ),
                series = DailySeries(
                    hr5m = hr5mList,
                    spo2Pts = spo2Points,
                    steps1h = steps1hList,
                    kcal1h = kcal1hList,
                    sleepStages = sleepStageSpans,
                ),
            )
            return packet.takeIf { it.hasAnyData() }
        }

        private fun buildSleepOutputs(): Triple<SleepSummary?, List<SleepStageSpan>, Triple<Int?, Int?, Int?>> {
            if (sleepSessions.isEmpty()) {
                return Triple(null, emptyList(), Triple(null, null, null))
            }
            val unique = sleepSessions.distinctBy { it.session.startTime to it.session.endTime }
                .sortedBy { it.session.startTime }

            val daytimeNaps = ArrayList<SleepSession>()
            val nightCandidates = ArrayList<SleepSession>()
            for (item in unique) {
                val s = item.session
                val spanMin = ((s.endTime - s.startTime) / 60L).toInt()
                val wakeHour = LocalCalendarMath.localHourOfDay(s.endTime, item.offsetSec)
                if (wakeHour in 12..21 && spanMin < NAP_MAX_DURATION_MIN) {
                    daytimeNaps += s
                } else {
                    nightCandidates += s
                }
            }

            val napMin = daytimeNaps.sumOf { computeSessionAsleepMin(it) }
            val napCount = daytimeNaps.size

            val allStageSpans = unique.flatMap { normalizeSleepStages(it.session) }
                .sortedBy { it.startSec }

            if (nightCandidates.isEmpty()) {
                val napOnlySummary = SleepSummary(
                    totalMin = 0,
                    inBedMin = 0,
                    napMin = napMin,
                    napCount = napCount,
                )
                return Triple(napOnlySummary, allStageSpans, Triple(null, null, null))
            }

            var deepSec = 0L
            var lightSec = 0L
            var remSec = 0L
            var awakeSec = 0L
            var coarseAsleepMin = 0
            var stageCount = 0
            for (s in nightCandidates) {
                if (s.stages.isEmpty()) {
                    coarseAsleepMin += computeSessionAsleepMin(s)
                } else {
                    stageCount += s.stages.size
                    for (st in s.stages) {
                        val dur = (st.endTime - st.startTime).coerceAtLeast(0L)
                        when (mapMiSleepStage(st.stage)) {
                            WearableSyncSchema.SLEEP_STAGE_DEEP -> deepSec += dur
                            WearableSyncSchema.SLEEP_STAGE_LIGHT -> lightSec += dur
                            WearableSyncSchema.SLEEP_STAGE_REM -> remSec += dur
                            WearableSyncSchema.SLEEP_STAGE_AWAKE -> awakeSec += dur
                        }
                    }
                }
            }
            val deepMin = ((deepSec + 30L) / 60L).toInt()
            val lightMin = ((lightSec + 30L) / 60L).toInt()
            val remMin = ((remSec + 30L) / 60L).toInt()
            val awakeMin = ((awakeSec + 30L) / 60L).toInt()
            val totalAsleepMin = deepMin + lightMin + remMin + coarseAsleepMin

            val bedSec = nightCandidates.minOf {
                if (it.inBedStart in 1L..it.startTime) it.inBedStart else it.startTime
            }
            val wakeSec = nightCandidates.maxOf {
                if (it.inBedEnd >= it.endTime) it.inBedEnd else it.endTime
            }
            val inBedSpanMin = max(totalAsleepMin + awakeMin, ((wakeSec - bedSec) / 60L).toInt())

            val hrvAvg = nightCandidates.mapNotNull { it.avgHrvMs }.takeIf { it.isNotEmpty() }
                ?.average()?.roundToInt()
            val hrvMin = nightCandidates.mapNotNull { it.minHrvMs }.minOrNull()
            val hrvMax = nightCandidates.mapNotNull { it.maxHrvMs }.maxOrNull()

            val summary = SleepSummary(
                totalMin = totalAsleepMin,
                inBedMin = inBedSpanMin,
                deepMin = deepMin,
                lightMin = lightMin,
                remMin = remMin,
                awakeMin = awakeMin,
                bedTimeSec = bedSec,
                wakeTimeSec = wakeSec,
                stageCount = stageCount,
                napMin = napMin,
                napCount = napCount,
            )
            return Triple(summary, allStageSpans, Triple(hrvAvg, hrvMin, hrvMax))
        }

        private fun buildHeartSummary(sleepHrv: Triple<Int?, Int?, Int?>): HeartSummary? {
            val bpms = hrByEpochMinute.values
            val hrvAvg = sleepHrv.first ?: hrvSamples.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
            val hrvMin = sleepHrv.second ?: hrvSamples.minOrNull()?.roundToInt()
            val hrvMax = sleepHrv.third ?: hrvSamples.maxOrNull()?.roundToInt()

            if (bpms.isEmpty() && restingBpm == null && hrvAvg == null) return null
            return HeartSummary(
                restingBpm = restingBpm,
                avgBpm = bpms.takeIf { it.isNotEmpty() }?.average()?.roundToInt(),
                minBpm = bpms.minOrNull(),
                maxBpm = bpms.maxOrNull(),
                sampleCount = bpms.size,
                hrvAvgMs = hrvAvg,
                hrvMinMs = hrvMin,
                hrvMaxMs = hrvMax,
            )
        }

        private fun buildOxygenSummary(sleepSummary: SleepSummary?): OxygenSummary? {
            if (spo2Samples.isEmpty()) return null
            val bedSec = sleepSummary?.bedTimeSec
            val wakeSec = sleepSummary?.wakeTimeSec
            val sleepMin = if (bedSec != null && wakeSec != null && wakeSec > bedSec) {
                spo2Samples.filter { it.timestampSec in bedSec..wakeSec }.minOfOrNull { it.pct }
            } else {
                null
            }
            return OxygenSummary(
                avgPct = spo2Samples.map { it.pct }.average().roundToInt(),
                minPct = spo2Samples.minOf { it.pct },
                maxPct = spo2Samples.maxOf { it.pct },
                sleepMinPct = sleepMin,
                sampleCount = spo2Samples.size,
            )
        }

        private fun buildActivitySummary(): ActivitySummary? {
            val steps = stepsTotal.roundToInt()
            val distM = distanceMetersTotal.roundToInt()
            val kcal = activeKcalTotal.roundToInt()
            if (steps <= 0 && distM <= 0 && kcal <= 0 && vo2Max == null) return null
            return ActivitySummary(
                steps = steps,
                distanceM = distM,
                activeKcal = kcal,
                vo2Max = vo2Max,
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

    private fun computeSessionAsleepMin(session: SleepSession): Int {
        if (session.stages.isEmpty()) {
            return ((session.endTime - session.startTime) / 60L).toInt().coerceAtLeast(0)
        }
        var asleepSec = 0L
        for (st in session.stages) {
            if (mapMiSleepStage(st.stage) != WearableSyncSchema.SLEEP_STAGE_AWAKE) {
                asleepSec += (st.endTime - st.startTime).coerceAtLeast(0L)
            }
        }
        return ((asleepSec + 30L) / 60L).toInt()
    }

    private fun normalizeSleepStages(session: SleepSession): List<SleepStageSpan> {
        if (session.stages.isEmpty()) {
            return listOf(
                SleepStageSpan(
                    startSec = session.startTime,
                    endSec = session.endTime,
                    stage = WearableSyncSchema.SLEEP_STAGE_LIGHT,
                ),
            )
        }
        return session.stages
            .filter { it.endTime > it.startTime }
            .sortedBy { it.startTime }
            .map { st: SleepStage ->
                SleepStageSpan(
                    startSec = st.startTime,
                    endSec = st.endTime,
                    stage = mapMiSleepStage(st.stage),
                )
            }
    }

    private fun mapMiSleepStage(miStage: Int): Int = when (miStage) {
        2 -> WearableSyncSchema.SLEEP_STAGE_DEEP
        3 -> WearableSyncSchema.SLEEP_STAGE_LIGHT
        4 -> WearableSyncSchema.SLEEP_STAGE_REM
        5, 1, 0 -> WearableSyncSchema.SLEEP_STAGE_AWAKE
        else -> WearableSyncSchema.SLEEP_STAGE_LIGHT
    }
}
