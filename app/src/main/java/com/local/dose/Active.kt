package com.local.dose

import android.content.Context
import android.util.Log
import android.database.Cursor
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File

/** Settings keys, all stored in active.db's kv table so the alarm path can read them unlocked. */
object Setting {
    /** Epoch ms of the last real unlock (USER_PRESENT). 0 means "never recorded". */
    const val LAST_INTERACT = "lastInteract"

    /** dayKey for which the wake timer has already been anchored. Never moved by later unlocks. */
    const val WAKE_DAY = "wakeDay"

    /**
     * dayKey of the one prompt chain that exists or has run. A chain is identified by the day the
     * prompt *lands* on, which is what "one alert per day" is about: unlock at 23:50, the reminder
     * lands at 00:50 and belongs to tomorrow, and no later unlock may start a second one.
     */
    const val BUNDLE_DAY = "bundleDay"

    /** dayKey whose prompt has already been posted, so a reboot re-arm cannot fire it twice. */
    const val PROMPTED_DAY = "promptedDay"

    /**
     * dayKey for which the app has already said "there are no meds yet". Distinct from
     * [PROMPTED_DAY] on purpose: a day with nothing configured must not be marked as prompted, or
     * adding the first med at 11:00 would silently forfeit that day's reminder.
     */
    const val NUDGE_DAY = "nudgeDay"

    /** Epoch ms of the next scheduled ladder alarm. Only used to show what is armed in Settings. */
    const val LADDER_NEXT = "ladderNext"

    /**
     * "1" (default): no day goes by silent unless the person named that day off. A day left out by a
     * repeat interval is not a day anyone chose, so the safety net asks anyway. "0": only days that
     * have a dose scheduled for them may make a noise.
     */
    const val ALERT_QUIET_DAYS = "alertQuietDays"

    /** Epoch ms the single prompt for that day was anchored to (wake + lead). */
    const val WAKE_DUE = "wakeDue"

    /**
     * The sound the reminder makes, as a ringtone URI. Not PHI, so it does not need to be in the
     * encrypted log: it lives in the operational store, which the alarm path can read while it is
     * running. That store is encrypted too - "not PHI" is about what may be read outside the vault,
     * not a claim that anything on this phone sits in the clear.
     */
    const val TONE_URI = "toneUri"

    /** dayKey whose day-end has already run, so the close-out cannot notify twice. */
    const val DAY_END_DAY = "dayEndDay"

    /**
     * Alarms this app has armed and not yet cleared, as `kind:slot:day:time` rows - the moment last,
     * because there is no API that asks the device which alarms belong to *this* app, so a book that
     * says only *what* is armed cannot say *when*, and the Today screen would have nothing of its own
     * to quote. Rows in the older three-part form still read, and give no time back.
     *
     * Only Android 14 and newer can cancel all of an app's alarms in one call, so below that API level
     * the list *is* the only way to take back an alarm belonging to a medication that no longer exists.
     */
    const val ARMED = "armedAlarms"

    const val TONE = "tone"

    /** How hard the tier-1 knock hits. See [Engine.knockLevel] for what that can and cannot mean. */
    const val KNOCK = "knock"

    /**
     * Whether this app draws dark or light: 0 (default) do what the phone is doing, 1 always light,
     * 2 always dark. Look only - see [Engine.themeMode] for how far that reach goes and where it stops.
     */
    const val THEME = "theme"

    const val DISCREET = "discreet"

    /**
     * "1": a dose ask may step over the phone's own silence - Do Not Disturb, or an automatic rule
     * with the same effect - to reach the person, for the seconds of its own sound only, and only once
     * the phone has actually handed over the Do-Not-Disturb-access grant. "0" (the default): the
     * phone's silence is the phone's business. [Engine.dndLift] holds the whole doctrine; this row is
     * only the memory of the choice, and like every choice on the operational side it has to be
     * readable by the alarm path, which asks no one's permission and unlocks nothing.
     */
    const val DND_LIFT = "dndLift"

    /**
     * How the app writes a time: 0 (default) follow the phone's own 12/24-hour setting, 1 always
     * 24-hour, 2 always 12-hour. Presentation only - a dose is due at the same moment whichever way
     * it is written.
     */
    const val CLOCK = "clock"
    const val WAKE_GAP_MIN = "wakeGapMin"
    const val LEAD_MIN = "leadMin"
    const val RETRY_MIN = "retryMin"
    const val NAG_MIN = "nagMin"

    /**
     * Hour the once-a-day safety net may fire if nothing else has asked (see
     * [Engine.backstopStandsDownFor]). It is a floor under the day, not a ceiling over it: the app asks
     * *at least* by this hour and keeps asking until an answer or the day ends. It replaced a stored
     * `cutoffHour`, which stopped the asking at a fixed hour; an old row under that name is simply
     * unread now, and the first time the person opens Setup it is replaced with whatever the stepper
     * shows.
     */
    const val ASK_BY_HOUR = "askByHour"

    /**
     * When a day stops being asked about. 0 (default): at midnight, and anything still unanswered is
     * written missed with "nobody answered". 1: at the next detected wake-up instead, so a shift worker
     * whose day crosses midnight is not marked missed at 00:07 for a dose they were going to take at
     * 04:00. Either way the ladder runs off the wake timer, not off the clock on the wall.
     */
    const val DAY_END = "dayEnd"

    const val QUIET_FROM = "quietFrom"
    const val QUIET_TO = "quietTo"

    /** Tier of the last prompt posted today, so escalation survives the process dying between alarms. */
    const val TIER = "tier"

    /**
     * The day the person said they had read the alpha / not-medical-advice terms, as a day key. Empty
     * means never, and the app stops at those terms until it is not empty. It lives in the mirror, not
     * the vault: the gate it unlocks comes before the vault does, and the fact carries no health
     * information - just a date.
     */
    const val DISCLAIMER = "disclaimerAck"

    const val LAST_ERROR = "lastError"
    const val LAST_ERROR_AT = "lastErrorAt"
}

/**
 * active.db — the operational copy, opened with no fingerprint on purpose.
 *
 * The 07:52 prompt and its Taken/Skip buttons have to work when the app has never been launched and
 * nothing has been authenticated. That means the keys for the reminder state must open without
 * biometrics, so they are wrapped by a keystore key with no auth binding. What lives here:
 * med names (not notes), schedules, today's dose slots, timing settings, and photographs of the pills.
 * What does not: notes, and any history older than today.
 *
 * The photographs are here rather than in the vault for the same reason the med names are: a reminder
 * is assembled by an alarm, with no fingerprint in sight, and a picture that could only be read after
 * unlocking would never be seen at the moment it is worth - the one where someone is holding out a
 * hand of pills and asking whether this is the right one. It also crosses no line the names have not
 * already crossed. This store already says which drug is due at what time; a photograph of a tablet in
 * someone's palm is the same fact in a second medium, and both of them are inside the same encrypted
 * file on a phone that is itself encrypted and never talks to a network. A pill photo is not a face, a
 * name, or a diagnosis; a person who would rather keep even that out of here can simply not take one,
 * and everything else in the app works exactly as it did.
 *
 * If that trade-off is wrong for you, the alternative is one line — bind the key to biometrics and
 * make every answer happen inside the app after a fingerprint. The cost is that a notification button
 * stops being one tap, which is the difference between logging meds and not logging meds.
 */
class ActiveStore(context: Context) {

    private val file = File(context.noBackupFilesDir, "active.db")
    private val key = Keys.activeKey(context)
    private var handle: SQLiteDatabase? = null

    val isOpen: Boolean get() = handle != null

    /**
     * Set by [Wipe] once a Start over has destroyed `active.db`.
     *
     * The handle is closed and the key that encrypted it now exists only in this process's memory, so
     * the next launch will generate a different key. Anything that reopened the path after the deletion
     * would therefore write a database that nothing can ever decrypt again - a permanent broken app
     * pretending to be a fresh one. Better that this store refuse to open at all: every read here
     * already answers empty on failure and every write logs, so the rest of the app degrades into
     * silence while the "everything is gone" screen is up, and nothing is written behind it.
     */
    @Volatile private var destroyed = false

    fun sealAfterWipe() {
        destroyed = true
    }

    private val db: SQLiteDatabase
        get() = synchronized(this) {
            if (destroyed) throw IllegalStateException("active.db was deleted by a Start over")
            handle ?: openAndReport()
        }

    /**
     * Why this store last refused to open, or null while it will open. Set once per process, because every
     * read tries the open again and a store that will not open will not open again: a line per read would
     * bury the one sentence that matters in logcat.
     *
     * Before 2026-11-29 this did not exist, and the failure was invisible where it hurt. Every read in this
     * class answers empty when it throws, so an `active.db the keystore will no longer hand a key for, or a
     * file that has been damaged, produced exactly one screen: a phone with no medications on it and nothing
     * due, with a single `read failed` warning behind it. That is the worst possible confusion this app can
     * make - a person who has taken everything today and a person whose entire log has gone unreadable are
     * shown the same empty Today, and only one of them has anything to worry about. The other store says its
     * piece in this situation ([com.local.dose.Vault] reports `vault.db would not open`); this one now does
     * too, through the same failure line the app already has and already clears.
     */
    @Volatile private var openFailure: String? = null

    /**
     * Try to open, and if it will not, say why - in the log and on the app's own failure line - before the
     * exception goes back to the caller that asked.
     *
     * Only the announcement is wrapped; the failure itself is rethrown untouched, so nothing downstream
     * starts believing the store is merely empty.
     */
    private fun openAndReport(): SQLiteDatabase =
        try {
            EncDb.open(file.absolutePath, key, ::ensureSchema).also {
                handle = it
                // It opened. Whatever stopped it before is behind the person now, and the next time this
                // refuses must be allowed to say so rather than be swallowed as "already announced".
                openFailure = null
            }
        } catch (t: Throwable) {
            if (openFailure == null) {
                openFailure = wontOpenLine(t)
                App.dbError = openFailure
                Log.w(TAG, openFailure + " - every read answers empty until this is fixed, so an empty list " +
                    "is not evidence of a phone with nothing on it")
            }
            throw t
        }

    private fun ensureSchema(target: SQLiteDatabase) {
        Schema.ready(target, Schema.base + Schema.pictures + IDX_DAY)
    }

    // ---- catalog (read side; the vault is the writer) -------------------------------------

    fun meds(includeArchived: Boolean = false): List<Med> {
        val where = if (includeArchived) "" else " WHERE archived=0"
        return read("SELECT id, name, archived FROM meds$where ORDER BY id") { c ->
            Med(id = c.getLong(0), name = c.getString(1), archived = c.getInt(2) != 0)
        }
    }

    fun schedules(): List<Schedule> = read(
        "SELECT id, medId, kind, hh, mm, weekdays, everyDays, anchorDay, enabled FROM sched ORDER BY id",
    ) { c ->
        Schedule(
            id = c.getLong(0),
            medId = c.getLong(1),
            kind = Kind.of(c.getInt(2)),
            hour = c.getInt(3),
            minute = c.getInt(4),
            weekdays = c.getInt(5),
            everyDays = c.getInt(6),
            anchorDay = c.getLong(7),
            enabled = c.getInt(8) != 0,
        )
    }

    /**
     * Whole-catalog mirror of the vault, called after any edit. Notes are deliberately dropped:
     * they stay in vault.db. DELETE+INSERT is not a performance choice here (tens of rows), it is
     * the simplest way to guarantee the mirror and the vault cannot drift.
     */
    fun replaceCatalog(meds: List<Med>, schedules: List<Schedule>) = write("catalog mirror") { d ->
        d.execSQL("DELETE FROM sched")
        d.execSQL("DELETE FROM meds")
        meds.forEach { m ->
            d.execSQL(
                "INSERT OR REPLACE INTO meds(id,name,note,archived) VALUES(?,?,?,?)",
                arrayOf<Any>(m.id, m.name, "", if (m.archived) 1 else 0),
            )
        }
        schedules.forEach { s ->
            d.execSQL(
                "INSERT OR REPLACE INTO sched(id,medId,kind,hh,mm,weekdays,everyDays,anchorDay,enabled)" +
                    " VALUES(?,?,?,?,?,?,?,?,?)",
                arrayOf<Any>(
                    s.id, s.medId, s.kind.code, s.hour, s.minute,
                    s.weekdays, s.everyDays, s.anchorDay, if (s.enabled) 1 else 0,
                ),
            )
        }
    }

    // ---- pill photos ------------------------------------------------------------------------

    /**
     * The photo for one exact thing. `slot` is a minute of the day plus one, or 0 for the
     * medication's own picture - the meaning of those numbers, and why they are not schedule ids, is
     * written on [Schema.PHOTO]. Null means nobody has taken one, which is the ordinary state of a
     * medication in this app and has to stay a cheap thing to ask about.
     */
    fun photo(medId: Long, slot: Int): ByteArray? = readOne(
        "SELECT bytes FROM photos WHERE medId=? AND slot=?",
        arrayOf<Any>(medId, slot),
    ) { it.getBlob(0) }

    /**
     * What to show for a dose: that minute's own photo if the person took one for it, otherwise the
     * medication's picture, otherwise nothing at all. A dose row knows the instant it was due and
     * nothing about the schedule that made it, which is exactly why [Schema.PHOTO] is keyed the way
     * it is - a dose from last month can still find its picture.
     */
    fun photoFor(medId: Long, minuteOfDay: Int): ByteArray? =
        photo(medId, minuteOfDay + 1) ?: photo(medId, 0)

    /**
     * Which times have a picture of their own, without loading one byte of any image. The editor uses
     * this to say which of a medication's times already have a photo, and a list of a handful of
     * integers is not worth caching.
     */
    fun photoSlots(medId: Long): List<Int> = read(
        "SELECT slot FROM photos WHERE medId=? ORDER BY slot", arrayOf<Any>(medId),
    ) { it.getInt(0) }

    fun setPhoto(medId: Long, slot: Int, bytes: ByteArray) = write("photo set") { d ->
        d.execSQL(
            "INSERT OR REPLACE INTO photos(medId,slot,bytes,addedAt) VALUES(?,?,?,?)",
            arrayOf<Any>(medId, slot, bytes, System.currentTimeMillis()),
        )
    }

    fun deletePhoto(medId: Long, slot: Int) {
        write("photo delete") { d ->
            d.execSQL("DELETE FROM photos WHERE medId=? AND slot=?", arrayOf<Any>(medId, slot))
        }
        // Out of the store and out of the pictures being held in memory, in the same breath. Whoever
        // deletes a picture should not also have to know that a decoded copy is sitting in a cache.
        PillPhotos.forget(medId, slot)
    }

    /**
     * Every picture belonging to a medication - its own and each time's. Deleting the medication must
     * not leave the images behind: they are the most recognisable part of what this app holds, and a
     * row that outlives its medication would be found again by the next medication to be given that
     * same id, which is how a picture of one person's pills ends up labelling another tablet.
     */
    fun deletePhotos(medId: Long) {
        write("photos cleared") { d ->
            d.execSQL("DELETE FROM photos WHERE medId=?", arrayOf<Any>(medId))
        }
        PillPhotos.forgetMed(medId)
    }

    // ---- dose slots -----------------------------------------------------------------------

    private val DUE_SELECT =
        "SELECT d.medId, COALESCE(m.name,'deleted med'), d.dueAt, d.dayKey, d.kind, d.state, " +
            "d.answeredAt, d.promptCount, COALESCE(d.reason,'') " +
            "FROM dose d LEFT JOIN meds m ON m.id=d.medId "

    fun due(dayKey: String): List<DueRow> =
        read(DUE_SELECT + "WHERE d.dayKey=? ORDER BY d.kind,d.dueAt", arrayOf<Any>(dayKey)) { row(it) }

    fun pending(dayKey: String): List<DueRow> =
        read(DUE_SELECT + "WHERE d.dayKey=? AND d.state=0 ORDER BY d.kind,d.dueAt", arrayOf<Any>(dayKey)) { row(it) }

    fun dueAt(medId: Long, at: Long): DueRow? =
        readOne(DUE_SELECT + "WHERE d.medId=? AND d.dueAt=?", arrayOf<Any>(medId, at)) { row(it) }

    /**
     * Delete one slot that is still waiting for an answer, and say whether anything went.
     *
     * The `state=0` in the WHERE clause is the whole of it: this can take away a slot nobody has
     * answered and cannot touch one that has been. It exists so the debug build can be tidy with
     * itself - a probe that fires the wake prompt invents slots stamped at the instant it fired, and a
     * person's real day must not end up holding doses of their real medication stamped at 1am by
     * somebody poking the app from a laptop. Those stamps close as missed doses of pills that were
     * never due, which is the one thing this app's numbers are supposed to be immune to.
     */
    fun dropUnaskedRow(medId: Long, dueAt: Long): Boolean {
        var gone = false
        write("dropUnaskedRow") { d ->
            gone = d.delete("dose", "medId=? AND dueAt=? AND state=0", arrayOf<Any>(medId, dueAt)) > 0
        }
        return gone
    }

    /**
     * Delete one slot outright - answered or not - and say whether anything went. Paired with
     * [Vault.deleteDueRow], which does the same to the permanent record.
     *
     * Nothing the person does touches a slot through this. Deleting an answered dose from the mirror
     * alone would leave the log holding it, which is why Today takes answers *back* rather than
     * deleting them. This exists for one narrower job: a slot that should never have existed at all -
     * one a debug probe stamped at the instant it fired, then got answered on the way to silencing it.
     * Taking that back leaves a dose nobody is ever going to answer, which the day then closes as
     * missed, so a wrong slot has to go, not be un-answered.
     */
    fun dropRow(medId: Long, dueAt: Long): Boolean {
        var gone = false
        write("dropRow") { d ->
            gone = d.delete("dose", "medId=? AND dueAt=?", arrayOf<Any>(medId, dueAt)) > 0
        }
        return gone
    }

    /** INSERT OR IGNORE: an alarm that fires twice must not create a second slot. */
    fun insertDue(medId: Long, dueAtMs: Long, dayKey: String, kind: Kind) = write("insertDue") { d ->
        d.execSQL(
            "INSERT OR IGNORE INTO dose(medId,dueAt,dayKey,kind,state,answeredAt,promptCount,reason,flushed)" +
                " VALUES(?,?,?,?,0,0,0,'',0)",
            arrayOf<Any>(medId, dueAtMs, dayKey, kind.code),
        )
    }

    /** A dose the user logged by hand, with the time they actually said. */
    fun logManual(medId: Long, name: String, whenMs: Long, state: State, reason: String) = write("logManual") { d ->
        d.execSQL(
            "INSERT OR REPLACE INTO dose(medId,dueAt,dayKey,kind,state,answeredAt,promptCount,reason,flushed)" +
                " VALUES(?,?,?,2,?,?,0,?,0)",
            arrayOf<Any>(medId, whenMs, dayKeyOf(whenMs), state.code, whenMs, reason),
        )
    }

    /** Only answers a slot that is still pending. Returns false if somebody already answered it. */
    fun answer(medId: Long, dueAtMs: Long, state: State, reason: String, answeredAtMs: Long): Boolean {
        var changed = false
        write("answer") { d ->
            d.execSQL(
                "UPDATE dose SET state=?, answeredAt=?, reason=? WHERE medId=? AND dueAt=? AND state=0",
                arrayOf<Any>(state.code, answeredAtMs, reason, medId, dueAtMs),
            )
            changed = EncDb.queryInt(d, "SELECT changes()") > 0
        }
        return changed
    }

    /**
     * Writes over an answer that is already on the record.
     *
     * Deliberately separate from [answer], and deliberately without its `state=0` guard: that guard is
     * what stops a notification still lying in the shade from walking over an answer the person gave on
     * purpose. Only the buttons the person taps while looking at today's log get to overwrite, and they
     * also have to clear `flushed` - the encrypted copy of that dose is stale the moment the answer
     * changes, and the next unlock has to be told to write it again.
     */
    fun reanswer(medId: Long, dueAtMs: Long, state: State, reason: String, answeredAtMs: Long) =
        write("reanswer") { d ->
            d.execSQL(
                "UPDATE dose SET state=?, answeredAt=?, reason=?, flushed=0 WHERE medId=? AND dueAt=?",
                arrayOf<Any>(state.code, answeredAtMs, reason, medId, dueAtMs),
            )
        }

    fun setReason(medId: Long, dueAtMs: Long, reason: String) = write("setReason") { d ->
        d.execSQL(
            "UPDATE dose SET reason=? WHERE medId=? AND dueAt=?",
            arrayOf<Any>(reason, medId, dueAtMs),
        )
    }

    fun bumpPrompts(dayKey: String) = write("bumpPrompts") { d ->
        d.execSQL("UPDATE dose SET promptCount=promptCount+1 WHERE dayKey=? AND state=0", arrayOf<Any>(dayKey))
    }

    /** Days before [dayKey] that still have an unanswered slot. Text comparison is the point. */
    fun stalePendingDays(dayKey: String): List<String> =
        read("SELECT DISTINCT dayKey FROM dose WHERE state=0 AND dayKey<? ORDER BY dayKey", arrayOf<Any>(dayKey)) {
            it.getString(0)
        }

    /**
     * Mark every still-pending slot of a day as missed (the day closing at midnight, or at a wake).
     *
     * This is the app giving up on a dose, not anyone answering it, so the rows are stamped with
     * [NO_ANSWER_NOTE]: everything downstream - Today's card, the log, the copy - needs to be able to
     * tell "this never happened" apart from "nobody ever said". Pending slots always carry a blank
     * reason, so writing here can never walk over something a person typed.
     */
    fun markDayMissed(dayKey: String): List<DueRow> {
        val rows = pending(dayKey)
        write("markDayMissed") { d ->
            d.execSQL(
                "UPDATE dose SET state=3, answeredAt=?, reason=? WHERE dayKey=? AND state=0",
                arrayOf<Any>(System.currentTimeMillis(), NO_ANSWER_NOTE, dayKey),
            )
        }
        return rows
    }

    /**
     * Take an answer back off a dose, putting it back to waiting: "that was a mis-tap, it is still in
     * the bottle".
     *
     * The `reason` goes too - it described the answer that is being withdrawn - and `flushed` is
     * cleared like on every other rewrite of an answer. That last part is not enough on its own:
     * [unflushed] only ever carries *answered* rows to the encrypted store, so a row reset to pending
     * would never be carried there again and the taken dose it used to be would sit in the permanent
     * log forever. [com.local.dose.VaultStore.deleteDueRow] is what removes it, and it only works while
     * the vault is open - which it is, because this screen cannot be seen locked.
     */
    fun unanswer(medId: Long, dueAtMs: Long) = write("unanswer") { d ->
        d.execSQL(
            "UPDATE dose SET state=0, answeredAt=NULL, reason='', flushed=0 WHERE medId=? AND dueAt=?",
            arrayOf<Any>(medId, dueAtMs),
        )
    }

    fun unflushed(): List<DueRow> =
        read(DUE_SELECT + "WHERE d.flushed=0 AND d.state<>0 ORDER BY d.dueAt") { row(it) }

    /**
     * Answered slots of one medication that have not been written into History yet. Asked by
     * [com.local.dose.VaultStore.deleteMed], which has to be sure none is left before it removes the
     * rows - after the medication is gone, the join in [DUE_SELECT] is the only thing that knows what
     * they were, and all it can say then is "deleted med".
     */
    fun unflushedFor(medId: Long): List<DueRow> =
        read(DUE_SELECT + "WHERE d.flushed=0 AND d.state<>0 AND d.medId=? ORDER BY d.dueAt",
            arrayOf<Any>(medId)) { row(it) }

    fun markFlushed(medId: Long, dueAtMs: Long) = write("markFlushed") { d ->
        d.execSQL("UPDATE dose SET flushed=1 WHERE medId=? AND dueAt=?", arrayOf<Any>(medId, dueAtMs))
    }

    /**
     * Slots this store says are still waiting but that were already written into the encrypted log.
     * Nothing produces that combination in normal use - an answer is copied over and a mis-taken
     * answer is deleted again - so a non-empty list means the process died in the moment between
     * taking an answer off this file and removing it from the log, which would leave a dose in the
     * permanent record that Today is still asking about. [com.local.dose.VaultStore.flush] clears
     * them. Asking costs nothing when there is none, which is the normal case.
     */
    fun stranded(): List<Pair<Long, Long>> =
        read("SELECT medId, dueAt FROM dose WHERE state=0 AND flushed=1") { c ->
            c.getLong(0) to c.getLong(1)
        }

    /** Says a stranded slot is no longer sent, so the check above stops reporting it. */
    fun clearStranded(medId: Long, dueAtMs: Long) = write("clearStranded") { d ->
        d.execSQL("UPDATE dose SET flushed=0 WHERE medId=? AND dueAt=?", arrayOf<Any>(medId, dueAtMs))
    }

    /** Keeps the operational file small. History is in vault.db; this is scratch space. */
    fun pruneOlderThan(oldestDayKey: String) = write("prune") { d ->
        d.execSQL("DELETE FROM dose WHERE dayKey<? AND flushed=1", arrayOf<Any>(oldestDayKey))
    }

    /** Every working slot this medication ever had in this file, answered or not. */
    fun dosesFor(medId: Long): List<DueRow> =
        read(DUE_SELECT + "WHERE d.medId=? ORDER BY d.dueAt", arrayOf<Any>(medId)) { row(it) }

    /**
     * Delete every working slot of one medication. Only safe once its answers have been written into
     * History with its name, which is what [com.local.dose.VaultStore.deleteMed] does first: these
     * rows take their label from the medications table, so with that row gone the only name left to
     * show is the placeholder in [DUE_SELECT], and a day's worth of pills someone actually took would
     * read as doses of something called "deleted med".
     */
    fun deleteDosesFor(medId: Long) = write("deleteDoses") { d ->
        d.execSQL("DELETE FROM dose WHERE medId=?", arrayOf<Any>(medId))
    }

    /**
     * Delete one day's slots that are still waiting for an answer but belong to a medication that is
     * no longer configured, and say how many went.
     *
     * This is the safety net, not the fix: [com.local.dose.VaultStore.deleteMed] clears a medication's
     * own rows as it deletes it. What it cannot cover is a row an older build left behind, or one
     * orphaned by a process killed between the two writes. Left in place such a row is counted as
     * still waiting, is noise nobody can answer, and closes the day as a missed dose of a medication
     * that does not exist - the one thing this app's numbers are supposed to be immune to.
     *
     * Slots that have been answered are deliberately left alone. They are evidence, and moving
     * evidence into the permanent record needs the medication's name, which only the vault can give;
     * deleting it from here would destroy the record instead of saving it.
     */
    fun dropUnaskedForMissing(living: Set<Long>, dayKey: String): Int {
        val orphans = due(dayKey).filter { it.state == State.PENDING && it.medId !in living }
        orphans.forEach { r ->
            write("dropGone") { d ->
                d.execSQL("DELETE FROM dose WHERE medId=? AND dueAt=?", arrayOf<Any>(r.medId, r.dueAt))
            }
        }
        return orphans.size
    }

    /**
     * Take one day's list apart at the seams: remove the slots that are still waiting, have never been
     * knocked about, and are no longer a time of day any schedule of theirs points at, and say how many
     * went.
     *
     * This is what happens when someone moves a dose. Measured on 2026-11-26: a dose of 8:00 am was
     * changed to 11:50 am, the alarm for 8:00 was cancelled and rewritten for 11:50, a row for 11:50 was
     * created - and the row for 8:00 stayed on today's list, `8:00 am still to come`. So Today said two
     * doses were waiting when one was, nothing at all was armed to ask about 8:00, and at midnight the
     * day closed that phantom as `never answered`: a missed dose in the record for a minute the app had
     * cancelled with its own hand. A number on the screen was bigger than the promise behind it.
     *
     * Only [live] is kept, as the pairs of (medication, moment) that the schedules still standing on
     * this day actually produce, and only rows of the medications in [scheduled] are examined - a
     * medication switched off is a decision this class does not second-guess.
     *
     * A row is only taken when nobody has been asked about it ([State.PENDING] and zero prompts), which
     * is also the guarantee that no ladder rung is left pointing at it: a rung exists only once the
     * first ask has been stamped, and that stamp is what disqualifies a row here. Answered rows and
     * asked-about rows are evidence and stay, closing as they always have.
     */
    fun dropUnaskedUnscheduled(dayKey: String, scheduled: Set<Long>, live: Set<Pair<Long, Long>>): Int {
        val stale = due(dayKey).filter {
            it.state == State.PENDING && it.promptCount == 0 &&
                it.medId in scheduled && (it.medId to it.dueAt) !in live
        }
        stale.forEach { r ->
            write("dropMoved") { d ->
                d.delete(
                    "dose",
                    "medId=? AND dueAt=? AND state=0 AND promptCount=0",
                    arrayOf<Any>(r.medId, r.dueAt),
                )
            }
        }
        return stale.size
    }

    // ---- kv --------------------------------------------------------------------------------

    fun str(key: String, fallback: String): String =
        readOne("SELECT v FROM kv WHERE k=?", arrayOf<Any>(key)) { c -> c.getString(0) } ?: fallback

    fun num(key: String, fallback: Long): Long =
        str(key, fallback.toString()).toLongOrNull() ?: fallback

    fun setStr(key: String, value: String) = write("kv:$key") { d ->
        d.execSQL("INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)", arrayOf<Any>(key, value))
    }

    fun setNum(key: String, value: Long) = setStr(key, value.toString())

    /**
     * Forget a key entirely, rather than replacing it. Used when the thing a key was written about stops
     * existing: a bookkeeping value about a schedule that has been deleted has nothing left to describe,
     * and leaving it behind would mean the store quietly keeps records of things this phone no longer
     * holds.
     */
    fun clear(key: String) = write("kv:-$key") { d ->
        d.execSQL("DELETE FROM kv WHERE k=?", arrayOf<Any>(key))
    }

    fun recordError(message: String) {
        Log.w(TAG, message)
        runCatching {
            setStr(Setting.LAST_ERROR, message.take(400))
            setNum(Setting.LAST_ERROR_AT, System.currentTimeMillis())
        }
    }

    fun lastError(): Pair<String, Long>? {
        val text = str(Setting.LAST_ERROR, "")
        if (text.isEmpty()) return null
        return text to num(Setting.LAST_ERROR_AT, 0L)
    }

    fun close() = synchronized(this) {
        EncDb.closeQuietly(handle)
        handle = null
    }

    // ---- plumbing ---------------------------------------------------------------------------

    private inline fun <T> read(sql: String, args: Array<Any>? = null, crossinline read1: (Cursor) -> T): List<T> =
        try {
            val cursor = db.rawQuery(sql, args?.map { it.toString() }?.toTypedArray())
            try {
                val out = ArrayList<T>(cursor.count)
                while (cursor.moveToNext()) out.add(read1(cursor))
                out
            } finally {
                cursor.close()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "read failed: ${t.message}")
            emptyList()
        }

    private inline fun <T> readOne(sql: String, args: Array<Any>?, crossinline read1: (Cursor) -> T?): T? =
        read(sql, args, read1).firstOrNull()

    /** Every background caller is wrapped: an exception in an alarm receiver is a silent no-reminder. */
    private inline fun write(what: String, block: (SQLiteDatabase) -> Unit) {
        try {
            block(db)
        } catch (t: Throwable) {
            noteFailure(what, t)
        }
    }

    /**
     * Writes the failure straight to the open handle instead of going back through [write] or
     * through Engine - a database that fails must not recurse into the thing that failed.
     */
    private fun noteFailure(what: String, cause: Throwable) {
        Log.w(TAG, "$what failed: ${cause.message}")
        val open = handle ?: return
        try {
            open.execSQL(
                "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
                arrayOf<Any>(Setting.LAST_ERROR, "$what: ${cause.message}".take(300)),
            )
            open.execSQL(
                "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
                arrayOf<Any>(Setting.LAST_ERROR_AT, System.currentTimeMillis()),
            )
        } catch (_: Throwable) {
            // Nothing left to do: the file is the thing that is broken. dbError still surfaces it.
        }
    }

    private fun row(c: Cursor): DueRow = DueRow(
        medId = c.getLong(0),
        medName = c.getString(1),
        dueAt = c.getLong(2),
        dayKey = c.getString(3),
        kind = Kind.of(c.getInt(4)),
        state = State.of(c.getInt(5)),
        answeredAt = c.getLong(6),
        promptCount = c.getInt(7),
        reason = c.getString(8),
    )

    companion object {
        private const val TAG = "dose.active"
        private const val IDX_DAY =
            "CREATE INDEX IF NOT EXISTS ix_dose_day ON dose(dayKey,state)"
    }
}

/**
 * The sentence shown when `active.db` will not open, where `cause` is whatever the open threw - and
 * possibly nothing at all, since an exception is allowed to carry no message.
 *
 * The name of the file comes first because that is the question this answers: of the two databases, this is
 * the one that holds today's asks and tomorrow's alarms, the one that opens without a fingerprint, and the
 * one whose going quiet looks like a phone with no medicines on it. Then the reason, or the sort of failure
 * it was when there was no reason to read, so the sentence is always a sentence. A bare `"active.db would
 * not open: null"` on a banner is how a bug turns into a mystery.
 */
internal fun wontOpenLine(cause: Throwable?): String {
    val reason = cause?.message?.takeIf { it.isNotBlank() }
        ?: cause?.javaClass?.simpleName?.takeIf { it.isNotBlank() }
        ?: "no reason was given"
    return "active.db would not open: $reason"
}

