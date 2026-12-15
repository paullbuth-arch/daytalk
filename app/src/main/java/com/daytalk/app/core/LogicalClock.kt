package com.daytalk.app.core

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * 逻辑日时钟：默认凌晨 04:00 作为每日分界点，
 * 让深夜交谈与凌晨灵感自然归属同一个 logicalDate，不会在 00:00 被硬切。
 */
object LogicalClock {
    private val dateFmt: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
    private val timeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    private val fullTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun logicalDateOf(
        epochMillis: Long,
        boundaryHour: Int = 4,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val clampedHour = boundaryHour.coerceIn(0, 12)
        val zdt = Instant.ofEpochMilli(epochMillis).atZone(zone)
        val date = if (zdt.hour < clampedHour) zdt.toLocalDate().minusDays(1) else zdt.toLocalDate()
        return date.format(dateFmt)
    }

    fun logicalDayRange(
        logicalDate: String,
        boundaryHour: Int = 4,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Pair<Long, Long> {
        val clampedHour = boundaryHour.coerceIn(0, 12)
        val date = LocalDate.parse(logicalDate, dateFmt)
        val start = ZonedDateTime.of(date, LocalTime.of(clampedHour, 0), zone).toInstant().toEpochMilli()
        val end = ZonedDateTime.of(date.plusDays(1), LocalTime.of(clampedHour, 0), zone).toInstant().toEpochMilli()
        return start to end
    }

    fun todayLogicalDate(boundaryHour: Int = 4, zone: ZoneId = ZoneId.systemDefault()): String =
        logicalDateOf(System.currentTimeMillis(), boundaryHour, zone)

    fun formatHm(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(epochMillis).atZone(zone).format(timeFmt)

    fun formatHms(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(epochMillis).atZone(zone).format(fullTimeFmt)

    fun hourOf(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): Int =
        Instant.ofEpochMilli(epochMillis).atZone(zone).hour

    /**
     * 将逻辑日期 `2026-12-15` 格式化为自然阅读标题 `12月15日 · 周二`。
     */
    fun formatDisplayDateWithWeekday(logicalDate: String): String {
        val date = runCatching { LocalDate.parse(logicalDate, dateFmt) }.getOrNull() ?: return logicalDate
        val weekday = when (date.dayOfWeek) {
            DayOfWeek.MONDAY -> "周一"
            DayOfWeek.TUESDAY -> "周二"
            DayOfWeek.WEDNESDAY -> "周三"
            DayOfWeek.THURSDAY -> "周四"
            DayOfWeek.FRIDAY -> "周五"
            DayOfWeek.SATURDAY -> "周六"
            DayOfWeek.SUNDAY -> "周日"
        }
        return "${date.monthValue}月${date.dayOfMonth}日 · $weekday"
    }
}
