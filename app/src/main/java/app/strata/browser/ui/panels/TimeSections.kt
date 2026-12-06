package app.strata.browser.ui.panels

import android.text.format.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** One heading of a History, Archive or Downloads list: its name and the date set beside it. */
data class TimeHeading(val id: String, val title: String, val caption: String)

/**
 * The time sections History, Archive and Downloads group their rows into: Today, Yesterday, the rest of
 * the past week by each day's name, Last Week, weeks ago up to six weeks, then calendar months. Each
 * heading has a caption: its day, the day its week began, or its month's year. One instance heads one
 * list drawn at [now], naming each day once however many rows it holds (Downloads redraws every second).
 */
class TimeSections(
    private val now: Long = System.currentTimeMillis(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val locale: Locale = Locale.getDefault(),
) {
    private val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    private val byDay = HashMap<LocalDate, TimeHeading>()
    private val formats = HashMap<String, DateTimeFormatter>()

    fun of(moment: Long): TimeHeading {
        // A time ahead of the clock (a changed clock, another device's) counts as today.
        val day = Instant.ofEpochMilli(minOf(moment, now)).atZone(zone).toLocalDate()
        return byDay.getOrPut(day) { heading(day) }
    }

    private fun format(skeleton: String, date: LocalDate): String = formats.getOrPut(skeleton) {
        DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
    }.format(date)

    private fun heading(day: LocalDate): TimeHeading {
        val daysAgo = ChronoUnit.DAYS.between(day, today).toInt()
        fun dayHeading(title: String) = TimeHeading("day-$day", title, format("MMMd", day))
        fun weekHeading(title: (Int) -> String): TimeHeading {
            val weeks = maxOf(daysAgo / DAYS_IN_WEEK, 1)
            return TimeHeading("week-$weeks", title(weeks), format("MMMd", today.minusDays(weeks * DAYS_IN_WEEK.toLong())))
        }
        return when {
            daysAgo <= 0 -> dayHeading("Today")
            daysAgo == 1 -> dayHeading("Yesterday")
            daysAgo < DAYS_IN_WEEK -> dayHeading(format("EEEE", day))
            daysAgo < 2 * DAYS_IN_WEEK -> weekHeading { "Last Week" }
            daysAgo < DAYS_BEFORE_MONTHS -> weekHeading { "$it weeks ago" }
            else -> TimeHeading("month-${YearMonth.from(day)}", format("LLLL", day), format("y", day))
        }
    }

    companion object {
        private const val DAYS_IN_WEEK = 7
        private const val DAYS_BEFORE_MONTHS = 42

        fun of(
            moment: Long,
            now: Long = System.currentTimeMillis(),
            zone: ZoneId = ZoneId.systemDefault(),
            locale: Locale = Locale.getDefault(),
        ): TimeHeading = TimeSections(now, zone, locale).of(moment)
    }
}
