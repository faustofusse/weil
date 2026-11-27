package ar.fausto.weil

import kotlin.time.Instant
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.minus
import kotlinx.datetime.toLocalDateTime

/**
 * The window Categorías sums spending over. A category's all-time total
 * answers nothing anyone asks ("how much have I ever spent on food?"), so the
 * screen opens on [LastMonth]; [Custom] is the range picker.
 */
sealed interface CategoryPeriod {
    /** The month up to today: from the same day one month ago, inclusive. */
    data object LastMonth : CategoryPeriod

    /** The calendar month so far. */
    data object ThisMonth : CategoryPeriod

    data object All : CategoryPeriod

    /** Inclusive local days, as epoch ms of their local midnights. */
    data class Custom(val fromDay: Long, val toDay: Long) : CategoryPeriod

    /**
     * Inclusive epoch-ms bounds for the query, null for an open end. The
     * preset windows are left open at the end so a row recorded later today
     * (or dated into the future) still counts.
     */
    fun bounds(now: Long = epochMillis()): Pair<Long?, Long?> {
        val tz = TimeZone.currentSystemDefault()
        val today = Instant.fromEpochMilliseconds(now).toLocalDateTime(tz).date
        return when (this) {
            LastMonth -> today.minus(1, DateTimeUnit.MONTH).atStartOfDayIn(tz).toEpochMilliseconds() to null
            ThisMonth -> LocalDate(today.year, today.month, 1).atStartOfDayIn(tz).toEpochMilliseconds() to null
            All -> null to null
            is Custom -> fromDay to (toDay + DAY_MILLIS - 1)
        }
    }
}
