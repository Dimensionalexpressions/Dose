package com.local.dose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.time.format.DateTimeFormatter

/**
 * The next-alarm line has to say which day, not only what hour.
 *
 * Why this file exists. Today answers the day it is showing, and once the only dose has been taken or
 * skipped the card above goes green and says the day is settled - then the line under it reads
 * "Next alarm: 08:00". Read at 23:00 that is not an hour, it is a different day, and the word
 * "tomorrow" on its own only holds for one night. Someone who did not open the app for two days is
 * shown "tomorrow" by a screen whose heading has quietly moved on, so the one number that decides
 * whether they need to be awake has no date on it. Requested on 2026-12-01 (box clock): "it needs to include the
 * day, like Tomorrow Month Day at x time".
 *
 * [fmtWhen] did name the day for anything beyond tomorrow, with [relativeDay] falling through to a
 * formatted date - but for the single most common case, tomorrow morning, it printed the word and the
 * hour and nothing else. These assertions pin the whole shape of the line: a relative word when one
 * is true, the date always, and the time last, in the format the rest of the app uses.
 */
class NextAlarmNamesItsDayTest {

    /** The date part, built the way production builds it: same default locale, no weekday. */
    private val dmy: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM")

    /**
     * Every case here is anchored to the day the test process believes it is in. A run that crosses
     * local midnight between the anchor and the assertion would move an alarm to a different day
     * relation, so the run is skipped rather than made to pass by an accident of timing. The check is
     * inside each test, not in the constructor: an assumption that throws there is reported as an
     * initialization error, not a skip.
     */
    private fun assumeAwayFromMidnight() {
        val now = java.time.ZonedDateTime.now(zone())
        val minuteOfDay = now.hour * 60 + now.minute
        Assume.assumeTrue(
            "skipped near local midnight: the day relation under test would move",
            minuteOfDay > 2 && minuteOfDay < 24 * 60 - 2,
        )
    }

    /** Nothing is asked of a moment on today's day beyond the hour, and this must not regress. */
    @Test
    fun aMomentOnTodaysDayIsJustTheClock() {
        assumeAwayFromMidnight()
        val at = atTime(today(), 23, 30)
        val line = fmtWhen(at)
        assertEquals(
            "a dose due today must read as a time and nothing else, got: $line",
            fmtClock(at),
            line,
        )
    }

    /**
     * Tomorrow: the word, the date, and the hour - in that order. This is the case that was wrong;
     * against the shipped formatter this assertion is the one that fails, on the missing date.
     */
    @Test
    fun tomorrowCarriesItsDateAndItsHour() {
        assumeAwayFromMidnight()
        val day = today().plusDays(1)
        val at = atTime(day, 8, 0)
        val line = fmtWhen(at)

        assertTrue("the word tomorrow has gone missing, got: $line", line.startsWith("tomorrow"))
        assertTrue(
            "the date is missing from the next-alarm line, got: $line",
            line.contains(dmy.format(day)),
        )
        assertTrue(
            "the hour is no longer last, got: $line",
            line.endsWith(fmtClock(at)),
        )
        assertTrue(
            "the parts are not separated the way the line is meant to read, got: $line",
            line.contains(", at "),
        )
        assertEquals("the line must not carry a doubled space: $line", line, line.replace("  ", " "))
    }

    /**
     * Anything further out already carried a date; it must keep it, and must not also be given a
     * relative word it would have to be counted forwards to interpret.
     */
    @Test
    fun twoDaysOutCarriesItsDateAndNoRelativeWord() {
        assumeAwayFromMidnight()
        val day = today().plusDays(2)
        val at = atTime(day, 8, 0)
        val line = fmtWhen(at)

        assertTrue("the date is missing, got: $line", line.contains(dmy.format(day)))
        assertTrue("the hour is missing, got: $line", line.endsWith(fmtClock(at)))
        assertTrue("a date two days out does not need a relative word: $line",
            !line.contains("tomorrow"))
    }

    /**
     * The same line is printed for a nag, and a nag is minutes away. If a nag were ever armed for
     * another day, the line must still date it rather than read like it is about to fire now.
     */
    @Test
    fun theLineNeverPrintsABareHourForAnotherDay() {
        assumeAwayFromMidnight()
        for (offset in listOf(-3L, -1L, 1L, 2L, 9L)) {
            val day = today().plusDays(offset)
            val at = atTime(day, 6, 45)
            val line = fmtWhen(at)
            assertEquals(
                "a moment on day $offset away printed as a bare hour: $line",
                false,
                line == fmtClock(at),
            )
            assertTrue(
                "a moment on day $offset away carries no date: $line",
                line.contains(dmy.format(day)),
            )
        }
    }
}
