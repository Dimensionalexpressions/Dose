package com.local.dose

import android.content.Context
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * All wall-clock reasoning in the app goes through here. java.time, not the legacy Calendar:
 * the whole design turns on "7 hours of no interaction" and "before 13:00 local", and the two
 * things that break naive time code are DST and monotonic-vs-wallclock confusion.
 *
 * Elapsed-time decisions use SystemClock.elapsedRealtime() where the difference is measured inside
 * one running process; anything that has to survive a reboot is stored as an epoch-millis wallclock
 * value, accepting that a user who changes their clock can move their own reminders. There is no
 * server to argue with - this app has no network permission.
 */

private val UTC: ZoneId = ZoneId.of("UTC")
private val dayFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM")

/**
 * The date with no weekday beside it, for the lines that already carry a word for the day - "tomorrow,
 * 8 Dec, at 08:00" needs no "Wed" in it as well.
 */
private val dmyFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM")

// ==== how the time is written ======================================================================
//
// The app printed 24-hour time everywhere whatever the phone was set to, so someone whose whole
// device reads 8:30 pm was being told 20:30 by the one thing on the phone that matters. The default
// is now the phone's own setting; the person may override it in Setup, and the override is applied
// to every string the app shows.
//
// 12-hour text is written by this file, from the hour and minute - the same code path serves a
// notification, a card and the stepper, so the app never shows 20:30 in one place and 8:30 pm in
// another. Only the phone's own 12/24-hour *setting* is read from Android.

const val CLOCK_FOLLOW_PHONE = 0
const val CLOCK_24 = 1
const val CLOCK_12 = 2

@Volatile private var clockMode: Int = CLOCK_FOLLOW_PHONE
@Volatile private var phoneIsTwentyFour: Boolean = true

/** Called at startup, and again whenever Setup changes the choice. */
fun initClock(context: Context, mode: Int) {
    phoneIsTwentyFour =
        android.text.format.DateFormat.is24HourFormat(context.applicationContext)
    clockMode = mode.coerceIn(CLOCK_FOLLOW_PHONE, CLOCK_12)
}

fun twentyFour(): Boolean = when (clockMode) {
    CLOCK_24 -> true
    CLOCK_12 -> false
    else -> phoneIsTwentyFour
}

private val fmt24: DateTimeFormatter get() = DateTimeFormatter.ofPattern("HH:mm")

/** Clock text for an instant, in the format the person is being shown everywhere else. */
private fun clockText(millis: Long): String {
    val t = Instant.ofEpochMilli(millis).atZone(zone()).toLocalTime()
    return if (twentyFour()) t.format(fmt24) else fmtHourMinuteAs(t.hour, t.minute, twelve = true)
}

/**
 * Clock text for an hour and a minute with no instant behind it - what the time stepper shows. The
 * hour is kept as the caller gave it, so switching from 24-hour to 12-hour mid-edit cannot move a
 * 00:30 dose to noon.
 */
fun fmtHourMinute(hour: Int, minute: Int): String =
    fmtHourMinuteAs(hour, minute, twelve = !twentyFour())

fun zone(): ZoneId = ZoneId.systemDefault()

/** Stable, sortable, comparable-as-text: 2026-11-22. */
fun dayKeyOf(millis: Long): String = dayOf(millis).toString()

fun dayKeyOfDay(day: LocalDate): String = day.toString()

/**
 * `LocalDate.ofInstant` only exists from Android 14; this app's floor is Android 8, and this function
 * sits under every day key the app writes - history rows, alarms, prompts. On anything older than 14
 * the original call was a `NoSuchMethodError` on the first thing the app tried to do. `atZone` has
 * been there since the first API with `java.time`, and means exactly the same thing.
 */
fun dayOf(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(zone()).toLocalDate()

fun today(): LocalDate = LocalDate.now(zone())

fun dayFromKey(key: String): LocalDate? = runCatching { LocalDate.parse(key) }.getOrNull()

fun startOfDay(day: LocalDate): Long = day.atStartOfDay(zone()).toInstant().toEpochMilli()

fun atTime(day: LocalDate, hour: Int, minute: Int): Long =
    day.atTime(hour.coerceIn(0, 23), minute.coerceIn(0, 59))
        .atZone(zone()).toInstant().toEpochMilli()

fun fmtClock(millis: Long): String = clockText(millis)

/**
 * What one of the three clock choices would look like for a real moment, for the Setup screen to
 * show side by side. It has to be a real moment and the caller passes one: this used to default to
 * a made-up 20:30, so the line "Follow the phone - right now that means 8:30 pm" was a sentence
 * about the time of day that was false whenever the person's own clock said otherwise. The hour and
 * minute come from [millis] through the same [hourOf] and [minuteOf] every other string in the app
 * uses, so nothing here can disagree with the phone.
 */
fun clockSample(mode: Int, millis: Long): String {
    val hour = hourOf(millis)
    val minute = minuteOf(millis)
    return when (mode) {
        CLOCK_24 -> "%02d:%02d".format(hour, minute)
        CLOCK_12 -> fmtHourMinuteAs(hour, minute, twelve = true)
        else -> fmtHourMinuteAs(hour, minute, twelve = !phoneIsTwentyFour)
    }
}

private fun fmtHourMinuteAs(hour: Int, minute: Int, twelve: Boolean): String {
    if (!twelve) return "%02d:%02d".format(hour, minute)
    val suffix = if (hour < 12) "am" else "pm"
    val h12 = when (hour % 12) { 0 -> 12; else -> hour % 12 }
    return "$h12:%02d %s".format(minute, suffix)
}

fun hourOf(millis: Long): Int = Instant.ofEpochMilli(millis).atZone(zone()).hour

fun minuteOf(millis: Long): Int = Instant.ofEpochMilli(millis).atZone(zone()).minute

fun fmtStamp(millis: Long): String =
    Instant.ofEpochMilli(millis).atZone(zone()).format(dayFmt) + " " + clockText(millis)

fun fmtDayHeading(millis: Long): String = Instant.ofEpochMilli(millis).atZone(zone()).format(dayFmt)

/**
 * Same heading from a bare day. The millisecond version goes through an instant, and a day has no
 * instant at its start - in a zone that shifts the clock at midnight, "midnight on that day" is not
 * a real moment and would print yesterday's date.
 */
fun fmtDayHeading(day: LocalDate): String = day.format(dayFmt)

/**
 * A moment on the phone's clock, with its **date** on it whenever it is not today's. The Today screen
 * prints a next-alarm line under a card that has just said nothing more is due today - "Next alarm:
 * 8:00 am" there reads like a contradiction, and tomorrow morning is exactly what it means.
 *
 * Until 2026-12-01 that case printed a word and an hour ("tomorrow 08:00"), which is true only for one
 * night and is not a date. It now reads "tomorrow, 8 Dec, at 08:00", and anything further out
 * "Wed 10 Dec, at 08:00". A moment on today's day is still just the hour. Pinned by
 * `NextAlarmNamesItsDayTest`.
 */
fun fmtWhen(millis: Long): String {
    // One reading of the clock, not two. This used to ask twice - once for the day comparison and once
    // inside relativeDay through today() - and a call that straddled local midnight would answer about
    // two different days in one line.
    val now = System.currentTimeMillis()
    if (dayKeyOf(millis) == dayKeyOf(now)) return clockText(millis)
    val day = dayOf(millis)
    val word = relativeWord(day)?.takeIf { it != "today" }
    val clock = clockText(millis)
    // The date goes on the line even where a word would do. "tomorrow" is only true for one night, and
    // this line is still being read two days later by someone whose heading has moved on without it.
    return if (word == null) "${day.format(dayFmt)}, at $clock"
    else "$word, ${day.format(dmyFmt)}, at $clock"
}

/** "today" / "tomorrow" / "yesterday" for the lists; a date for anything further out. */
fun relativeDay(day: LocalDate): String = relativeWord(day) ?: day.format(dayFmt)

/**
 * The one place the three relative words are decided, so [relativeDay] and [fmtWhen] cannot drift into
 * disagreeing about which days have a name. Null means "no word for this - it needs a date".
 */
private fun relativeWord(day: LocalDate): String? =
    when (day.toEpochDay() - today().toEpochDay()) {
        0L -> "today"
        1L -> "tomorrow"
        -1L -> "yesterday"
        else -> null
    }
