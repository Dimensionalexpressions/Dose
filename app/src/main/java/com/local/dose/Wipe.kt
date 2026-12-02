package com.local.dose

import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import java.io.File

/**
 * The one destructive operation in the app, and the reason this file exists at all.
 *
 * Everything this app knows is in two encrypted files on this phone. Nothing is sent anywhere, so a
 * person who wants out - selling the phone, handing it to somebody else, or simply starting their
 * record on the day they stop testing and begin using it for real - has one route: this one. Android's
 * own "Clear storage" also works, but it is buried in system settings, and an app that holds medical
 * history and offers no way to destroy it is worse than an app that offers a way and makes it hard.
 *
 * The design goal is **proof of authorisation**, not convenience. Three things have to be true before a
 * byte is deleted, in this order:
 *
 * 1. the person has typed the phrase [PHRASE], so the deletion cannot have been a mis-tap or a pocket;
 * 2. the person has passed the fingerprint or PIN prompt, so the typed words are tied to somebody the
 *    phone recognises rather than to whoever was holding it;
 * 3. nothing is deleted while a database handle is still open, because an open handle writes back.
 *
 * [erase] then ends the process on the calling side: [com.local.dose.MainActivity] shows a "everything
 * is gone" card whose only button exits the app. There is deliberately no gentler option - no "clear
 * the log but keep my medications" - because two half-deletions of an encrypted store are a support
 * nightmare and a data-integrity hazard, and the person who wants one can export first.
 */
internal object Wipe {

    /**
     * Log line goes to the engine's tag, not a new one: the three tags anyone debugging this app
     * knows how to dump are the ones the reminder path already writes to.
     */
    private const val TAG = "dose.engine"

    /**
     * What has to be typed. Long enough that it cannot happen by accident, ordinary enough that it
     * does not need to be looked up, and it says what will happen rather than feeling like a password.
     */
    const val PHRASE = "delete everything"

    /** Compared trimmed and case-insensitively: shift is sticky, and a stray space is not a new word. */
    fun accepted(typed: String): Boolean = typed.trim().equals(PHRASE, ignoreCase = true)

    /**
     * What is about to die, in numbers, for the confirmation dialog. Read from the vault, so it has to
     * be called while the log is open - which it is, since the only way to this screen is through the
     * gate. Anything goes wrong reading it, the sentence degrades to something still true.
     */
    fun describe(context: Context): String {
        val parts = runCatching {
            val meds = App.vault.meds(includeArchived = true)
            val shots = meds.sumOf { App.active.photoSlots(it.id).size }
            val logged = App.vault.historyCount()
            val out = mutableListOf(
                counted(meds.size, "medication", "medications"),
                counted(App.vault.schedules().size, "schedule", "schedules"),
                counted(logged, "dose logged", "doses logged"),
            )
            if (shots > 0) out += "$shots ${countedWord(shots, "photograph", "photographs")} of a pill"
            out
        }.getOrNull() ?: return "Every record and every setting in this app"
        val list = if (parts.size == 1) parts[0]
        else parts.dropLast(1).joinToString(", ") + " and " + parts.last()
        return list.replaceFirstChar { it.uppercase() }
    }

    private fun counted(n: Int, one: String, many: String) = "$n ${countedWord(n, one, many)}"

    private fun countedWord(n: Int, one: String, many: String) = if (n == 1) one else many

    /**
     * Destroys the medication log, the medications and their schedules, the photographs, every setting,
     * and the keys that made any of it readable.
     *
     * Returns the parts that did **not** go away. Anything left in that list is a thing this app
     * promised was gone and cannot promise about, so the caller has to say so out loud rather than
     * show a cheerful empty app on top of a file it failed to delete.
     *
     * The order is the whole point of the function; do not reorder it:
     *
     * 1. alarms first, because clearing them is the only step that still needs to *read* the store it
     *    is about to lose, and because an alarm that outlives its medication wakes the phone at 07:00
     *    for a dose of nothing;
     * 2. any sound still playing and anything still in the shade, so the phone stops asking a question
     *    the app is about to forget it asked;
     * 3. both databases closed, which is what makes SQLCipher checkpoint its write-ahead log into the
     *    main file - a `-wal` left behind next to a deleted database is litter at best;
     * 4. [ActiveStore.sealAfterWipe] before the file goes, because that store reopens its path on
     *    demand and the key it would reopen it with is the old one, still in this process's memory;
     * 5. the files, and only then the keystore entries. Deleting a key before its database would leave
     *    an unreadable database behind; deleting the database first leaves an entry with no name to
     *    answer to, which [Keys.forget] then removes.
     */
    fun erase(context: Context): List<String> {
        val failed = ArrayList<String>()
        Log.i(TAG, "Start over: authorised. Destroying every record this app holds.")

        App.engine.disarmAll()
        Notifier.stopSounding(context)
        Notifier.cancelAll(context)

        runCatching { App.vault.lock() }
            .onFailure { Log.w(TAG, "vault would not close cleanly: ${it.message}") }
        App.active.sealAfterWipe()

        val dir = context.noBackupFilesDir
        val before = dir.listFiles()?.mapNotNull { it.name } ?: emptyList()
        val gone = runCatching { dir.deleteRecursively() && !dir.exists() }.getOrDefault(false)
        if (gone) {
            dir.mkdirs()
        } else {
            failed += "the encrypted data files"
            Log.e(TAG, "Start over: some files in ${dir.absolutePath} survived: ${before.joinToString()}")
        }

        runCatching { Keys.forget() }.onFailure {
            failed += "the encryption keys"
            Log.e(TAG, "Start over: keystore entries survived", it)
        }

        // Any copy this app made of its own data for another app to pick up. [Export.purgeShare] is
        // best effort by design; if a file is somehow wedged, the process exit below is the next chance.
        runCatching { Export.purgeShare(context) }
        runCatching { File(context.cacheDir, "shots").deleteRecursively() }

        App.dbError = null
        Log.i(TAG, "Start over: finished. ${before.size} files were present, " +
            "${failed.size} part(s) did not go away.")
        return failed
    }
}

/**
 * The bottom section of the Settings screen: one button, and the three gates in front of it.
 *
 * It sits at the very end, after the section that explains the two databases, so the last thing on a
 * screen full of settings is the one that cannot be undone - and so that it is far away from the
 * controls somebody reaches for every day.
 */
@Composable
internal fun StartOverSection(onWiped: (List<String>) -> Unit) {
    val context = LocalContext.current
    var asking by rememberSaveable { mutableStateOf(false) }
    // Deliberately not saved: a typed confirmation phrase should not survive being rotated the phone,
    // and there is no reason for the half-typed words to be written into a saved-instance bundle.
    var typed by remember { mutableStateOf("") }
    var refused by remember { mutableStateOf("") }

    /**
     * The last gate: fingerprint or PIN, and only then the deletion.
     *
     * Everything in the callback is on the short side on purpose - the person has just proved who they
     * are and is standing there waiting, so nothing is handed to a background thread. [Wipe.erase] is a
     * handful of file deletions; the phone is not going to freeze on it.
     *
     * A refused or unavailable prompt puts the dialog back with the typed words still in it: refusing
     * the fingerprint is not the same as cancelling the delete, and making somebody type the sentence
     * out again is its own kind of rudeness.
     */
    val proceed = {
        if (Wipe.accepted(typed)) {
            val host = context.doseActivity()
            if (host == null) {
                // No activity to raise the system prompt with means this is not running where it
                // expects to. Say so instead of deleting anything on the strength of a gesture nobody
                // was able to check.
                refused = "The fingerprint prompt could not be reached, so nothing was deleted."
            } else {
                asking = false
                host.reauthorize(
                    why = "Confirm that you are deleting your medication log",
                    unavailable = { refused = it; asking = true },
                    refused = { refused = checkNotFinished("deleted", it); asking = true },
                ) { onWiped(Wipe.erase(context)) }
            }
        }
    }

    HorizontalDivider()
    Text("Start over", style = MaterialTheme.typography.titleSmall)
    Text(
        "This destroys everything this app knows: the medications and their schedules, every dose " +
            "you have answered, the photographs, the sound you chose, and the settings on this screen. " +
            "It leaves the app exactly as it was the day you installed it, terms included.\n\n" +
            "There is no backup anywhere to restore from, so anything you might want later has to be " +
            "exported or sent before you do it. Files you already saved or sent are yours to keep or " +
            "delete - this app cannot reach them once they are gone.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    )
    Button(
        onClick = { typed = ""; refused = ""; asking = true },
        modifier = Modifier.fillMaxWidth(),
    ) { Text("Start over") }

    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Are you sure?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "You are about to delete ${Wipe.describe(context)} from this phone.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "It cannot be undone afterwards.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        "Type ${Wipe.PHRASE} and press enter on the keyboard.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = typed,
                        onValueChange = { typed = it },
                        singleLine = true,
                        label = { Text(Wipe.PHRASE) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { proceed() })
                    )
                    if (refused.isNotBlank()) Text(
                        refused,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    // The button is enabled only once the words are there, so the enter key and the
                    // button are the same gesture rather than two ways to be surprised.
                    enabled = Wipe.accepted(typed),
                    onClick = proceed,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("Delete everything") }
            },
            dismissButton = {
                TextButton(onClick = { asking = false }) { Text("Keep everything") }
            },
        )
    }
}

/**
 * What the app looks like after a Start over, and the only thing on screen until the person leaves.
 *
 * Every other screen is drawn from stores that have been sealed, so none of them can be trusted to
 * show anything meaningful - and Today, which opens itself off the sealed store so reminders work,
 * would be the first thing to try to write to it. This card is not a nicety. It is what stops the app
 * from carrying on in a half-state.
 */
@Composable
internal fun ClearedCard(failures: List<String>, onStartAgain: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Everything is gone.", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(10.dp))
        Text(
            "Your medication log, the medications and their schedules, the photographs and every " +
                "setting are deleted, along with the keys that made them readable. Nothing of yours " +
                "is left on this phone, and there is no backup here to restore from.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (failures.isNotEmpty()) {
            Spacer(Modifier.height(18.dp))
            Text(
                "Part of it did not go away:",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            failures.forEach {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "If that list is not empty, remove this app from the phone and check in system " +
                    "settings that Dose shows 0 bytes before you trust it.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.height(26.dp))
        Button(onClick = onStartAgain, modifier = Modifier.fillMaxWidth()) { Text("Start again") }
        Spacer(Modifier.height(6.dp))
        Text(
            "This closes the app. It is the only way to be sure that nothing still held in memory " +
                "can write anything back down.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
