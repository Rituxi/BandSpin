package com.bandspin.relay

import com.bandspin.relay.aggregator.DailyPacketAggregator
import com.bandspin.relay.ledger.DeliveryLedgerStore
import com.bandspin.relay.ledger.PersistedRelayData
import com.bandspin.relay.ledger.RelayLedgerBackend
import com.bandspin.relay.model.DailyPacket
import com.bandspin.relay.model.DailySummary
import com.bandspin.relay.model.WearableSyncBatch
import com.bandspin.relay.model.WearableSyncSchema
import com.bandspin.relay.token.ConnectionTokenCodec
import com.bandspin.relay.token.ParsedConnectionToken
import com.bandspin.relay.util.Sha256
import com.bandspin.relay.util.gzipCompressOrNull
import com.bettermifitness.sync.data.api.ActiveCaloriesSample
import com.bettermifitness.sync.data.api.BloodPressureSample
import com.bettermifitness.sync.data.api.DistanceSample
import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.HrvSample
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SleepStage
import com.bettermifitness.sync.data.api.SpO2Sample
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.api.TemperatureSample
import com.bettermifitness.sync.data.api.Vo2MaxSample
import com.bettermifitness.sync.data.api.WeightMeasurement
import com.bettermifitness.sync.data.api.WorkoutRoutePoint
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.api.WorkoutTimedSample
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.localstore.LocalHealthRecord
import com.bettermifitness.sync.sync.MetricKeys
import com.bettermifitness.sync.sync.SyncMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject

class WearableRelayArchitectureTest {

    // 2026-05-10 00:00:00 +08:00 (UTC+8 = 32 * 15min) -> 1778342400 UTC
    private val tzUtcPlus8QuarterHours = 32
    private val dayStartUtc = 1_778_342_400L

    @Test
    fun sha256_matches_nist_vectors() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Sha256.hex(""),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256.hex("abc"),
        )
    }

    @Test
    fun connection_token_codec_roundtrips_bs1_and_extracts_url_secrets_without_hardcoded_domains() {
        val token = ConnectionTokenCodec.encodeBs1Token(
            endpointUrl = "https://relay.example.org/v1/wearable/ingest",
            bearerKey = "sec_987654321",
        )
        assertTrue(token.startsWith("bs1_"))
        assertTrue(ConnectionTokenCodec.looksLikeClipboardCandidate(token))

        val parsed = ConnectionTokenCodec.parse(token)
        val remote = assertIs<ParsedConnectionToken.RemoteEndpoint>(parsed)
        assertEquals("https://relay.example.org/v1/wearable/ingest", remote.endpointUrl)
        assertEquals("sec_987654321", remote.bearerToken)
        assertEquals("relay.example.org", remote.maskedLabel)

        val directWithFragment = ConnectionTokenCodec.parse(
            "https://worker.custom-domain.dev/ingest#k=frag_secret_123",
        )
        val directRemote = assertIs<ParsedConnectionToken.RemoteEndpoint>(directWithFragment)
        assertEquals("https://worker.custom-domain.dev/ingest", directRemote.endpointUrl)
        assertEquals("frag_secret_123", directRemote.bearerToken)
        val legacyPrefixSecret = ConnectionTokenCodec.parse(
            "https://worker.custom-domain.dev/ingest#k=stw_custom_receiver_key",
        )
        assertEquals(
            "stw_custom_receiver_key",
            assertIs<ParsedConnectionToken.RemoteEndpoint>(legacyPrefixSecret).bearerToken,
        )

        val preview = ConnectionTokenCodec.parse("sync_k9x2p4v7r1n8m4q")
        assertIs<ParsedConnectionToken.LocalPreview>(preview)

        // 拒绝明文公网 HTTP 与小米登录回调链接误判
        assertNull(ConnectionTokenCodec.parse("http://insecure.example.com/ingest"))
        assertNull(
            ConnectionTokenCodec.parse("https://trusted.example.org@evil.example.net/ingest"),
        )
        assertNull(
            ConnectionTokenCodec.parse("https://trusted.example.org:443@evil.example.net/ingest"),
        )
        assertNull(ConnectionTokenCodec.parse("http://127.0.0.1:8787/ingest"))
        assertNull(ConnectionTokenCodec.parse("https:///path"))
        assertNull(ConnectionTokenCodec.parse("https://sts-hlth.io.mi.com/healthapp/sts?d=device123"))
        assertFalse(ConnectionTokenCodec.looksLikeClipboardCandidate("https://example.org/article"))
        assertIs<ParsedConnectionToken.LocalPreview>(ConnectionTokenCodec.parse("sync_123456"))
        assertFalse(
            ConnectionTokenCodec.looksLikeClipboardCandidate(
                "https://sts-hlth.io.mi.com/healthapp/sts?d=device123",
            ),
        )
    }

    @Test
    fun aggregator_attributes_overnight_sleep_to_wakeup_date_and_separates_daytime_naps() {
        // 前一晚 23:30 入睡 -> 当日 07:10 醒来（应归属到 2026-05-10 主睡眠）
        val bedStart = dayStartUtc - 30 * 60L
        val wakeEnd = dayStartUtc + (7 * 60 + 10) * 60L
        val mainSleep = SleepSession(
            startTime = bedStart,
            endTime = wakeEnd,
            stages = listOf(
                SleepStage(bedStart, bedStart + 90 * 60L, stage = 2), // Deep 90m
                SleepStage(bedStart + 90 * 60L, bedStart + 330 * 60L, stage = 3), // Light 240m
                SleepStage(bedStart + 330 * 60L, bedStart + 440 * 60L, stage = 4), // REM 110m
                SleepStage(bedStart + 440 * 60L, wakeEnd, stage = 5), // Awake 20m
            ),
            avgHrvMs = 54,
            minHrvMs = 39,
            maxHrvMs = 76,
            tzIn15Min = tzUtcPlus8QuarterHours,
        )

        // 当日 13:15 ~ 13:55 午睡 40 分钟（应单独计入 napMin / napCount）
        val napStart = dayStartUtc + (13 * 60 + 15) * 60L
        val napEnd = napStart + 40 * 60L
        val afternoonNap = SleepSession(
            startTime = napStart,
            endTime = napEnd,
            stages = listOf(SleepStage(napStart, napEnd, stage = 3)),
            tzIn15Min = tzUtcPlus8QuarterHours,
        )

        val records = CloudRecordMapper.sleep(
            sessions = listOf(mainSleep, afternoonNap),
            observedAtSeconds = wakeEnd + 60L,
            ingestRunId = "run-1",
            source = SyncMethod.MI_CLOUD,
        )

        val packets = DailyPacketAggregator.aggregateRecords(
            records = records,
            fallbackTzOffsetMin = 480,
        )
        assertEquals(1, packets.size)
        val day = packets.single()
        assertEquals("2026-05-10", day.date)
        assertEquals(480, day.tzOffsetMin)

        val sleep = assertNotNull(day.summary.sleep)
        assertEquals(440, sleep.totalMin)
        assertEquals(90, sleep.deepMin)
        assertEquals(240, sleep.lightMin)
        assertEquals(110, sleep.remMin)
        assertEquals(20, sleep.awakeMin)
        assertEquals(40, sleep.napMin)
        assertEquals(1, sleep.napCount)
        assertEquals(5, day.series.sleepStages.size)
        assertTrue(day.series.sleepStages.last().nap)
        assertEquals(WearableSyncSchema.SLEEP_STAGE_DEEP, day.series.sleepStages.first().stage)

        val heart = assertNotNull(day.summary.heart)
        assertEquals(54, heart.hrvAvgMs)
        assertEquals(39, heart.hrvMinMs)
        assertEquals(76, heart.hrvMaxMs)
    }

    private fun allFamilyRecords(): List<LocalHealthRecord> {
        val observed = dayStartUtc + 72_000L

        // 1. 心率（含被锻炼抑制的背景心率标记应自动跳过）+ 静息心率 + 血氧
        val normalHr = CloudRecordMapper.heartRate(
            samples = listOf(
                HeartRateSample(dayStartUtc + 8 * 3_600L, 68, tzUtcPlus8QuarterHours),
                HeartRateSample(dayStartUtc + 8 * 3_600L + 120L, 72, tzUtcPlus8QuarterHours),
            ),
            observedAtSeconds = observed,
            ingestRunId = null,
            source = SyncMethod.MI_CLOUD,
        )
        val suppressedHr = CloudRecordMapper.heartRate(
            samples = listOf(
                HeartRateSample(dayStartUtc + 18 * 3_600L, 199, tzUtcPlus8QuarterHours),
            ),
            observedAtSeconds = observed,
            ingestRunId = null,
            source = SyncMethod.MI_CLOUD,
        ).map { it.copy(flags = CloudRecordMapper.FLAG_SUPPRESSED_BY_WORKOUT_HR) }

        val rhr = CloudRecordMapper.restingHeartRate(
            samples = listOf(HeartRateSample(dayStartUtc + 7 * 3_600L, 56, tzUtcPlus8QuarterHours)),
            observedAtSeconds = observed,
            ingestRunId = null,
            source = SyncMethod.MI_CLOUD,
        )
        val spo2 = CloudRecordMapper.spo2(
            samples = listOf(
                SpO2Sample(dayStartUtc + 2 * 3_600L, 96, tzUtcPlus8QuarterHours),
                SpO2Sample(dayStartUtc + 10 * 3_600L, 99, tzUtcPlus8QuarterHours),
            ),
            observedAtSeconds = observed,
            ingestRunId = null,
            source = SyncMethod.MI_CLOUD,
        )

        // 2. 步数、距离、活动千卡、VO2Max、体温/皮温
        val steps = CloudRecordMapper.steps(
            records = listOf(
                StepsRecord(
                    date = (dayStartUtc + 9 * 3_600L).toString(),
                    steps = 4_200,
                    tzIn15Min = tzUtcPlus8QuarterHours,
                ),
            ),
            observedAtSeconds = observed,
            ingestRunId = null,
            source = SyncMethod.MI_CLOUD,
        )
        val dist = CloudRecordMapper.distance(
            samples = listOf(
                DistanceSample(
                    startTime = dayStartUtc + 9 * 3_600L,
                    endTime = dayStartUtc + 9 * 3_600L + 899L,
                    meters = 3_150.4,
                    tzIn15Min = tzUtcPlus8QuarterHours,
                ),
            ),
            observedAtSeconds = observed,
            ingestRunId = null,
            source = SyncMethod.MI_CLOUD,
        )
        val kcal = CloudRecordMapper.activeCalories(
            samples = listOf(
                ActiveCaloriesSample(
                    startTime = dayStartUtc + 9 * 3_600L,
                    endTime = dayStartUtc + 9 * 3_600L + 899L,
                    kilocalories = 215.6,
                    tzIn15Min = tzUtcPlus8QuarterHours,
                ),
            ),
            observedAtSeconds = observed,
            ingestRunId = null,
            source = SyncMethod.MI_CLOUD,
        )
        val vo2 = CloudRecordMapper.vo2Max(
            samples = listOf(Vo2MaxSample(dayStartUtc + 19 * 3_600L, 47.3, tzUtcPlus8QuarterHours)),
            observedAtSeconds = observed,
            ingestRunId = null,
            source = SyncMethod.MI_CLOUD,
        )
        val temp = CloudRecordMapper.temperature(
            samples = listOf(
                TemperatureSample(
                    timestamp = dayStartUtc + 6 * 3_600L,
                    bodyCelsius = 36.62,
                    skinCelsius = 33.41,
                    tzIn15Min = tzUtcPlus8QuarterHours,
                ),
            ),
            observedAtSeconds = observed,
            ingestRunId = null,
            source = SyncMethod.MI_CLOUD,
        )

        // 3. 体脂秤全量 14 项指标 + 独立穿戴域血压
        val weight = CloudRecordMapper.weight(
            measurements = listOf(
                WeightMeasurement(
                    timestamp = dayStartUtc + 7 * 3_600L + 600L,
                    weightKg = 68.45,
                    bodyFatPercent = 17.8,
                    bmi = 22.1,
                    leanBodyMassKg = 56.26,
                    bodyWaterMassKg = 41.2,
                    bodyWaterPercent = 60.2,
                    muscleMassKg = 53.1,
                    musclePercent = 77.5,
                    boneMassKg = 3.16,
                    basalMetabolismKcal = 1_640.0,
                    visceralFat = 6.0,
                    proteinPercent = 17.3,
                    proteinMassKg = 11.8,
                    fatMassKg = 12.18,
                    tzIn15Min = tzUtcPlus8QuarterHours,
                ),
            ),
            observedAtSeconds = observed,
            ingestRunId = null,
            source = SyncMethod.MI_CLOUD,
        )
        val bp = CloudRecordMapper.bloodPressure(
            samples = listOf(
                BloodPressureSample(
                    timestamp = dayStartUtc + 8 * 3_600L + 300L,
                    systolicMmhg = 118,
                    diastolicMmhg = 76,
                    pulseBpm = 64,
                    tzIn15Min = tzUtcPlus8QuarterHours,
                ),
            ),
            observedAtSeconds = observed,
            ingestRunId = null,
            source = SyncMethod.MI_CLOUD,
        )

        // 4. 含重型 GPS 轨迹与逐秒序列的户外跑步记录（验证 GPS 被完全剔除且锻炼心率被正确降采样）
        val runStart = dayStartUtc + 18 * 3_600L
        val runEnd = runStart + 1_800L
        val heavyRoute = List(600) { idx ->
            WorkoutRoutePoint(
                timeSec = runStart + idx * 3L,
                latitude = 31.2304 + idx * 0.0001,
                longitude = 121.4737 + idx * 0.0001,
                altitudeMeters = 12.0,
            )
        }
        val denseHr = List(180) { idx ->
            WorkoutTimedSample(timeSec = runStart + idx * 10L, value = 152.0)
        }
        val workoutRecord = assertNotNull(
            CloudRecordMapper.workout(
                session = WorkoutSession(
                    startTime = runStart,
                    endTime = runEnd,
                    activityType = "outdoor_running",
                    distanceMeters = 5_020.0,
                    caloriesKcal = 342.0,
                    avgHeartRateBpm = 152,
                    maxHeartRateBpm = 171,
                    totalSteps = 4_890,
                    avgPaceSecPerKm = 358.0,
                    avgCadenceSpm = 174.0,
                    hrZoneAerobicSec = 1_120,
                    hrZoneAnaerobicSec = 420,
                    trainEffect = 3.4,
                    tzIn15Min = tzUtcPlus8QuarterHours,
                    route = heavyRoute,
                    heartRateSeries = denseHr,
                ),
                summaryFingerprint = 12345L,
                complete = true,
                observedAtSeconds = observed,
                ingestRunId = null,
                source = SyncMethod.MI_CLOUD,
            ),
        )

        return normalHr + suppressedHr + rhr + spo2 + steps + dist + kcal +
            vo2 + temp + weight + bp + workoutRecord
    }

    @Test
    fun allFamiliesExcludeGpsAndIncludeWorkoutActivity() {
        val packet = DailyPacketAggregator.aggregateRecords(allFamilyRecords(), fallbackTzOffsetMin = 480).single()
        assertEquals("2026-05-10", packet.date)

        // 验证 288 槽位心率与抑制标记生效（199 BPM 被剔除，08:00 槽位均值 = 70，18:00 槽位 = 152）
        assertEquals(288, packet.series.hr5m.size)
        assertEquals(70, packet.series.hr5m[8 * 12])
        assertEquals(152, packet.series.hr5m[18 * 12])
        assertEquals(56, packet.summary.heart?.restingBpm)

        // 验证步数与热量 24 小时分桶
        assertEquals(9_090, packet.summary.activity?.steps)
        assertEquals(4_200, packet.series.steps1h[9])
        assertEquals(4_890, packet.series.steps1h[18])
        assertEquals(8_170, packet.summary.activity?.distanceM)
        assertEquals(558, packet.summary.activity?.activeKcal)
        assertEquals(558, packet.series.kcal1h.sum())
        assertEquals(47.3, packet.summary.activity?.vo2Max)

        // 验证体脂秤 14 项指标完整重组
        val body = packet.summary.body.single()
        assertEquals(68.45, body.weightKg)
        assertEquals(17.8, body.bodyFatPct)
        assertEquals(53.1, body.muscleMassKg)
        assertEquals(1640, body.bmrKcal)
        assertEquals(11.8, body.proteinMassKg)

        // 验证穿戴血压独立域标记
        val bpSpot = packet.summary.bloodPressure.single()
        assertEquals(118, bpSpot.sysMmhg)
        assertEquals(76, bpSpot.diaMmhg)
        assertEquals(WearableSyncSchema.BP_DOMAIN_WEARABLE, bpSpot.domain)
        assertTrue(""""domain":"wearable"""" in packet.canonicalContentJson())

        // 验证锻炼摘要保留核心指标且彻底剥离重型 GPS 经纬度坐标
        val workout = packet.summary.workouts.single()
        assertEquals("outdoor_running", workout.type)
        assertEquals(5_020, workout.distanceM)
        assertEquals(listOf(0, 0, 1_120, 420, 0), workout.hrZonesSec)

        val jsonText = packet.canonicalContentJson()
        assertFalse("121.4737" in jsonText, "GPS coordinates must never leak into DailyPacket JSON")
        assertTrue(jsonText.encodeToByteArray().size < 2_600)
    }

    @Test
    fun workoutBriefOmitsMeasurementsFromDisabledFamilies() {
        val day = DailyPacketAggregator.aggregateRecords(
            allFamilyRecords(), enabledMetrics = setOf(MetricKeys.WORKOUTS),
        ).single()
        val brief = day.summary.workouts.single()
        assertEquals("outdoor_running", brief.type)
        assertNull(day.summary.heart)
        assertNull(day.summary.activity)
        assertFalse(day.series.hasAnyData())
        assertNull(brief.avgHrBpm)
        assertNull(brief.maxHrBpm)
        assertTrue(brief.hrZonesSec.isEmpty())
        assertNull(brief.distanceM)
        assertNull(brief.avgPaceSecKm)
        assertNull(brief.steps)
        assertNull(brief.avgCadenceSpm)
        assertNull(brief.activeKcal)
    }

    @Test
    fun denseDayRoundTripsInACompactVersionedEnvelope() {
        val observed = dayStartUtc + 72_000L
        val denseRecords = CloudRecordMapper.heartRate(
            List(1440) { HeartRateSample(dayStartUtc + it * 60, 55 + (it * 37 + it / 9) % 53, 32) },
            observed, null, SyncMethod.MI_CLOUD,
        ) + CloudRecordMapper.spo2(
            List(96) { SpO2Sample(dayStartUtc + it * 900, 93 + (it * 23) % 7, 32) },
            observed, null, SyncMethod.MI_CLOUD,
        ) + CloudRecordMapper.sleep(
            listOf(
                SleepSession(
                    dayStartUtc - 3600, dayStartUtc + 7 * 3600,
                    stages = List(48) {
                        val start = dayStartUtc - 3600 + it * 600
                        SleepStage(start, start + 600, 2 + it % 4)
                    },
                    tzIn15Min = 32, avgHrvMs = 51, minHrvMs = 36, maxHrvMs = 74,
                ),
            ),
            observed, null, SyncMethod.MI_CLOUD,
        ) + allFamilyRecords().filterNot { it.metric in setOf(MetricKeys.HEART_RATE, MetricKeys.SPO2) }
        val dense = DailyPacketAggregator.aggregateRecords(denseRecords).single()
        assertEquals(1440, dense.summary.heart?.sampleCount)
        assertEquals(96, dense.series.spo2Pts.size)
        assertEquals(48, dense.series.sleepStages.size)
        val json = WearableSyncSchema.json
        val summaryBytes = json.encodeToString(DailySummary.serializer(), dense.summary).encodeToByteArray()
        val dayBytes = json.encodeToString(DailyPacket.serializer(), dense).encodeToByteArray()
        val batch = WearableSyncBatch(sentAt = observed, days = listOf(dense))
        val wire = json.encodeToString(WearableSyncBatch.serializer(), batch)
        val obj = json.parseToJsonElement(wire).jsonObject
        assertEquals("1", obj["schemaVersion"].toString())
        assertEquals("\"bandspin-android\"", obj["source"].toString())
        assertFalse("latitude" in wire || "longitude" in wire || "route" in wire)
        assertEquals(batch, json.decodeFromString(WearableSyncBatch.serializer(), wire))
        val zipped = gzipCompressOrNull(wire.encodeToByteArray())
        val dayCompressed = gzipCompressOrNull(dayBytes)
        assertNotNull(zipped)
        assertNotNull(dayCompressed)
        assertTrue(zipped.size < 5_000)
        println("Synthetic bytes summary=${summaryBytes.size} day=${dayBytes.size} dayGzip=${dayCompressed.size} " +
            "batch=${wire.encodeToByteArray().size} batchGzip=${zipped.size}")
    }

    @Test
    fun sleepOxygenUsesPreviousEveningButExcludesAwakeTimeAndNaps() {
        val t = dayStartUtc
        val sleep = CloudRecordMapper.sleep(
            listOf(
                SleepSession(
                    t - 3600, t + 7200, tzIn15Min = 32,
                    stages = listOf(
                        SleepStage(t - 3600, t, 2),
                        SleepStage(t, t + 1800, 5),
                        SleepStage(t + 1800, t + 6000, 3),
                        SleepStage(t + 6000, t + 7200, 99),
                    ),
                ),
            ),
            t + 7200, null, SyncMethod.MI_CLOUD,
        )
        val oxygen = CloudRecordMapper.spo2(
            listOf(SpO2Sample(t - 600, 91, 32), SpO2Sample(t + 5, 80, 32), SpO2Sample(t + 3000, 97, 32)),
            t + 7200, null, SyncMethod.MI_CLOUD,
        )
        val day = DailyPacketAggregator.aggregateRecords(sleep + oxygen, "2026-05-10", "2026-05-10").single()
        assertEquals(91, day.summary.oxygen?.sleepMinPct)
        assertEquals(80, day.summary.oxygen?.minPct)
        assertEquals(2, day.series.spo2Pts.size)
        assertEquals(70, day.summary.sleep?.lightMin)
        assertEquals(WearableSyncSchema.SLEEP_STAGE_UNKNOWN, day.series.sleepStages.last().stage)
    }

    @Test
    fun sleepCorrectionAcrossMidnightUsesOneWakeDateAndHonoursHrvOptOut() {
        val t = dayStartUtc
        fun report(start: Long, end: Long, observed: Long) = CloudRecordMapper.sleep(
            listOf(
                SleepSession(
                    start, end, stages = listOf(SleepStage(start, end, 3)), avgHrvMs = 42, tzIn15Min = 32,
                ),
            ),
            observed, null, SyncMethod.MI_CLOUD,
        )
        val old = report(t - 3660, t - 60, t)
        val corrected = report(t - 3540, t + 60, t + 120)
        val packet = DailyPacketAggregator.aggregateRecords(
            corrected + old, enabledMetrics = setOf(MetricKeys.SLEEP),
        ).single()
        assertEquals("2026-05-10", packet.date)
        assertEquals(60, packet.summary.sleep?.totalMin)
        assertEquals(t + 60, packet.summary.sleep?.wakeTimeSec)
        assertNull(packet.summary.heart)
    }

    @Test
    fun slightOverlapKeepsBothSleepSegmentsWithoutCountingMinutesTwice() {
        val t = dayStartUtc
        val records = CloudRecordMapper.sleep(
            listOf(
                SleepSession(t, t + 3600, stages = listOf(SleepStage(t, t + 3600, 2))),
                SleepSession(t + 3300, t + 7200, stages = listOf(SleepStage(t + 3300, t + 7200, 3))),
            ),
            t + 7200, null, SyncMethod.MI_CLOUD,
        )
        val packet = DailyPacketAggregator.aggregateRecords(records.reversed()).single()
        val summary = assertNotNull(packet.summary.sleep)
        assertEquals(120, summary.totalMin)
        assertEquals(60, summary.deepMin)
        assertEquals(60, summary.lightMin)
        assertEquals(t + 3600, packet.series.sleepStages.last().startSec)
    }

    @Test
    fun separatedSleepSessionsDoNotCountTheGapOrInventHrvExtremes() {
        val t = dayStartUtc
        val sleeps = listOf(t, t + 10_800L).map {
            SleepSession(it, it + 3600, stages = listOf(SleepStage(it, it + 3600, 3)), tzIn15Min = 32)
        }
        val records = CloudRecordMapper.sleep(sleeps, t + 14_400, null, SyncMethod.MI_CLOUD) +
            CloudRecordMapper.hrv(listOf(HrvSample(t + 14_400, 43.0, 32)), t + 14_400, null, SyncMethod.MI_CLOUD)
        val summary = DailyPacketAggregator.aggregateRecords(records).single().summary
        assertEquals(120, summary.sleep?.inBedMin)
        assertEquals(120, summary.sleep?.totalMin)
        assertEquals(43, summary.heart?.hrvAvgMs)
        assertNull(summary.heart?.hrvMinMs)
        assertNull(summary.heart?.hrvMaxMs)
    }

    @Test
    fun denseHeartRateMinutesKeepMeasuredExtremesWithoutOverweightingTheMean() {
        val samples = listOf(
            HeartRateSample(dayStartUtc, 100, 32),
            HeartRateSample(dayStartUtc + 30, 180, 32),
            HeartRateSample(dayStartUtc + 60, 60, 32),
        )
        val records = CloudRecordMapper.heartRate(samples, dayStartUtc + 100, null, SyncMethod.MI_CLOUD)
        val day = DailyPacketAggregator.aggregateRecords(records).single()
        val summary = assertNotNull(day.summary.heart)
        assertEquals(100, summary.avgBpm)
        assertEquals(2, summary.sampleCount)
        assertEquals(60, summary.minBpm)
        assertEquals(180, summary.maxBpm)
        assertEquals(100, day.series.hr5m.first())
        assertEquals(day, DailyPacketAggregator.aggregateRecords(records.reversed()).single())
    }

    @Test
    fun splitWorkoutPreservesStepsAndMissingActivityDoesNotBecomeZero() {
        val start = dayStartUtc - 300
        val workout = assertNotNull(
            CloudRecordMapper.workout(
                WorkoutSession(
                    start, start + 600, "walking", totalSteps = 501, tzIn15Min = 32,
                    distanceMeters = 450.0, caloriesKcal = 72.0,
                ),
                1L, true, start + 1200, null, SyncMethod.MI_CLOUD,
            ),
        )
        val days = DailyPacketAggregator.aggregateRecords(listOf(workout))
        assertEquals(2, days.size)
        assertEquals(501, days.sumOf { it.series.steps1h.sum() })
        assertEquals(listOf(36, 36), days.map { it.summary.activity?.activeKcal })
        assertEquals(1, days.sumOf { it.summary.workouts.size })
        val onlyDistance = DailyPacketAggregator.aggregateRecords(
            listOf(workout), enabledMetrics = setOf(MetricKeys.WORKOUTS, MetricKeys.DISTANCE),
        )
        assertNull(onlyDistance.first().summary.activity?.steps)
        assertEquals(225, onlyDistance.first().summary.activity?.distanceM)
        assertTrue(onlyDistance.first().series.steps1h.isEmpty())
    }

    @Test
    fun aggregator_preserves_cross_midnight_workout_heart_rate_across_both_calendar_days() {
        // 2026-05-10 23:55 ~ 2026-05-11 00:10 跨零点夜跑
        val lateStart = dayStartUtc + (23 * 60 + 55) * 60L
        val lateEnd = dayStartUtc + (24 * 60 + 10) * 60L
        val hrSeries = listOf(
            WorkoutTimedSample(timeSec = dayStartUtc + (23 * 60 + 56) * 60L, value = 148.0),
            WorkoutTimedSample(timeSec = dayStartUtc + (24 * 60 + 5) * 60L, value = 156.0),
        )
        val workoutRecord = assertNotNull(
            CloudRecordMapper.workout(
                session = WorkoutSession(
                    startTime = lateStart,
                    endTime = lateEnd,
                    activityType = "outdoor_running",
                    distanceMeters = 2_400.0,
                    caloriesKcal = 165.0,
                    avgHeartRateBpm = 152,
                    tzIn15Min = tzUtcPlus8QuarterHours,
                    heartRateSeries = hrSeries,
                ),
                summaryFingerprint = 98765L,
                complete = true,
                observedAtSeconds = lateEnd + 30L,
                ingestRunId = null,
                source = SyncMethod.MI_CLOUD,
            ),
        )

        val packets = DailyPacketAggregator.aggregateRecords(
            records = listOf(workoutRecord),
            fallbackTzOffsetMin = 480,
        )
        assertEquals(listOf("2026-05-10", "2026-05-11"), packets.map { it.date })
        assertEquals(148, packets[0].series.hr5m[287]) // 23:55 槽位
        assertEquals(156, packets[1].series.hr5m[1]) // 次日 00:05 槽位
    }

    @Test
    fun delivery_ledger_skips_unchanged_days_detects_intraday_updates_isolates_accounts_and_resets_on_new_token() =
        runTest {
            val backend = object : RelayLedgerBackend {
                override val stateFlow = MutableStateFlow(PersistedRelayData())
                override suspend fun updateData(transform: (PersistedRelayData) -> PersistedRelayData) {
                    stateFlow.update(transform)
                }
            }
            val store = DeliveryLedgerStore(backend, backgroundScope)
            val tokenA = ConnectionTokenCodec.encodeBs1Token("https://a.example.com/ingest", "keyA")
            val tokenB = ConnectionTokenCodec.encodeBs1Token("https://b.example.com/ingest", "keyB")

            store.saveConnectionToken("mi_user_1", tokenA)
            val revision = store.currentData().account("mi_user_1").revision

            val morningPacket = DailyPacketAggregator.aggregateRecords(
                records = CloudRecordMapper.steps(
                    records = listOf(StepsRecord(dayStartUtc.toString(), 1_500, tzIn15Min = tzUtcPlus8QuarterHours)),
                    observedAtSeconds = dayStartUtc + 3_600L,
                    ingestRunId = null,
                    source = SyncMethod.MI_CLOUD,
                ),
                fallbackTzOffsetMin = 480,
            ).single()
            val morningHash = morningPacket.contentSha256()

            store.updateIfCurrent("mi_user_1", revision) {
                it.copy(delivered = mapOf(morningPacket.date to morningHash))
            }

            // 同一账号无变化时哈希完全一致 -> 跳过重复上传
            assertEquals(morningHash, store.currentData().account("mi_user_1").delivered[morningPacket.date])
            // 另一小米账号账本严格隔离
            assertTrue(store.currentData().account("mi_user_2").delivered.isEmpty())
            assertTrue(store.currentData().account("mi_user_2").rawConnectionToken.isEmpty())
            store.saveConnectionToken("mi_user_2", "")
            assertEquals(tokenA, store.currentData().account("mi_user_1").rawConnectionToken)

            // 下午步数增长 -> 当日内容哈希改变 -> 触发幂等覆盖重传
            val afternoonPacket = DailyPacketAggregator.aggregateRecords(
                records = CloudRecordMapper.steps(
                    records = listOf(StepsRecord(dayStartUtc.toString(), 6_800, tzIn15Min = tzUtcPlus8QuarterHours)),
                    observedAtSeconds = dayStartUtc + 28_800L,
                    ingestRunId = null,
                    source = SyncMethod.MI_CLOUD,
                ),
                fallbackTzOffsetMin = 480,
            ).single()
            assertNotEquals(morningHash, afternoonPacket.contentSha256())

            // 更换连接口令 -> 自动清空旧端点已送达账本，以便向新端点全窗口补发
            store.saveConnectionToken("mi_user_1", tokenB)
            assertTrue(store.currentData().account("mi_user_1").delivered.isEmpty())
            assertEquals(tokenB, store.currentData().account("mi_user_1").rawConnectionToken)
            store.saveConnectionToken("mi_user_1", tokenA)
            assertFalse(store.updateIfCurrent("mi_user_1", revision) { error("stale response") })
        }
}
