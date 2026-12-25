package com.financier.app.common

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class HalfOpenDateRange(
    val startInclusiveMs: Long,
    val endExclusiveMs: Long
) {
    fun contains(timestampMs: Long): Boolean = timestampMs >= startInclusiveMs && timestampMs < endExclusiveMs
}

object DateFormatter {

    private val timeFormatThreadLocal = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm", Locale.getDefault())
    }

    private val dateFormatThreadLocal = ThreadLocal.withInitial {
        SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
    }

    private val dayFormatThreadLocal = ThreadLocal.withInitial {
        SimpleDateFormat("EEE", Locale.getDefault())
    }

    private val calendarThreadLocal = ThreadLocal.withInitial {
        Calendar.getInstance()
    }

    fun isSameLocalDay(
        aMs: Long,
        bMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Boolean {
        val cal = calendarThreadLocal.get()!!
        cal.timeZone = timeZone
        cal.timeInMillis = aMs
        val aYear = cal.get(Calendar.YEAR)
        val aDay = cal.get(Calendar.DAY_OF_YEAR)
        cal.timeInMillis = bMs
        return aYear == cal.get(Calendar.YEAR) && aDay == cal.get(Calendar.DAY_OF_YEAR)
    }

    fun formatTime(ms: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val fmt = timeFormatThreadLocal.get()!!
        fmt.timeZone = timeZone
        return fmt.format(Date(ms))
    }

    fun formatDate(ms: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val fmt = dateFormatThreadLocal.get()!!
        fmt.timeZone = timeZone
        return fmt.format(Date(ms))
    }

    fun formatDay(date: Date, timeZone: TimeZone = TimeZone.getDefault()): String {
        val fmt = dayFormatThreadLocal.get()!!
        fmt.timeZone = timeZone
        return fmt.format(date)
    }

    fun dayRange(
        year: Int,
        month1To12: Int,
        dayOfMonth: Int,
        timeZone: TimeZone = TimeZone.getDefault()
    ): HalfOpenDateRange {
        val start = Calendar.getInstance(timeZone).apply {
            clear()
            set(year, month1To12 - 1, dayOfMonth, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val end = (start.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }
        return HalfOpenDateRange(start.timeInMillis, end.timeInMillis)
    }

    fun dayRangeFromTimestamp(
        timestampMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): HalfOpenDateRange {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = timestampMs }
        return dayRange(
            year = cal.get(Calendar.YEAR),
            month1To12 = cal.get(Calendar.MONTH) + 1,
            dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
            timeZone = timeZone
        )
    }

    fun monthRange(
        month1To12: Int,
        year: Int,
        timeZone: TimeZone = TimeZone.getDefault()
    ): HalfOpenDateRange {
        val start = Calendar.getInstance(timeZone).apply {
            clear()
            set(year, month1To12 - 1, 1, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val end = (start.clone() as Calendar).apply { add(Calendar.MONTH, 1) }
        return HalfOpenDateRange(start.timeInMillis, end.timeInMillis)
    }

    fun yearRange(
        year: Int,
        timeZone: TimeZone = TimeZone.getDefault()
    ): HalfOpenDateRange {
        val start = Calendar.getInstance(timeZone).apply {
            clear()
            set(year, Calendar.JANUARY, 1, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val end = (start.clone() as Calendar).apply { add(Calendar.YEAR, 1) }
        return HalfOpenDateRange(start.timeInMillis, end.timeInMillis)
    }

    fun rollingDaysRange(
        dayCount: Int,
        anchorMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): HalfOpenDateRange {
        require(dayCount >= 1) { "dayCount must be >= 1" }
        val anchorDayStart = dayRangeFromTimestamp(anchorMs, timeZone)
        val startCal = Calendar.getInstance(timeZone).apply {
            timeInMillis = anchorDayStart.startInclusiveMs
            add(Calendar.DAY_OF_YEAR, -(dayCount - 1))
        }
        return HalfOpenDateRange(startCal.timeInMillis, anchorDayStart.endExclusiveMs)
    }

    fun monthYearFromTimestamp(
        timestampMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Pair<Int, Int> {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = timestampMs }
        return (cal.get(Calendar.MONTH) + 1) to cal.get(Calendar.YEAR)
    }

    fun monthPeriodKey(month1To12: Int, year: Int): String {
        return "${year}-${month1To12.toString().padStart(2, '0')}"
    }

    fun getStartOfDay(cal: Calendar): Long {
        val c = cal.clone() as Calendar
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    fun getEndOfDayExclusive(cal: Calendar): Long {
        val c = cal.clone() as Calendar
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        c.add(Calendar.DAY_OF_YEAR, 1)
        return c.timeInMillis
    }

    fun getStartOfMonth(month: Int, year: Int, timeZone: TimeZone = TimeZone.getDefault()): Long =
        monthRange(month, year, timeZone).startInclusiveMs

    fun getEndOfMonthExclusive(month: Int, year: Int, timeZone: TimeZone = TimeZone.getDefault()): Long =
        monthRange(month, year, timeZone).endExclusiveMs
}
