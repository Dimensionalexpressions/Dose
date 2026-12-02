package com.local.dose

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

/**
 * What an edit is allowed to do to the day a reminder was written down.
 *
 * `anchorDay` is the day a person wrote a reminder down, and it is the only thing that tells the app
 * "this minute went by before the reminder existed, so nobody missed it". The day-and-time editor saves
 * the draft exactly as stored, so editing a reminder - including moving it to a minute of today that has
 * already gone - leaves that stamp on an old day. The app then believes the reminder was due at that
 * minute today, puts it on the list, arms no alarm for a minute in the past, asks nobody, and closes the
 * row at midnight as `never answered`. That is a missed dose written into the record for a time of day that
 * did not exist until the edit made it one. It is the same wound as the two cases fixed on 2026-11-25 (a
 * medication added at 21:48 for 8:00 am) and 2026-11-28 (a reminder switched off when its minute went by),
 * reached through the editor rather than through adding or switching off.
 *
 * The other half of this file is the reason the fix is not simply "always stamp today": for an "every 2
 * days" or "every 3 days" reminder, `anchorDay` decides *which* days it lands on. Moving it on a day the
 * pattern skips would quietly move the whole pattern.
 */
class ScheduleAnchorAfterEditTest {

    /** A fixed date, so the arithmetic in these tests is the same whoever runs them and whenever. */
    private val today = LocalDate.of(2026, 11, 30)

    /** A daily reminder at 08:00 written down 30 days ago - the shape of a reminder nobody has touched. */
    private fun written(daysAgo: Long, hour: Int = 8, everyDays: Int = 1) = Schedule(
        id = 1L, medId = 1L, kind = Kind.TIMED, hour = hour, minute = 0,
        weekdays = Schedule.ALL_DAYS, everyDays = everyDays, anchorDay = today.minusDays(daysAgo).toEpochDay(),
    )

    @Test
    fun `moving a reminder to a minute of today does not leave the stamp of the day it was first written`() {
        val before = written(daysAgo = 30, hour = 8)
        val moved = before.copy(hour = 7)
        val anchor = Schedule.anchorDayAfterEdit(before, moved, today)
        // The bug: this came back as the 30-day-old day, which is what tells the app that 07:00 today was a
        // dose this reminder was always going to ask about. It is not - it was 08:00 until this edit.
        assertEquals(today.toEpochDay(), anchor)
    }

    @Test
    fun `a reminder edited on a day its repeat skips keeps that repeat where it was`() {
        // Every 3 days, anchored yesterday: today is one step in, so today is a day the pattern leaves out.
        val before = written(daysAgo = 1, everyDays = 3)
        assertEquals(false, before.dosingOn(today))
        val anchor = Schedule.anchorDayAfterEdit(before, before.copy(hour = 7), today)
        // Stamping today here would move every future dose by two days, over a person who only retimed it.
        assertEquals(before.anchorDay, anchor)
    }

    @Test
    fun `retiming on a day the repeat does land on keeps the repeat landing on the same days`() {
        val before = written(daysAgo = 3, everyDays = 3)
        assertEquals(true, before.dosingOn(today))
        val anchor = Schedule.anchorDayAfterEdit(before, before.copy(hour = 7), today)
        val after = before.copy(hour = 7, anchorDay = anchor)
        // The proof that the fix above is safe for an every-3-days reminder: today is a whole number of
        // repeats from the old anchor, so restamping it to today moves the pattern by exactly nothing.
        for (offset in 0L..21L) {
            val day = today.plusDays(offset)
            assertEquals("day +$offset", before.dosingOn(day), after.dosingOn(day))
        }
    }

    @Test
    fun `an edit that never touches the time of day leaves the stamp alone`() {
        // Switching a weekday off, or changing the repeat, is not a claim that today's minute was missed -
        // and the two places that change the repeat stamp the anchor themselves, where they know it.
        val before = written(daysAgo = 30, hour = 8)
        val daysOnly = before.copy(weekdays = Schedule.ALL_DAYS and (1 shl 2).inv())
        assertEquals(before.anchorDay, Schedule.anchorDayAfterEdit(before, daysOnly, today))
        val off = before.copy(enabled = false)
        assertEquals(before.anchorDay, Schedule.anchorDayAfterEdit(before, off, today))
    }

    @Test
    fun `a reminder that is new keeps the stamp it was created with`() {
        // The editor adds new rows through a different path, which stamps today. Nothing in this function
        // may invent an anchor for a reminder it has no stored row for.
        val created = written(daysAgo = 0, hour = 20)
        assertEquals(created.anchorDay, Schedule.anchorDayAfterEdit(null, created, today))
    }
}
