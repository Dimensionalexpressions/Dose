package com.local.dose

import android.util.Log
import net.zetetic.database.sqlcipher.SQLiteDatabase

/**
 * SQLCipher, opened by hand instead of through Room.
 *
 * Deliberate: no annotation processor, no generated code, no codegen/KSP version matrix to chase,
 * and the entire data access layer is readable in two files - which for a database holding someone's
 * medication history is worth more than the convenience of @Query. Room would add ~1.5 MB and a build
 * plugin that has to agree with the Kotlin version on every upgrade.
 */
object EncDb {
    private const val TAG = "dose.db"
    private var nativeLoaded = false

    @Synchronized
    private fun loadNative() {
        if (nativeLoaded) return
        // SQLCipher's Java layer is only half the library; the native lib has to be resident
        // before the first statement. Idempotent, so callers need not care who got there first.
        System.loadLibrary("sqlcipher")
        nativeLoaded = true
    }

    /**
     * @param key raw 32 bytes from [Keys]. SQLCipher derives its own cipher key from this; the
     *            database header, every page, and the filenames themselves (in vault.db's case)
     *            carry no readable content.
     */
    fun open(path: String, key: ByteArray, ddl: (SQLiteDatabase) -> Unit): SQLiteDatabase {
        loadNative()
        // WAL is requested as a flag rather than `PRAGMA journal_mode=WAL`: that statement returns a
        // row, and execSQL is for statements that do not. The alarm receiver and the UI can touch
        // these files in the same second, and without WAL the second writer gets SQLITE_BUSY.
        val flags = SQLiteDatabase.CREATE_IF_NECESSARY or
            SQLiteDatabase.OPEN_READWRITE or
            SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING
        val db = SQLiteDatabase.openDatabase(path, key, null, flags, null)
        try {
            // Overwrite pages on delete instead of leaving them marked free. The point is that a
            // deleted dose record or a deleted medication's name should not be recoverable from the
            // raw file later.
            pragma(db, "PRAGMA secure_delete=ON")
            pragma(db, "PRAGMA foreign_keys=ON")
            ddl(db)
        } catch (t: Throwable) {
            EncDb.closeQuietly(db)
            throw t
        }
        return db
    }

    /**
     * Run a PRAGMA. This is not paranoia: an assignment pragma answers with a row (the value that
     * resulted), and `execSQL` refuses anything that returns a result set - the exact failure seen
     * on the first run on a real phone was
     * `unknown error (code 0): Queries can be performed using SQLiteDatabase query or rawQuery
     * methods only`, which closed the vault before the schema could be created. rawQuery is correct
     * in both directions: a pragma that answers gets its row read and discarded, a silent one just
     * yields an empty cursor.
     */
    fun pragma(db: SQLiteDatabase, sql: String) {
        db.rawQuery(sql, null).use { it.moveToFirst() }
    }

    fun queryInt(db: SQLiteDatabase, sql: String): Int =
        queryOne(db, sql) { c -> c.getInt(0) } ?: 0

    /**
     * Run one query and read one row. The cursor is SQLCipher's own - it implements
     * [android.database.Cursor], which is what `rawQuery` is declared to return, so that is the type
     * every reader in this codebase is written against.
     */
    inline fun <T> queryOne(
        db: SQLiteDatabase,
        sql: String,
        read: (android.database.Cursor) -> T?,
    ): T? {
        val c = db.rawQuery(sql, null)
        try {
            return if (c.moveToFirst()) read(c) else null
        } finally {
            c.close()
        }
    }

    fun closeQuietly(db: SQLiteDatabase?) {
        runCatching { db?.close() }.onFailure { Log.w(TAG, "close: ${it.message}") }
    }
}
