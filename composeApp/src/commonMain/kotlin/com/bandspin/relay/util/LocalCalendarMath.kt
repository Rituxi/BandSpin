package com.bandspin.relay.util

import kotlin.math.roundToInt
import kotlinx.datetime.LocalDate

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

    fun formatEpochDay(epochDay: Long): String = LocalDate.fromEpochDays(epochDay).toString()

    fun parseIsoDateToEpochDay(isoDate: String): Long? = try {
        LocalDate.parse(isoDate).toEpochDays()
    } catch (_: IllegalArgumentException) {
        null
    }

    /** 四舍五入保留 2 位小数，消除浮点尾差。 */
    fun round2(value: Double): Double = (value * 100.0).roundToInt() / 100.0

    /** 四舍五入保留 1 位小数。 */
    fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0
}
