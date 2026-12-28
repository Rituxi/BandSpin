@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.bandspin.relay.model

import com.bandspin.relay.util.Sha256
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 通用穿戴健康数据同步协议（Schema v1）。
 *
 * 设计原则：
 * 1. 按自然日 [DailyPacket] 组织（幂等覆盖键：`date`），天然支持当天日内增量重传与历史回填。
 * 2. 每日包预先拆分为两大语义层：
 *    - [DailySummary]：按日摘要，适合长期存档与趋势分析；
 *      包含睡眠与小睡、静息与全天心率/HRV、压力、血氧、步数/距离/热量/VO2Max、有效站立和目标、体表体温、
 *      剔除重型 GPS 轨迹后的单次运动摘要、体脂秤 14 项身体成分单点测量、独立穿戴域血压测量。
 *    - [DailySeries]：紧凑日内波形序列（288 槽位 5 分钟心率直方图、血氧与压力点、24 小时步数/热量柱、
 *      标准化睡眠分期时间轴），按需用于单日详情图表渲染。
 * 3. 品牌中立且平台无关：不绑定小米内部枚举值，未来接入蓝牙直连或其他穿戴设备均可直接复用同一协议。
 */
object WearableSyncSchema {
    const val CURRENT_VERSION: Int = 1
    const val SOURCE_ANDROID: String = "bandspin-android"

    /** 标准化睡眠分期编码（跨品牌统一，避免上游私有枚举泄漏到云端/小程序）。 */
    const val SLEEP_STAGE_UNKNOWN: Int = 0
    const val SLEEP_STAGE_AWAKE: Int = 1
    const val SLEEP_STAGE_REM: Int = 2
    const val SLEEP_STAGE_LIGHT: Int = 3
    const val SLEEP_STAGE_DEEP: Int = 4

    /** 穿戴设备血压测量独立域标识，防止与医疗级上臂式血压计记录混写。 */
    const val BP_DOMAIN_WEARABLE: String = "wearable"

    val json: Json = Json {
        encodeDefaults = false
        explicitNulls = false
        ignoreUnknownKeys = true
    }
}

/**
 * 单次 HTTP 批量投递信封（`POST` 请求体，支持 Gzip 压缩）。
 */
@Serializable
data class WearableSyncBatch(
    @EncodeDefault val schemaVersion: Int = WearableSyncSchema.CURRENT_VERSION,
    val sentAt: Long,
    @EncodeDefault val source: String = WearableSyncSchema.SOURCE_ANDROID,
    val days: List<DailyPacket>,
    val withdrawnDates: List<String> = emptyList(),
)

/**
 * 单个本地自然日的完整穿戴数据包（以 `YYYY-MM-DD` 为幂等主键）。
 */
@Serializable
data class DailyPacket(
    /** 本地自然日，格式 `YYYY-MM-DD`。 */
    val date: String,
    /** 当日记录对应的本地 UTC 偏移分钟数（例如东八区为 `480`）。 */
    val tzOffsetMin: Int,
    /** 参与聚合的底层记录最大观测时间戳（Unix 秒），仅作诊断参考，不参与内容哈希。 */
    val updatedAt: Long = 0L,
    /** 每日核心摘要、单次运动简报、体脂秤与穿戴血压单点测量。 */
    val summary: DailySummary = DailySummary(),
    /** 日内图表包含 5 分钟粒度心率、血氧与压力点、24 小时步数/热量分布、睡眠分期区间。 */
    val series: DailySeries = DailySeries(),
) {
    /** 是否包含至少一项有效穿戴健康数据。 */
    fun hasAnyData(): Boolean = summary.hasAnyData() || series.hasAnyData()

    /**
     * 剥离易变时间戳 [updatedAt] 后的规范化内容 JSON，用于生成确定性 SHA-256 指纹。
     * 只要当日实际健康数据未发生变化，无论重新聚合多少次，哈希值恒定不变。
     */
    fun canonicalContentJson(): String =
        WearableSyncSchema.json.encodeToString(
            serializer(),
            copy(updatedAt = 0L),
        )

    /** 当日数据包内容的确定性 SHA-256 十六进制摘要。 */
    fun contentSha256(): String = Sha256.hex(canonicalContentJson())
}

/**
 * 每日核心摘要与离散单点事件。
 */
@Serializable
data class DailySummary(
    val sleep: SleepSummary? = null,
    val heart: HeartSummary? = null,
    val oxygen: OxygenSummary? = null,
    val activity: ActivitySummary? = null,
    val temperature: TemperatureSummary? = null,
    val workouts: List<WorkoutBrief> = emptyList(),
    val body: List<BodyCompositionSpot> = emptyList(),
    val bloodPressure: List<BloodPressureSpot> = emptyList(),
    val stress: StressSummary? = null,
) {
    fun hasAnyData(): Boolean =
        sleep != null ||
            heart != null ||
            oxygen != null ||
            stress != null ||
            activity != null ||
            temperature != null ||
            workouts.isNotEmpty() ||
            body.isNotEmpty() ||
            bloodPressure.isNotEmpty()
}

/**
 * 睡眠摘要（主睡眠按醒来所在的本地自然日归属；午睡/零星小睡单独计入 [napMin] 与 [napCount]）。
 */
@Serializable
data class SleepSummary(
    /** 主睡眠实际入睡总时长（分钟，不含清醒段）。 */
    val totalMin: Int,
    /** 主睡眠卧床总时长（分钟）。 */
    val inBedMin: Int = totalMin,
    val deepMin: Int = 0,
    val lightMin: Int = 0,
    val remMin: Int = 0,
    val awakeMin: Int = 0,
    /** 主睡眠入睡时间戳（Unix 秒）。 */
    val bedTimeSec: Long? = null,
    /** 主睡眠醒来时间戳（Unix 秒）。 */
    val wakeTimeSec: Long? = null,
    /** 主睡眠包含的分期明细段数（`0` 表示设备仅上报了粗粒度起止时间）。 */
    val stageCount: Int = 0,
    /** 当日日间午睡/小睡累计时长（分钟）。 */
    val napMin: Int = 0,
    /** 当日日间午睡/小睡次数。 */
    val napCount: Int = 0,
    /** 来自源端的全天睡眠分数，按醒来日只保留一份。 */
    val score: Int? = null,
)

/**
 * 心率与夜间心率变异性（HRV）摘要。
 */
@Serializable
data class HeartSummary(
    val restingBpm: Int? = null,
    val avgBpm: Int? = null,
    val minBpm: Int? = null,
    val maxBpm: Int? = null,
    /** Number of distinct minutes with measurements, independent of sensor sampling frequency. */
    val sampleCount: Int = 0,
    val hrvAvgMs: Int? = null,
    val hrvMinMs: Int? = null,
    val hrvMaxMs: Int? = null,
)

/**
 * 血氧饱和度（SpO2）摘要，额外提取睡眠期间最低血氧 [sleepMinPct] 辅助夜间低氧筛查。
 */
@Serializable
data class OxygenSummary(
    val avgPct: Int? = null,
    val minPct: Int? = null,
    val maxPct: Int? = null,
    val sleepMinPct: Int? = null,
    val sampleCount: Int = 0,
)

/**
 * 全天活动与最大摄氧量（VO2 Max）摘要。
 */
@Serializable
data class ActivitySummary(
    val steps: Int? = null,
    val distanceM: Int? = null,
    val activeKcal: Int? = null,
    val vo2Max: Double? = null,
    val stepsGoal: Int? = null,
    val activeKcalGoal: Int? = null,
    val standCount: Int? = null,
    val standGoal: Int? = null,
)

@Serializable
data class StressSummary(
    val avgScore: Int,
    val minScore: Int? = null,
    val maxScore: Int? = null,
    /** 详情中实际有采样的分钟数。 */
    val sampleCount: Int? = null,
    val relaxMin: Int? = null,
    val mildMin: Int? = null,
    val moderateMin: Int? = null,
    val severeMin: Int? = null,
)

@Serializable
data class StressPoint(val min: Int, val score: Int, val grade: Int? = null)

/**
 * 体温与腕部皮肤温度摘要（摄氏度，保留 2 位小数）。
 */
@Serializable
data class TemperatureSummary(
    val bodyAvgC: Double? = null,
    val bodyMaxC: Double? = null,
    val skinAvgC: Double? = null,
    val skinMinC: Double? = null,
    val skinMaxC: Double? = null,
)

/**
 * 单次锻炼核心摘要（已剥离动辄数百 KB 的 GPS 经纬度轨迹点与逐秒传感器数组）。
 */
@Serializable
data class WorkoutBrief(
    val startSec: Long,
    val endSec: Long,
    val type: String,
    val durationSec: Int,
    val distanceM: Int? = null,
    val activeKcal: Int? = null,
    val steps: Int? = null,
    val avgHrBpm: Int? = null,
    val maxHrBpm: Int? = null,
    val minHrBpm: Int? = null,
    val avgPaceSecKm: Int? = null,
    val avgCadenceSpm: Int? = null,
    val elevationGainM: Int? = null,
    val vo2Max: Double? = null,
    val trainEffect: Double? = null,
    val trainLoad: Int? = null,
    val recoverMin: Int? = null,
    /** 五区间心率停留秒数 `[热身, 燃脂, 有氧, 无氧, 极限]`（仅当存在有效区间数据时携带）。 */
    val hrZonesSec: List<Int> = emptyList(),
)

/**
 * 体脂秤单次上秤完整测量（保留全部 14 项身体成分指标）。
 */
@Serializable
data class BodyCompositionSpot(
    val timeSec: Long,
    val weightKg: Double,
    val bmi: Double? = null,
    val bodyFatPct: Double? = null,
    val fatMassKg: Double? = null,
    val leanMassKg: Double? = null,
    val muscleMassKg: Double? = null,
    val musclePct: Double? = null,
    val boneMassKg: Double? = null,
    val waterMassKg: Double? = null,
    val waterPct: Double? = null,
    val visceralFat: Double? = null,
    val bmrKcal: Int? = null,
    val proteinPct: Double? = null,
    val proteinMassKg: Double? = null,
)

/**
 * 穿戴设备单点血压测量（显式标记 `domain = "wearable"`，与医疗血压计数据物理隔离）。
 */
@Serializable
data class BloodPressureSpot(
    val timeSec: Long,
    val sysMmhg: Int,
    val diaMmhg: Int,
    val pulseBpm: Int? = null,
    @EncodeDefault val domain: String = WearableSyncSchema.BP_DOMAIN_WEARABLE,
)

/**
 * 日内紧凑时间序列层（供单日详情波形图按需渲染）。
 */
@Serializable
data class DailySeries(
    /** 固定 288 槽位（每 5 分钟一格，`00:00`~`23:55`）的平均心率 BPM；未佩戴槽位填 `0`，全天无心率时为空列表。 */
    val hr5m: List<Int> = emptyList(),
    /** 稀疏血氧采样点列表（按当日分钟升序排列）。 */
    val spo2Pts: List<Spo2Point> = emptyList(),
    /** 24 小时步数柱状分布（长度 24，`0`~`23` 时；全天无步数时为空列表）。 */
    val steps1h: List<Int> = emptyList(),
    /** 24 小时活动千卡柱状分布（长度 24，`0`~`23` 时；全天无热量时为空列表）。 */
    val kcal1h: List<Int> = emptyList(),
    /** 当日归属的睡眠与午睡分期时间轴（按开始时间升序排列）。 */
    val sleepStages: List<SleepStageSpan> = emptyList(),
    val stressPts: List<StressPoint> = emptyList(),
) {
    fun hasAnyData(): Boolean =
        hr5m.isNotEmpty() ||
            spo2Pts.isNotEmpty() ||
            stressPts.isNotEmpty() ||
            steps1h.isNotEmpty() ||
            kcal1h.isNotEmpty() ||
            sleepStages.isNotEmpty()
}

/**
 * 单个稀疏血氧采样点：[min] 为本地自然日内分钟偏移（`0..1439`），[pct] 为血氧百分比。
 */
@Serializable
data class Spo2Point(
    val min: Int,
    val pct: Int,
)

/**
 * 单段标准化睡眠分期区间：[stage] 取值见 [WearableSyncSchema.SLEEP_STAGE_AWAKE] 等常量。
 */
@Serializable
data class SleepStageSpan(
    val startSec: Long,
    val endSec: Long,
    val stage: Int,
    val nap: Boolean = false,
)
