package com.local.dose

import java.time.LocalDate
import java.time.LocalTime

/**
 * What happened to a dose.
 *
 * MISSED has two origins and they must never be conflated: a person who said "not taken", and a day
 * closing over a dose nobody ever answered. Neither is a judgement, but only one of them is an answer -
 * see [NO_ANSWER_NOTE], which is what keeps them apart in the record.
 */
enum class State(val code: Int) {
    PENDING(0), TAKEN(1), SKIPPED(2), MISSED(3);

    companion object {
        fun of(code: Int): State = entries.firstOrNull { it.code == code } ?: PENDING
    }
}

/**
 * Written into a dose's `reason` when a day closes over an unanswered dose, and by nothing else.
 *
 * The value is frozen. It is compared against rather than read, and rows already on someone's phone
 * were written with this exact text - renaming it would quietly turn every one of those machine-closed
 * lines into a declared "not taken", which is the one error this whole design exists to avoid. What a
 * person reads comes from [NO_ANSWER_TEXT] instead.
 *
 * Without something like this the log holds two different facts under one word. History used to print
 * "never answered" for every missed dose, which told a person who had genuinely said "not taken" that
 * nobody had replied - and the Today screen used to refuse to call a day finished while a single
 * machine-guessed missed row sat in it, which was right for the wrong reason. The note is fixed text
 * so it can be compared against; a person's own words can never collide with it, and any change to the
 * answer clears it.
 */
const val NO_ANSWER_NOTE = "deadline passed with nobody answering"

/**
 * How [NO_ANSWER_NOTE] is put anywhere a person can read - the exported file, for instance, which is a
 * document they hand a clinician. The stored marker above keeps its wording so old rows still match it;
 * the phrase "deadline passed" was never true of the new design anyway, since nothing expires now.
 *
 * It ends in a question mark on purpose, everywhere a person reads it. A line the app closed is the
 * app saying *I do not know*, and the mark is what tells the person this line is still theirs to fix.
 */
const val NO_ANSWER_TEXT = "nobody answered? the day closed with nobody to say"

/** Where a dose came from: the after-wake bundle, a med with its own clock time, or the user
 *  logging something that was never scheduled. Only WAKE and TIMED get prompted. */
enum class Kind(val code: Int) {
    WAKE(0), TIMED(1), MANUAL(2);

    companion object {
        fun of(code: Int): Kind = entries.firstOrNull { it.code == code } ?: WAKE
    }
}

/**
 * Alarm callbacks. Codes are stable on purpose: an alarm scheduled before an upgrade still has to
 * mean the same thing afterwards.
 *
 * There is deliberately one alarm kind (LADDER) for the whole retry chain rather than one per step.
 * A chain is one live alarm at a time that re-arms itself, so "cancel this day's nagging" is one
 * cancel call, and a step that fires while the phone is off is not lost - the next fire re-posts
 * everything still unanswered.
 */
enum class AlarmKind(val code: Int) {
    WAKE_PROMPT(1),
    LADDER(4),

    /**
     * The moment a day stops being asked about and its unanswered doses are written as missed. What it
     * used to be called (CUTOFF) says the old design, where it arrived at 13:00 and ended the day's
     * asking. The code stays 5 so an alarm or an `armedAlarms` row written by an installed build still
     * resolves after an update - a renamed constant is free, a renumbered one is a crash on upgrade.
     */
    DAY_END(5),
    TIMED(6);

    companion object {
        fun of(code: Int): AlarmKind? = entries.firstOrNull { it.code == code }
    }
}

data class Med(
    val id: Long,
    val name: String,
    val note: String = "",
    val archived: Boolean = false,
)

/**
 * One med can have several schedules (one pill twice a day, another on weekdays only).
 *
 * weekdays is a bitmap, bit0 = Monday .. bit6 = Sunday (so 127 = every day). Combined with
 * everyDays/anchorDay it expresses "alternate days" and "every third day" without a rule language:
 * a day is a dosing day when the weekday bit is set AND the distance from the anchor is a whole
 * multiple of everyDays.
 */
data class Schedule(
    val id: Long,
    val medId: Long,
    val kind: Kind,
    val hour: Int = 8,
    val minute: Int = 0,
    val weekdays: Int = ALL_DAYS,
    val everyDays: Int = 1,
    val anchorDay: Long = 0L,
    val enabled: Boolean = true,
) {
    fun dosingOn(day: LocalDate): Boolean {
        if (weekdays and (1 shl (day.dayOfWeek.value - 1)) == 0) return false
        val step = everyDays.coerceAtLeast(1)
        if (step == 1 || anchorDay <= 0L) return true
        val distance = day.toEpochDay() - anchorDay
        return distance >= 0L && distance % step == 0L
    }

    /**
     * Why this schedule is quiet on a day, or null when it doses then.
     *
     * [dosingOn] answers yes/no, and both kinds of no look identical from the outside - but one of
     * them is a day the person chose to skip by switching that weekday off, and the other is a hole
     * their "every 2 days" pattern left without anyone saying so. Only the first one is a day they
     * decided to miss, and the app has to be able to tell them apart to honour that.
     */
    fun skippedBecause(day: LocalDate): String? {
        if (dosingOn(day)) return null
        if (!enabled) return "it is switched off"
        if (weekdays and (1 shl (day.dayOfWeek.value - 1)) == 0)
            return "you switched ${weekdayNames()[day.dayOfWeek.value - 1]} off"
        val step = everyDays.coerceAtLeast(1)
        if (step > 1) {
            return if (day.toEpochDay() < anchorDay) "the repeat starts after this day"
            else "your every-$step-days repeat leaves this day out"
        }
        return "nothing is scheduled for it"
    }

    fun atInstant(day: LocalDate): Long =
        day.atTime(LocalTime.of(hour.coerceIn(0, 23), minute.coerceIn(0, 59)))
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

    companion object {
        const val ALL_DAYS = 0b1111111

        fun weekdayLabels(): List<String> = listOf("M", "T", "W", "T", "F", "S", "S")

        /**
         * Same seven, spelled out enough to tell apart. "M T W T F S S" has two T's and two S's in
         * it, which is a puzzle to decode every time it is looked at, and this is a screen someone
         * glances at half asleep. Bit 0 is Monday, as in [dosingOn].
         */
        fun weekdayShortLabels(): List<String> = listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su")

        fun weekdayNames(): List<String> =
            listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")

        /**
         * The anchor day a reminder should carry after its person edits it, where `before` is the row as
         * it was stored and `after` is what they saved.
         *
         * `anchorDay` is the day this person wrote the reminder down, and it does two jobs: it starts an
         * "every n days" pattern, and it is what [com.local.dose.Engine.syncToday] trusts when it decides
         * that a minute which has already gone was never missed - a reminder written down at 21:48 for
         * 8:00 am is not a missed 8:00 am, it is a reminder whose first dose is tomorrow. See the guard
         * there, which refuses to make such a minute into a dose.
         *
         * The editor in [com.local.dose.Root] saves the draft as it stands, and the draft begins life as a
         * copy of the stored row, so the anchor stays on the day it was first written - even when the edit
         * moved the reminder to a minute of today that has already gone by. That minute then gets a dose
         * row (the anchor says "this reminder has been around all along"), no alarm is armed for a minute
         * in the past, nobody is asked, and at midnight the row closes as `never answered`: a missed dose
         * of a medicine at a time of day that did not exist until this edit. Same shape as the two cases
         * already fixed on 2026-11-25 and 2026-11-28, reached by a different door.
         *
         * This asks nothing about the clock, and deliberately so: a minute still ahead of us is handled by
         * the branch before the guard, whether or not the anchor moved, so the only thing to get right here
         * is the pattern. Restamping is safe exactly when today is a day this reminder doses on, because
         * then today sits a whole number of repeats from the old anchor and an "every 3 days" stays an
         * "every 3 days" landing on the same days. On a day it skips, the anchor must not move.
         */
        fun anchorDayAfterEdit(before: Schedule?, after: Schedule, today: LocalDate): Long {
            if (before == null) return after.anchorDay
            val retimed = before.kind != after.kind || before.hour != after.hour || before.minute != after.minute
            // Untouched time: whatever the draft carries is what its person or the app decided elsewhere -
            // the repeat control next to it restamps this day itself, and that decision is not this one's
            // to undo.
            if (!retimed) return after.anchorDay
            // Retimed onto a day this reminder does not dose on: no minute of today is being claimed, so
            // there is nothing to refuse - and this is a reminder whose anchor is holding a pattern up.
            if (!after.dosingOn(today)) return after.anchorDay
            // Retimed onto a day it does dose on. Today is a whole number of repeats from the old anchor,
            // so stamping it moves the pattern by exactly nothing and says the true thing about the minute
            // this person has just moved into the past: they wrote it down after it went.
            return today.toEpochDay()
        }
    }

}

/** A dose slot: one med, at one instant, with an answer that may still be missing. */
data class DueRow(
    val medId: Long,
    val medName: String,
    val dueAt: Long,
    val dayKey: String,
    val kind: Kind,
    val state: State,
    val answeredAt: Long? = null,
    val promptCount: Int = 0,
    val reason: String? = null,
)
