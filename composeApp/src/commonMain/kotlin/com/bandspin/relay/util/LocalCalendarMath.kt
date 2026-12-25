package com.bandspin.relay.util

import kotlin.math.roundToInt

/**
 * 纯整数日历与本地时区时间换算工具（Howard Hinnant civil-from-days / days-from-civil 算法）。
 * 零对象分配、跨平台完全确定性，避免高频时间序列分桶时的日期对象开销。
 */
object LocalCalendarMath {
    const val SECONDS_PER_MINUTE: Int = 60
    const val SECONDS_PER_HOUR: Int = 3_600
    const val SECONDS_PER_DAY: Long = 86_400L
    const val FIVE_MIN_SECONDS: Int = 300
    const val HR_SLOTS_PER_DAY: Int = 288
    const val HOURS_PER_DAY: Int = 24

    fun epochSecondsToEpochDay(epochSeconds: Long, tzOffsetSeconds: Int): Long =
        (epochSeconds + tzOffsetSeconds.toLong()).floorDiv(SECONDS_PER_DAY)

    fun epochSecondsToLocalDate(epochSeconds: Long, tzOffsetSeconds: Int): String =
        formatEpochDay(epochSecondsToEpochDay(epochSeconds, tzOffsetSeconds))

    fun localSecondOfDay(epochSeconds: Long, tzOffsetSeconds: Int): Int =
        (epochSeconds + tzOffsetSeconds.toLong()).mod(SECONDS_PER_DAY).toInt()

    fun localMinuteOfDay(epochSeconds: Long, tzOffsetSeconds: Int): Int =
        localSecondOfDay(epochSeconds, tzOffsetSeconds) / SECONDS_PER_MINUTE

    fun localHourOfDay(epochSeconds: Long, tzOffsetSeconds: Int): Int =
        localSecondOfDay(epochSeconds, tzOffsetSeconds) / SECONDS_PER_HOUR

    fun localFiveMinSlot(epochSeconds: Long, tzOffsetSeconds: Int): Int =
        (localSecondOfDay(epochSeconds, tzOffsetSeconds) / FIVE_MIN_SECONDS)
            .coerceIn(0, HR_SLOTS_PER_DAY - 1)

    fun localDayStartEpochSeconds(epochDay: Long, tzOffsetSeconds: Int): Long =
        epochDay * SECONDS_PER_DAY - tzOffsetSeconds.toLong()

    /** 将 `epochDay`（1970-01-01 为 0）格式化为 `YYYY-MM-DD`。 */
    fun formatEpochDay(epochDay: Long): String {
        val z = epochDay + 719_468L
        val era = (if (z >= 0) z else z - 146_096L) / 146_097L
        val doe = z - era * 146_097L
        val yoe = (doe - doe / 1_460L + doe / 36_524L - doe / 146_096L) / 365L
        val y = yoe + era * 400L
        val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
        val mp = (5L * doy + 2L) / 153L
        val d = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
        val m = (mp + if (mp < 10L) 3L else -9L).toInt()
        val year = (y + if (m <= 2) 1L else 0L).toInt()
        val yearStr = year.toString().padStart(4, '0')
        val monthStr = m.toString().padStart(2, '0')
        val dayStr = d.toString().padStart(2, '0')
        return "$yearStr-$monthStr-$dayStr"
    }

    /** 将 `YYYY-MM-DD` 解析为 `epochDay`（1970-01-01 为 0），格式非法时返回 `null`。 */
    fun parseIsoDateToEpochDay(isoDate: String): Long? {
        val parts = isoDate.trim().split('-')
        if (parts.size != 3) return null
        val yRaw = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val d = parts[2].toLongOrNull() ?: return null
        if (m !in 1L..12L || d !in 1L..31L) return null
        val y = yRaw - if (m <= 2L) 1L else 0L
        val era = (if (y >= 0L) y else y - 399L) / 400L
        val yoe = y - era * 400L
        val mp = m + if (m > 2L) -3L else 9L
        val doy = (153L * mp + 2L) / 5L + d - 1L
        val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
        return era * 146_097L + doe - 719_468L
    }

    /** 四舍五入保留 2 位小数，消除浮点尾差。 */
    fun round2(value: Double): Double = (value * 100.0).roundToInt() / 100.0

    /** 四舍五入保留 1 位小数。 */
    fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0
}
