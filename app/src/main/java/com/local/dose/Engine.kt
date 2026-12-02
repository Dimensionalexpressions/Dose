package com.local.dose

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import java.time.LocalDate
import java.util.Date

/** The timing numbers, in the units the user thinks in. Settings reads and writes this. */
data class Timing(
    val wakeGapHours: Int,
    val leadMinutes: Int,
    val retryMinutes: Int,
    val nagMinutes: Int,
    val askByHour: Int,
    val quietFromHour: Int,
    val quietToHour: Int,
)

/**
 * Every decision the app makes, in one class, with no Android lifecycle inside it.
 *
 * The rules, in the order they matter:
 *
 *  1. A wake event is the first *unlock* after at least [Timing.wakeGapHours] with no unlock at all.
 *     It anchors one prompt at [Timing.leadMinutes] later, and nothing else that day moves it: five
 *     unlocks in the first ten minutes is one timer, not five. The anchor is deliberately not "the
 *     first screen-on" - checking the clock at 03:00 must not start a timer whose reminder then
 *     lands at 04:00, which is the failure that turns a reminder app into an alarm clock.
 *  2. The prompt is armed at most once per calendar day, where the day is the day the *reminder*
 *     lands on. Wake at 23:50 and the prompt belongs to tomorrow; later unlocks that morning cannot
 *     start a second one.
 *  3. Unanswered: prompt, then [Timing.retryMinutes] twice, then every [Timing.nagMinutes], the wording
 *     harder each time and never running out. Answering stops it immediately.
 *  4. The ladder has no deadline. It asks until the person answers, because the job is to get the dose
 *     taken, not to close a book. A day *ends* instead - at midnight, or at the next detected wake-up
 *     for someone whose day crosses midnight - and only at that point does anything still unanswered
 *     become MISSED, with [NO_ANSWER_NOTE] as its reason: the app knows nobody said anything, it does
 *     not know that no tablet was swallowed. [Timing.askByHour] is the floor under a day, not a ceiling
 *     over it: if no unlock has happened at all by that hour, a prompt goes out anyway, so a day with
 *     zero alerts cannot happen.
 *  5. Between [Timing.quietFromHour] and [Timing.quietToHour] the ladder waits instead of buzzing
 *     through the night; it resumes at the end of the quiet window. Those hours are the only brake on
 *     the ladder apart from answering, which is what it costs to be asked until you answer.
 *
 * Nothing here is a coroutine, a worker, or a service. The app is not running when an alarm fires;
 * the receiver calls in, this class reads state from active.db, acts, and the process is free to die.
 * Every step is idempotent because every alarm's identity is its own URI - arming the same alarm
 * twice replaces it rather than adding one - so a reboot, a double broadcast, or [reArmAll] running
 * after a schedule edit all converge on the same set of live alarms.
 */
class Engine(
    private val context: Context,
    private val active: ActiveStore,
    private val vault: VaultStore,
    private val lines: Lines,
) {
    private val alarms: AlarmManager = context.getSystemService(AlarmManager::class.java)

    // ==== what the receivers call ===============================================================

    /**
     * USER_PRESENT: a real unlock, not a glance at the lock screen. This is the only thing that can
     * start the day's timer.
     */
    fun onUserPresent() = guard("userPresent") {
        val now = System.currentTimeMillis()
        val last = active.num(Setting.LAST_INTERACT, 0L)
        Notifier.stopSounding(context)
        active.setNum(Setting.LAST_INTERACT, now)

        val candidate = dayKeyOf(now + leadMs())
        if (active.str(Setting.BUNDLE_DAY, "") == candidate) {
            // Already anchored for that day. Never move the anchor; only catch up if the phone was
            // off or asleep when the prompt was due.
            if (active.str(Setting.PROMPTED_DAY, "") != candidate) {
                val due = liveAnchor(candidate, now)
                if (due != null && due <= now) fireWake(candidate)
            }
            return@guard
        }

        val gap = if (last == 0L) Long.MAX_VALUE else now - last
        if (gap >= wakeGapMs()) anchorWake(candidate, now + leadMs())
    }

    /** SCREEN_ON: enough to stop a buzzing notification, not enough to count as an interaction. */
    fun onScreenOn() = runCatching { Notifier.stopSounding(context) }

    /**
     * SCREEN_OFF is an interaction - they were holding the phone - so it resets the 7-hour idle
     * clock. A 03:00 notification check therefore cannot become a wake event.
     */
    fun onScreenOff() = guard("screenOff") {
        active.setNum(Setting.LAST_INTERACT, System.currentTimeMillis())
    }

    fun onBoot() = guard("boot") { reArmAll(catchUp = true) }

    /** The one alarm callback. Everything above is a reason to arm; this is the reason firing. */
    fun onAlarm(kind: AlarmKind, dayKey: String, medId: Long, dueAt: Long, tier: Int) =
        guard("alarm:${kind.name}") {
            Log.i(TAG, "onAlarm ${kind.name} day=$dayKey tier=$tier due=$dueAt")
            when (kind) {
                AlarmKind.WAKE_PROMPT ->
                    if (active.str(Setting.PROMPTED_DAY, "") != dayKey) fireWake(dayKey)

                AlarmKind.TIMED -> onTimed(dayKey, medId, dueAt)
                AlarmKind.LADDER -> onLadder(dayKey, tier)
                AlarmKind.DAY_END -> runDayEnd(dayKey)
            }
        }

    // ==== the chain ==============================================================================

    /**
     * Lock the anchor for the day and arm the single prompt. Called from exactly one place, the
     * wake-event branch above, so there is one owner of "has today's timer started yet".
     */
    private fun anchorWake(dayKey: String, dueAt: Long) {
        // The wake-up itself is the day-end for anyone who chose "close my day when I next wake up".
        closePastDays()
        active.setStr(Setting.WAKE_DAY, dayKeyOf(System.currentTimeMillis()))
        active.setStr(Setting.BUNDLE_DAY, dayKey)
        active.setNum(Setting.WAKE_DUE, dueAt)
        ensureDayEnd(dayKey)

        // The anchor stays exactly where it was earned - an hour after the wake that started it - because
        // that is the dose's own time and it belongs in the log. Only the *buzz* moves: a prompt that
        // lands between 22:00 and 06:00 is not a reminder, it is a wake-up call, and the person who
        // glanced at a message at 23:40 has done nothing to deserve a noise at 00:40.
        // A prompt that cannot fit before the day closes must not simply vanish: the person would be
        // logged as never having answered a question that was never asked. It goes out silently instead,
        // and the day-end close-out says plainly that it was left unanswered.
        val at = pushOutOfQuiet(dueAt, dayEndMs(dayKey))
        if (at == null) {
            Log.i(TAG, "prompt for $dayKey cannot fit before the day closes: posting it silently")
            val pending = active.pending(dayKey)
            if (pending.isNotEmpty()) {
                Notifier.postQuiet(
                    context,
                    lines.title(pending.size, discreet()),
                    lines.body(1, tone(), dayKey.hashCode() / 7) +
                        " (silent - it falls in your quiet hours, and this day closes before " +
                        "they end.)",
                )
            }
        } else arm(AlarmKind.WAKE_PROMPT, "w", dayKey, at)
        Log.i(TAG, "anchored prompt for $dayKey at ${fmtStamp(at ?: dueAt)}")
    }

    /** The prompt itself: create today's slots, post them, start the ladder. */
    private fun fireWake(dayKey: String) {
        val day = dayFromKey(dayKey) ?: return
        // Covers the paths that reach a prompt without going through [anchorWake] - a boot catch-up, or
        // the safety net - so a day that ended while the phone was off is closed out and said out loud
        // at the first moment the person is awake to read about it.
        closePastDays()
        // A dose has the time it was earned at: an hour after the unlock that started the day. But the
        // stored anchor belongs to a day, and an anchor from yesterday must not stamp today's slots at
        // yesterday's hour - that would put a 07:00 dose in the calendar for a day that had no unlock
        // at 06:00. With no anchor for this day, the moment of firing *is* the dose's time.
        val now = System.currentTimeMillis()
        val due = if (active.str(Setting.BUNDLE_DAY, "") == dayKey) active.num(Setting.WAKE_DUE, now)
        else now.also { Log.i(TAG, "no anchor belongs to $dayKey: this prompt fires at its own moment") }
        val byMed = active.schedules().filter { it.enabled }.groupBy { it.medId }
        val meds = active.meds()
        Log.i(TAG, "fireWake $dayKey: ${meds.size} med(s) configured")

        if (meds.isEmpty()) {
            // The one state in which the app is running, armed and completely useless. Say so,
            // once a day, on the silent channel - a person who is bad at their meds should not have
            // to discover at the end of the day that nothing was ever configured.
            if (active.str(Setting.NUDGE_DAY, "") != dayKey) {
                active.setStr(Setting.NUDGE_DAY, dayKey)
                Notifier.postQuiet(
                    context,
                    "No meds set up yet",
                    "Open Dose and add a med. Until then there is nothing to remind you about.",
                )
            }
            return
        }

        meds.forEach { med ->
            // `byMed` holds only enabled schedules, so a missing entry means every schedule this med
            // has is switched off - and "switched off" has to mean no dose on today's list either, not
            // merely no alarm. It used to fall through to the wake branch below and produce a slot
            // anyway, so turning a med off changed nothing a person could see.
            val own = byMed[med.id] ?: return@forEach
            val wakeRules = own.filter { it.kind == Kind.WAKE }
            if (wakeRules.isEmpty()) return@forEach  // timed-only med: its own alarms make its slots
            if (wakeRules.any { it.dosingOn(day) }) active.insertDue(med.id, due, dayKey, Kind.WAKE)
        }
        active.setStr(Setting.PROMPTED_DAY, dayKey)
        postPrompt(dayKey, 1)
    }

    /** A med with its own clock time. */
    private fun onTimed(dayKey: String, medId: Long, dueAt: Long) {
        val day = dayFromKey(dayKey) ?: return
        val stillScheduled = active.schedules().any {
            it.medId == medId && it.kind == Kind.TIMED && it.enabled && it.dosingOn(day)
        }
        // An alarm left behind by a schedule that has since been edited or turned off. Not an error;
        // this is why stale alarms are ignored instead of trusted.
        if (!stillScheduled) return
        active.insertDue(medId, dueAt, dayKey, Kind.TIMED)
        // Asked about at whatever rung the app is already on, which [postPrompt] works out; a dose
        // becoming due is not a new chain starting at the polite end.
        postPrompt(dayKey, 1)
    }

    private fun onLadder(dayKey: String, tier: Int) {
        // Deliberately *not* "ignore a chain belonging to a previous day": in the next-wake mode a dose
        // from a day that crossed midnight is still askable, and silently dropping the rung is how the
        // ladder stopped asking at midnight whatever the settings said. A day that has been closed out
        // has no pending rows, which is the test that actually means "nothing left to ask about".
        if (active.pending(dayKey).isEmpty()) {
            if (dayKey == dayKeyOf(System.currentTimeMillis())) {
                active.setNum(Setting.LADDER_NEXT, 0L)
                Notifier.cancelAll(context)
            }
            return
        }
        postPrompt(dayKey, tier.coerceAtLeast(1))
    }

    /**
     * Post the day's bundle. One notification for the whole app, re-posted under the same id so
     * every retry makes it sound again instead of stacking five copies in the shade. The tier goes to
     * [Lines.body] with it; the pool does not run out, it gets harder to ignore.
     *
     * [tier] is what this caller thinks the rung should be, and it is a floor rather than the answer:
     * a chain already running always wins, because the alternative is a reminder that got quieter.
     */
    private fun postPrompt(dayKey: String, tier: Int) {
        val pending = active.pending(dayKey)
        if (pending.isEmpty()) {
            if (dayKey == dayKeyOf(System.currentTimeMillis())) {
                Notifier.cancelAll(context)
                active.setNum(Setting.LADDER_NEXT, 0L)
            }
            return
        }
        // Never walk the ladder backwards. There is one ladder alarm for the whole app and one rung
        // number stamped with the day it last fired for, so reading the rung only for a matching day -
        // which is what has to be done to be honest about that stamp - means a dose becoming due on a
        // day that has not been asked about yet looks like a fresh chain at rung 1. The first timed dose
        // after midnight, or the wake ask of a new day, would then replace a reminder that was already
        // three rungs deep with a polite knock and start the climb again from the bottom: later, never
        // sooner, but also never softer. A chain counts as running while its next rung is still armed,
        // which is what lets a day that has been answered - or a day that has closed - begin politely.
        val rung = maxOf(tier, rungLive())
        val body = lines.body(rung, tone(), dayKey.hashCode() / 7 + rung * 31)
        // A picture of the pill goes with the ask when the ask is about exactly one dose. That limit is
        // deliberate and not shyness about the code: the photograph exists so a person can check "is
        // this the tablet I think it is?" before they put anything in their mouth, and beside a list of
        // three names one picture answers none of them - it only hints that the first is the one to
        // take. With nothing waiting but one dose, the picture and the question are about the same pill.
        // The lookup is the one the screens use, wake doses included: Notifier keeps the image off a
        // locked screen, so reading it here costs a person nothing they did not already pay by setting
        // a reminder at all.
        val photo = pending.singleOrNull()?.let { r ->
            if (r.kind == Kind.WAKE) active.photo(r.medId, PillPhotos.MED_SLOT)
            else active.photoFor(r.medId, PillPhotos.minuteOf(r.dueAt))
        }
        Notifier.postPrompt(
            context = context,
            title = lines.title(pending.size, discreet()),
            body = body,
            medNames = lines.askNames(pending.map { it.medName to it.dueAt }, ::clockOf),
            tier = rung,
            discreet = discreet(),
            photo = photo,
        )
        active.setStr(Setting.TIER, "$dayKey:$rung")
        active.bumpPrompts(dayKey)

        if (pastDayEnd(dayKey)) {
            // The day closed while this was being posted - a midnight alarm Doze deferred, or a nudge
            // arriving after the close-out. One copy, no chain: the next thing this day hears is the
            // close-out itself.
            active.setNum(Setting.LADDER_NEXT, 0L)
        } else {
            armLadder(dayKey, rung + 1)
        }
    }

    /**
     * Schedule the next rung. Same alarm identity every time, so this replaces the pending one.
     *
     * Nothing here asks "have we asked enough times" or "is it past the hour". The only reasons this
     * returns without arming are that the day has closed, or that quiet hours leave no room before it
     * does - both of which mean there is nobody left to ask yet, not that asking has been given up on.
     */
    private fun armLadder(dayKey: String, nextTier: Int) {
        val now = System.currentTimeMillis()
        val step = if (nextTier <= 3) retryMs() else nagMs()
        val end = dayEndMs(dayKey)
        val wanted = now + step
        if (wanted >= end) {
            ensureDayEnd(dayKey)
            active.setNum(Setting.LADDER_NEXT, 0L)
            return
        }
        val at = pushOutOfQuiet(wanted, end) ?: run {
            ensureDayEnd(dayKey)
            active.setNum(Setting.LADDER_NEXT, 0L)
            return
        }
        arm(AlarmKind.LADDER, "l", dayKey, at, medId = 0L, tier = nextTier)
        active.setNum(Setting.LADDER_NEXT, at)
    }

    /**
     * Do not buzz between 22:00 and 06:00. Returns null when the quiet window runs past the end of the
     * day, which in the next-wake mode it cannot: there `end` is never a moment on the clock.
     */
    private fun pushOutOfQuiet(at: Long, cut: Long): Long? {
        val from = active.num(Setting.QUIET_FROM, 22L).toInt()
        val to = active.num(Setting.QUIET_TO, 6L).toInt()
        if (from == to) return at
        var candidate = at
        repeat(2) {
            val hour = hourOf(candidate)
            val inside = if (from < to) hour in from until to else hour >= from || hour < to
            if (!inside) return candidate
            // Asleep before the window closes -> resume at the end of it tonight. Inside it after
            // midnight -> resume at the end of it today.
            val day = dayOf(candidate)
            candidate = if (hour >= from) atTime(day.plusDays(1), to, 0) else atTime(day, to, 0)
        }
        return if (candidate < cut) candidate else null
    }

    /**
     * The end of a day: anything still unanswered is written as missed with [NO_ANSWER_NOTE], the
     * notification goes away, and tomorrow starts being armed. Reached from the day-end alarm (midnight
     * mode), from [closePastDays] at a detected wake-up, and from the sweep on launch.
     *
     * Two things it is careful about. [Active.markDayMissed] returns only rows it actually changed, so a
     * day that is already closed cannot notify twice; and silencing the shade is allowed only when the
     * day being closed *is* today, because otherwise closing last week's dose from the calendar would
     * take away a reminder that is asking about today.
     */
    private fun runDayEnd(dayKey: String) {
        val missed = active.markDayMissed(dayKey)
        if (missed.isEmpty()) return
        Log.i(TAG, "day end closing $dayKey: ${missed.size} unanswered")
        if (active.str(Setting.DAY_END_DAY, "") != dayKey) {
            active.setStr(Setting.DAY_END_DAY, dayKey)
            Notifier.postQuiet(context, "The day closed", lines.dayClosed(missed.size, dayEndOnWake()))
        }
        val today = dayKeyOf(System.currentTimeMillis())
        // Silencing the shade belongs to the day on screen now: closing last week's dose from the
        // calendar must not take away a reminder that is asking about this morning.
        if (dayKey == today) {
            Notifier.cancelAll(context)
            active.setNum(Setting.LADDER_NEXT, 0L)
        } else if (active.pending(today).isEmpty()) {
            Notifier.cancelAll(context)
        }
        armForward()
    }

    /**
     * Anything still unanswered on a day that has ended, closed out now.
     *
     * In the next-wake mode this *is* the day-end: the 7-hour idle gap is the only clock someone working
     * nights can be marked by, so a dose belonging to a day that crossed midnight stays askable right up
     * to the moment they wake. In midnight mode the midnight alarm has normally been there first and
     * this finds nothing to do.
     */
    private fun closePastDays() = guard("closePastDays") {
        val todayKey = dayKeyOf(System.currentTimeMillis())
        active.stalePendingDays(todayKey).forEach { runDayEnd(it) }
    }

    /**
     * Called at boot, after a clock or timezone change, after any schedule edit, and on replace.
     * Cancels this app's alarms - it has no others - and re-derives the whole set from settings and
     * schedules, which is why nothing else has to keep track of what it armed.
     */
    /**
     * Re-derive every alarm from what is stored. Idempotent, so it is safe after anything changes.
     *
     * `catchUp` is the one dangerous flag: it allows a wake prompt whose moment has already passed to
     * fire immediately. Only the boot path sets it - after a reboot the phone was genuinely asleep
     * through the moment. Every other caller is the person editing their own schedule inside the app,
     * and buzzing them while they are standing there with the phone in their hand is not a reminder.
     */
    fun reArmAll(catchUp: Boolean = false) = guard("reArmAll") {
        sweepPastDays()
        clearArmedAlarms()
        val now = System.currentTimeMillis()
        val todayKey = dayKeyOf(now)

        liveAnchor(todayKey, now)?.let { due ->
            if (due > now) arm(AlarmKind.WAKE_PROMPT, "w", todayKey, due)
            else if (catchUp) fireWake(todayKey)
        }
        if (active.pending(todayKey).isNotEmpty() && active.str(Setting.PROMPTED_DAY, "") == todayKey) {
            armLadder(todayKey, rungStampedFor(todayKey) + 1)
        } else {
            // `clearArmedAlarms` above has just taken whatever ladder alarm was pending away with
            // everything else. When no new rung is armed, the stored moment has to go with it: it is a
            // time with nothing behind it, and while no screen prints one the day is answered, every log
            // afterwards keeps reporting an ask that will never arrive. Measured on 2026-11-25: a rung
            // stamped for 08:08 survived the alarm being cancelled, and said so for two days.
            // The rung count lives in [Setting.TIER], not here, so this cannot make the ladder start
            // asking more or less loudly - only less falsely.
            active.setNum(Setting.LADDER_NEXT, 0L)
        }
        armTimedForDay(todayKey)
        ensureDayEnd(todayKey)
        ensureBackstop(todayKey, now)
        for (offset in 1L..ARM_AHEAD_DAYS) armDayAhead(today().plusDays(offset), now)
        active.pruneOlderThan(dayKeyOf(now - 7L * DAY))
        // Last, deliberately: the ladder arming above is a promise about doses the app has already
        // asked about, and adding a medication is not a reason to start a fresh chain of noises.
        syncToday(now)
    }

    /**
     * Put today's list in sync with what is configured, right now, without touching an alarm.
     *
     * Until now the only two things in this file that ever wrote a dose row were alarms: the wake
     * prompt and each timed reminder. That is fine for a day being lived through, and completely wrong
     * the moment a med is added - by then today's prompt has often already fired, and a timed slot at
     * 08:00 has no alarm left to fire at all. The result was a medication that was configured, armed
     * for tomorrow, and *invisible today*: "have I taken today's X?" had no line to look at. Same for
     * a med added after the app was killed and restarted, or after an update swallowed the process.
     *
     * So anything scheduled to be dosed today gets its slot here, at the time the schedule says -
     * including a time that has already gone by. Someone adding a med in the evening may perfectly well
     * have taken it that morning and want the log to say so; being able to record the past is what
     * separates this from an alarm clock.
     *
     * It creates rows and nothing else. No notification, no ladder: adding a med is not a reminder, and
     * the person is standing in front of the list, which is where the answer gets given. Re-running it
     * is free - `insertDue` is an INSERT OR IGNORE on (medId, dueAt), and the alarms write the same
     * keys, so a slot created here and a slot created later by its alarm are the same row.
     */
    fun syncToday(now: Long = System.currentTimeMillis()) = guard("syncToday") {
        val dayKey = dayKeyOf(now)
        val day = dayFromKey(dayKey) ?: return@guard
        val byMed = active.schedules().filter { it.enabled }.groupBy { it.medId }
        // Schedules are not joined to meds anywhere in the store, so a med that has been put away can
        // leave rows behind. Nothing on the schedule of something the person has finished with is ever a
        // dose they are being asked about, so an unanswered row like that comes off today's list here -
        // deleting a med clears its own rows as it goes, and this is what removes the ones an older
        // build or a killed process left. Before the emptiness check, deliberately: deleting the last
        // medication is the case where a leftover row would otherwise have nowhere to be noticed.
        val living = active.meds().mapTo(mutableSetOf()) { it.id }
        val dropped = active.dropUnaskedForMissing(living, dayKey)
        if (dropped > 0) Log.i(TAG, "syncToday $dayKey: $dropped slot(s) of med(s) that are gone came off the list")
        if (byMed.isEmpty()) return@guard

        // The wake bundle's moment belongs to the day, not to this call: it is the hour the day
        // actually started, and every wake dose on it shares it. A day whose bundle has not happened
        // yet gets no wake slot - inventing "due 19:04" for a morning that has not been lived would
        // put a lie in the log, and tomorrow's prompt will ask about it properly.
        val wakeDue: Long? = when {
            active.str(Setting.BUNDLE_DAY, "") == dayKey -> active.num(Setting.WAKE_DUE, 0L)
            else -> active.due(dayKey).firstOrNull { it.kind == Kind.WAKE }?.dueAt
        }?.takeIf { it > 0L }

        val before = active.due(dayKey).size
        byMed.forEach { (medId, own) ->
            if (medId !in living) return@forEach
            own.filter { it.kind == Kind.TIMED && it.dosingOn(day) }.forEach { s ->
                val at = s.atInstant(day)
                // A minute that has already gone is not turned into a dose when the schedule was written
                // after it went. Measured on 2026-11-25: a medication added at 21:48 for 8:00 am produced
                // "8:00 am already past, PENDING, asked 0 time(s)" on Today's list, with no alarm of any
                // kind behind it - and at midnight the day closes it as `never answered`, which is a
                // missed dose in the record for a time of day when this medication did not yet exist.
                // People write their medicines down in the evening; the first dose of a morning tablet is
                // the next morning, exactly as the wake kind already promises.
                //
                // anchorDay is the day this person wrote the schedule down - a new one is stamped with
                // today, and only changing the repeat moves it - so the case the other way round still
                // works: a medication added at 07:00 keeps its 8:00 am today, because that minute had not
                // gone when it was written down. And anything whose anchor is an earlier day fills in
                // today's row the way it always has, so a phone that was off all day loses nothing it
                // could honestly have logged. [insertDue] is an insert-and-ignore, so this never rewrites
                // or removes a row that is already there - it only refuses to invent one.
                // Three ways this minute can be behind us, and they are not the same sentence.
                when {
                    at > now -> active.insertDue(medId, at, dayKey, Kind.TIMED)
                    // A minute that went by while this reminder was switched off was a minute the app
                    // was told, by the person's own thumb, not to ask. Turning it back on later must not
                    // put a dose on the list that was never going to be asked about: at the end of the
                    // day that row closes as `never answered`, which is a missed dose of a medicine that
                    // was deliberately off. Measured on the source on 2026-11-28 - the second branch
                    // below let it through, because a reminder switched off today was written down on an
                    // earlier day and that guard only asks about the day it was written.
                    wasOffWhenItPassed(s.id, at) -> Log.i(TAG,
                        "syncToday $dayKey: ${fmtHourMinute(s.hour, s.minute)} is not made a dose - this " +
                            "reminder was switched off when that minute went by")
                    s.anchorDay == day.toEpochDay() -> Log.i(TAG,
                        "syncToday $dayKey: ${fmtHourMinute(s.hour, s.minute)} is not made a dose " +
                            "for something written down after it passed")
                    else -> active.insertDue(medId, at, dayKey, Kind.TIMED)
                }
            }
            val wakeRules = own.filter { it.kind == Kind.WAKE }
            if (wakeDue != null && wakeRules.isNotEmpty() && wakeRules.any { it.dosingOn(day) }) {
                active.insertDue(medId, wakeDue, dayKey, Kind.WAKE)
            }
        }
        // Worth a line: "my med is not on the list" is answerable from the log afterwards, and if this
        // one says nothing then the schedule itself - not the list - is where to look.
        val added = active.due(dayKey).size - before
        if (added > 0) Log.i(TAG, "syncToday $dayKey: $added slot(s) were missing from today's list")
        // And now the other direction: a time of day that has been moved away from. The rows above are
        // added by the same code that never removes the old one, so without this a person who edits
        // 8:00 am to 9:00 am is asked about two doses today and is logged as having missed one of them.
        val live = mutableSetOf<Pair<Long, Long>>()
        byMed.forEach { (medId, own) ->
            if (medId !in living) return@forEach
            own.filter { it.kind == Kind.TIMED && it.dosingOn(day) }.forEach { live += medId to it.atInstant(day) }
            if (wakeDue != null && own.any { it.kind == Kind.WAKE && it.dosingOn(day) }) live += medId to wakeDue
        }
        val moved = active.dropUnaskedUnscheduled(dayKey, byMed.keys, live)
        if (moved > 0) Log.i(TAG, "syncToday $dayKey: $moved slot(s) nobody was asked about, of a time of day " +
            "the schedules no longer name, came off the list")
    }

    /**
     * Was this reminder switched off at the moment its own time of day went by today?
     *
     * [Vault.updateSchedule] stamps `onAt:<schedule id>` in the working store on the thumbprint that
     * switches a reminder back on, and nothing else writes that key. So a minute that sits behind the
     * stamp is a minute this app was not allowed to ask about, and honesty in the log - and in
     * tomorrow's count of missed doses - means no row for it. A reminder that has never been switched
     * off has no stamp and behaves exactly as it always has.
     */
    private fun wasOffWhenItPassed(schedId: Long, at: Long): Boolean {
        val onSince = active.num(ON_AT_PREFIX + schedId, 0L)
        return onSince > 0L && at < onSince
    }

    /**
     * The next moment this schedule will actually make noise, inside the next [FIRST_ASK_DAYS] days - or
     * null when no day in that stretch is switched on for it.
     *
     * Asked by the screens that are about to write a time down, or are busy editing one, so that the
     * promise on screen is made out of the same arithmetic the alarms are built from and never out of
     * what the boxes happen to say. That arithmetic is [Schedule.dosingOn] plus [Schedule.atInstant],
     * walked day by day with anything already behind the clock skipped.
     */
    fun firstAskAt(s: Schedule): Long? {
        val probe = s.copy(
            hour = s.hour.coerceIn(0, 23),
            minute = s.minute.coerceIn(0, 59),
            everyDays = s.everyDays.coerceAtLeast(1),
        )
        val now = System.currentTimeMillis()
        return (0L until FIRST_ASK_DAYS)
            .map { today().plusDays(it) }
            .filter { probe.dosingOn(it) }
            .map { probe.atInstant(it) }
            .firstOrNull { it > now }
    }

    /**
     * What the stored wake anchor means right now: a moment still to come, a miss worth catching up
     * on, or nothing at all.
     *
     * An anchor in the past is not an instruction to buzz. Most of the time it is a leftover - the
     * anchor was written at 03:43 by something else and the person is standing in the app at 11:00
     * adding their first med; or the phone was rebuilt and re-armed hours after the moment passed.
     * Buzzing in those cases is worse than silence, because it is a reminder that arrives when the
     * person is already holding the phone, which teaches them the reminder means nothing. Past the end
     * of the day the morning is history whatever the file says - and in the next-wake mode no moment on
     * the clock is the end of the day, which is why [CATCH_UP] rather than midnight bounds it there.
     */
    private fun liveAnchor(todayKey: String, now: Long): Long? {
        if (active.str(Setting.BUNDLE_DAY, "") != todayKey) return null
        if (active.str(Setting.PROMPTED_DAY, "") == todayKey) return null
        val due = active.num(Setting.WAKE_DUE, 0L)
        if (due <= 0L) return null
        if (due > now) return due
        if (now >= dayEndMs(todayKey) || now - due > CATCH_UP) return null
        return due
    }

    private fun armTimedForDay(dayKey: String) {
        val day = dayFromKey(dayKey) ?: return
        val now = System.currentTimeMillis()
        active.schedules().forEach { s ->
            if (!s.enabled || s.kind != Kind.TIMED || !s.dosingOn(day)) return@forEach
            val at = s.atInstant(day)
            if (at > now) arm(AlarmKind.TIMED, s.id.toString(), dayKey, at, medId = s.medId)
        }
    }

    /**
     * Arm the alarm that closes this day. In the next-wake mode there is no such moment on the clock, so
     * there is nothing to arm and the close happens in [closePastDays] instead.
     */
    private fun ensureDayEnd(dayKey: String) {
        val at = dayEndMs(dayKey)
        if (at == Long.MAX_VALUE) return
        if (at > System.currentTimeMillis() && active.str(Setting.DAY_END_DAY, "") != dayKey) {
            arm(AlarmKind.DAY_END, "c", dayKey, at)
        }
    }

    /**
     * The promise that cannot be left to the wake detector: *"I should have 1 alert unless I have
     * stated taken or skipped by 1 pm each day."*
     *
     * Every other path in this file needs an unlock to have happened first - seven hours of silence
     * and then a screen. A day spent with the phone face-down, or on a charger with the notifications
     * glanced at without a fingerprint, produces no unlock at all, and then the correct behaviour of
     * the wake logic is to say nothing. That is a day with zero alerts, which is the exact failure the
     * whole app exists to prevent. So at [Timing.askByHour], if the day is still completely untouched,
     * prompt anyway. This is the floor under the day and the only place a fixed hour still decides
     * anything; it has stopped being a deadline as well.
     *
     * The conditions are all reasons *not* to add a noise, and each one is checked rather than
     * assumed: the day has not already been prompted; no real anchor is waiting to fire (that one is
     * armed under a different slot, so it would otherwise sit alongside and buzz a second time); the
     * day has no slots at all, whether answered or not - a person who marked their meds from the
     * calendar has earned the silence; and something is actually scheduled to be dosed today.
     *
     * If its own moment has already gone by it is not armed, and it is not caught up later: this
     * arrives as an instruction to take medication, and a 14:05 "take your morning meds" is worse than
     * nothing - the day it belongs to has gone. Tomorrow's is armed tonight along with tomorrow's
     * alarms, which is what makes the net real for a phone that is never unlocked at all.
     */
    private fun ensureBackstop(dayKey: String, now: Long) {
        // Each of these is a reason to stay quiet, and each one gets said out loud. A day that ends
        // with no alert has to be explainable afterwards - to me, or to the person who missed their
        // meds and is asking why. Silence that has to be reverse-engineered from the source is how
        // this file kept producing bugs I could only guess at.
        val day = dayFromKey(dayKey)
        if (day == null) {
            Log.i(TAG, "backstop stands down for $dayKey: its day key does not parse")
            return
        }
        val waking = active.schedules().filter { it.enabled && it.kind == Kind.WAKE }
        val scheduled = waking.any { it.dosingOn(day) }
        val reason = when {
            active.str(Setting.PROMPTED_DAY, "") == dayKey -> "it has already been prompted"
            liveAnchor(dayKey, now) != null -> "a real wake prompt is armed for it"
            active.due(dayKey).isNotEmpty() -> "the day already has entries, answered or not"
            waking.isEmpty() -> "no wake reminder is switched on"
            // A day with a dose on it always gets the net: without an unlock nothing else will ask.
            scheduled -> null
            weekdaySwitchedOff(waking, day) -> "every reminder has " +
                Schedule.weekdayNames()[day.dayOfWeek.value - 1] + " switched off"
            !alertQuietDays() -> "the repeat leaves it out and asking anyway is switched off"
            else -> null
        }
        if (reason != null) {
            Log.i(TAG, "backstop stands down for $dayKey: $reason")
            return
        }

        val at = askByMs(dayKey)
        if (at <= now) {
            Log.i(TAG, "backstop stands down for $dayKey: its moment (${fmtStamp(at)}) is already past")
            return
        }
        val whenMs = pushOutOfQuiet(at, dayEndMs(dayKey))
        if (whenMs == null) {
            Log.i(TAG,
                "backstop stands down for $dayKey: quiet hours leave no room before " +
                    fmtStamp(dayEndMs(dayKey)))
            return
        }
        arm(AlarmKind.WAKE_PROMPT, "b", dayKey, whenMs)
        Log.i(TAG, "backstop armed for $dayKey at ${fmtStamp(whenMs)} - nothing has prompted or answered it")
    }

    /**
     * What this setup actually means, day by day from today, in words. The med card shows these
     * lines and `--es test days` prints them, so there is one version of the truth instead of a
     * screen that says one thing and an engine that quietly does another.
     *
     * No med names: these lines go to logcat, and a med name is the part that is PHI.
     */
    fun dayPlan(span: Int = 14): List<String> {
        val scheds = active.schedules()
        val now = System.currentTimeMillis()
        val todayKey = dayKeyOf(now)
        return (0 until span).map { offset ->
            val day = today().plusDays(offset.toLong())
            val live = scheds.filter { it.enabled && it.dosingOn(day) }
            val label = fmtDayHeading(day)
            if (live.isEmpty()) {
                val why = scheds.mapNotNull { it.skippedBecause(day) }.distinct().joinToString("; ")
                return@map if (why.isEmpty()) "$label: nothing is set up yet" else "$label: quiet - $why"
            }
            val isToday = offset == 0
            val wake = live.count { it.kind == Kind.WAKE }
            val timed = live.filter { it.kind == Kind.TIMED }.sortedBy { it.atInstant(day) }
            val parts = buildList {
                if (wake > 0) {
                    // A wake ask is a promise about a morning, not a record of one. Until this day has
                    // started, and until its prompt has gone out, nothing about it has happened - and
                    // `--es test days` used to print "1 an hour after unlocking" for days whose bundle
                    // never took place, which is a dose the log describes and nobody was ever asked
                    // about. Naming it as still to come is the whole correction.
                    val bundleDone = active.str(Setting.BUNDLE_DAY, "") == todayKey ||
                        active.str(Setting.PROMPTED_DAY, "") == todayKey
                    add(
                        "$wake an hour after unlocking" +
                            if (isToday && !bundleDone)
                                " (still to come - it goes out an hour after you first unlock)"
                            else "",
                    )
                }
                if (timed.isNotEmpty()) {
                    // The clock times themselves, not just a count. A line that says "1 at a set time"
                    // cannot be checked against the phone's alarm list or against what the person
                    // remembers writing down; a line that says "1 at a set time (7:05 pm)" can.
                    add("${timed.size} at a set time (" + timed.joinToString(", ") {
                        fmtHourMinute(it.hour, it.minute)
                    } + ")")
                    val gone = timed.count { it.atInstant(day) <= now }
                    if (isToday && gone > 0) {
                        add("$gone of those time(s) have already gone by today - they are on today's " +
                            "list only where the app could have asked about them")
                    }
                }
            }
            "$label: $parts"
        }
    }

    /**
     * True when every switched-on wake reminder has this weekday turned off in the day picker.
     *
     * That is a day the person named - "no alert on Mondays" - which is allowed to be silent. A day
     * that is merely skipped by an every-2-days pattern was named by nobody, and does not get that
     * pass. This is the whole difference between the two, so it is worth its own function.
     *
     * A reminder with no day chosen at all does not count as a stated day off either. Turning every
     * circle off is not "no alerts on Tuesdays", it is a reminder that has quietly stopped existing -
     * one tap on "none" would mute the whole app forever and look like a phone that never rang. Such
     * a setup still gets the safety net, and the card says so out loud.
     */
    private fun weekdaySwitchedOff(waking: List<Schedule>, day: LocalDate): Boolean =
        waking.all { it.enabled && it.weekdays != 0 } &&
            waking.all { it.weekdays and (1 shl (day.dayOfWeek.value - 1)) == 0 }

    /**
     * The raw flags, one line per schedule, for `--es test audit`. The card shows the plan in words;
     * when the words and the felt truth disagree, this is the line that settles it. No med names.
     */
    fun scheduleAudit(): List<String> = active.schedules().map {
        "sched: kind=" + it.kind + " enabled=" + it.enabled +
            " weekdays=0b" + it.weekdays.toUInt().toString(2).padStart(7, '0') +
            " every=" + it.everyDays + " anchor=" + it.anchorDay +
            (if (it.enabled && it.weekdays == 0) "  <-- NO DAYS CHOSEN, will never ask" else "")
    }

    /** The standing instruction: no day goes by silent unless the person named that day off. */
    fun alertQuietDays(): Boolean = active.str(Setting.ALERT_QUIET_DAYS, "1") == "1"

    fun setAlertQuietDays(on: Boolean) {
        active.setStr(Setting.ALERT_QUIET_DAYS, if (on) "1" else "0")
        reArmAll()
    }

    /**
     * The next day inside a week that will make no noise, said out loud with the reason - or null
     * when every day is covered.
     *
     * A day that goes by silent is the one failure the person cannot see coming: nothing happens,
     * and nothing happens looks exactly like a quiet phone. So the card states which day is quiet,
     * what made it quiet, and whether the safety net will still ask.
     */
    fun quietDayNotice(): String? {
        val scheds = active.schedules()
        if (scheds.none { it.enabled }) return null
        val day = (0 until 7).map { today().plusDays(it.toLong()) }
            .firstOrNull { d -> scheds.none { it.enabled && it.dosingOn(d) } } ?: return null
        val why = scheds.mapNotNull { it.skippedBecause(day) }.distinct().joinToString("; ")
        val waking = scheds.filter { it.enabled && it.kind == Kind.WAKE }
        val namedOff = waking.isNotEmpty() && weekdaySwitchedOff(waking, day)
        // The safety net hour is a moment on that day, so it is only a promise while it is still to come.
        // Asked in the evening about a day that was quiet from its own morning, "Dose will still ask once,
        // at 12:00 pm" is a promise the day has already spent, and it was also shown without saying which
        // day that 12:00 pm falls on. fmtWhen names the day whenever it is not today, and a moment behind
        // us goes under "nothing will ask", which is what is actually true about it.
        val askAt = askByMs(dayKeyOfDay(day))
        val willAsk = alertQuietDays() && !namedOff && askAt > System.currentTimeMillis()
        val tail = when {
            willAsk -> " Dose will still ask once, " + fmtWhen(askAt) + "."
            namedOff -> " You switched that day off, so nothing will ask."
            else -> " Nothing will ask that day - turn on \"Ask even on a quiet day\" in Setup to change that."
        }
        return "${fmtDayHeading(day)} is quiet: $why.$tail"
    }

    /**
     * Make sure the next two days are armed: their timed slots, their day-end, their safety net.
     *
     * Called when a day closes, because that is the last moment anyone can count on for planning
     * tomorrow - a day that never produces an unlock never calls [reArmAll] either, so the net for a
     * phone that is never touched has to be in place the night before. Everything in here is idempotent,
     * so calling it from a wake-up close-out as well as from midnight costs an extra `arm` call and
     * nothing else; a day that has already been prompted or already has entries simply stands the net
     * down, with the reason in the log as always.
     */
    /**
     * Make sure the days ahead are armed: their timed slots, their day-end, their safety net.
     *
     * Called when a day closes, because that is the last moment anyone can count on for planning
     * tomorrow - a day that never produces an unlock never calls [reArmAll] either, so the net for a
     * phone that is never touched has to be in place the night before. Everything in here is idempotent,
     * so calling it from a wake-up close-out as well as from midnight costs an extra `arm` call and
     * nothing else; a day that has already been prompted or already has entries simply stands the net
     * down, with the reason in the log as always.
     *
     * [ARM_AHEAD_DAYS], not just tomorrow. Arming a single day ahead is a promise that only holds while
     * the phone is used every day: a day spent powered off, or a night in battery saver that dropped the
     * one exact alarm registered for tomorrow morning, leaves the following day with nothing waiting in
     * it. Looking further ahead costs registered alarms - every call here is a no-op for a day that is
     * already armed - and no extra noise.
     */
    private fun armForward() {
        val now = System.currentTimeMillis()
        val todayKey = dayKeyOf(now)
        armTimedForDay(todayKey)
        ensureDayEnd(todayKey)
        ensureBackstop(todayKey, now)
        for (offset in 1L..ARM_AHEAD_DAYS) armDayAhead(today().plusDays(offset), now)
    }

    /** One day's worth of arming: the slots on it, the moment it closes, and the net under it. */
    private fun armDayAhead(day: LocalDate, now: Long) {
        val key = dayKeyOfDay(day)
        armTimedForDay(key)
        ensureDayEnd(key)
        ensureBackstop(key, now)
    }

    /**
     * Leftovers from days that are unambiguously over, closed out silently on the way past. Finding out
     * about three days of unanswered meds in one notification at 07:00 is a bad way to start a day, and
     * the calendar shows every one of them, correctably, anyway. This is also the net for a phone that
     * was powered off at midnight: the day-end alarm never fired and nobody would ever have said so.
     *
     * In the next-wake mode yesterday is not necessarily over - a run that started at 22:00 is still
     * that person's current day until they wake up - so the sweep leaves yesterday alone, closes what is
     * two days back and older, and lets [closePastDays] finish the job at the next wake-up.
     */
    private fun sweepPastDays() {
        val todayKey = dayKeyOf(System.currentTimeMillis())
        val floor = dayKeyOfDay(today().minusDays(if (dayEndOnWake()) 2L else 1L))
        active.stalePendingDays(todayKey).filter { it < floor }.forEach { day ->
            active.markDayMissed(day)
            active.setStr(Setting.DAY_END_DAY, day)
        }
    }

    // ==== answering ==============================================================================

    /** Taken/Skip on a single dose. */
    fun answer(medId: Long, dueAt: Long, state: State, reason: String = "") = guard("answer") {
        val row = active.dueAt(medId, dueAt) ?: return@guard
        active.answer(medId, dueAt, state, reason, System.currentTimeMillis())
        settle(row.dayKey)
    }

    /** "Taken all" - the tap that matters most, so it must never need the app to be open. */
    fun answerDay(dayKey: String, state: State, reason: String = "") = guard("answerDay") {
        active.pending(dayKey).forEach {
            active.answer(it.medId, it.dueAt, state, reason, System.currentTimeMillis())
        }
        settle(dayKey)
    }

    /**
     * "Not now." The noise stops, nothing is answered, and the ask comes back later.
     *
     * This state of affairs existed long before it had a button, and badly: until now every button on
     * the ask wrote a verdict, so the only way to make a 01:17 reminder shut up was to tell it the doses
     * had been taken. Four doses went into a permanent medical record that way, marked *taken*, by
     * somebody whose only intention was to go back to sleep - and a log cannot tell that tap apart from
     * a decision, it only knows somebody pressed something. For an app whose entire claim is that its
     * history can be trusted, making silence expensive is the worst bug it has.
     *
     * So this path writes nothing about any dose. No row changes state, nothing goes to the encrypted
     * log, no reason gets invented. The doses stay waiting exactly where they were, and the day still
     * closes afterwards exactly as it always did, with a note that says plainly that they were never
     * answered rather than pretending otherwise.
     *
     * The next ask goes in at the *same rung* of the ladder, not the next one. Getting louder because a
     * person answered honestly would make the polite button the expensive one, which is how you end up
     * with "Taken" answers that are not true: it escalates for being ignored, not for being answered.
     * The pause is never shorter than the wait the ladder would have imposed by itself, and never
     * shorter than [SNOOZE_MIN] - a snooze that goes off sooner than the reminder it replaced is not a
     * snooze.
     */
    fun askLater(dayKey: String) = guard("askLater") {
        val waiting = active.pending(dayKey).size
        // The sound, the ongoing card and the status-bar pill all go, and with them the thing that makes
        // a reminder unbearable at night. This is not "dismissed": the next ask re-posts it by itself.
        Notifier.cancelAll(context)
        if (waiting == 0) {
            // Nothing owed - so nothing to postpone and nothing to leave in the shade. An answer landed
            // first, which settles the ladder on its own; this only makes sure it stays settled.
            cancel(AlarmKind.LADDER, "l", dayKey)
            active.setNum(Setting.LADDER_NEXT, 0L)
            Log.i(TAG, "asked to be left alone on $dayKey with nothing waiting")
            return@guard
        }
        // The rung the chain is actually on, not the rung this one day is stamped with: "Not now" buys a
        // pause at that rung, and must not hand the reminder back to rung 1 to start over.
        val tier = rungLive().coerceAtLeast(1)
        val end = dayEndMs(dayKey)
        val wanted = System.currentTimeMillis() +
            maxOf(if (tier <= 3) retryMs() else nagMs(), SNOOZE_MIN * MINUTE)
        val at = if (wanted >= end) null else pushOutOfQuiet(wanted, end)
        if (at == null) {
            // The day ends before the app could ask again, or quiet hours run right through what is left
            // of it. Same conclusion the ladder reaches on its own in that case: the close-out is the
            // next thing this day says, and the doses are accounted for there, honestly.
            ensureDayEnd(dayKey)
            active.setNum(Setting.LADDER_NEXT, 0L)
            Notifier.postRest(
                context,
                "Not now - nothing recorded",
                "$waiting still waiting, and nothing has been answered. This day closes the way it " +
                    "always does. Open the app whenever you want, to answer them one at a time.",
                dayKey,
            )
            Log.i(TAG, "silenced for the rest of $dayKey: $waiting dose(s) left owed, no room left to ask")
            return@guard
        }
        arm(AlarmKind.LADDER, "l", dayKey, at, medId = 0L, tier = tier)
        active.setNum(Setting.LADDER_NEXT, at)
        Notifier.postRest(
            context,
            "Not now - still owed",
            // The next rung is a moment, not just a time of day: asked at 9 pm with quiet hours until
            // 6 am, it lands tomorrow, and "Asking again at 6:00 am" read as an ask that had already gone
            // by. fmtWhen puts tomorrow (or the date) in front of the time whenever it is not today.
            "$waiting still waiting, nothing recorded. The next ask is ${fmtWhen(at)} - or open the app " +
                "whenever you want to answer them one at a time.",
            dayKey,
        )
        Log.i(TAG, "ask silenced: $waiting dose(s) on $dayKey left waiting, next ask ${fmtWhen(at)} " +
            "at the same rung (tier $tier)")
    }

    /**
     * Correcting an answer that is already recorded: "I did take that", "that Skip was a mis-tap".
     *
     * The Today screen has always offered these buttons and the store has always refused them -
     * [Active.answer] only writes slots that are still pending, so the tap did nothing at all, and a
     * dose the day-end had marked missed could never be answered by anyone. This is the write path they
     * were supposed to reach, and it is also what a correction on the calendar is for: taking a dose
     * late and putting the record right hours afterwards, or saying that a night the app wrote off was
     * actually fine. The reason is cleared with the answer, because the old reason described
     * the old answer; leaving it would make the log say "skipped - vomited" underneath a dose now
     * recorded as taken.
     */
    fun correct(medId: Long, dueAt: Long, state: State, reason: String = "") = guard("correct") {
        val row = active.dueAt(medId, dueAt)
        if (row == null) {
            // The mirror is pruned a week after a day closes, so on anything older there is no row left
            // in active.db for this to update - and `?: return` used to mean the tap on a calendar line
            // simply did nothing, with no error anywhere, which is the worst possible failure for a
            // button that corrects a medical record. Past a week the encrypted log *is* the record, and
            // it is open: nobody can reach the calendar without unlocking.
            val n = vault.correctRow(medId, dueAt, state, reason, System.currentTimeMillis())
            Log.i(TAG, "correct: no mirror row for medId=$medId, wrote the log entry only ($n line)")
            return@guard
        }
        active.reanswer(medId, dueAt, state, reason, System.currentTimeMillis())
        settle(row.dayKey)
    }

    /**
     * "That was a mis-tap - put it back to waiting." The mirror row goes pending again and the
     * encrypted copy of the answer is deleted: the flush path only carries *answered* rows forward, so
     * without the delete, a dose the person has just un-answered would still be sitting in their
     * permanent history as taken, in the one place they cannot see it because it is no longer today.
     *
     * Nothing here re-posts the notification or restarts the nag chain. That is deliberate: un-answering
     * is a correction to a record, not a request to be shouted at again, and the ladder re-arms itself
     * on the next unlock through [reArmAll] anyway. A dose un-answered after its day closed stays
     * waiting until then - honest, if slightly untidy, and the day's card says so rather than going
     * green.
     */
    fun unanswer(medId: Long, dueAt: Long) = guard("unanswer") {
        val row = active.dueAt(medId, dueAt) ?: return@guard
        active.unanswer(medId, dueAt)
        if (vault.isOpen) vault.deleteDueRow(medId, dueAt)
        settle(row.dayKey)
    }

    fun setReason(medId: Long, dueAt: Long, reason: String) = guard("setReason") {
        active.setReason(medId, dueAt, reason)
        if (vault.isOpen) vault.updateReason(medId, dueAt, reason)
    }

    /** Log something that was never scheduled, at a time the user states. */
    fun logManual(medId: Long, name: String, whenMs: Long, state: State, reason: String) = guard("logManual") {
        active.logManual(medId, name, whenMs, state, reason)
        if (vault.isOpen) vault.flush()
    }

    /**
     * After any answer: if the day is finished with, the notification and the nagging stop *now*. The
     * day-end alarm stays armed; it will find nothing to mark and do nothing.
     *
     * The shade and the "next nag at" line belong to today, so only an answer about today may clear
     * them. Putting right last Tuesday's dose from the calendar must not silence the reminder that is
     * asking about this morning, which is what the first version of this did.
     */
    private fun settle(dayKey: String) {
        val today = dayKeyOf(System.currentTimeMillis())
        if (active.pending(dayKey).isEmpty()) {
            cancel(AlarmKind.LADDER, "l", dayKey)
            if (dayKey == today) {
                Notifier.cancelAll(context)
                active.setNum(Setting.LADDER_NEXT, 0L)
            } else if (active.pending(today).isEmpty()) {
                Notifier.cancelAll(context)
            }
        }
        if (vault.isOpen) vault.flush()
    }

    // ==== for the UI =============================================================================

    fun rowsToday(): List<DueRow> = active.due(dayKeyOf(System.currentTimeMillis()))

    /**
     * Doses from a day that has not closed yet but is no longer today, still waiting.
     *
     * Empty unless someone chose "close my day when I next wake up" and their run crossed midnight. They
     * are on the Today screen, under their own heading, because that mode means the app is still asking
     * about them - and a notification about a dose with nowhere on screen to answer it is a dead end.
     */
    fun rowsCarry(): List<DueRow> {
        val todayKey = dayKeyOf(System.currentTimeMillis())
        return active.stalePendingDays(todayKey).flatMap { active.pending(it) }
    }

    fun tone(): Int = active.num(Setting.TONE, DEFAULT_TONE).toInt().coerceIn(0, 2)

    /**
     * How a day ends: at midnight, or at the next detected wake-up. Day-end meaning wake-up is the shift
     * worker's setting - at 00:07 they are midway through their afternoon, and marking a dose missed at
     * that hour accuses them of something they were planning to do at 04:00.
     */
    fun dayEndMode(): Int = active.num(Setting.DAY_END, DAY_END_MIDNIGHT.toLong()).toInt()
        .coerceIn(DAY_END_MIDNIGHT, DAY_END_ON_WAKE)

    /** Changing how a day ends changes which alarms close which days, so everything is re-derived. */
    fun setDayEndMode(value: Int) = guard("setDayEndMode") {
        active.setNum(Setting.DAY_END, value.coerceIn(DAY_END_MIDNIGHT, DAY_END_ON_WAKE).toLong())
        reArmAll()
    }

    /**
     * How the app writes a time. Default follows the phone; Setup can pin it. Reading it is what
     * [initClock] is fed at startup, so a cold start cannot show 20:30 to someone who chose 12-hour.
     */
    fun clockMode(): Int = active.num(Setting.CLOCK, CLOCK_FOLLOW_PHONE.toLong()).toInt()
        .coerceIn(CLOCK_FOLLOW_PHONE, CLOCK_12)

    fun setClockMode(value: Int) = guard("setClockMode") {
        val v = value.coerceIn(CLOCK_FOLLOW_PHONE, CLOCK_12)
        active.setNum(Setting.CLOCK, v.toLong())
        initClock(context, v)
    }

    /** The day the alpha terms were read and accepted; "" means they have never been accepted. */
    fun disclaimerAck(): String = active.str(Setting.DISCLAIMER, "")

    fun acknowledgeDisclaimer() = guard("acknowledgeDisclaimer") {
        active.setStr(Setting.DISCLAIMER, dayKeyOfDay(today()))
    }

    fun setTone(value: Int) = guard("setTone") {
        active.setNum(Setting.TONE, value.coerceIn(0, 2).toLong())
    }

    /**
     * How hard the knock is, on the first ask and its early retries.
     *
     * Worth being exact about what this can be, because "reminder volume" is a phrase that promises more
     * than an app is allowed to deliver. Loudness of an alert belongs to the phone's *alarm stream*, which
     * the system owns and shares with the Clock's alarms. This setting is still not a volume control: it
     * chooses between knock sounds that were built at different levels and measured, quieter and shorter
     * for a quiet house, harder and longer for a person who has already missed one - and a phone
     * loudspeaker cannot reproduce the low end of a knock, so turning a file up mostly moves air.
     *
     * What changed on 2026-11-28 is the other half of the problem: a measured alarm volume of 4 of 7 made
     * the ask a chime nobody heard in the next room. So while an ask is sounding, the app now turns that
     * slider to its top and puts it back when the sound has finished (Notifier.raiseAlarmVolume). That is
     * MODIFY_AUDIO_SETTINGS, granted at install with no dialog, and it is not the Do-Not-Disturb grant.
     * That grant does exist in this app now, but only ever in the direction the owner asked for: behind
     * the "Ring through Do Not Disturb" switch in Setup ([dndLift]), held for the seconds of an ask's own
     * sound and handed straight back - the app never uses it to silence anything. The
     * phone's own alarm clock is still at whatever its owner set, which is why Setup says out loud where
     * that volume sits instead of staying quiet and letting them believe they had been reminded.
     */
    fun knockLevel(): Int =
        active.num(Setting.KNOCK, DEFAULT_KNOCK).toInt().coerceIn(KNOCK_SOFT, KNOCK_INSISTENT)

    /**
     * Changing the knock means rebuilding the channel that carries it - a channel's sound cannot be
     * edited in place, so anything else would make this setting a label. Rebuilding clears what is in the
     * shade, so the ask that was up goes away until the next retry; that is the same cost the tone choice
     * already pays, and it is paid while the owner is looking at the screen, not at 07:40.
     */
    fun setKnockLevel(value: Int) = guard("setKnockLevel") {
        active.setNum(Setting.KNOCK, value.coerceIn(KNOCK_SOFT, KNOCK_INSISTENT).toLong())
        Notifier.knockLevelChanged()
    }

    /**
     * Whether this app draws dark or light, and by whose say-so.
     *
     * Worth being exact about the reach, because "dark mode" is a phrase people read as covering their
     * whole phone. It covers Dose: every card, row and word in this app, including the one standing at
     * 03:00 when somebody wakes to a knock and reaches for the phone in a dark room. It does not cover
     * the reminder sitting in the shade, the fingerprint box, or any other app - those are drawn by
     * other processes that never ask this app anything, and they keep the look the phone was given.
     *
     * That is also the whole reason the setting exists. A pale screen at 03:00 is a lamp switched on
     * next to somebody's head, and it is the one part of waking up to a reminder that this app can be
     * told to be gentler about without asking for a single new permission.
     */
    fun themeMode(): Int =
        active.num(Setting.THEME, DEFAULT_THEME).toInt().coerceIn(THEME_PHONE, THEME_DARK)

    /**
     * Written down rather than remembered in a field, so the choice outlives the phone being put away.
     * It does not repaint anything by itself: the colours belong above the content, out of reach of a
     * list's own refresh, so whoever changes this has to ask the window to redraw -
     * [MainActivity.recolour].
     */
    fun setThemeMode(value: Int) = guard("setThemeMode") {
        active.setNum(Setting.THEME, value.coerceIn(THEME_PHONE, THEME_DARK).toLong())
    }

    /**
     * What a tone's line looks like at a given rung of the ladder, for Setup to print beside its name.
     * Choosing a voice without reading a sentence in it is how somebody ends up with an insult on their
     * lock screen by surprise, and then uninstalls the whole app over it.
     */
    fun toneSample(tone: Int, tier: Int): String = lines.sample(tone, tier)

    /** How far the ladder goes, so the debug hook can print the whole of it without knowing the pool. */
    fun maxTier(): Int = lines.maxTier()

    fun discreet(): Boolean = active.num(Setting.DISCREET, 1L) != 0L

    fun setDiscreet(value: Boolean) = guard("setDiscreet") {
        active.setNum(Setting.DISCREET, if (value) 1L else 0L)
    }

    /**
     * Whether a dose ask may step over the phone's silence to reach the person.
     *
     * Off by default, and the default is the point. This app exists to cut through noise, but doing it
     * by *lifting the owner's own Do Not Disturb* is only ever right when that owner asked for it,
     * deliberately, on this screen. The person who chose a "Sleeping" rule at 22:30 may want exactly
     * that rule between the phone and their ears - and the same person, the morning after a dose went
     * unnoticed, may want the opposite. The switch on the Setup screen is theirs to move; nothing here
     * moves it, no build turns it on at an update, and Setup says in as many words which way it stands
     * right now.
     *
     * Being switched on is also not the same as being able. Android keeps this behind a grant called
     * Do Not Disturb access - `ACCESS_NOTIFICATION_POLICY` - which is not in the install-time list and
     * cannot be granted from inside an app: the phone hands it over, if at all, on its own settings
     * page, and Setup reads that answer from the system every time the screen is drawn, because the
     * owner can take it away again at any moment. With the grant, an ask borrows the phone's
     * interruption state for the seconds of its own sound and hands it straight back - the same
     * borrowed-and-returned shape as the alarm-volume promise beside it ([Notifier.raiseAlarmVolume]
     * documents that doctrine, and this follows it exactly): restored when the sound ends, the moment
     * the phone is picked up, and at the next launch if this process somehow died mid-tone. What it
     * never does is edit anyone's schedules: the "Sleeping" rule is back in charge the second the ask
     * is over, and while the phone is already loud nothing is borrowed at all.
     */
    fun dndLift(): Boolean = active.num(Setting.DND_LIFT, 0L) != 0L

    /**
     * Turning this on from a phone that has never granted the access changes nothing audible today -
     * the screen says so, in red, beside a button to the phone's own page. What it does buy is that
     * when the grant arrives the promise works without anyone coming back to flip a switch. Nothing
     * else follows from this write: every ask re-checks the phone's answer itself, precisely so that a
     * withdrawn grant is obeyed from the very next reminder.
     */
    fun setDndLift(value: Boolean) = guard("setDndLift") {
        active.setNum(Setting.DND_LIFT, if (value) 1L else 0L)
    }

    fun timing(): Timing = Timing(
        wakeGapHours = (active.num(Setting.WAKE_GAP_MIN, DEFAULT_WAKE_GAP_MIN) / 60L).toInt(),
        leadMinutes = active.num(Setting.LEAD_MIN, DEFAULT_LEAD_MIN).toInt(),
        retryMinutes = active.num(Setting.RETRY_MIN, DEFAULT_RETRY_MIN).toInt(),
        nagMinutes = active.num(Setting.NAG_MIN, DEFAULT_NAG_MIN).toInt(),
        askByHour = active.num(Setting.ASK_BY_HOUR, DEFAULT_ASK_BY_HOUR).toInt(),
        quietFromHour = active.num(Setting.QUIET_FROM, 22L).toInt(),
        quietToHour = active.num(Setting.QUIET_TO, 6L).toInt(),
    )

    /**
     * Timing changes take effect immediately, which is the same as re-arming everything.
     *
     * Clamping happens in [TimingLimits], the same table the screen's boxes read from. It used to be
     * written out again here with wider numbers, which is how the two could disagree.
     */
    fun setTiming(t: Timing) = guard("setTiming") {
        val kept = TimingLimits.clamp(t)
        active.setNum(Setting.WAKE_GAP_MIN, kept.wakeGapHours * 60L)
        active.setNum(Setting.LEAD_MIN, kept.leadMinutes.toLong())
        active.setNum(Setting.RETRY_MIN, kept.retryMinutes.toLong())
        active.setNum(Setting.NAG_MIN, kept.nagMinutes.toLong())
        active.setNum(Setting.ASK_BY_HOUR, kept.askByHour.toLong())
        active.setNum(Setting.QUIET_FROM, kept.quietFromHour.toLong())
        active.setNum(Setting.QUIET_TO, kept.quietToHour.toLong())
        reArmAll()
    }

    /**
     * The sound a reminder makes. Defaults to the phone's own *alarm* sound rather than its
     * notification sound, because the notification stream is the one ringer=vibrate and silent mode
     * and Do Not Disturb switch off - and a medication reminder that goes quiet exactly when the
     * person has put the phone on silent has failed at the only job it has.
     */
    fun soundUri(): String = active.str(Setting.TONE_URI, "").ifBlank {
        Settings.System.DEFAULT_ALARM_ALERT_URI?.toString().orEmpty()
    }

    /**
     * A moment, in the phone's own clock words - 12-hour or 24-hour, whichever the owner's locale asks
     * for, because printing "20:00" to someone whose every other app says "8:00 pm" makes a person do
     * arithmetic while being woken up.
     *
     * Asked for each call instead of cached: the formatter is not thread-safe, and an owner can change
     * that setting at any moment without restarting anything. A blank answer means the phone would not
     * format it, and [Lines.askNames] turns that into an ask with no times on it rather than a card with
     * holes in it.
     */
    private fun clockOf(ms: Long): String =
        runCatching { android.text.format.DateFormat.getTimeFormat(context).format(Date(ms)) }
            .getOrNull().orEmpty()

    /** `null` means the person backed out of the picker without choosing; that is not a change. */
    fun setSoundUri(uri: String?) = guard("setSoundUri") {
        if (uri.isNullOrBlank()) return@guard
        active.setStr(Setting.TONE_URI, uri)
        Log.i(TAG, "reminder sound set to $uri")
        // A channel's sound cannot be changed in place, so the channel is rebuilt here - otherwise
        // the picker writes a setting that only takes effect the next time the app is started.
        Notifier.toneChanged()
    }

    /**
     * The next moment this app has armed one of its own alarms for, taken from this app's own book of
     * what it armed. 0 means nothing of ours is waiting to fire, and both screens that show this say so.
     *
     * This used to ask the alarm manager (`alarms.nextAlarmClock`), and that question has no owner. The
     * device keeps a single "next alarm clock" slot for the whole phone - `dumpsys alarm` prints it as
     * `Next alarm clock information: user:0 pendingSend:false time:...`, with no package named, because
     * it is whichever alarm-clock alarm is nearest, whoever set it. Measured on 2026-11-25 at 17:27: the
     * Clock app held an alarm for 17:30, this app's nearest was midnight, and Today read
     * "Next alarm: 5:30 pm" - somebody else's ring, presented as our promise. At 17:39 the same probe
     * read "12:00 am", which is how a lie like this survives being looked at: once the stranger's moment
     * has gone it is the right answer again. A number on that screen means "I will wake you", so it may
     * only ever come from a wake-up this app actually arranged.
     */
    fun nextAlarmAt(): Long = armedArms().mapNotNull { it.atMs }
        .filter { it > System.currentTimeMillis() }
        .minOrNull() ?: 0L

    /**
     * The nearest alarm-clock alarm on the whole phone, whoever set it. Debug output only, so that a
     * disagreement between the two is visible in one log read; no screen a person sees reads this.
     */
    fun deviceAlarmClockAt(): Long =
        runCatching { alarms.nextAlarmClock?.triggerTime }.getOrNull() ?: 0L

    fun ladderAt(): Long = active.num(Setting.LADDER_NEXT, 0L)

    /**
     * Preview without touching any state or alarm: the Settings screen uses it to prove the ladder
     * works, and on a phone nobody has tested yet, proving it is worth more than trusting it.
     */
    fun preview(tier: Int) = guard("preview") {
        val waiting = active.pending(dayKeyOf(System.currentTimeMillis())).map { it.medName to it.dueAt }
            .ifEmpty { listOf("preview only" to 0L) }
        Notifier.postPrompt(
            context = context,
            title = lines.title(waiting.size, discreet()),
            body = lines.body(tier, tone(), System.currentTimeMillis().toInt()),
            medNames = lines.askNames(waiting, ::clockOf),
            tier = tier,
            discreet = discreet(),
        )
    }

    /** Right after an unlock: move anything the notification buttons recorded into the permanent record. */
    fun flushIfOpen(): Int = if (vault.isOpen) runCatching { vault.flush() }.getOrDefault(0) else 0

    fun lastFailure(): String? {
        val stored = active.lastError()
        return App.dbError ?: stored?.let { "${it.first}  (${fmtStamp(it.second)})" }
    }

    /**
     * Clear the failure line once the person has read it. Both places it can live have to be
     * cleared: a failure that was recorded straight into memory never went to the file at all, so
     * clearing only the file left the banner on screen with no way to get rid of it.
     */
    fun acknowledgeFailure() = guard("ackFailure") {
        App.dbError = null
        active.setStr(Setting.LAST_ERROR, "")
    }

    // ==== alarms: identity =======================================================================

    /**
     * An alarm's PendingIntent is identified by this URI, so the URI carries everything that makes an
     * alarm *different* - and deliberately not the tier or the due time, which are payload. Two
     * alarms with the same URI are the same alarm: the second [arm] replaces the first instead of
     * adding a duplicate, and [cancel] can name an alarm without knowing what it was carrying. That
     * one property is what makes every caller above safe to call twice, from a reboot or an edit,
     * with no bookkeeping about what is already armed.
     */
    private fun alarmUri(kind: AlarmKind, slot: String, dayKey: String): Uri =
        Uri.Builder()
            .scheme("dose").authority("a")
            .appendPath(kind.code.toString())
            .appendPath(slot)
            .appendPath(dayKey)
            .build()

    private fun alarmIntent(
        kind: AlarmKind,
        slot: String,
        dayKey: String,
        medId: Long,
        dueAt: Long,
        tier: Int,
    ): Intent = Intent(context, AlarmReceiver::class.java)
        .setAction(ACTION_ALARM)
        .setData(alarmUri(kind, slot, dayKey))
        .putExtra(EX_KIND, kind.code)
        .putExtra(EX_DAY, dayKey)
        .putExtra(EX_MED, medId)
        .putExtra(EX_DUE, dueAt)
        .putExtra(EX_TIER, tier)

    private fun pending(intent: Intent, flags: Int = broadcastFlags()): PendingIntent {
        val code = (intent.dataString?.hashCode() ?: 0) and 0x7FFFFFFF
        return PendingIntent.getBroadcast(context, code, intent, flags)
    }

    private fun broadcastFlags(): Int =
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    private fun arm(
        kind: AlarmKind,
        slot: String,
        dayKey: String,
        atMs: Long,
        medId: Long = 0L,
        tier: Int = 0,
    ) = guard("arm:${kind.name}") {
        val intent = alarmIntent(kind, slot, dayKey, medId, atMs, tier)
        // setAlarmClock, not setExactAndAllowWhileIdle: these are the kind of alarms a person would
        // put on an alarm clock, and they are the only form Android will not defer for Doze or for a
        // phone in deep idle - the device confirms it by listing them as "Next wake from idle".
        // They are NOT exempt from the exact-alarm permission, whatever the older documentation
        // implies: on this device (Android 17) setAlarmClock threw
        // "Caller ... needs to hold android.permission.SCHEDULE_EXACT_ALARM" until USE_EXACT_ALARM
        // and SCHEDULE_EXACT_ALARM were declared in the manifest. The visible cost is the alarm chip
        // in the status bar, an honest cost for an app whose whole job is waking someone up.
        val info = AlarmManager.AlarmClockInfo(atMs, showIntent(intent))
        alarms.setAlarmClock(info, pending(intent))
        // After the call, deliberately: if the arm throws - an app whose exact-alarm permission was
        // revoked, for one - nothing was armed, and writing the row anyway would put a phantom in the
        // journal that no later pass could ever clear.
        noteArmed(kind, slot, dayKey, atMs)
    }

    /** Tapping the alarm chip in the status bar lands in the app. */
    private fun showIntent(alarm: Intent): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(ACTION_SHOW_TODAY)
            .setData(alarm.data)
        val code = (intent.dataString?.hashCode() ?: 0) and 0x7FFFFFFF
        return PendingIntent.getActivity(
            context, code, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /**
     * Debug builds only, reached through `adb shell am start -n … --es test wake`. Arms a wake
     * prompt 45 seconds from now exactly the way a real unlock after the long idle would, so the
     * whole chain - alarm, receiver, full-screen notification, five seconds of vibration, the Taken
     * and Skip buttons, the ladder behind it - can be watched once in a minute instead of waiting
     * for a morning that behaves.
     */
    fun debugArmWakePrompt(delayMs: Long) = guard("debugWake") {
        val now = System.currentTimeMillis()
        val todayKey = dayKeyOf(now)
        active.setNum(Setting.WAKE_DUE, now + delayMs)
        active.setStr(Setting.BUNDLE_DAY, todayKey)
        arm(AlarmKind.WAKE_PROMPT, "w", todayKey, now + delayMs)
    }

    /**
     * Debug builds only: run the arrival path straight away, exactly as the alarm callback would.
     * Separates "the prompt path is broken" from "the alarm never came", which is otherwise the same
     * symptom - silence - and takes 45 seconds and a log reader to tell apart.
     */
    /**
     * Read-only: what the app has decided to do next, printed instead of inferred from the source.
     *
     * "The reminders stopped coming" was reported from a phone nobody was holding, and in that build it
     * was true - the day's asking died after the first prompt. Nothing on screen shows the next armed
     * ask, so the only way to tell a stopped ladder from a sleeping person was to read the arm paths.
     * Nothing here writes anything: it is safe to run on somebody's real data.
     */
    fun debugNextAsks(): List<String> {
        val dayKey = dayKeyOf(System.currentTimeMillis())
        val now = System.currentTimeMillis()
        val ladder = active.num(Setting.LADDER_NEXT, 0L)
        val rows = rowsToday()
        val open = rows.count { it.state == State.PENDING }
        val asks = rows.maxOfOrNull { it.promptCount } ?: 0
        val carry = rowsCarry()
        val own = nextAlarmAt()
        val theirs = deviceAlarmClockAt()
        val ladderArmed = armedArms()
            .any { it.kind == AlarmKind.LADDER && (it.atMs ?: Long.MAX_VALUE) > now }
        return listOf(
            // Two answers, not one. This probe used to report only the ladder, so while a day-end alarm
            // or a wake prompt sat armed in the phone it printed "nothing armed" - which reads as a
            // dead scheduler and sends the next probe hunting for a bug that is not there.
            "the next moment this app has armed for itself: " +
                if (own <= 0L) "nothing - no alarm of ours is due" else fmtWhen(own),
            // Printed beside it on purpose. `dumpsys alarm` keeps one next-alarm-clock slot for the whole
            // phone, whoever set the alarm in it; on 2026-11-25 it held another app's 17:30 and Today
            // showed it as our own promise. Where these two lines differ, that is what happened.
            "the phone's next alarm clock, whoever owns it: " +
                if (theirs <= 0L) "nothing" else fmtWhen(theirs) +
                    if (theirs != own) "  <-- not an alarm this app armed" else "",
            "left armed by this app: " + armedNow(dayKey).ifEmpty { listOf("nothing") }
                .joinToString("; "),
            // Every one of these is a moment that may land on another day, so the day travels with it:
            // a bare "12:00 am" is read as midnight or noon by whoever is tired, and a bare "6:00 am"
            // while it is 9 pm reads as an ask already missed.
            "next ask of the ladder: " + if (ladder <= 0L) "none until the next dose" else
                fmtWhen(ladder) + when {
                    ladder > now -> ""
                    ladderArmed -> "  <-- already due, waiting on the device"
                    else -> "  <-- overdue with no ladder alarm armed: a time with nothing behind it"
                },
            "today $dayKey: $open still open, $asks asks so far",
            "this day closes: " + if (dayEndOnWake()) "when you next wake up - no clock time"
            else fmtWhen(dayEndMs(dayKey)),
            "safety net hour: " + fmtClock(askByMs(dayKey)) + " - the floor under a day, not a limit on it",
            "quiet hours: " + fmtHourOf(active.num(Setting.QUIET_FROM, 22L).toInt()) + " to " +
                fmtHourOf(active.num(Setting.QUIET_TO, 6L).toInt()) +
                " (equal means off)",
            "carried over from days before this one: ${carry.size}",
        )
    }

    /**
     * Debug builds only (`--es test join`): "a dose fell due while the app was already several rungs into
     * asking about another day - did the ask go out at the rung the ladder had reached, or did it start
     * over from a polite knock?"
     *
     * The state this is about has to be made on purpose, because it is the state a clock makes for free:
     * the rung is stamped with the day it last fired for, so the stamp is moved onto yesterday holding
     * rung 4 - exactly what crossing midnight leaves behind - with a next rung still armed, which is what
     * makes the chain a running one. Today is then asked about the way [onTimed] asks about it: at rung 1.
     * Nothing about the outcome is taken on trust from the source; the probe reports the rung the ask
     * actually went out at, read back out of the app's own settings.
     *
     * The two settings it moves are put back at the end, whatever happened, and the alarms are rebuilt
     * with [reArmAll] so the phone is left as it was found. The ask itself is real, so the count of asks
     * today goes up by one and a card appears with its noise: that card and that noise are the test.
     */
    fun debugLadderJoin(): List<String> {
        val dayKey = dayKeyOf(System.currentTimeMillis())
        val yesterday = dayKeyOf(System.currentTimeMillis() - DAY)
        if (active.pending(dayKey).isEmpty())
            return listOf("join: nothing is due today, so there is no ask to post - this probe needs a " +
                "dose that has not been answered yet")
        val wasTier = active.str(Setting.TIER, "")
        val wasNext = active.num(Setting.LADDER_NEXT, 0L)
        val rungBefore = rungLive()
        active.setStr(Setting.TIER, "$yesterday:4")
        active.setNum(Setting.LADDER_NEXT, System.currentTimeMillis() + retryMs())
        Log.i(TAG, "join: rung staged as 4 on $yesterday with the next rung armed, now asking about " +
            "$dayKey at rung 1 - what rung does it go out at")
        val out = mutableListOf("join: a ladder was running at rung 4, stamped for $yesterday, and " +
            "today was asked about at rung 1 (it was really at rung $rungBefore before this probe moved)")
        try {
            postPrompt(dayKey, 1)
            val rung = rungStamped()
            out += "join: stamp now reads " + active.str(Setting.TIER, "") + " - the ask went out at rung " +
                rung + if (rung >= 4) ", so the running ladder was neither demoted nor walked backwards"
                else "  <-- WRONG: a dose becoming due turned a running ask back into a quieter one"
            val next = active.num(Setting.LADDER_NEXT, 0L)
            out += "join: ladder left " + if (next <= 0L) "with no rung armed - the day closed or quiet " +
                "hours took it, which postPrompt decides on its own"
                else "armed to ask again ${fmtWhen(next)}"
        } catch (t: Throwable) {
            Log.e(TAG, "join: the ask threw - ${t.message}", t)
            out += "join: the ask threw: ${t.message}"
        } finally {
            active.setStr(Setting.TIER, wasTier)
            active.setNum(Setting.LADDER_NEXT, wasNext)
            reArmAll()
            out += "join: put back as found - stamp '" + active.str(Setting.TIER, "") + "', ladder " +
                if (active.num(Setting.LADDER_NEXT, 0L) <= 0L) "not armed" else "armed"
            out += "join: the alarms were rebuilt from the schedules, so the phone is where you left it"
        }
        return out
    }

    /**
     * What this app believes it left in the alarm manager, in words. A row is left behind when an alarm
     * fires and nobody cancels it, so rows belonging to days that have gone by are dropped - listing
     * them makes a working phone look like it has a stack of stale alarms waiting to nag somebody.
     */
    private fun armedNow(dayKey: String): List<String> =
        armedArms().filter { it.dayKey >= dayKey }
            // Each line says when as well as what, so that "left armed" can be checked against
            // `dumpsys alarm` line by line instead of against the source that arms it. The time carries
            // its own day, not the day it is asking about: on 2026-11-25 this printed "a repeat ask for
            // 2026-11-25 at 6:00 am", which looked like an alarm left armed 16 hours in the past when in
            // fact it was the rung quiet hours pushed out to tomorrow morning, exactly as designed.
            .map { arm -> when (arm.kind) {
                AlarmKind.WAKE_PROMPT -> "the wake prompt for ${arm.dayKey}"
                AlarmKind.LADDER -> "a repeat ask for ${arm.dayKey}"
                AlarmKind.DAY_END -> "the closing of ${arm.dayKey}"
                AlarmKind.TIMED -> "a dose due on ${arm.dayKey}"
            } + arm.atMs?.let { ", going off ${fmtWhen(it)}" }.orEmpty() }
            .distinct().sorted()

    /**
     * Read-only: lines the permanent log holds that the operational store no longer has a copy of -
     * everything older than the week the mirror keeps. A correction on one of them cannot go through the
     * usual path, which is why [Vault.correctRow] exists. This is here so "does the calendar still work
     * on the old days?" gets answered off the device instead of by editing somebody's record to find out.
     */
    fun debugOrphanLog(): List<String> {
        if (!vault.isOpen)
            return listOf("old lines: the vault is shut until you unlock - open the app, then send it again")
        val now = System.currentTimeMillis()
        val rows = vault.historyBetween(dayKeyOf(now - 60L * DAY), dayKeyOf(now))
            .filter { it.state != State.PENDING && active.dueAt(it.medId, it.dueAt) == null }
        if (rows.isEmpty())
            return listOf("old lines: none - every line in the log still has a mirror copy")
        return listOf("old lines: ${rows.size} only the encrypted log holds; the calendar can still change " +
            "them, straight into the log",
            "range: ${rows.minOf { it.dayKey }} to ${rows.maxOf { it.dayKey }}") +
            rows.sortedBy { it.dayKey }.take(8).map {
                "line: ${it.dayKey} ${it.medName} ${it.state} due ${fmtClock(it.dueAt)}"
            }
    }

    private fun fmtHourOf(hour: Int): String =
        fmtClock(atTime(today(), hour, 0))

    fun debugFireNow() = guard("debugFire") {
        onAlarm(AlarmKind.WAKE_PROMPT, dayKeyOf(System.currentTimeMillis()), -1L,
            System.currentTimeMillis(), 1)
    }

    /** Debug builds only: take the test prompt away again, alarms and day state both. */
    fun debugClearWakePrompt() = guard("debugWakeClear") {
        val todayKey = dayKeyOf(System.currentTimeMillis())
        cancel(AlarmKind.WAKE_PROMPT, "w", todayKey)
        cancel(AlarmKind.WAKE_PROMPT, "b", todayKey)
        cancel(AlarmKind.LADDER, "l", todayKey)
        active.setStr(Setting.BUNDLE_DAY, "")
        active.setStr(Setting.PROMPTED_DAY, "")
        reArmAll()
    }

    /**
     * Debug builds only (`--es test undo`): proves that an answer can be put right and taken off
     * altogether, which is the thing nobody should have to discover by losing a day's record.
     * Answers a dose that is still waiting, changes its mind, then removes the answer, reporting what
     * the mirror and the encrypted history each hold at every step. It ends on the row exactly as it
     * found it - open, with nothing in the log behind it - and re-arms, because a probe that settled
     * the day it was testing would be its own new bug.
     *
     * With the screen locked the vault is shut, so the encrypted half cannot be checked; it says so
     * rather than reporting a clean result it did not measure. Run it again with the app unlocked.
     */
    fun debugUndoProbe(): List<String> {
        val dayKey = dayKeyOf(System.currentTimeMillis())
        val row = active.pending(dayKey).firstOrNull()
            ?: return listOf("undo probe: nothing is waiting today, so there is nothing to answer")
        val open = vault.isOpen
        fun hist(): String =
            if (!open) "not checked"
            else vault.historyFor(dayKey)
                .firstOrNull { it.medId == row.medId && it.dueAt == row.dueAt }?.state?.name ?: "absent"
        fun mirror(): String = active.dueAt(row.medId, row.dueAt)?.state?.name ?: "gone"
        val out = mutableListOf("undo probe: ${row.medName} due ${fmtClock(row.dueAt)}",
            if (open) "vault open: the encrypted log is checked at every step"
            else "vault shut: only the mirror was checked - unlock the app and run it again")
        out += "start: log=${mirror()} encrypted=${hist()}"
        answer(row.medId, row.dueAt, State.TAKEN)
        out += "answered taken: log=${mirror()} encrypted=${hist()}"
        correct(row.medId, row.dueAt, State.SKIPPED)
        out += "changed to skipped: log=${mirror()} encrypted=${hist()}"
        unanswer(row.medId, row.dueAt)
        val back = active.dueAt(row.medId, row.dueAt)
        out += "taken back off: log=${mirror()} reason=\"${back?.reason}\" encrypted=${hist()}"
        out += if (back?.state != State.PENDING) "FAIL: the dose is still answered on Today"
        else if (open && hist() != "absent") "FAIL: Today shows it as waiting again but the log still holds it"
        else "ok: back to waiting, and nothing left behind in the log"
        reArmAll()
        return out
    }

    private fun cancel(kind: AlarmKind, slot: String, dayKey: String) {
        cancelIdentity(kind, slot, dayKey)
        forgetArmed(kind, slot, dayKey)
    }

    private fun cancelIdentity(kind: AlarmKind, slot: String, dayKey: String) {
        runCatching { alarms.cancel(pending(alarmIntent(kind, slot, dayKey, 0L, 0L, 0))) }
    }

    // ==== what is currently armed ================================================================

    /**
     * Take back every alarm this app put in the alarm clock.
     *
     * Android 14 gave apps [AlarmManager.cancelAll] and, in the same release, stopped letting an app
     * look up its own pending intents below that level. The floor here is Android 8, where `cancelAll`
     * is a `NoSuchMethodError` - and it was thrown inside [reArmAll], the only thing that puts
     * tomorrow's doses into the alarm clock. On Android 8 through 13 that is not a cosmetic failure:
     * the person keeps whatever was armed before their first edit and gets nothing after it - no new
     * dose ever goes off, and nothing on screen says so. Below 14 the only honest way to clear the
     * field is to remember what was put into it.
     */
    /**
     * Every alarm this app put in the alarm clock, taken back. Called by a Start over before the files
     * those alarms point at are deleted: an alarm that survives its medication wakes the phone for a
     * dose of something that no longer exists, and the receiver has nothing left to say about it.
     */
    fun disarmAll() = guard("disarmAll") { clearArmedAlarms() }

    private fun clearArmedAlarms() {
        val rows = armedArms()
        if (Build.VERSION.SDK_INT >= 34) {
            runCatching { alarms.cancelAll() }
        } else {
            rows.forEach { cancelIdentity(it.kind, it.slot, it.dayKey) }
        }
        active.setStr(Setting.ARMED, "")
    }

    /** One entry in the book of alarms this app has armed: what kind, which slot, which day, and when it
     * is due. `atMs` is null only for a row written by a build that did not record the time, on a day
     * that cannot produce an answer for it either. */
    private data class Arm(val kind: AlarmKind, val slot: String, val dayKey: String, val atMs: Long?)

    /** One row per alarm this app put in the alarm clock, with the moment each one is due. */
    private fun armedArms(): List<Arm> {
        val rows = armedRows().mapNotNull { parseArm(it) }
        // A row whose day has gone can never be the next alarm, and deriving a moment for it would be a
        // schedule read done for nothing - so only the rows that could still come are given one.
        val today = dayKeyOf(System.currentTimeMillis())
        val past = rows.filter { it.dayKey < today }
        val live = rows.filter { it.dayKey >= today }
        val schedules =
            if (live.any { it.atMs == null && it.kind == AlarmKind.TIMED }) active.schedules() else emptyList()
        return past + live.map { if (it.atMs != null) it else it.copy(atMs = legacyArmAt(it, schedules)) }
    }

    /**
     * `kind:slot:day:time` - a time in milliseconds, so the book can say when as well as whether. Rows
     * in the older three-part form still parse, with no time; the callers that cancel by identity ignore
     * the fourth field, so an upgrade from a build that wrote the old form loses nothing it could cancel.
     */
    private fun parseArm(row: String): Arm? {
        val parts = row.split(':')
        if (parts.size < 3) return null
        val kind = parts[0].toIntOrNull()?.let { AlarmKind.of(it) } ?: return null
        return Arm(kind, parts[1], parts[2], parts.getOrNull(3)?.toLongOrNull())
    }

    /**
     * Where an old row's moment comes from: the same arithmetic that armed it, not a guess. A day-end row
     * is the close of its day, a backstop is the hour it asks by, the wake prompt and the ladder have
     * their moments in their own settings, and a dose row is the schedule's own time for that day. A row
     * that cannot be placed is reported as unknown rather than given a plausible time.
     */
    private fun legacyArmAt(arm: Arm, schedules: List<Schedule>): Long? {
        val day = dayFromKey(arm.dayKey) ?: return null
        val at = when {
            arm.kind == AlarmKind.DAY_END -> dayEndMs(arm.dayKey)
            arm.kind == AlarmKind.WAKE_PROMPT && arm.slot == "b" -> askByMs(arm.dayKey)
            arm.kind == AlarmKind.WAKE_PROMPT -> active.num(Setting.WAKE_DUE, 0L)
            arm.kind == AlarmKind.LADDER -> active.num(Setting.LADDER_NEXT, 0L)
            else -> schedules.firstOrNull { it.id.toString() == arm.slot && it.dosingOn(day) }
                ?.atInstant(day) ?: return null
        }
        return if (at <= 0L || at == Long.MAX_VALUE) null else at
    }

    /** `kind:slot:day:time` rows. No medication name, no note - nothing the mirror does not already hold. */
    private fun armedRows(): List<String> =
        active.str(Setting.ARMED, "").split(',').map { it.trim() }.filter { it.isNotBlank() }

    private fun noteArmed(kind: AlarmKind, slot: String, dayKey: String, atMs: Long) {
        val identity = "${kind.code}:$slot:$dayKey"
        // Arming the same alarm for a second time replaces its row instead of leaving the first one
        // beside it: two rows describing one alarm would both be listed as armed, and only the later
        // moment could ever be cancelled.
        val rows = armedRows().filterNot { it == identity || it.startsWith("$identity:") } +
            "$identity:$atMs"
        // Bounded: an alarm that has already fired leaves a row nobody will ever cancel, so the tail
        // of the list - the ones still in the future - is the part worth keeping.
        active.setStr(Setting.ARMED, rows.takeLast(MAX_ARMED).joinToString(","))
    }

    private fun forgetArmed(kind: AlarmKind, slot: String, dayKey: String) {
        val identity = "${kind.code}:$slot:$dayKey"
        active.setStr(Setting.ARMED,
            armedRows().filterNot { it == identity || it.startsWith("$identity:") }.joinToString(","))
    }

    // ==== settings reads =========================================================================

    private fun wakeGapMs(): Long =
        active.num(Setting.WAKE_GAP_MIN, DEFAULT_WAKE_GAP_MIN).coerceAtLeast(60L) * MINUTE

    private fun leadMs(): Long = active.num(Setting.LEAD_MIN, DEFAULT_LEAD_MIN).coerceAtLeast(0L) * MINUTE
    private fun retryMs(): Long = active.num(Setting.RETRY_MIN, DEFAULT_RETRY_MIN).coerceAtLeast(5L) * MINUTE
    private fun nagMs(): Long = active.num(Setting.NAG_MIN, DEFAULT_NAG_MIN).coerceAtLeast(5L) * MINUTE

    /**
     * The moment this day stops being asked about, and anything unanswered on it is written as missed.
     * Midnight by default; `Long.MAX_VALUE` in the next-wake mode, where the day is closed by a wake-up
     * instead. Every caller that asks "is it too late to keep asking about this day?" therefore answers
     * "no" in that mode, which is exactly the point of it.
     */
    private fun dayEndMs(dayKey: String): Long {
        if (dayEndOnWake()) return Long.MAX_VALUE
        return dayFromKey(dayKey)?.let { atTime(it.plusDays(1), 0, 0) } ?: Long.MAX_VALUE
    }

    private fun dayEndOnWake(): Boolean = dayEndMode() == DAY_END_ON_WAKE

    private fun pastDayEnd(dayKey: String): Boolean = System.currentTimeMillis() >= dayEndMs(dayKey)

    /** When the safety net may go off for that day, as an instant. */
    private fun askByMs(dayKey: String): Long =
        dayFromKey(dayKey)?.let { atTime(it, askByHour(), 0) } ?: Long.MAX_VALUE

    private fun askByHour(): Int =
        active.num(Setting.ASK_BY_HOUR, DEFAULT_ASK_BY_HOUR).toInt().coerceIn(0, 23)

    /**
     * The rung the ladder is on right now, or 0 when nothing is being asked about.
     *
     * The rung is stored as "dayKey:3" - the day is stamped on it because the wording of an ask belongs
     * to a day - but the ladder itself is one chain for the whole app, which is what `LADDER_NEXT`, a
     * single alarm, reflects. So the rung is read from the chain, and the chain is only live while a next
     * rung is still armed. Reading the number only for a day that matches the stamp - which is the honest
     * reading of that string, and what this question used to be asked with - reported rung 0 for any day
     * other than the one that last asked, which is how a dose becoming due after midnight quietly demoted
     * a reminder that had already got three rungs in.
     */
    private fun rungLive(): Int =
        if (active.num(Setting.LADDER_NEXT, 0L) == 0L) 0 else rungStamped()

    /** The rung in [Setting.TIER], whichever day it was stamped for. 0 when it cannot be read at all. */
    private fun rungStamped(): Int {
        val stored = active.str(Setting.TIER, "")
        if (!stored.contains(':')) return 0
        return stored.split(':', limit = 2)[1].toIntOrNull() ?: 0
    }

    /**
     * The rung stamped for [dayKey], or 0 when the stamp belongs to another day. The right question only
     * for a chain that is being rebuilt for that day and no other - resuming today's ladder after a
     * reboot must not inherit yesterday's volume. See [rungLive] for "is anything being asked about, and
     * how loudly?", which is not a question about a day at all.
     */
    private fun rungStampedFor(dayKey: String): Int =
        if (active.str(Setting.TIER, "").substringBefore(':') == dayKey) rungStamped() else 0

    // ==== failure handling =======================================================================

    /**
     * The one thing that matters most in this file: an exception here is not a crash dialog, it is a
     * reminder that never happened, at 07:00, with nothing to show for it. So nothing is allowed to
     * throw out of a callback, and everything that fails writes a line the Settings screen can show.
     */
    private inline fun guard(what: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            fail(what, t)
        }
    }

    private fun fail(what: String, cause: Throwable) {
        Log.e(TAG, "$what failed", cause)
        val line = "$what: ${cause.message}"
        runCatching { active.recordError(line) }
        App.dbError = line
    }

    /** Same channel, for a failure raised outside the engine (a receiver whose body threw). */
    fun failExtern(line: String) {
        Log.e(TAG, line)
        runCatching { active.recordError(line) }
        App.dbError = line
    }

    companion object {
        private const val TAG = "dose.engine"

        const val ACTION_ALARM = "com.local.dose.ALARM"
        const val ACTION_SHOW_TODAY = "com.local.dose.SHOW_TODAY"

        const val EX_KIND = "kind"
        const val EX_DAY = "dayKey"
        const val EX_MED = "medId"
        const val EX_DUE = "dueAt"
        const val EX_TIER = "tier"

        /**
         * Prefix of the working-store key that records the moment a reminder was switched back on.
         * [Vault.updateSchedule] writes it; [wasOffWhenItPassed] reads it. It is a moment, not a
         * judgement - everything that is decided from it is decided in the engine, in words.
         */
        const val ON_AT_PREFIX = "onAt:"

        const val DEFAULT_WAKE_GAP_MIN = 420L     // 7 hours of nothing = "just woke up"
        const val DEFAULT_LEAD_MIN = 60L          // an hour to get up and eat something
        const val DEFAULT_RETRY_MIN = 60L
        const val DEFAULT_NAG_MIN = 30L

        /**
         * The shortest pause "Not now" can buy. It is a floor, not the pause itself: [askLater] waits
         * the interval the ladder would have used anyway unless that is shorter than this, so pressing
         * the button can never make the app ask *more* often than it was going to.
         */
        private const val SNOOZE_MIN = 10L

        /**
         * The hour the once-a-day safety net sits at. Nobody asked for an alert at noon in particular;
         * it is the hour from the original brief - "1 alert unless by then I have stated taken or
         * skipped" - kept as a promise that a day cannot pass in silence, and nothing more.
         */
        const val DEFAULT_ASK_BY_HOUR = 12L

        /**
         * How many days past today the app keeps armed: slots, day-end, and the safety net on each.
         *
         * Two days (today and tomorrow) was the old reach, and it only holds while the phone is used
         * every single day. A Saturday powered off, or a night in battery saver that drops the exact
         * alarm registered for tomorrow, and Sunday morning has nothing waiting in it - which is the
         * one failure a medication reminder is not allowed to have silently. Three days of reach means
         * the day after a lost one is still armed, and every call that re-arms is a no-op for a day
         * that is armed already. This costs registered alarms; it adds no noise, and nothing about it
         * changes what is asked, only when the app is prepared to ask it.
         */
        private const val ARM_AHEAD_DAYS = 3L

        /**
         * How far ahead [firstAskAt] will look for a moment that will actually ask, in days. A month is
         * long enough that "no day in the next month is switched on for this" is a real warning rather
         * than a quirk of a two-week schedule, and short enough that the sentence is still about
         * something this person would recognise as their own routine.
         */
        private const val FIRST_ASK_DAYS = 30L

        /** How a day ends: 0 at midnight, 1 at the next detected wake-up. See [dayEndMode]. */
        const val DAY_END_MIDNIGHT = 0
        const val DAY_END_ON_WAKE = 1
        /**
         * Clean. The rude voices are opt-in and stay opt-in: a copy of this app that a person forwards
         * to a relative lands on somebody's lock screen, and the first thing out of its mouth should not
         * be an insult they never chose. Tone is one tap away in Setup for anyone who wants it.
         */
        const val DEFAULT_TONE = 0L

        /**
         * How hard the knock hits. Three rendered files rather than a slider, because what the app does
         * own is how hard the sound it made for itself hits - a phone loudspeaker cannot reproduce the low
         * end of a knock, so a louder file is not the same thing as a volume dial. The level of the alarm
         * stream itself is the owner's: an ask turns that up to its top while it is sounding and puts it
         * back afterwards (Notifier.raiseAlarmVolume), which is the whole of what this app does to it.
         */
        const val KNOCK_SOFT = 0
        const val KNOCK_FIRM = 1
        const val KNOCK_INSISTENT = 2

        /** Firm, the level that was measured and auditioned. Nobody gets an untested sound by default. */
        const val DEFAULT_KNOCK = KNOCK_FIRM.toLong()

        /**
         * Dark or light. Doing what the phone does is the default because it is what every other app on
         * the phone already does, and a person who has set their phone to go dark at sunset has said the
         * thing they meant. The two deliberate choices beside it are for the opposite person: one whose
         * phone stays pale all night and whose bedroom does not.
         */
        const val THEME_PHONE = 0
        const val THEME_LIGHT = 1
        const val THEME_DARK = 2

        /** Following the phone. The default is the phone's own behaviour, not an opinion of this app's. */
        const val DEFAULT_THEME = THEME_PHONE.toLong()

        private const val MINUTE = 60_000L
        private const val DAY = 86_400_000L

        /**
         * Ceiling on the [Setting.ARMED] journal. A day of doses plus the wake prompt, ladder, day-end
         * and backstop is a couple of dozen alarms at most, so 64 rows is two full days of history and
         * then some - enough never to lose a live alarm to the cap.
         */
        private const val MAX_ARMED = 64

        /** How late a missed wake prompt is still that morning's prompt: two hours. */
        private const val CATCH_UP = 2L * 3_600_000L

    }
}
