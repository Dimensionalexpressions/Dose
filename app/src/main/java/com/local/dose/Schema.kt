package com.local.dose

import android.util.Log
import net.zetetic.database.sqlcipher.SQLiteDatabase

/**
 * Shared DDL for both databases. Version 1. `PRAGMA user_version` is stamped on create and checked on
 * open, and [ready] is the one place that turns a stamped version into a usable file: create when new,
 * walk [upgradeSteps] when old, stamp when done.
 */
internal object Schema {
    const val VERSION = 1

    /**
     * Statements that take a database from version `n` to version `n + 1`, keyed by the version they
     * start at. Empty today, which is a state the ladder has to handle correctly rather than by accident:
     * an app opening a file it already understands must run nothing and re-stamp nothing.
     *
     * This is where the first new column goes - as `1 to listOf("ALTER TABLE ... ADD COLUMN ...")`. It
     * cannot be left out: [base] is all `CREATE TABLE IF NOT EXISTS`, which does **nothing** to a table
     * that already exists. So an upgrade that adds a column to [base] alone gives every existing install
     * a database without that column, every query naming it then throws, and - since both stores answer
     * empty when a read throws - the person sees an app with no medications in it. The ladder's whole
     * reason for existing is to make that mistake impossible to make quietly: [ready] refuses to step
     * over a missing rung instead of carrying on as if the file were fine.
     *
     * Rules for any rung added here, because these files are encrypted and hold the only copy anyone has:
     *
     *  - **Add, never destroy.** No `DROP`, no `DELETE`, no `RENAME`, no rebuilt table. A migration that
     *    loses someone's history is worse than one that fails outright, and there is no dump to restore
     *    from - only what is on the phone and whatever export they happened to make.
     *  - **One rung per version, no gaps.** [upgradePlan] walks every version between the file's and
     *    [VERSION]; a hole means the file stays where it is and is said out loud.
     *  - **A rung runs exactly once**, so a plain `ALTER TABLE ... ADD COLUMN` is safe - SQLite has no
     *    `IF NOT EXISTS` for columns. [ready] runs a whole plan inside one transaction so a half-applied
     *    rung cannot leave a file stamped at the version it was trying to reach.
     */
    val upgradeSteps: Map<Int, List<String>> = emptyMap()

    /**
     * The statements that bring a file stamped `at` up to [VERSION], in order; empty when it is already
     * current; **null** when there is no honest way to get there.
     *
     * Null is an answer, not a shrug. It is returned for a file stamped with a version this app has
     * never heard of (going backwards is not a migration), and for a version with no rung, where getting
     * to [VERSION] would mean skipping a rung and pretending the file is shaped like one it has not read.
     *
     * `at == 0` is not an old version - it is a file with no stamp at all, which [ready] creates rather
     * than upgrades, so it never asks for a plan for it. It is null here so that a caller that *does* ask
     * gets "no plan" rather than an empty plan, which would mean "you are already up to date".
     */
    fun upgradePlan(at: Int): List<String>? {
        if (at <= 0 || at > VERSION) return null
        val plan = ArrayList<String>()
        var v = at
        while (v < VERSION) {
            val rung = upgradeSteps[v] ?: return null
            plan += rung
            v++
        }
        return plan
    }

    /**
     * Make this store usable: create whatever is missing, run the upgrade its stamp asks for, and leave
     * it stamped at [VERSION]. Called from each store's open, as the last thing before the handle is
     * handed out.
     *
     * `create` is the caller's DDL because the two files are not the same file: only vault.db holds the
     * permanent `hist` record, only active.db holds the pill photographs, and each keeps its own index.
     * Those statements run on *every* open, as they always have - they are all `IF NOT EXISTS`, so on a
     * healthy file they cost a few microseconds and they heal a table or index that went missing.
     *
     * Anything this cannot do is thrown, not swallowed: an open that half-succeeded is how an unreadable
     * log becomes an empty app, which is the failure this whole file exists to prevent.
     */
    fun ready(target: SQLiteDatabase, create: List<String>) {
        create.forEach { target.execSQL(it) }
        val at = EncDb.queryInt(target, "PRAGMA user_version")
        if (at == VERSION) return
        if (at == 0) {
            // A file with nothing stamped on it is a new one: the create statements above just made it.
            EncDb.pragma(target, "PRAGMA user_version=$VERSION")
            return
        }
        if (at > VERSION) {
            // A newer Dose wrote this. It is not ours to fix, and reading it is nearly always safe - the
            // extra columns are simply not named by this version's queries. Saying so is the point: this
            // is the one case where "the app looks empty" would be true of the app and not of the file.
            Log.w(TAG, "this file was written by a newer Dose (schema $at, this app knows $VERSION): " +
                "reading it without changing it. Reinstall the newer Dose to be sure of it.")
            return
        }
        val plan = upgradePlan(at)
            ?: throw IllegalStateException("no upgrade path from schema $at to $VERSION")
        if (plan.isNotEmpty()) {
            target.beginTransaction()
            try {
                plan.forEach { target.execSQL(it) }
                target.setTransactionSuccessful()
            } finally {
                target.endTransaction()
            }
            Log.i(TAG, "schema walked $at -> $VERSION in ${plan.size} statements")
        }
        EncDb.pragma(target, "PRAGMA user_version=$VERSION")
    }

    private fun sql(text: String): String = text.trim()

    const val MEDS = """
        CREATE TABLE IF NOT EXISTS meds(
          id INTEGER PRIMARY KEY,
          name TEXT NOT NULL DEFAULT '',
          note TEXT NOT NULL DEFAULT '',
          archived INTEGER NOT NULL DEFAULT 0
        )"""

    const val SCHED = """
        CREATE TABLE IF NOT EXISTS sched(
          id INTEGER PRIMARY KEY,
          medId INTEGER NOT NULL,
          kind INTEGER NOT NULL DEFAULT 0,
          hh INTEGER NOT NULL DEFAULT 8,
          mm INTEGER NOT NULL DEFAULT 0,
          weekdays INTEGER NOT NULL DEFAULT 127,
          everyDays INTEGER NOT NULL DEFAULT 1,
          anchorDay INTEGER NOT NULL DEFAULT 0,
          enabled INTEGER NOT NULL DEFAULT 1
        )"""

    const val DOSE = """
        CREATE TABLE IF NOT EXISTS dose(
          medId INTEGER NOT NULL,
          dueAt INTEGER NOT NULL,
          dayKey TEXT NOT NULL,
          kind INTEGER NOT NULL DEFAULT 0,
          state INTEGER NOT NULL DEFAULT 0,
          answeredAt INTEGER,
          promptCount INTEGER NOT NULL DEFAULT 0,
          reason TEXT,
          flushed INTEGER NOT NULL DEFAULT 0,
          PRIMARY KEY(medId, dueAt)
        )"""

    /** Same shape as dose minus the flush flag: this is the permanent record the calendar reads. */
    const val HIST = """
        CREATE TABLE IF NOT EXISTS hist(
          medId INTEGER NOT NULL,
          dueAt INTEGER NOT NULL,
          medName TEXT NOT NULL DEFAULT '',
          dayKey TEXT NOT NULL,
          kind INTEGER NOT NULL DEFAULT 0,
          state INTEGER NOT NULL DEFAULT 0,
          answeredAt INTEGER,
          promptCount INTEGER NOT NULL DEFAULT 0,
          reason TEXT,
          PRIMARY KEY(medId, dueAt)
        )"""

    const val KV = "CREATE TABLE IF NOT EXISTS kv(k TEXT PRIMARY KEY, v TEXT)"

    /**
     * A photograph of the pills, so a reminder can show the thing it is asking about. In active.db
     * and nowhere else - see [Active]'s note on photos for why, and what that choice buys.
     *
     * `slot` is the minute of the day the reminder sits at, plus one; **0 means the medication's own
     * photo**, the one used for any time that has none of its own. A minute of day rather than a
     * schedule id, deliberately: editing a medication deletes its schedule rows and writes new ones,
     * so a photo hung on a schedule id would be destroyed by an unrelated edit - and could reappear
     * under a different medication whose pills it would then mislabel. The time is what a person is
     * thinking of when they take the picture ("these are the ones at eight in the morning"), and the
     * time is what a dose row can still name years later, after the schedule that made it is gone.
     *
     * `bytes` is a JPEG this app wrote itself, never the camera's original: no more than 1024 pixels
     * on the long edge, so one photo is tens of kilobytes rather than the several megabytes a phone
     * camera produces, and the rotation the camera only *noted* in metadata is baked into the pixels.
     */
    const val PHOTO = """
        CREATE TABLE IF NOT EXISTS photos(
          medId INTEGER NOT NULL,
          slot INTEGER NOT NULL DEFAULT 0,
          bytes BLOB NOT NULL,
          addedAt INTEGER NOT NULL DEFAULT 0,
          PRIMARY KEY(medId, slot)
        )"""

    val base = listOf(sql(MEDS), sql(SCHED), sql(DOSE), sql(KV))

    /** Only vault.db gets the permanent record; active.db keeps today's slots in `dose` alone. */
    val hist = listOf(sql(HIST))

    /** Only active.db gets the photos: the vault is shut while a reminder is being shown. */
    val pictures = listOf(sql(PHOTO))

    private const val TAG = "dose.schema"
}
