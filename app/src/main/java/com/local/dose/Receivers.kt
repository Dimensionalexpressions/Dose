package com.local.dose

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.Executors

/**
 * Background entry points. None of these classes decides anything; they exist to hold the process
 * open long enough for [Engine] to act, and to make sure that nothing they do can surface as a crash.
 *
 * The rule that shapes this file: a receiver runs on the main thread with a ~10 second budget, and
 * opening an SQLCipher database means deriving a key, which is deliberately slow work. So every
 * receiver here takes `goAsync()`, moves to one shared daemon thread, and calls `finish()` even if
 * its body threw. A receiver that dies is a reminder that never happened, with no error and no log
 * the owner will ever see, which is the worst failure this app can have.
 */

/** One thread for all background work. The app's working set is tens of rows; it never needs more. */
private val io = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "dose-io").apply { isDaemon = true }
}

private fun BroadcastReceiver.runAsync(what: String, block: () -> Unit) {
    val pending = goAsync()
    io.execute {
        try {
            block()
        } catch (t: Throwable) {
            Log.e(TAG, "$what failed", t)
            runCatching { App.engine.failExtern("$what: ${t.message}") }
        } finally {
            pending.finish()
        }
    }
}

private const val TAG = "dose.receivers"

/** The alarm callback. Everything the app does on a schedule arrives through this one method. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Engine.ACTION_ALARM) return
        val kind = AlarmKind.of(intent.getIntExtra(Engine.EX_KIND, 0)) ?: return
        val dayKey = intent.getStringExtra(Engine.EX_DAY) ?: dayKeyOf(System.currentTimeMillis())
        val medId = intent.getLongExtra(Engine.EX_MED, -1L)
        val dueAt = intent.getLongExtra(Engine.EX_DUE, System.currentTimeMillis())
        val tier = intent.getIntExtra(Engine.EX_TIER, 1)
        // Proving the alarm arrived is the single most useful line in this app: everything after it
        // is ordinary code, and everything before it is the system's promise, which is worth checking.
        Log.i(TAG, "alarm arrived: ${kind.name} day=$dayKey tier=$tier med=$medId due=$dueAt")
        runAsync("alarm:${kind.name}") { App.engine.onAlarm(kind, dayKey, medId, dueAt, tier) }
    }
}

/**
 * The buttons on the ask. They work with the app closed and nothing authenticated: the answer lands in
 * active.db and is carried into the permanent history at the next unlock, which is the whole reason the
 * operational database is not bound to the fingerprint.
 *
 * "Not now" is the third one and the odd one out - it is here because a reminder nobody can silence
 * without answering is a reminder that gets answered falsely, at speed, in the dark. It touches no dose
 * and no log line; see `Engine.askLater`.
 */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val dayKey = intent.getStringExtra(Engine.EX_DAY) ?: dayKeyOf(System.currentTimeMillis())
        when (intent.action) {
            Act.TAKEN_ALL -> runAsync("takenAll") { App.engine.answerDay(dayKey, State.TAKEN) }
            Act.SKIP_ALL -> runAsync("skipAll") { App.engine.answerDay(dayKey, State.SKIPPED) }
            Act.NOT_NOW -> runAsync("notNow") { App.engine.askLater(dayKey) }
            else -> Unit
        }
    }
}

/**
 * Re-arm after anything that can invalidate live alarms: boot, the clock moving, the timezone
 * changing, the app being updated. `setAlarmClock` alarms do not survive a reboot, and a phone that
 * came back from a power cut at 04:00 has no idea what it was supposed to remember.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        runAsync("boot:${intent.action}") { App.engine.onBoot() }
    }
}

/**
 * Screen state, from the system. These are manifest receivers rather than registered ones precisely
 * because a manifest receiver still gets USER_PRESENT when the app is not running at all, which is
 * the normal state of this app.
 */
class ScreenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            // A real unlock. The only thing that can start the day's timer.
            Intent.ACTION_USER_PRESENT -> runAsync("userPresent") { App.engine.onUserPresent() }
            // Enough to stop a buzzing notification. Not enough to count as having been awake.
            Intent.ACTION_SCREEN_ON -> runAsync("screenOn") { App.engine.onScreenOn() }
            // Holding the phone and looking at the clock is an interaction, so it resets the idle
            // clock: a 03:00 glance must not become a wake event.
            Intent.ACTION_SCREEN_OFF -> runAsync("screenOff") { App.engine.onScreenOff() }
        }
    }
}
