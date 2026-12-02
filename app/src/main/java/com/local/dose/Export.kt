package com.local.dose

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.time.LocalDate
import java.time.YearMonth

/**
 * Getting the log out, by one of two doors.
 *
 * The person receiving this file is usually a doctor or a pharmacist, and the file is PHI, so both
 * doors are built narrow. This file's first design said one door only - the document picker, so that
 * a file could never end up in a chat app by accident - and that was the right instinct for a build
 * that had no way to ask permission nicely. It is now two deliberate routes, because "send this to my
 * doctor" and "keep a copy on my drive" are different errands and one button cannot be both:
 *
 * - [write] is the document picker ([android.content.Intent.ACTION_CREATE_DOCUMENT]). The person names
 *   the file and picks the folder or provider themselves; the app is handed one URI it may write once.
 *   Nothing leaves the phone, and no other app sees anything.
 * - [share] is the system chooser, for when the file has to reach an email, a messenger or a drive
 *   outside this phone. The file is written into this app's private cache and addressed by a single-use
 *   [FileProvider] URI, so no other app can walk into the folder; the recipient is picked in front of
 *   the person, out loud, by name.
 *
 * The permission list is still empty: no READ/WRITE_EXTERNAL_STORAGE, and still no INTERNET permission,
 * so nothing on this app's own initiative can ever leave the phone. What the chooser route changes is
 * that it puts the file in front of an app that very likely *can* send it on, and the app has no way to
 * watch what happens after that. That is why the send route is a separate button behind a warning in
 * plain words and a fingerprint, and why [purgeShare] deletes the copy this app made.
 *
 * Either way, the filename is the last thing here that could embarrass anybody, so [suggestName] keeps
 * dates in it and never a medication name.
 */
internal object Export {
    private const val TAG = "dose.export"
    private const val MIME = "text/csv"

    /** Name of the private cache subfolder [FileProvider] is allowed to address for sending. */
    private const val SHARE_DIR = "exports"

    /**
     * One row per scheduled dose, in date order. Machine-readable on purpose: ISO day, lowercase
     * state words, so it pivots in a spreadsheet or a notebook without find-and-replace.
     *
     * `due_local` is when the dose was supposed to happen; `taken_local` is when the answer was
     * tapped. Both are local wall clock with no zone suffix - this is one person's own record for
     * their own clinician, not a distributed system.
     */
    fun csv(rows: List<DueRow>): String {
        val sb = StringBuilder()
        sb.append("day,due_local,med,kind,state,taken_local,prompts,reason\n")
        rows.sortedWith(compareBy({ it.dayKey }, { it.dueAt }, { it.medName.lowercase() }))
            .forEach { r ->
                sb.append(csvField(r.dayKey)).append(',')
                sb.append(csvField(fmtClock(r.dueAt))).append(',')
                sb.append(csvField(r.medName)).append(',')
                sb.append(r.kind.name.lowercase()).append(',')
                sb.append(r.state.name.lowercase()).append(',')
                sb.append(csvField(r.answeredAt?.let { fmtClock(it) } ?: "")).append(',')
                sb.append(r.promptCount).append(',')
                // Never the stored marker itself: that carries the old word for it, and this file is
                // the one thing the app writes that other people read.
                sb.append(csvField(
                    if (r.reason == NO_ANSWER_NOTE) NO_ANSWER_TEXT else (r.reason ?: "")))
                sb.append('\n')
            }
        return sb.toString()
    }

    /** Quoting only where it is actually needed: commas, quotes, newlines. */
    private fun csvField(v: String): String = when {
        v.isEmpty() -> ""
        v.any { it == ',' || it == '"' || it == '\n' } -> "\"" + v.replace("\"", "\"\"") + "\""
        else -> v
    }

    /**
     * Writes into the URI the document picker handed back. Null means it worked; anything else is a
     * message for the screen - a failed export is the person's own file operation, so it is told to
     * them, not logged and forgotten.
     */
    fun write(context: Context, uri: Uri, rows: List<DueRow>): String? {
        if (rows.isEmpty()) return "There was nothing in that range to export."
        return try {
            val out = context.contentResolver.openOutputStream(uri, "wtf")
                ?: return "That file could not be opened for writing."
            out.use { it.write(csv(rows).toByteArray()); it.flush() }
            Log.i(TAG, "exported ${rows.size} rows")
            null
        } catch (e: Throwable) {
            Log.e(TAG, "export write failed", e)
            "Could not write that file: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * The only folder of this person's data that another app is ever shown, and the reason
     * [purgeShare] exists.
     *
     * In the private cache rather than in public storage on purpose: nothing else on the phone can walk
     * in and read it, the receiving app is given one file by URI rather than the directory, and the
     * system may clear it by itself at any time. It is still a copy of medical history sitting on the
     * person's own phone, which is why it is emptied before every write and again on every start.
     */
    private fun shareDir(context: Context): File = File(context.cacheDir, SHARE_DIR).apply { mkdirs() }

    /**
     * Deletes any CSV left behind by an earlier send. Called at startup and before each new send.
     *
     * Worth the trouble: whether the app in the chooser actually took the file is unknowable from here,
     * and a copy of somebody's medication history that nobody remembers making is the sort of thing
     * found years later on a phone that was handed on. Two files in the folder would also mean two
     * plausible attachments in the next chooser.
     */
    fun purgeShare(context: Context) {
        val left = runCatching { shareDir(context).listFiles()?.toList() ?: emptyList() }
            .getOrDefault(emptyList())
        left.forEach { f -> runCatching { f.delete() } }
        if (left.isNotEmpty()) Log.i(TAG, "cleared ${left.size} leftover export file(s) from the cache")
    }

    /**
     * Proves that the sending door is wired up, on a file that is nobody's medication data, and hands
     * back one line to log.
     *
     * There is exactly one failure this route carries that cannot be seen from the code: the provider
     * authority in the manifest and the paths in `res/xml/file_paths.xml` have to agree with what
     * [share] asks for, and a mismatch is silent until the moment a person is standing at a Send
     * button. So this writes two invented lines into the send folder, asks for an address for them, and
     * reports whether the provider agreed that the folder exists - then purges the folder with the same
     * call that runs at every start, which proves that half too. Nothing is offered to any app, and no
     * real row is read.
     */
    fun debugCheckSharePath(context: Context): String {
        purgeShare(context)
        val probe = File(shareDir(context), "probe.csv")
        val outcome = try {
            probe.writeText("day,med,kind,state\n1970-01-01,nothing,tablet,taken\n")
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", probe)
            "the provider gave an address for the send folder (${uri.authority})"
        } catch (e: Throwable) {
            Log.e(TAG, "send path probe failed", e)
            "the send path is BROKEN: ${e.javaClass.simpleName}: ${e.message}"
        }
        purgeShare(context)
        return "$outcome, and the purge deleted it again (${!probe.exists()})"
    }

    /**
     * Offers the file to another app - mail, a messenger, a drive - through the system chooser. Null
     * means the offer went out; anything else is a message for the screen.
     *
     * This is where the app's oldest promise is bent, so it is guarded by everything that can be
     * guarded: the person authenticates again at the moment of sending, is warned in plain words before
     * the chooser opens, gets one file whose name contains no medication name, and hands it over with a
     * read grant that expires instead of into a folder every app on the phone can list.
     *
     * The chooser is not a permission check and never pretends to be: whoever taps in it chooses where
     * the file goes next, and the warning says so.
     */
    fun share(context: Context, rows: List<DueRow>, name: String): String? {
        if (rows.isEmpty()) return "There was nothing in that range to export."
        return try {
            purgeShare(context)
            // Dates and hyphens only, whatever the caller was handed: this string becomes a path that
            // another app will be allowed to read.
            val file = File(shareDir(context), name.replace(Regex("[^A-Za-z0-9._-]"), "-"))
            file.writeText(csv(rows))
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = MIME
                putExtra(Intent.EXTRA_STREAM, uri)
                // One file, readable, to whoever is picked: not the folder, not the app, and nothing
                // that outlives the receiving app's process.
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(send, "Send $name").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            Log.i(TAG, "offered ${rows.size} rows to the chooser as $name")
            null
        } catch (e: Throwable) {
            Log.e(TAG, "share failed", e)
            "Could not offer that file to another app: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    /** Suggested filename - month and span only, never a med name. */
    fun suggestName(from: LocalDate, to: LocalDate): String =
        if (from.month == to.month && from.year == to.year)
            "dose-${from.year}-${"%02d".format(from.monthValue)}.csv"
        else "dose-$from-to-$to.csv"

    fun monthOf(month: YearMonth): Pair<String, String> =
        month.atDay(1).toString() to month.atEndOfMonth().toString()
}
