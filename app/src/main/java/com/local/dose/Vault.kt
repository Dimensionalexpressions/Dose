package com.local.dose

import android.content.ContentValues
import android.content.Context
import android.util.Log
import android.database.Cursor
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File

/**
 * vault.db - the source of truth: meds with their notes, schedules, and the permanent history the
 * calendar reads. It opens only after a fingerprint or the device PIN, inside the app, and closes
 * again the moment the app leaves the foreground.
 *
 * Closing on backgrounding is not theatre. The process can stay alive for hours after you put the
 * phone down, and a closed database means the derived key is not sitting in that process's memory
 * while it does.
 *
 * Answers given from a notification live in active.db until [flush] runs while this store is open.
 * Rows move in one direction and the insert is keyed on (medId, dueAt) with INSERT OR REPLACE, so a
 * flush that runs twice - or crashes halfway and runs again - cannot record a dose twice.
 */
class VaultStore(
    private val context: Context,
    private val active: ActiveStore,
) {
    private val file = File(context.noBackupFilesDir, "vault.db")
    private var handle: SQLiteDatabase? = null

    val isOpen: Boolean get() = handle != null

    /** Called on the auth-result path, never from a receiver. */
    fun unlock(): Boolean = synchronized(this) {
        if (handle != null) return true
        try {
            handle = EncDb.open(file.absolutePath, Keys.vaultKey(context), ::ensureSchema)
            true
        } catch (t: Throwable) {
            App.dbError = "vault.db would not open: ${t.message}"
            Log.w(TAG, "unlock failed: ${t.message}")
            false
        }
    }

    fun lock() = synchronized(this) {
        EncDb.closeQuietly(handle)
        handle = null
    }

    private fun ensureSchema(target: SQLiteDatabase) {
        Schema.ready(target, Schema.base + Schema.hist + IDX_HIST_DAY)
    }

    /** A fresh install has no meds. The Today screen uses this to ask for the first one. */
    fun isEmpty(): Boolean = isOpen && run {
        val count = readOne("SELECT count(*) FROM meds") { c -> c.getInt(0) } ?: 0
        count == 0
    }

    // ---- catalog ----------------------------------------------------------------------------

    fun meds(includeArchived: Boolean = false): List<Med> {
        val where = if (includeArchived) "" else " WHERE archived=0"
        return read("SELECT id, name, note, archived FROM meds$where ORDER BY id") { c ->
            Med(id = c.getLong(0), name = c.getString(1), note = c.getString(2), archived = c.getInt(3) != 0)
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

    fun addMed(name: String, note: String): Long {
        var id = -1L
        write("addMed") { d ->
            d.execSQL(
                "INSERT INTO meds(name,note,archived) VALUES(?,?,0)",
                arrayOf<Any>(name.trim(), note.trim()),
            )
            id = EncDb.queryInt(d, "SELECT last_insert_rowid()").toLong()
        }
        // A brand-new medication starts with no picture. sqlite hands ids out again once the highest
        // row is gone, so a medication deleted yesterday and one added now can share an id - and a
        // previous occupant's pills must not be waiting under it to label the new one.
        if (id > 0L) active.deletePhotos(id)
        mirror()
        return id
    }

    fun updateMed(id: Long, name: String, note: String, archived: Boolean) {
        write("updateMed") { d ->
            d.execSQL(
                "UPDATE meds SET name=?, note=?, archived=? WHERE id=?",
                arrayOf<Any>(name.trim(), note.trim(), if (archived) 1 else 0, id),
            )
        }
        mirror()
    }

    /**
     * Stops reminders for a med. History is not touched: it stores the name alongside every row, so
     * the calendar still says what was taken on the day, after the med itself is gone.
     */
    fun deleteMed(id: Long) {
        if (!isOpen) return
        // The name is needed one last time, by something that is not a screen. The slots in the other
        // file are labelled by joining to the table this empties, so from the DELETE below onwards the
        // only name that read can produce is the placeholder written into the query - and someone who
        // took their pill this morning would find History saying they took a dose of something called
        // "deleted med". So everything still unrecorded crosses over first, under the name read here
        // while it can still be read.
        val name = meds(includeArchived = true).firstOrNull { it.id == id }?.name ?: ""
        flush()
        var carried = true
        active.unflushedFor(id).forEach { r ->
            if (writeHist(r, name)) active.markFlushed(r.medId, r.dueAt) else carried = false
        }
        write("deleteMed") { d ->
            d.execSQL("DELETE FROM sched WHERE medId=?", arrayOf<Any>(id))
            d.execSQL("DELETE FROM meds WHERE id=?", arrayOf<Any>(id))
        }
        // The photographs go with it, from the other database, on the same tap. They are the part of
        // this app a person could never reconstruct, and they are also the part that would be most
        // confusing left behind - so they are deleted here rather than tidied up later somewhere.
        active.deletePhotos(id)
        // The day's slots go with it too, for the same reason in reverse: what was answered is in
        // History under its own name by now, and a slot still waiting for an answer belongs to a
        // medication nobody has any more. Left on it would sit in Today's list counting itself as
        // unanswered, be a reminder nobody can act on, and close the day as a missed dose of nothing.
        // If History could not be written the rows stay where they are: a leftover row costs nothing,
        // a lost answer does, and [Active.dropUnaskedForMissing] keeps waiting orphans out of sight.
        if (carried) active.deleteDosesFor(id)
        else Log.w(TAG, "deleteMed $id: working rows kept, History was not written")
        mirror()
    }

    fun addSchedule(
        medId: Long,
        kind: Kind,
        hour: Int,
        minute: Int,
        weekdays: Int,
        everyDays: Int,
        anchorDay: Long,
    ): Long {
        var id = -1L
        write("addSchedule") { d ->
            d.execSQL(
                "INSERT INTO sched(medId,kind,hh,mm,weekdays,everyDays,anchorDay,enabled) VALUES(?,?,?,?,?,?,?,1)",
                arrayOf<Any>(medId, kind.code, hour, minute, weekdays, everyDays.coerceAtLeast(1), anchorDay),
            )
            id = EncDb.queryInt(d, "SELECT last_insert_rowid()").toLong()
        }
        mirror()
        return id
    }

    fun updateSchedule(s: Schedule) {
        // Off -> On is the one edit in this function that changes what the past means, so it is stamped
        // with the moment it happened. Without the stamp, switching a reminder off at 07:30 and back on
        // at 09:00 makes the engine re-create today's 8:00 am slot the moment it is switched on again -
        // and the day ends by logging a missed dose of a medicine that was off when its minute went by.
        // With it, the engine declines that row out loud (see [Engine.wasOffWhenItPassed]) and the first
        // ask is the next day the schedule names. Any other edit leaves the stamp alone: it is a record
        // of what the thumb did, not of what this function was called for.
        val wasOff = schedules().firstOrNull { it.id == s.id }?.enabled == false
        write("updateSchedule") { d ->
            d.execSQL(
                "UPDATE sched SET medId=?,kind=?,hh=?,mm=?,weekdays=?,everyDays=?,anchorDay=?,enabled=? WHERE id=?",
                arrayOf<Any>(
                    s.medId, s.kind.code, s.hour, s.minute, s.weekdays,
                    s.everyDays.coerceAtLeast(1), s.anchorDay, if (s.enabled) 1 else 0, s.id,
                ),
            )
        }
        if (wasOff && s.enabled) {
            active.setNum(Engine.ON_AT_PREFIX + s.id, System.currentTimeMillis())
            Log.i(TAG, "schedule ${s.id} switched back on - the minutes that went by while it was off " +
                "stay out of today's list")
        }
        mirror()
    }

    fun deleteSchedule(id: Long) {
        write("deleteSchedule") { d -> d.execSQL("DELETE FROM sched WHERE id=?", arrayOf<Any>(id)) }
        // The moment this reminder was last switched back on was written down beside it, and it is worth
        // nothing now - there is no schedule left for it to explain. Ids are never handed out twice, so a
        // leftover key would never mislead anybody, which is exactly why it should not be there.
        active.clear(Engine.ON_AT_PREFIX + id)
        mirror()
    }

    /** Push the catalog into the unlocked-open copy, without notes. */
    private fun mirror() {
        if (!isOpen) {
            // The alarm reads the mirror, never the vault. If a catalog change never reaches the
            // mirror, the reminder stays silent forever with nothing anywhere to show for it.
            Log.w(TAG, "catalog NOT mirrored: vault is closed")
            return
        }
        val m = meds(includeArchived = true)
        val s = schedules()
        active.replaceCatalog(m, s)
        Log.i(TAG, "catalog mirrored: ${m.count { !it.archived }} med(s), ${s.count { it.enabled }} schedule(s)")
    }

    // ---- history ----------------------------------------------------------------------------

    private val histSelect =
        "SELECT medId, medName, dueAt, dayKey, kind, state, answeredAt, COALESCE(promptCount,0), COALESCE(reason,'') FROM hist "

    fun historyFor(dayKey: String): List<DueRow> =
        read(histSelect + "WHERE dayKey=? ORDER BY kind,dueAt", arrayOf<Any>(dayKey)) { histRow(it) }

    fun historyBetween(fromKey: String, toKey: String): List<DueRow> =
        read(histSelect + "WHERE dayKey BETWEEN ? AND ? ORDER BY dayKey,kind,dueAt", arrayOf<Any>(fromKey, toKey)) {
            histRow(it)
        }

    fun historyCount(): Int = readOne("SELECT count(*) FROM hist") { c -> c.getInt(0) } ?: 0

    /**
     * Move everything answered in active.db into the permanent record. Only ever runs with the vault
     * open, i.e. after a successful unlock. Returns how many rows moved.
     */
    fun flush(): Int {
        if (!isOpen) return 0
        sweepStranded()
        val rows = active.unflushed()
        if (rows.isEmpty()) return 0
        var written = false
        write("flush") { d ->
            rows.forEach { r ->
                d.execSQL(
                    HIST_INSERT,
                    arrayOf<Any>(
                        r.medId, r.dueAt, r.medName, r.dayKey, r.kind.code, r.state.code,
                        r.answeredAt ?: 0L, r.promptCount, r.reason ?: "",
                    ),
                )
            }
            written = true
        }
        // Marking happens only once the insert succeeded; otherwise the rows stay unflushed and are
        // retried at the next unlock, which is the whole point of the flag.
        if (written) rows.forEach { active.markFlushed(it.medId, it.dueAt) }
        return if (written) rows.size else 0
    }

    /**
     * One answered slot into the permanent record, under a name given here rather than looked up.
     * [deleteMed] needs exactly that: it is deleting the row every lookup goes through. It also
     * reports whether the row was written, because that is the one place a refusal has to be taken
     * back - the working rows stay put until nothing is left unwritten.
     */
    private fun writeHist(r: DueRow, name: String): Boolean {
        var ok = false
        write("flushOne") { d ->
            d.execSQL(
                HIST_INSERT,
                arrayOf<Any>(
                    r.medId, r.dueAt, name, r.dayKey, r.kind.code, r.state.code,
                    r.answeredAt ?: 0L, r.promptCount, r.reason ?: "",
                ),
            )
            ok = true
        }
        return ok
    }

    /**
     * Removes log entries for slots the operational store still shows as waiting - the one leftover
     * of a process killed between taking an answer off the mirror and deleting it here. The log is the
     * thing that outlives the phone, so it gets corrected rather than left holding a dose nobody ever
     * answered; [ActiveStore.stranded] is empty in every normal run, so this normally does nothing.
     */
    private fun sweepStranded() {
        val stranded = active.stranded()
        if (stranded.isEmpty()) return
        write("histSweep") { d ->
            stranded.forEach { (medId, dueAt) ->
                d.execSQL("DELETE FROM hist WHERE medId=? AND dueAt=?", arrayOf<Any>(medId, dueAt))
            }
        }
        // The flag drops only once the delete is in, for the same reason markFlushed waits above.
        stranded.forEach { active.clearStranded(it.first, it.second) }
        Log.i(TAG, "cleared ${stranded.size} log entries for doses still marked waiting")
    }

    /**
     * Forget a dose in the permanent record, because the answer that put it there has been taken back.
     *
     * Silently useless while locked, and that is acceptable: the only thing that can reach it is the
     * Today screen, which is behind the unlock. A delete queued against a locked vault would be the
     * worse option, since the mirror row it came from is no longer flagged as needing a write and so
     * nothing would ever carry the correction across.
     */
    fun deleteDueRow(medId: Long, dueAt: Long) {
        if (!isOpen) return
        write("histDelete") { d ->
            d.execSQL("DELETE FROM hist WHERE medId=? AND dueAt=?", arrayOf<Any>(medId, dueAt))
        }
    }

    /**
     * Put one line of the permanent record right, however long afterwards, when the person is looking
     * at it in History. Only the answer moves - state, reason, and the moment they said so. The day, the
     * scheduled time and which medicine it was are facts about the prescription rather than about the
     * answer, and letting a correction move those would rewrite the treatment instead of the record of
     * it. Used only when the mirror row is already gone; recent rows go through [Engine.correct] and are
     * re-mirrored from there.
     */
    fun correctRow(medId: Long, dueAt: Long, state: State, reason: String, answeredAt: Long): Int {
        if (!isOpen) return -1
        val values = ContentValues().apply {
            put("state", state.code)
            put("reason", reason)
            put("answeredAt", answeredAt)
        }
        return try {
            // The count is the point, not a detail: the calendar has already moved on to showing the
            // next line, so an update that matched nothing would look exactly like a correction that
            // worked. Anything other than 1 line is recorded as a failure and shows up in `err`.
            val n = db.update("hist", values, "medId=? AND dueAt=?", arrayOf("$medId", "$dueAt"))
            if (n != 1) App.dbError = "histCorrect: $n lines matched medId=$medId dueAt=$dueAt"
            n
        } catch (t: Throwable) {
            Log.w(TAG, "histCorrect failed: ${t.message}")
            App.dbError = "histCorrect: ${t.message}"
            -1
        }
    }

    fun updateReason(medId: Long, dueAt: Long, reason: String) {
        write("histReason") { d ->
            d.execSQL(
                "UPDATE hist SET reason=? WHERE medId=? AND dueAt=?",
                arrayOf<Any>(reason, medId, dueAt),
            )
        }
    }

    // ---- plumbing (mirrors ActiveStore; each store keeps its own handle and failure channel) --

    private val db: SQLiteDatabase
        get() = synchronized(this) {
            handle ?: throw IllegalStateException("vault is locked")
        }

    private inline fun <T> read(sql: String, args: Array<Any>? = null, crossinline map: (Cursor) -> T): List<T> =
        try {
            val cursor = db.rawQuery(sql, args?.map { it.toString() }?.toTypedArray())
            try {
                val out = ArrayList<T>(cursor.count)
                while (cursor.moveToNext()) out.add(map(cursor))
                out
            } finally {
                cursor.close()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "read failed: ${t.message}")
            emptyList()
        }

    private inline fun <T> readOne(sql: String, args: Array<Any>? = null, crossinline map: (Cursor) -> T?): T? =
        try {
            val cursor = db.rawQuery(sql, args?.map { it.toString() }?.toTypedArray())
            try {
                if (cursor.moveToFirst()) map(cursor) else null
            } finally {
                cursor.close()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "readOne failed: ${t.message}")
            null
        }

    private inline fun write(what: String, block: (SQLiteDatabase) -> Unit) {
        try {
            block(db)
        } catch (t: Throwable) {
            Log.w(TAG, "$what failed: ${t.message}")
            App.dbError = "$what: ${t.message}"
        }
    }

    private fun histRow(c: Cursor): DueRow = DueRow(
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
        private const val TAG = "dose.vault"

        /** How an answer becomes a permanent record. Both writers of History go through this. */
        private const val HIST_INSERT =
            "INSERT OR REPLACE INTO hist(medId,dueAt,medName,dayKey,kind,state,answeredAt,promptCount,reason)" +
                " VALUES(?,?,?,?,?,?,?,?,?)"
        private const val IDX_HIST_DAY = "CREATE INDEX IF NOT EXISTS ix_hist_day ON hist(dayKey)"
    }
}
