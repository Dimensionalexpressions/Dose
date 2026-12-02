package com.local.dose

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.util.Log
import android.app.PendingIntent
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.edit
import androidx.core.net.toUri
import java.io.File

/** Notification button actions, handled by [ActionReceiver]. */
object Act {
    const val TAKEN_ALL = "com.local.dose.action.TAKEN_ALL"
    const val SKIP_ALL = "com.local.dose.action.SKIP_ALL"

    /**
     * Make the reminder stop without answering it. The only button on the ask that writes nothing: see
     * `Engine.askLater`, which is where its meaning lives.
     */
    const val NOT_NOW = "com.local.dose.action.NOT_NOW"
    const val OPEN = "com.local.dose.action.OPEN"
}

/**
 * The one notification the app owns.
 *
 * Deliberately a single id for the whole day rather than one per med or one per reminder: retries
 * re-post the same notification, so the shade shows one reminder that got louder, not six copies of
 * the same sentence. It also makes "stop bothering me, I answered" a single call that cannot leave a
 * stale notification behind.
 *
 * Discreet by default: a locked phone shows the fact that there is a reminder, never which
 * medication. The wording is in the body, which is hidden until the owner unlocks.
 */
object Notifier {

    /**
     * Log tag, deliberately separate from the channel ids below. The tag has to stay stable so a
     * `logcat -s dose.reminder` from an earlier day still means the same thing.
     */
    private const val TAG = "dose.reminder"

    /**
     * The first ask and its early retries: the app's own knock. [ASK_CHANNEL_IDS] holds one id per
     * loudness level, and the level chosen in Settings decides which of them is used.
     *
     * It is a knock rather than the owner's chosen tone because the person answering this does so with
     * one thumb, half asleep, in a bed with somebody else in it. A whole tune of an alarm, replayed on
     * every retry, is not a reminder so much as an accusation - and it taught its own owner to answer
     * whatever was fastest just to make it stop.
     *
     * One id per level rather than one channel whose sound gets swapped, and that is forced, not tidy.
     * A channel's sound and audio attributes are frozen once the id exists: `createNotificationChannel`
     * on an id that is already there updates the name and nothing else, without complaint - which is what
     * ringer=vibrate kept winning with, on every phone, for builds that asked politely for the alarm
     * stream. The obvious answer was to delete the channel and re-create it under the same id. That does
     * not work either, and `dumpsys notification` on a real phone is what proved it: deleting a channel
     * that makes a noise is *deferred* - it survives, flagged `mDeleted=true`, so the owner can undo it -
     * and creating the id again resurrects that remembered channel with its remembered sound. The log
     * said "knock channel: sound=content://settings/system/" "alarm_alert", which is the sound this
     * channel was never asked to play. So the only thing that can change what a reminder sounds like is
     * an id nobody has ever used - which is why offering three levels means three ids, used once each.
     * The pleasant accident of that: changing the knock never clears the shade, because nothing is
     * rebuilt. It just asks on a different door.
     */
    private val ASK_CHANNEL_IDS = mapOf(
        Engine.KNOCK_SOFT to "dose.reminder.knock.soft",
        Engine.KNOCK_FIRM to "dose.reminder.knock.firm",
        Engine.KNOCK_INSISTENT to "dose.reminder.knock.insistent",
    )

    /**
     * The ids the knock has worn and outgrown. [CHANNEL_ASK_1] held a knock whose energy sat entirely
     * below 400 Hz, which is the part a phone loudspeaker declines to reproduce: it was measured on the
     * file, felt as a buzz, and heard as nothing at all. Its id cannot be given a new sound, so the sound
     * moved to the ids above and this one goes away, along with the channel that played the owner's tone
     * on the ask. Leaving either behind would mean Settings offering "Med reminders" more than once, with
     * one of them a lie - and a reminder nobody can hear is worse than that.
     */
    private const val CHANNEL_ASK_1 = "dose.reminder.knock"

    /**
     * The id the knock wanted and could not have (see [ASK_CHANNEL_IDS]). It played the owner's tone on
     * the alarm stream for exactly one release, and now has to go so that Settings does not offer two
     * channels both called "Med reminders", one of which is a lie.
     */
    private const val CHANNEL_PREKNOCK = "dose.reminder.alarm"

    /**
     * The top rungs of the ladder, and the only place the tone chosen in Setup is heard. Escalating to
     * the owner's own alarm sound is the point of a ladder: the app's knock is polite, and politeness is
     * allowed to run out, but only after the polite one has been ignored [LOUD_FROM_TIER] times.
     */
    private const val CHANNEL_LOUD = "dose.reminder.alarm.loud"

    /** From this ask onwards, the reminder stops knocking and uses the owner's alarm tone. */
    private const val LOUD_FROM_TIER = 4

    /** The notification-stream channel that older builds created and that now has to go away. */
    private const val CHANNEL_LEGACY = "dose.reminder"

    /**
     * Every channel this build does not post on, deleted on sight: Settings must not offer a "Med
     * reminders" that does nothing, one that plays a sound nobody chose, or one that plays a knock nobody
     * can hear. Android defers such a deletion so the owner can undo it, and a channel already deleted is
     * simply not returned to the app, so this costs nothing after the first pass.
     */
    private val RETIRED_CHANNELS = listOf(CHANNEL_ASK_1, CHANNEL_PREKNOCK, CHANNEL_LEGACY)

    private const val CHANNEL_QUIET = "dose.summary"

    /**
     * Bump this whenever something about the loud channel that Android refuses to change in place is
     * changed - sound, badge, importance, vibration pattern. The channel is then deleted and rebuilt once,
     * instead of the new setting being quietly ignored on every phone that already has the old one. It is
     * only ever *this* channel's counter: rebuilding clears what is in the shade, and there is no reason
     * the loud ask should lose its place there because something else changed its tune. The knock has no
     * counter any more because it never rebuilds - each level has an id of its own, once and for all
     * (see [ASK_CHANNEL_IDS]).
     *
     * 1 = first build, 2 = it badges, 3 = it inherited the ask's old id when the owner's tone moved out of
     * the first channel.
     */
    private const val LOUD_CHANNEL_SCHEMA = 3
    private const val ID_PROMPT = 1001
    private const val ID_QUIET = 1002

    /**
     * The silent note a silenced ask turns into. It has its own id rather than sharing [ID_QUIET] with
     * the end-of-day notes because it has to go away on its own schedule: the next real ask clears it,
     * while the day's close-out note is the last thing posted and must survive.
     */
    private const val ID_REST = 1003
    private const val SIX_HOURS = 6L * 3600_000L

    /** ~5 seconds of vibration, then it stops by itself: a buzz, not a jackhammer. */
    private val BUZZ = longArrayOf(0, 700, 300, 700, 300, 700, 300, 700, 300, 700)

    /**
     * The vibration twin of the knock: raps on the back of the phone, in the same shape as the sound - a
     * couple of quick ones and then, after a small gap, a heavier one. Then it is over; five seconds of
     * buzzing belongs to the loud ask, not to this.
     */
    private fun knockBuzz(level: Int): LongArray = when (level) {
        Engine.KNOCK_SOFT -> longArrayOf(0, 130, 130, 130)
        Engine.KNOCK_INSISTENT -> longArrayOf(0, 110, 80, 110, 80, 110, 80, 110, 150, 200)
        else -> longArrayOf(0, 130, 95, 130, 95, 130, 160, 190)
    }

    private lateinit var manager: NotificationManager
    private lateinit var appContext: Context

    /** What this process last posted, so screen-on can silence it without opening any database. */
    private var lastCopy: Copy? = null

    /**
     * That same copy, written down next to the notification, because [lastCopy] only survives inside the
     * process that posted it - and the process that posts an alarm is not the process that ends its noise.
     *
     * An alarm fires through a broadcast, and Android is free to run that broadcast in a process which
     * dies as soon as [notify] returns. The person then picks the phone up, which is the moment the noise
     * is supposed to end, and this object is fresh and holding nothing: nothing is silenced, and the tone
     * keeps screaming at them until they answer something. That is the complaint this answers - "an alarm
     * woke me and I could not turn it off" - and no amount of reading the source could have found it,
     * because in the debug rig the posting process and the silencing process are the same process.
     *
     * What gets written is the wording the card already shows over the lock screen, so the rule that
     * medication names never appear while the phone is locked is not offended: the names are kept in a
     * private prefs file the lock screen never reads, and the pill photograph in a cache file. Losing
     * either costs a picture or a name in a repost, never a reminder.
     */
    private const val PROMPT_COPY_PREFS = "dose_prompt_copy"
    private const val PHOTO_CACHE_FILE = "dose_prompt_photo.bin"

    /** One separator that cannot appear in a medication name typed on a keyboard. */
    private const val NAME_JOIN = "\u0001"

    private fun storeCopy(context: Context, copy: Copy) = runCatching {
        context.getSharedPreferences(PROMPT_COPY_PREFS, Context.MODE_PRIVATE).edit {
            putString("title", copy.title)
            putString("body", copy.body)
            putString("names", copy.names.joinToString(NAME_JOIN))
            putInt("tier", copy.tier)
            putBoolean("discreet", copy.discreet)
            putString("dayKey", copy.dayKey)
        }
        val file = File(context.cacheDir, PHOTO_CACHE_FILE)
        val photo = copy.photo
        if (photo == null) file.delete() else runCatching { file.writeBytes(photo) }
    }.onFailure { Log.w(TAG, "the posted ask could not be written down: ${it.message}") }

    /** The copy some process posted and wrote down, or null when nothing is standing in the shade. */
    private fun storedCopy(context: Context): Copy? = runCatching {
        val prefs = context.getSharedPreferences(PROMPT_COPY_PREFS, Context.MODE_PRIVATE)
        val title = prefs.getString("title", "").orEmpty()
        if (title.isEmpty()) return@runCatching null
        Copy(
            title = title,
            body = prefs.getString("body", "").orEmpty(),
            names = prefs.getString("names", "").orEmpty().split(NAME_JOIN).filter { it.isNotEmpty() },
            tier = prefs.getInt("tier", 1),
            discreet = prefs.getBoolean("discreet", true),
            dayKey = prefs.getString("dayKey", "").orEmpty(),
            photo = runCatching {
                File(context.cacheDir, PHOTO_CACHE_FILE).takeIf { it.exists() }?.readBytes()
            }.getOrNull(),
        )
    }.getOrNull()

    /** The written-down copy goes away with the notification it describes. */
    private fun clearStoredCopy(context: Context) = runCatching {
        context.getSharedPreferences(PROMPT_COPY_PREFS, Context.MODE_PRIVATE).edit { clear() }
        File(context.cacheDir, PHOTO_CACHE_FILE).delete()
        lastCopy = null
    }

    /**
     * Until when the ask that is up there is still making a noise, and how loud that ask was. Both 0 when
     * nothing is sounding.
     *
     * Android gives the whole phone one notification player: posting a notification that makes a sound
     * stops whatever was already playing, whichever app it belonged to. Inside this app that is invisible
     * in the code and unmistakable in a bedroom - an ask at a lower rung, posted a second later, cuts a
     * loud ask off a second into its alarm tone and walks away having left a card behind. Measured on the
     * test phone, where the loud ask's `piid` was paused and released by the knock's own player start.
     * The rung that was screaming had done its job for one second out of ten, and the rung below it is
     * the one thing that cannot wake anybody.
     *
     * So a post that would do this goes up with its own alert switched off: the words change, the dose
     * that just became due joins the card, and the ask that was already shouting finishes the noise it
     * started. Nothing is lost by waiting half a second for a knock - the card and its buttons are there
     * either way, and the ladder goes on making it louder from the rung it had reached.
     */
    private var soundingUntil = 0L
    private var soundingTier = 0

    // The numbers for how long a sound is busy used to be kept here, one per caller, and disagreed with
    // each other on a real phone. They are in [AskSound] now, with the measurements that say why.

    /** The length of the owner's tone, remembered against the tone it belongs to. See [loudAskMs]. */
    private var toneLengthUri: String? = null
    private var toneLengthMs = 0L

    /**
     * Where the alarm volume stood before an ask turned it up, kept in a prefs file of its own - NOT in
     * [PROMPT_COPY_PREFS], because that one is wiped every time the shade is cleared ([cancelAll] calls
     * `clearStoredCopy`) and an owed volume that is wiped is a volume that never goes back.
     */
    private const val VOLUME_PREFS = "dose_audio"
    private const val KEY_ALARM_VOLUME_OWED = "alarmVolumeOwed"

    /**
     * The phone's interruption state as it stood before an ask borrowed it, kept under its own key in
     * the same file and for the same reason as the owed volume two lines above: this one is wiped by
     * nothing, and an owed silence that is wiped is a silence that never goes back. See
     * [liftDndForAsk] and [restoreDnd].
     */
    private const val KEY_DND_FILTER_OWED = "interruptionFilterOwed"

    /** One restore at a time, on the main looper. See [scheduleVolumeRestore]. */
    private val volumeRestorer = Handler(Looper.getMainLooper())

    /**
     * When [volumeRestorer] is due to put the borrowed volume and borrowed silence back, on the
     * `elapsedRealtime` clock, or 0 when nothing is standing. Kept because a `Handler` will not tell you
     * what it is already holding: without it, the second ask of an overlapping pair replaced the first
     * one's restore instead of extending it, and that is bug three. See [AskSound.restoreDueMs].
     */
    private var restoreDueAtMs = 0L

    private fun volumePrefs(context: Context) =
        context.getSharedPreferences(VOLUME_PREFS, Context.MODE_PRIVATE)

    /**
     * Turn the alarm volume up to the top of the alarm stream for as long as one ask is making a noise.
     *
     * The reason this exists is a measurement, not a theory. On the owner's handset on 2026-11-28 at
     * 14:50:00, the phone's own audio service recorded the ask leaving as `usage=USAGE_ALARM` - correct -
     * played by SystemUI as one file of 0.92 seconds, at an alarm volume of 4 out of 7 on the built-in
     * speaker. What he heard through a closed door was, in his words, "the short chime it did"; what he
     * asked for was "the app must ensure it ignores that setting or raises it temporarily to be heard for
     * its alarms". Raising it is what this does.
     *
     * Three things it is deliberately not:
     *  - it moves the *alarm* slider and nothing else, so a dose can be heard with the ring switch off
     *    while a film nobody paused, a phone ringing, and the navigation app all stay exactly as loud as
     *    their owner left them;
     *  - it is temporary and reversible ([restoreAlarmVolume]), because an ask answered at 07:02 must not
     *    leave the owner's own 06:30 alarm louder than the notch they chose for it;
     *  - it is not the Do-Not-Disturb answer, and still does not need that grant to do its job. Android
     *    refuses a volume change that would itself tip the phone into or out of an interruption state
     *    unless the caller holds Do-Not-Disturb access; turning up a stream that is already audible is
     *    not that case, and this function stays exactly what it always was: one slider, moved for
     *    seconds, put back. Reaching an ask through a phone that has silenced itself is a separate
     *    mechanism behind a separate setting the owner turns on for itself - see [liftDndForAsk] - and
     *    no ask waits on it.
     *
     * 2026-11-30: this phone does refuse it, and not in a way the code could see. Android let
     *  `setStreamVolume` return successfully while logging the refusal in its own name -
     *  `W/AS.HardeningEnforcer: AudioHardening volume control ... ignored for com.local.dose ... level:
     *  partial usage: 0 exemption: 4`, twice, at 11:00:01 and again seven seconds later. The old wording
     *  promised the refusal would be logged in full; it could not be, because a refusal that throws
     *  nothing looks exactly like a change. What this does now is read the number back and believe only
     *  that (see [alarmVolumeMove]): if it did not move, the ask says so itself and goes out at the
     *  phone's own level - quieter than it should be, as it always was, but never later, never lost, and
     *  no longer described as something the app managed to do.
     *
     *  That instance was read off the live `logcat` ring buffer and was never captured to a file, so the
     *  only *captured* instance of this warning in the records is the emulator's of 2026-11-28, where the
     *  volume moved anyway. The two together are why the read-back - not the warning, not the return value -
     *  is the only thing here worth believing.
     */
    private fun raiseAlarmVolume(context: Context) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val max = runCatching { audio.getStreamMaxVolume(AudioManager.STREAM_ALARM) }.getOrDefault(0)
        if (max <= 0) return
        val was = runCatching { audio.getStreamVolume(AudioManager.STREAM_ALARM) }.getOrDefault(max)
        if (was >= max) {
            Log.i(TAG, alarmVolumeMove(was = was, max = max, after = was).line)
            return
        }
        var refusedBy: Throwable? = null
        runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, max, 0) }.onFailure { refusedBy = it }
        val refused = refusedBy
        if (refused != null) {
            Log.w(TAG, "alarm volume stayed where the phone left it ($was of $max): " +
                "${refused.javaClass.simpleName} ${refused.message} - this ask plays at that level")
            return
        }
        // The phone is believed only after it has been read back, because on 2026-11-30 it refused this
        // call without saying so to the caller: Android logged the refusal itself
        // (W/AS.HardeningEnforcer ... ignored for com.local.dose) while the call returned as if it had
        // worked, and the app reported a raise that had not happened and promised to undo it.
        val after = runCatching { audio.getStreamVolume(AudioManager.STREAM_ALARM) }.getOrDefault(was)
        val move = alarmVolumeMove(was = was, max = max, after = after)
        if (move.owed != null) {
            // Only the ask that starts a run writes the number. A second ask must not record this
            // app's own raised level as the position to go back to, which would strand the slider
            // permanently at maximum. And an ask that changed nothing writes no number at all, so it
            // cannot promise - or perform - a put-back of a level it never touched.
            val prefs = volumePrefs(context)
            if (!prefs.contains(KEY_ALARM_VOLUME_OWED)) prefs.edit { putInt(KEY_ALARM_VOLUME_OWED, move.owed) }
        }
        Log.i(TAG, move.line)
    }

    /**
     * Put the alarm volume back where it was and forget the debt. The marker is removed before the phone
     * is asked, because a refusal that left it standing would have every later ask - and every launch -
     * trying the same refused call, and would log the same failure for the rest of the app's life.
     */
    private fun restoreAlarmVolume(context: Context) {
        clearScheduledRestore()
        val prefs = volumePrefs(context)
        val owed = prefs.getInt(KEY_ALARM_VOLUME_OWED, -1)
        if (owed < 0) return
        prefs.edit { remove(KEY_ALARM_VOLUME_OWED) }
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val now = runCatching { audio.getStreamVolume(AudioManager.STREAM_ALARM) }.getOrDefault(owed)
        var refusedBy: Throwable? = null
        runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, owed, 0) }.onFailure { refusedBy = it }
        val refused = refusedBy
        if (refused != null) {
            Log.w(TAG, "alarm volume could not be put back (left at $now, was $owed): " +
                "${refused.javaClass.simpleName} ${refused.message}")
            return
        }
        // Read back rather than believed, for the reason given in [alarmVolumeMove]: this call can be
        // refused by the phone without throwing, and a put-back that never happened has to be said out
        // loud, because the owner's own alarm is the thing that would end up too loud.
        val landed = runCatching { audio.getStreamVolume(AudioManager.STREAM_ALARM) }.getOrDefault(now)
        if (landed == owed) {
            Log.i(TAG, "alarm volume back where it was: $now -> $owed")
        } else {
            Log.w(TAG, "alarm volume was left at $landed, not the $owed it was asked for - this Android " +
                "would not move it, so the ask's own level is still in place")
        }
    }

    /**
     * When nobody answers, what was borrowed still has to come back on its own, so the return is
     * scheduled for the end of the window the ask is allowed for its sound - plus the margin the sound
     * itself gets. Restoring the instant the notification went up would turn the ask back down while it
     * was still playing: stream volume is applied live, and the 14:50 recording shows the player running
     * a full second after the post. Volume and silence are returned by the same one scheduled act, on
     * purpose: an ask that raised one and lifted the other must not have them expire at different times.
     */
    private fun scheduleVolumeRestore(context: Context, afterMs: Long) {
        // One restore is ever owed, so a second ask or preview inside the first one's window may only move
        // its due time later. Wiping the scheduled restore and posting the newer one - which is what this
        // did until 2026-11-28 - hands the phone back its own volume while the earlier sound is still
        // playing on the borrowed one, and logs `already at the top` while the first debt stands.
        val now = SystemClock.elapsedRealtime()
        val due = AskSound.restoreDueMs(now, restoreDueAtMs.takeIf { it > 0L }, now + afterMs)
        restoreDueAtMs = due
        volumeRestorer.removeCallbacksAndMessages(null)
        volumeRestorer.postDelayed(
            {
                restoreDueAtMs = 0L
                restoreAlarmVolume(context)
                restoreDnd(context)
            },
            (due - now).coerceAtLeast(0L),
        )
    }

    /**
     * Forget the scheduled restore without performing it, for the paths that are performing it themselves
     * right now. [restoreDueAtMs] goes with it: a due time left standing after the restore it stands for
     * would make the next ask believe a longer window is already open than there is.
     */
    private fun clearScheduledRestore() {
        restoreDueAtMs = 0L
        volumeRestorer.removeCallbacksAndMessages(null)
    }

    /**
     * The previews in Setup, at the loudness of a real ask. Without this the row called "hear it" is a
     * control that reports the phone's current alarm volume and calls it the sound: on the handset this
     * was measured on, 4 of 7, so choosing a knock by ear meant choosing it at a level the ask itself will
     * no longer use. Same raise, same automatic put-back, same window the ask itself would be given for the
     * sound being previewed - the one difference is that it is the person's own thumb that started it.
     *
     * They borrow the phone's silence too, when the owner has switched that through: a preview that held
     * back the one part of a real ask the owner opted into would not be them testing what they are about
     * to be woken by, it would be them testing something else.
     */
    fun previewKnockAtAskVolume(context: Context) {
        raiseAlarmVolume(context)
        liftDndForAsk(context)
        scheduleVolumeRestore(context, AskSound.previewKnockRestoreDelayMs())
    }

    /**
     * The owner's own tone, which is allowed the window the loud ask is allowed for that tone: measured,
     * never assumed. Until 2026-11-28 this path held the borrowed volume at maximum for a flat twenty
     * seconds whatever it had played - on the owner's handset, seventeen seconds of silence at full alarm
     * volume, with the phone's own alarm due at 00:00. See the header of [AskSound].
     */
    fun previewToneAtAskVolume(context: Context) {
        raiseAlarmVolume(context)
        liftDndForAsk(context)
        // Null when he has chosen no tone: the loud ask is knocking then, and a knock is not twenty seconds.
        val toneLengthMs = chosenToneUri()?.let { toneLengthMsFor(it) }
        scheduleVolumeRestore(context, AskSound.previewToneRestoreDelayMs(toneLengthMs, BUZZ.sum()))
    }

    /**
     * Called once at app start, before anything else can post: an ask that turned the volume up or the
     * phone's silence off, and whose process was killed mid-tone, would otherwise leave the phone's
     * alarms - including the owner's own alarm clock - louder than their owner left them, or leave the
     * phone playing everything it had been asked to hold back, with nothing on any screen to say so. A
     * process that is itself in the middle of an ask leaves both debts standing on purpose; its own
     * scheduled restore is what pays them.
     */
    fun reclaimOwedAsk(context: Context) {
        if (SystemClock.elapsedRealtime() < soundingUntil) return
        runCatching { restoreAlarmVolume(context) }
            .onFailure { Log.w(TAG, "an owed alarm volume could not be put back at launch", it) }
        runCatching { restoreDnd(context) }
            .onFailure { Log.w(TAG, "an owed Do Not Disturb state could not be put back at launch", it) }
    }

    /**
     * Whether the phone has handed this app its Do Not Disturb access. Asked of the system every time
     * rather than remembered: the owner can withdraw it at any moment from the phone's own page, and a
     * Settings row that showed yesterday's answer would be a row that lies.
     */
    fun dndAccessGranted(context: Context): Boolean = runCatching {
        context.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true
    }.getOrDefault(false)

    /**
     * Whether the phone is holding its noise back right now - Do Not Disturb switched on, or one of its
     * automatic rules ("Sleeping") doing the same. Setup prints it so that the switch above it describes
     * the phone in the owner's hand rather than a phone they remember. Reading it needs the grant, so
     * without the grant the honest answer is that we do not know, and this says so by saying nothing
     * louder than false.
     */
    fun dndQuietNow(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager != null && manager.isNotificationPolicyAccessGranted &&
            manager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
    }.getOrDefault(false)

    /**
     * Take the phone's silence, for the seconds of one ask, when - and only when - the owner has said
     * they want doses to reach them through Do Not Disturb.
     *
     * The Setup switch is the whole feature: [Engine.dndLift] is off by default, and while it is off this
     * function reads one stored number and does nothing else. Switching it on is also not the same as
     * getting it: Android honours this call only for apps the phone has given Do-Not-Disturb access,
     * which is not granted at install and cannot be granted from inside an app - Setup says so and opens
     * the phone's own page, and without the grant a switched-on setting is an ask that behaves exactly
     * as it did before, with one log line saying why.
     *
     * With the grant, this borrows rather than overrides, in the same shape as [raiseAlarmVolume] borrows
     * the alarm slider: the interruption state as the phone had it is written down first and only by the
     * ask that starts a run - a second ask must not record this app's own lifted state as the phone's,
     * which would strand the phone loud permanently - the ask is allowed to be heard, and [restoreDnd]
     * hands back exactly what was found when nobody answers, the moment somebody answers, when the shade
     * is cleared, or at the next launch if this process died mid-tone. What is never borrowed is a phone
     * that is already loud: no marker, no state change, and no log line about a silence that was not
     * there.
     *
     * And what this is not: a change to anyone's schedules. The "Sleeping" rule stays exactly where the
     * owner put it, untouched, and takes the phone back the second this app's own noise is over. This
     * does not delete anyone's quiet; it steps over it for the length of a knock because the person who
     * owns the quiet asked it to.
     */
    private fun liftDndForAsk(context: Context) {
        if (!runCatching { App.engine.dndLift() }.getOrDefault(false)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!runCatching { manager.isNotificationPolicyAccessGranted }.getOrDefault(false)) {
            Log.i(TAG, "ring through Do Not Disturb is switched on but the phone has never granted the " +
                "access - this ask goes out under the phone's own rule, exactly as it always did")
            return
        }
        val prefs = volumePrefs(context)
        if (prefs.contains(KEY_DND_FILTER_OWED)) return
        val was = runCatching { manager.currentInterruptionFilter }.getOrDefault(
            NotificationManager.INTERRUPTION_FILTER_ALL
        )
        if (was == NotificationManager.INTERRUPTION_FILTER_ALL) {
            Log.i(TAG, "the phone is not holding anything back - there is no silence to borrow")
            return
        }
        runCatching { manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL) }
            .onSuccess {
                prefs.edit { putInt(KEY_DND_FILTER_OWED, was) }
                Log.i(TAG, "Do Not Disturb borrowed for the ask: the phone was on filter $was, and " +
                    "goes back to it when this sound has finished")
            }
            .onFailure { err ->
                Log.w(TAG, "the phone would not lend its silence (${err.javaClass.simpleName} " +
                    "${err.message}) - this ask plays under its own rule, like it always did")
            }
    }

    /**
     * Hand the phone's silence back. Shaped exactly like [restoreAlarmVolume], down to the order: the
     * marker goes first, because a refusal that left it standing would have every later ask and every
     * launch repeat the same refused call. Nothing here reads the Setup switch: a silence this app
     * borrowed is handed back whether the owner has since switched the setting off or not - the marker
     * is what remembers the phone was ever quiet because of us, and it only exists if we took it.
     */
    private fun restoreDnd(context: Context) {
        val prefs = volumePrefs(context)
        val owed = prefs.getInt(KEY_DND_FILTER_OWED, -1)
        if (owed < 0) return
        prefs.edit { remove(KEY_DND_FILTER_OWED) }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val now = runCatching { manager.currentInterruptionFilter }.getOrDefault(owed)
        runCatching { manager.setInterruptionFilter(owed) }
            .onSuccess { Log.i(TAG, "Do Not Disturb back where it was: filter $now -> $owed") }
            .onFailure { err ->
                Log.w(TAG, "the phone's silence could not be handed back (it is left lifted): " +
                    "${err.javaClass.simpleName} ${err.message} - its own schedule or its owner will " +
                    "put it back")
            }
    }

    fun init(context: Context) {
        manager = context.getSystemService(NotificationManager::class.java)
        appContext = context.applicationContext
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        // Built defensively, because this runs from Application.onCreate: an exception here is not a
        // broken sound setting, it is an app that never starts again - no reminders, no alarms, nothing,
        // and nothing on the phone to say why. A reminder that is silent is bad enough without also
        // being the thing that killed the process. The failure is logged where the three Dose tags show
        // it, and Settings still says notifications are not arriving if that turns out to be true.
        runCatching {
            retireOldChannels()
            ensureChannels()
            manager.createNotificationChannel(quietChannel())
        }.onFailure { Log.e(TAG, "notification channel setup failed, a reminder may be silent", it) }
    }

    /**
     * Delete the channels this app has outgrown: the notification-stream one older builds made, the
     * alarm-stream one the knock tried to take over and could not, and the knock id whose sound was built
     * out of energy below 400 Hz - the part of the spectrum a phone loudspeaker declines to reproduce, so
     * it played, wrote to the speaker, and was heard as nothing at all.
     *
     * They have to go rather than sit there unused: channels called "Med reminders" in Settings invite
     * tapping the wrong one and turning off the wrong thing, and a channel that plays a noise nobody
     * asked for is not a harmless spare. Deleting one also clears any prompt posted on it, which is fine
     * - the next re-arm re-posts it on the channel that is real. Android remembers the deletion
     * (see [ASK_CHANNEL_IDS]), so this costs nothing after the first pass: a deleted channel is simply
     * not returned to the app any more.
     */
    private fun retireOldChannels() {
        RETIRED_CHANNELS.forEach { id ->
            if (manager.getNotificationChannel(id) != null) {
                manager.deleteNotificationChannel(id)
                Log.i(TAG, "retired channel $id: this build does not post on it")
            }
        }
    }

    /**
     * The channels that can make a noise, built once and then left alone unless something Android refuses
     * to change in place has genuinely changed.
     *
     * Both sounds are played on the **alarm** stream, and that choice is the entire point of each of
     * them. A channel with a notification-stream sound is silenced by ringer=vibrate, by silent mode,
     * and by Do Not Disturb - which is exactly when this app stops working. The alarm stream is the one
     * stream the system declines to silence, because an alarm clock that respects "vibrate" is not an
     * alarm clock. It is also why the quiet reminder had to be the app's own sound file rather than a
     * soft system tone: the knock is unmissable because of *when* it stops, not because of a stream
     * somebody can switch off.
     *
     * Rebuilding is expensive in one specific way - deleting a channel clears what is in the shade - so
     * it happens only on an actual change, never on a plain restart.
     */
    private fun ensureChannels() {
        ensureKnockChannels()
        ensureLoudChannel()
    }

    /**
     * The knock's channels, one per loudness level, each built once under an id it keeps forever.
     *
     * All three are created whether or not one of them is the chosen level, because there is no other way
     * to offer a choice of sound on a channel whose sound cannot be changed after the fact - and that was
     * paid for once already (see [ASK_CHANNEL_IDS]). The cost is that the phone's own settings list three
     * rows for this app, which the wording under each one spells out: only the knock chosen inside Dose
     * ever makes a sound, so poking the wrong row does something visible rather than nothing at all. The
     * gain is that changing level is instant and never clears a prompt the owner is in the middle of.
     */
    private fun ensureKnockChannels() {
        ASK_CHANNEL_IDS.forEach { (level, id) ->
            if (manager.getNotificationChannel(id) != null) return@forEach
            manager.createNotificationChannel(
                alertChannel(
                    id,
                    askName(level),
                    askDescription(level),
                    knockBuzz(level),
                    knockSoundUri(appContext, level),
                ),
            )
            logChannel(id, "knock channel ${askName(level)}")
        }
    }

    /** What a level's row is called in the phone's own notification settings. */
    private fun askName(level: Int): String = when (level) {
        Engine.KNOCK_SOFT -> "Med reminders - soft knock"
        Engine.KNOCK_INSISTENT -> "Med reminders - insistent knock"
        else -> "Med reminders - knock"
    }

    /**
     * Written into the row so a person who goes looking in the system settings for "why is my reminder
     * silent" finds an answer there too, and does not turn off the row for a knock they never chose and
     * then wonder why nothing changed.
     */
    private fun askDescription(level: Int): String =
        "The ${askName(level).removePrefix("Med reminders - ")} knock, on the alarm stream, so vibrate, " +
            "silent mode and Do Not Disturb cannot hush a dose by accident. The loudness is the phone's " +
            "alarm volume: a Dose ask turns that up to the top while it is sounding and puts it back " +
            "afterwards. Only the knock chosen in Dose ever sounds: silencing this row silences that knock " +
            "everywhere, including its own preview."

    /**
     * The loud ask: the tone the owner chose, and the only channel that plays anything this app did not
     * make itself. Rebuilt whenever the tone changes, because a channel's sound cannot be edited in
     * place - otherwise "Choose a sound" would be a control that does nothing until the next launch.
     */
    private fun ensureLoudChannel() {
        val wanted = runCatching { App.engine.soundUri() }.getOrNull()?.takeIf { it.isNotBlank() }
        val prefs = appContext.getSharedPreferences("dose_channel", Context.MODE_PRIVATE)
        val built = prefs.getString("loudSound", "").orEmpty()
        val want = wanted.orEmpty()
        val existing = manager.getNotificationChannel(CHANNEL_LOUD)
        // A channel that exists with the tone we asked for stays put - but one whose audio usage is
        // not the alarm stream is useless however polite its settings are, so it is rebuilt too.
        val onAlarmStream = existing?.audioAttributes?.usage == AudioAttributes.USAGE_ALARM
        val schema = prefs.getInt("loudSchema", 0)
        if (existing != null && built == want && onAlarmStream && schema == LOUD_CHANNEL_SCHEMA) return
        if (existing != null) {
            manager.deleteNotificationChannel(CHANNEL_LOUD)
            Log.i(TAG, "loud ask rebuilt: tone, badge or stream changed since it was built")
        }
        // Better the knock than silence: a rung nobody can hear is worse than a rung that repeats
        // something the person has already heard.
        if (wanted == null) Log.w(TAG, "no reminder tone could be resolved, the loud ask will knock")
        manager.createNotificationChannel(
            alertChannel(
                CHANNEL_LOUD,
                "Med reminders - the loud ask",
                "The tone you chose, for the rungs of the ladder after the knocking stopped working",
                BUZZ,
                wanted?.toUri() ?: knockSoundUri(appContext, Engine.KNOCK_FIRM),
            ),
        )
        prefs.edit { putString("loudSound", want); putInt("loudSchema", LOUD_CHANNEL_SCHEMA) }
        logChannel(CHANNEL_LOUD, "loud ask channel")
    }

    /**
     * Read back what the system actually kept, so "is it audible on vibrate?" is a question answerable
     * from a log line instead of an argument.
     */
    private fun logChannel(id: String, label: String) {
        val made = manager.getNotificationChannel(id)
        Log.i(
            TAG,
            "$label: sound=${made?.sound} usage=${made?.audioAttributes?.usage} " +
                "importance=${made?.importance}",
        )
    }

    /** The file that carries one level. Three files, because three levels cannot share one recording. */
    private fun knockRes(level: Int): Int = when (level) {
        Engine.KNOCK_SOFT -> R.raw.knock_soft
        Engine.KNOCK_INSISTENT -> R.raw.knock_insistent
        else -> R.raw.knock
    }

    /**
     * The knock, addressed the only way that works in both build types: by resource id, which is shared,
     * rather than by path, which is not. Public for the one place that has to let a person *judge* the
     * sound rather than post it - the Setup screen's loudness rows, so nobody first learns what their own
     * reminders sound like at 07:40.
     */
    fun knockSoundUri(context: Context, level: Int): Uri =
        "android.resource://${context.packageName}/${knockRes(level)}".toUri()

    /**
     * The loudness the owner chose. Firm if the setting cannot be read at all: the middle of the three,
     * and never a silent channel, whatever the failure was.
     */
    private fun knockLevel(): Int =
        runCatching { App.engine.knockLevel() }.getOrDefault(Engine.KNOCK_FIRM)

    /**
     * Which door this ask knocks on. Below [LOUD_FROM_TIER] it is the knock of the level chosen in Setup;
     * from [LOUD_FROM_TIER] up it is the owner's own alarm tone.
     *
     * A row in the phone's notification settings can be deleted by the owner - Android lets them do
     * that - so the chosen knock falls back to any knock that is still there, and only after that to the
     * loud channel. Silence is the last thing tried, not the first.
     */
    private fun channelFor(tier: Int): String {
        if (tier >= LOUD_FROM_TIER && manager.getNotificationChannel(CHANNEL_LOUD) != null) {
            return CHANNEL_LOUD
        }
        knockChannel()?.let { return it }
        Log.w(TAG, "no knock channel exists at all, the loud ask has to answer a tier-$tier prompt")
        return CHANNEL_LOUD
    }

    /** The channel for the chosen level, or whichever knock still exists if that row has been deleted. */
    private fun knockChannel(): String? =
        ASK_CHANNEL_IDS[knockLevel()]?.takeIf { manager.getNotificationChannel(it) != null }
            ?: ASK_CHANNEL_IDS.values.firstNotNullOfOrNull { id ->
                id.takeIf { manager.getNotificationChannel(it) != null }
            }

    /**
     * The owner just picked a different tone. That channel *is* the sound, so rebuild it now rather than
     * at next launch - otherwise "Choose a sound" looks like a control that does nothing. The knock is
     * not rebuilt: the tone they chose cannot change it, by design.
     */
    fun toneChanged() {
        if (!::manager.isInitialized) {
            Log.i(TAG, "tone change noted, channel will be built when the app next starts")
            return
        }
        ensureLoudChannel()
    }

    /**
     * The owner just picked a different knock. Nothing is rebuilt, because the channel for the new level
     * already exists with its sound and always will (see [ASK_CHANNEL_IDS]) - a prompt sitting in the
     * shade stays put and the next ask simply uses the other door, which is more than can be said for
     * [toneChanged]. What this does do is create any knock channel that has gone missing (the owner can
     * delete a row in the phone's own settings), and log the level: that line is the only way a later
     * "the reminder was too quiet" report can be matched to the sound that was actually in use.
     */
    fun knockLevelChanged() {
        if (!::manager.isInitialized) {
            Log.i(TAG, "knock level change noted, channels will be built when the app next starts")
            return
        }
        runCatching {
            ensureKnockChannels()
            val level = knockLevel()
            Log.i(TAG, "knock level is now ${askName(level)} on ${knockChannel() ?: "nothing"}")
        }.onFailure { Log.e(TAG, "could not apply the new knock level", it) }
    }

    private fun alertChannel(
        id: String,
        name: String,
        about: String,
        buzz: LongArray,
        sound: Uri?,
    ): NotificationChannel = NotificationChannel(
        id,
        name,
        NotificationManager.IMPORTANCE_HIGH,
    ).apply {
        description = about
        enableVibration(true)
        vibrationPattern = buzz
        enableLights(false)
        // A dot on the app icon for as long as a prompt is unanswered. The owner asked for indicators
        // they can see, and a launcher badge is the one that survives a swipe of the shade.
        setShowBadge(true)
        lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        sound?.let { uri ->
            setSound(
                uri,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
        }
        // Only honoured if the owner has granted this app Do-Not-Disturb access - which only ever
        // happens if they switched on "Ring through Do Not Disturb" in Setup and then said yes on the
        // phone's own page. It is a courtesy beside the design, not part of it: the alarm stream above
        // is already the one a DND rule lets through, and no ask waits on this row being honoured.
        runCatching { setBypassDnd(true) }
    }

    private fun quietChannel(): NotificationChannel = NotificationChannel(
        CHANNEL_QUIET,
        // Renamed along with the copy it carries: this channel posts the close-out note, which admits
        // it never got an answer instead of claiming doses were missed. A channel's name is user-visible
        // in the system settings, so it says what the notifications actually are.
        "Unanswered and summaries",
        NotificationManager.IMPORTANCE_LOW,
    ).apply {
        description = "End-of-day notes, no sound"
        enableVibration(false)
        setSound(null, null)
        setShowBadge(false)
    }

    /**
     * Post or re-post the day's prompt. [tier] escalates the alert: 1 and 2 are a normal heads-up,
     * 3 and above also try the full-screen intent - the only way to get someone's attention from a
     * locked phone, and one that only works if they granted "full-screen notifications for alarms",
     * so it is tried when available and never assumed.
     *
     * [photo] is a picture of the pill, when the ask is about one dose and the owner has taken a
     * photograph of it. It is shown next to the words in the shade and on the unlocked screen, and kept
     * off every screen the phone can show while it is locked - see [builder].
     */
    fun postPrompt(
        context: Context,
        title: String,
        body: String,
        medNames: List<String>,
        tier: Int,
        discreet: Boolean,
        photo: ByteArray? = null,
    ) {
        runCatching {
            if (!::manager.isInitialized) init(context)
            // A sound chosen in Setup while the app was closed must not need a reboot to take effect.
            ensureChannels()
            val copy = Copy(title, body, medNames, tier, discreet, bundleDay(context), photo)
            lastCopy = copy
            // Written down too, so a later process - the one that handles screen-on, or the one a tap on
            // the card launches - can end this noise without knowing anything else about the day.
            storeCopy(context, copy)
            // The ask is making a noise again, so the silent note that stood in for it has said its
            // piece. Same reason [cancelAll] takes it: one card from this app at a time.
            manager.cancel(ID_REST)
            // Which of the two sounds this ask is about to make. Asked once, because the same answer
            // decides how long the phone stays busy (see [loudAskMs]) and belongs in the log line that
            // proves the ask was posted at all.
            val loud = channelFor(tier) == CHANNEL_LOUD
            val now = SystemClock.elapsedRealtime()
            val cuttingOff = tier < soundingTier && now < soundingUntil
            // An ask that is only updating words the person is already listening to to must not change
            // the phone's settings underneath it; an ask that is about to make a noise turns the alarm
            // volume up first, because the noise it is allowed to make is a knock of two seconds and it
            // gets one chance at it. See [raiseAlarmVolume]. And if the owner switched it through, the
            // same ask borrows the phone's silence for exactly as long - same window, same scheduled
            // return, one act restoring both. See [liftDndForAsk].
            if (!cuttingOff) {
                raiseAlarmVolume(context)
                liftDndForAsk(context)
            }
            manager.notify(ID_PROMPT, build(copy, alertOnce = cuttingOff))
            if (cuttingOff) {
                Log.i(TAG, "prompt posted: tier=$tier meds=${medNames.size} photo=${photo != null} " +
                    "sound=silent")
                Log.i(TAG, "this tier-$tier ask would have cut off the tier-$soundingTier ask, which " +
                    "has ${soundingUntil - now}ms of noise left - its card was updated without its " +
                    "alert, so the louder ask finishes what it started")
            } else {
                soundingTier = tier
                val window = if (loud) loudAskMs() else AskSound.knockWindowMs()
                soundingUntil = now + window
                // and the volume it was played at comes back a margin after the sound has had its turn
                scheduleVolumeRestore(context, AskSound.restoreDelayMs(window))
                Log.i(TAG, "prompt posted: tier=$tier meds=${medNames.size} photo=${photo != null} " +
                    "sound=${if (loud) "loud" else "knock"}")
            }
        }.onFailure { Log.e(TAG, "PROMPT POST FAILED", it) }
    }

    /**
     * Called on screen-on, on a real unlock, and on a tap of the card: put the same notification back
     * with sound and vibration suppressed. The buzzing stops the instant the phone is picked up, and the
     * reminder is still in the shade when they go looking for it.
     *
     * Deliberately uses only what this app posted - in memory, or written down by whichever process
     * posted it (see [storeCopy]) - never the database: a screen-on happens dozens of times a day and
     * must not be the thing that decrypts the operational file to ask a question it can already answer.
     */
    fun stopSounding(context: Context) = runCatching {
        if (!::manager.isInitialized) init(context)
        // Nothing is to be treated as sounding any more, whatever the phone had not got round to
        // finishing. Leaving the window standing would have the next ask hold its noise back for a loud
        // ask whose person is already holding the phone - and picking the phone up has always been, in
        // this app, the end of the noise.
        soundingUntil = 0L
        soundingTier = 0
        // Picking the phone up is the end of the noise, and everything the noise was allowed to use ends
        // with it: the turned-up volume and, if it was borrowed, the phone's silence. Before the early
        // returns below, because "there was no card left to silence" is not a reason to leave either one
        // out.
        restoreAlarmVolume(context)
        restoreDnd(context)
        val copy = lastCopy ?: storedCopy(context) ?: return@runCatching
        if (manager.activeNotifications.none { it.id == ID_PROMPT }) {
            clearStoredCopy(context)
            return@runCatching
        }
        // Worth a line: this is the one path that stops a reminder making noise without taking the card
        // away, and "why did it stop buzzing" is a question somebody has a right to ask hours later, when
        // neither the shade nor the record shows anything unusual. Without it, a tone that ended here is
        // indistinguishable in the log from one the system itself decided had been delivered.
        Log.i(TAG, "ask silenced: noise stopped, card left where it was")
        manager.notify(ID_PROMPT, build(copy, alertOnce = true))
        lastCopy = copy
    }

    /** End-of-day note: visible, never loud. */
    fun postQuiet(context: Context, title: String, body: String) = runCatching {
        val notification = builder(context, CHANNEL_QUIET, title, body, Notification.CATEGORY_REMINDER)
            .setContentIntent(openIntent(context, "quiet"))
            .build()
        manager.notify(ID_QUIET, notification)
        // TAG, not the channel id. `CHANNEL_QUIET` is "dose.summary", which reads exactly like a log tag
        // and is not one: everything logged under it was invisible to `logcat -s dose.reminder:V`, so a
        // quiet note that posted fine looked like a quiet note that never happened.
        Log.i(TAG, "quiet note posted: $title")
    }.onFailure { Log.e(TAG, "QUIET POST FAILED", it) }

    /**
     * What the ask becomes when the person says "not now": the same reminder with the noise taken out
     * of it. It is on the silent channel, it does not badge, it is not `ongoing` - they have asked for
     * quiet, so they get real quiet, including the ability to swipe the last trace of it away - and it
     * names no medication, because a note this calm is the one most likely to be read on a locked screen
     * by somebody who is not the owner.
     *
     * The tap still leads to the day: this is where "answer them one at a time" is now pointed out, in
     * a moment when there is no clamour and no finger on a fingerprint sensor.
     */
    fun postRest(context: Context, title: String, body: String, dayKey: String) = runCatching {
        val notification = builder(context, CHANNEL_QUIET, title, body, Notification.CATEGORY_REMINDER)
            .setContentIntent(openIntent(context, "open:$dayKey"))
            .build()
        manager.notify(ID_REST, notification)
        Log.i(TAG, "ask silenced: still owed, note left in the shade")
    }.onFailure { Log.e(TAG, "REST NOTE POST FAILED", it) }

    fun cancelAll(context: Context) = runCatching {
        Log.i(TAG, "shade cleared")
        // Nothing of ours is left up, so nothing of ours can be interrupted - and a window that outlives
        // the notification it was measuring would hush the next day's first knock for no reason at all.
        soundingUntil = 0L
        soundingTier = 0
        // Same for an answered ask: nothing is owed to it any more, including a turned-up alarm volume
        // or a borrowed silence.
        restoreAlarmVolume(context)
        restoreDnd(context)
        manager.cancel(ID_PROMPT)
        manager.cancel(ID_QUIET)
        manager.cancel(ID_REST)
        // The written-down copy belongs to the card that just went away. Left standing, a screen-on an
        // hour from now would repost a silenced ask that nobody has seen since, and the shade would
        // suddenly hold a reminder that was already answered.
        clearStoredCopy(context)
    }

    /** Whether notifications are switched off for the app. Settings shows this, because a muted
     *  channel is the most likely way a reminder silently never happens. */
    fun blocked(): Boolean = ::manager.isInitialized && !manager.areNotificationsEnabled()

    fun notificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ---- internals ------------------------------------------------------------------------------

    /**
     * How long the loud ask is to be treated as busy making a noise: the tone the owner chose, or the
     * buzz if that is longer, plus room. The length is asked of the phone rather than guessed, because a
     * tone is whatever a person picked - a beep and a nine-second siren are both legal answers, and a
     * guess that comes out too short is a guess that silences a knock that had no right to be silenced.
     * Measured once per chosen tone and remembered, since asking costs a media player.
     */
    private fun loudAskMs(): Long {
        val tone = chosenToneUri()
        // No tone at all means the loud ask is playing one of the knocks, so it cannot be busy for longer
        // than a knock is. Saying so here keeps this honest instead of letting the fallback below claim
        // twenty seconds for a sound that lasts one.
        if (tone == null) return AskSound.loudWindowMs(toneLengthMs = null, buzzSumMs = BUZZ.sum())
        // Sizing a tone the phone would not size is [AskSound]'s business now, not this function's.
        return AskSound.loudWindowMs(toneLengthMsFor(tone), BUZZ.sum())
    }

    /** The sound the owner chose as his ask, or null when he has chosen none and the knocks are all there is. */
    private fun chosenToneUri(): String? =
        runCatching { App.engine.soundUri() }.getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * How long the sound at [uri] is, as the phone reports it, or 0 when it will not say. Remembered
     * against the uri it belongs to: asking means a `MediaPlayer`, and the same sound gets asked for both
     * by an ask and by the preview of it.
     *
     * This is the one place that measures. Before it, the ask measured and the preview guessed, which is
     * how a preview came to be twenty seconds long for a sound of six and a half.
     */
    private fun toneLengthMsFor(uri: String): Long {
        if (uri == toneLengthUri) return toneLengthMs
        toneLengthUri = uri
        toneLengthMs = runCatching {
            val player = MediaPlayer.create(appContext, uri.toUri())
            try {
                player?.duration?.toLong() ?: 0L
            } finally {
                player?.release()
            }
        }.getOrNull() ?: 0L
        Log.i(TAG, "ask tone measured at ${toneLengthMs}ms")
        return toneLengthMs
    }

    /**
     * How long a preview of [uri] is allowed to play before the app stops it. [com.local.dose.playSound]
     * asks this instead of keeping its own number, so that the button which offers a trial of an ask cannot
     * be shorter than the ask, and cannot run on past the volume it borrowed to play it.
     *
     * Public because [com.local.dose.Setup] is the one that plays previews, and the number belongs to the
     * code that knows what an ask is worth. It has to be public, not merely internal: `AskSound` is an
     * internal type and a function of the public `Notifier` is not allowed to be seen returning one.
     */
    fun previewClipMs(uri: String): Long {
        val lengthMs = toneLengthMsFor(uri)
        if (lengthMs == 0L) {
            // The honest branch: some sources - a live ringtone provider, a file the phone will not open -
            // have no length to report. The preview is then played the loud ask's own allowance rather than
            // three seconds, because a guess about a sound is allowed to be too long and is not allowed to
            // cut the sound off. It says so, so that nobody reads a guess as a measurement.
            Log.w(TAG, "the phone will not say how long this sound is, so the preview of it is played the ask's allowance: a guess, too long rather than too short")
        }
        return AskSound.clipMs(lengthMs, BUZZ.sum())
    }

    /** Assemble the notification from a [Copy]. Same code path for a first post and a silencing
     *  repost, so the only difference between them is `setOnlyAlertOnce`. */
    private fun build(copy: Copy, alertOnce: Boolean): Notification {
        val context = appContext
        val still = copy.names.joinToString(separator = "  ·  ")
        val words = "${copy.body}\n\n$still"
        // A picture of the pill rides along with the ask, as the system's own icon object: it is drawn
        // beside the words, it is not a replacement for them, and the sentence is still complete with
        // the image off the screen entirely. Nothing here waits on it - an undecodable file or an
        // out-of-memory while inflating a bitmap costs a reminder its picture and nothing else.
        val picture = iconOf(copy.photo)
        val builder = builder(
            context, channelFor(copy.tier), copy.title, copy.body, Notification.CATEGORY_ALARM,
            copy.discreet,
            waiting = copy.names.size, picture = picture != null, bigText = words,
            dayKey = copy.dayKey,
        )
            .setStyle(Notification.BigTextStyle().bigText(words))
            // A plain line in the collapsed row's small print saying where the buttons are. Not one of
            // the creative sentences: this is a fact about the shade, not a reminder's tone, and it is
            // the answer to the complaint that "Taken all" could not be clicked - it was there, folded
            // behind the arrow, and nothing on the collapsed card said so.
            .setSubText(context.getString(R.string.ask_buttons_hint))
            .setOnlyAlertOnce(alertOnce)
            .setContentIntent(openIntent(context, "open:${copy.dayKey}"))
            // The prompt stays put until it is answered: it cannot be swiped away by an elbow, and
            // while it is up there is a pill in the status bar - the silent way of answering "what
            // was that that went off?" hours later. Answering is what removes it (settle -> cancelAll).
            .setOngoing(true)

        picture?.let { builder.setLargeIcon(it) }
        actions(context, copy.dayKey).forEach { builder.addAction(it) }
        // One decision, read once, governing both things it applies to: whether this post may replay its
        // noise, and whether it may fill the screen. They were two calls writing the same field, and the
        // later one won - see [askAlertPolicy].
        val alert = askAlertPolicy(copy.tier, alertOnce, fullScreenAllowed())
        if (alert.fillScreen) {
            // The second argument is the noise decision, not a constant. It was `true`, which is what
            // silenced the loud rung on every phone that had been granted full-screen alerts.
            builder.setFullScreenIntent(
                openIntent(context, "full:${copy.dayKey}", fullscreen = true), alert.onlyAlertOnce,
            )
            // Both directions leave a trace from now on. Until 2026-11-29 this branch wrote no log line at
            // all, so a night where the screen was asked looked exactly like a night where it was not, and
            // "did it actually try to wake me?" had no answer in the log.
            val noise = if (alert.onlyAlertOnce) {
                "held back - this post only updates a card that is already sounding"
            } else {
                "plays"
            }
            Log.i(TAG, "ask tier ${copy.tier}: full-screen alerts are allowed, so this ask asks the phone " +
                "to fill the screen; noise=$noise")
        } else if (copy.tier >= 3) {
            // Nothing in the copy changes, because this is not the owner's doing and not the ask's: it
            // still sounds. But it is said out loud, in the log and on the Setup screen, because the
            // difference between the two branches is being woken versus finding a notification in the
            // shade an hour later, and until now this branch was taken in complete silence.
            Log.i(TAG, "ask tier ${copy.tier}: full-screen alerts are not allowed on this phone, so " +
                "this ask stays a notification. Allow it in the phone's settings for Dose.")
        }
        return builder.build()
    }

    /**
     * The photograph of a pill as the notification system wants it, or null. Null is a perfectly
     * normal answer and must stay that way: the reminder's job is the sentence, and a picture is an
     * extra way to recognise what that sentence is about.
     */
    private fun iconOf(bytes: ByteArray?): Icon? = bytes?.let { data ->
        runCatching {
            BitmapFactory.decodeByteArray(data, 0, data.size)?.let { bmp -> Icon.createWithBitmap(bmp) }
        }.onFailure { err -> Log.w(TAG, "pill photo not drawable: ${err.message}") }.getOrNull()
    }

    private data class Copy(
        val title: String,
        val body: String,
        val names: List<String>,
        val tier: Int,
        val discreet: Boolean,
        val dayKey: String,
        /** Bytes of the pill photograph, if this ask carries one. Kept in the copy, not looked up
         *  again, so silencing the buzz reposts exactly the notification that went off. */
        val photo: ByteArray? = null,
    )

    private fun builder(
        context: Context,
        channel: String,
        title: String,
        body: String,
        category: String,
        discreet: Boolean = true,
        waiting: Int? = null,
        picture: Boolean = false,
        bigText: String? = null,
        /** The day the answers belong to. Null on the calm notes, which offer no answers. */
        dayKey: String? = null,
    ): Notification.Builder = Notification.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_stat_dose)
        .setContentTitle(title)
        .setContentText(body)
        .setCategory(category)
        .setAutoCancel(false)
        .setOngoing(false)
        .setTimeoutAfter(SIX_HOURS)
        .apply {
            // Discreet (the default) keeps the medication names off a locked screen and off any
            // mirrored display. Turning it off is the owner's choice, made inside the app, after a
            // fingerprint - which is the only place an app can be sure it is talking to the right
            // person. What is still said on a locked screen is in [publicCopy]: enough to identify
            // the ringing, not enough to be a medical record.
            //
            // A photograph of someone's pills is in a category of its own. A name on a lock screen is
            // a word; a picture of the tablet is the thing itself, and there is no reading it that is
            // not a disclosure - so it goes up only once the phone is unlocked, whichever way the
            // discretion setting is set. That is what a public version is for: the system shows
            // [setPublicVersion] instead of this notification wherever the phone is locked, and the
            // versions built below draw nothing.
            // One more rule, learned the hard way on a real phone at 17:00 rather than from the docs: a
            // public version that is itself private shows *nothing*. Measured - while an ask was ringing,
            // `dumpsys notification` reported `publicVersion=Notification(... vis=PRIVATE)` and the cover
            // screen held no card at all, so a person with a locked phone had no button to press and no
            // card to tap, whatever the alarm was doing. These copies are therefore marked public: they
            // are the words this app has decided a stranger may read, and a card nobody can see is a
            // card nobody can answer.
            when {
                discreet -> {
                    setVisibility(Notification.VISIBILITY_PRIVATE)
                    setPublicVersion(publicCopy(context, waiting, channel, dayKey))
                }
                picture -> {
                    setVisibility(Notification.VISIBILITY_PRIVATE)
                    setPublicVersion(lockedWords(context, title, body, bigText, channel, dayKey))
                }
                else -> setVisibility(Notification.VISIBILITY_PUBLIC)
            }
        }

    /**
     * What a locked phone shows, and what a paired watch or a desktop mirror shows. Never which
     * medication, never the dose - but it does say that this is Dose and how many doses are waiting,
     * because "Reminder" on a locked screen while something is ringing tells a person nothing. It also
     * carries the buttons: the words here are the ones an outsider is allowed to read, and the answers
     * behind them name nothing, so they are safe on a cover screen.
     */
    private fun publicCopy(
        context: Context,
        waiting: Int?,
        channel: String,
        dayKey: String?,
    ): Notification =
        Notification.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_stat_dose)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setCategory(Notification.CATEGORY_ALARM)
        .setContentTitle(
            if (waiting != null && waiting > 0) {
                context.resources.getQuantityString(R.plurals.locked_waiting, waiting, waiting)
            } else {
                context.getString(R.string.public_reminder)
            },
        )
        .setContentText(context.getString(R.string.locked_hint))
        .apply {
            // The answers go here too, on the copy a locked phone shows. An answer needs no fingerprint:
            // it lands in the working database, which is deliberately not bound to the vault, and is
            // carried into the permanent log at the next unlock. Withholding the buttons from a locked
            // screen is what made a ringing reminder unanswerable, and an unanswerable reminder is a
            // reminder that gets answered falsely.
            if (dayKey != null) {
                setContentIntent(openIntent(context, "open:$dayKey"))
                actions(context, dayKey).forEach { addAction(it) }
            }
        }
        .build()

    /**
     * The other thing a locked phone may be allowed to show: the ask in its own words, because the
     * owner turned discretion off and asked for exactly that - and nothing drawn. The same sentence and
     * the same buttons, here on the cover screen as in the shade; only the photograph of the pills is
     * left out of this copy, so "names on the lock screen" never quietly becomes "my medication on the
     * cover screen, the watch, the car display".
     */
    private fun lockedWords(
        context: Context,
        title: String,
        body: String,
        bigText: String?,
        channel: String,
        dayKey: String?,
    ): Notification = Notification.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_stat_dose)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setContentTitle(title)
        .setContentText(body)
        .setCategory(Notification.CATEGORY_ALARM)
        .apply {
            bigText?.let { setStyle(Notification.BigTextStyle().bigText(it)) }
            // Same reasoning as [publicCopy]: the words are already cleared for a locked screen, so the
            // buttons that act on those words belong on it as well.
            if (dayKey != null) {
                setContentIntent(openIntent(context, "open:$dayKey"))
                actions(context, dayKey).forEach { addAction(it) }
            }
        }
        .build()

    /**
     * The buttons on the ask, in the order the shade will show them.
     *
     * Three is all the system ever shows, so the third seat matters as much as the first two. "Not now"
     * takes it, and it is first rather than last because it is the only one that costs nothing: the
     * person reaching for a button at three in the morning is by definition not in a state to choose
     * carefully, and a design that makes the careless tap the one that writes a verdict is a design that
     * writes verdicts nobody made. Until now the quietest thing available was "Taken all" - which ends
     * the noise by recording that the person answered, when what they did was make it stop.
     *
     * "One by one" held this seat before. Answering doses individually still exists and still needs the
     * fingerprint it has always needed; it is now reached by tapping the card itself, and the silent
     * note [postRest] leaves behind says so in as many words. A fourth action would simply not be
     * drawn, so one of the two had to go, and a shortcut to a screen is worth less at 03:00 than a way
     * to be quiet without lying about having taken something.
     */
    private fun actions(context: Context, dayKey: String): List<Notification.Action> {
        fun action(target: String, label: String): Notification.Action {
            val intent = Intent(context, ActionReceiver::class.java)
                .setAction(target)
                .putExtra(Engine.EX_DAY, dayKey)
            val pi = PendingIntent.getBroadcast(
                context, "$target:$dayKey".hashCode() and 0x7FFFFFFF, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return Notification.Action.Builder(null, label, pi).build()
        }
        return listOf(
            action(Act.NOT_NOW, "Not now"),
            action(Act.TAKEN_ALL, "Taken all"),
            action(Act.SKIP_ALL, "Skip them"),
        )
    }

    private fun openIntent(context: Context, slot: String, fullscreen: Boolean = false): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(MainActivity.EXTRA_FULLSCREEN, fullscreen)
            // Which button was pressed, and for which day. Without this the app opens on whatever
            // screen it was last on, which from the notification looks exactly like a dead button.
            .putExtra(MainActivity.EXTRA_OPEN, slot)
        return PendingIntent.getActivity(
            context, slot.hashCode() and 0x7FFFFFFF, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /** Whether the owner has allowed full-screen alarm notifications. False before API 34. */
    private fun fullScreenAllowed(): Boolean =
        Build.VERSION.SDK_INT >= 34 && runCatching { manager.canUseFullScreenIntent() }.getOrDefault(false)

    /**
     * The same answer, for the Setup screen to say out loud which way the phone has decided.
     *
     * Asked of the system, not remembered, because nothing else gives a straight answer: on this phone
     * `cmd appops get com.local.dose USE_FULL_SCREEN_INTENT` replies "No operations. Default mode:
     * default" - the phone declining to say either way - and the ladder quietly skips the screen-filling
     * ask on rung 3 and above without ever telling anyone why. 2026-11-28: an ask at tier 1 needed no such
     * permission, so which way this went was still unknown when it mattered most.
     */
    fun fullScreenAlertsAllowed(): Boolean = fullScreenAllowed()

    private fun bundleDay(context: Context): String =
        App.active.str(Setting.BUNDLE_DAY, dayKeyOf(System.currentTimeMillis()))
}

/**
 * What one ask is allowed to do to the phone: make a noise, fill the screen, or neither.
 *
 * Taken out of [Notifier.build] so the two decisions can be read side by side and tested without a phone,
 * and because of a trap in the platform: `Notification.Builder.setFullScreenIntent(intent, onlyAlertOnce)`
 * takes the alert-once flag as its second argument and writes it to the **same field** that
 * `setOnlyAlertOnce` writes. The full-screen call comes after it in the chain, so the full-screen call wins.
 *
 * 2026-11-29, found by reading [Notifier.build] line by line: that call passed a literal `true`, so every
 * ask on the loud rung was posted with `onlyAlertOnce = true` on exactly the phones whose owners had
 * granted full-screen alerts. The ladder escalates by reposting over the same notification id
 * (`ID_PROMPT`), and the platform suppresses the sound and vibration of a notification that is *updated*
 * while that flag is set - it does not suppress the first posting of a notification. So what was muted is
 * the climb: once a card from the ladder is on screen, every later rung that reposts over it arrives
 * without noise, on the handsets written for the loud rung. The knocks on the rungs below never reach that
 * line, and a dose whose very first card is the loud one is heard, because nothing with that id was up
 * before it.
 *
 * 2026-11-30, from the owner's own morning: the 10:00 loud ask and the 11:00 reminder were both heard,
 * which is the first-posting case and expected. The earlier write-up of this bug said "the loudest ask was
 * muted" plain out, which was too broad - the part that is muted is a rung after the first, and that is
 * what tomorrow's announced ladder test has to look at. It was invisible in the log either way, because
 * the only sound line this file writes is `sound=silent`, and that line is for the separate cut-off case.
 */
internal data class AskAlert(
    /** True means the phone will not replay its noise for this post, because it is only new words. */
    val onlyAlertOnce: Boolean,
    /** True means this ask asks the phone to fill the screen while it is locked. */
    val fillScreen: Boolean,
)

/**
 * The rule, as the code applies it today.
 *
 * @param tier which rung of the ladder this ask is; the screen is only ever asked from rung 3 up.
 * @param cuttingOff true when this ask would interrupt an ask that is still making its noise, in which
 *                   case this one is deliberately silent and only updates the card.
 * @param fullScreenAllowed whether the phone will let this app fill the screen at all.
 */
internal fun askAlertPolicy(tier: Int, cuttingOff: Boolean, fullScreenAllowed: Boolean): AskAlert {
    val fillScreen = tier >= 3 && fullScreenAllowed
    return AskAlert(onlyAlertOnce = cuttingOff, fillScreen = fillScreen)
}

/** What the ask may say about a volume change, and what it has to put back afterwards. */
internal data class AlarmVolumeMove(
    /** The level to return to when the noise ends, or null when nothing was changed and nothing is owed. */
    val owed: Int?,
    /** The one line the app writes about this, worded to match what actually happened. */
    val line: String,
)

/**
 * Decide what may be claimed about a volume change, from what the phone reports *after* being asked.
 *
 * Taken out of [Notifier.raiseAlarmVolume] so it can be tested without a phone, which is the whole point:
 * on 2026-11-30 the shipped code asked for the alarm slider at maximum, Android ignored the request and
 * logged that itself, and the call came back looking like a success - so the app wrote a line saying it
 * had raised the volume, recorded a level to restore that it had never changed, and seven seconds later
 * logged the put-back too. The person heard a knock at a level they had never chosen, and the log described
 * a thing that had not happened.
 *
 * A phone that will not move the slider is not an error to report loudly: the ask still goes out, at the
 * level the owner's phone is at. What it must not do is claim otherwise.
 *
 * @param was the alarm level before the ask touched it.
 * @param max the top of that slider, and what the ask wanted.
 * @param after what the slider reads now, having been asked.
 */
internal fun alarmVolumeMove(was: Int, max: Int, after: Int): AlarmVolumeMove {
    if (was >= max) {
        return AlarmVolumeMove(null, "alarm volume already at the top ($was of $max) - nothing to raise")
    }
    if (after == was) {
        return AlarmVolumeMove(null,
            "alarm volume stayed where the phone left it ($was of $max) - this Android would not let the " +
                "ask raise it, so this knock plays at that level")
    }
    val reached = after.coerceAtMost(max)
    return AlarmVolumeMove(was,
        "alarm volume raised for the ask: $was -> $reached of $max, and back to $was when the noise ends" +
            if (reached < max) " - short of the $max this ask asked for" else "")
}

