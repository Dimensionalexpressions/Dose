package com.local.dose

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.provider.Settings
import android.view.WindowManager
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File

/**
 * The whole app is one activity behind one gate.
 *
 * The gate is biometric **or device credential** rather than biometric-only: the vault key is opened
 * on success, and requiring a finger would make the history unreachable after a restart, with a wet
 * finger, or with a swollen finger - which for a medication log is not an edge case, it is Tuesday.
 *
 * [androidx.biometric] gives us the trusted UI path: the prompt is drawn by the system, in its own
 * process, so nothing here can fake the question or harvest the answer.
 */
class MainActivity : FragmentActivity() {

    private var unlocked by mutableStateOf(false)
    private var gateMessage by mutableStateOf("")
    private var revision by mutableStateOf(0)
    private var asked = false

    /**
     * Whether the alpha terms have been acknowledged. Starts true so the worst case - this code
     * misreading the store - is an app that opens, not an app that will not.
     */
    private var termsSeen by mutableStateOf(true)

    /**
     * True when this launch came from a reminder rather than from the launcher. Kept as state because
     * a reminder can arrive into a running activity through `onNewIntent`, and the terms screen must
     * get out of the way the moment it does.
     */
    private var cameFromReminder by mutableStateOf(false)

    /**
     * True from the instant a Start over has deleted everything until this window is closed.
     *
     * Not saved across recreation on purpose: the screen that follows is a goodbye, and an app that
     * came back to "everything is gone" after a reboot would be describing a deletion the person has
     * already been told about. The honest thing to find after a restart is the terms screen, because
     * there is genuinely nothing left to acknowledge.
     */
    private var wiped by mutableStateOf(false)
    private var wipeFailures by mutableStateOf<List<String>>(emptyList())

    /** Bumped when a notification asks to be shown. DoseRoot switches to Today on each bump. */
    private var focus by mutableStateOf(0)

    /**
     * Dark, light, or whatever the phone is doing - the choice made in Setup, held here because this
     * window is what has to wear it.
     *
     * Compose state rather than a plain field, and read where the colours are decided: the choice lives
     * above the content in the tree, so `refresh()` - which is what every other row on that screen calls
     * - repaints the list under the colours and nothing else. Tapping Night would move the dot and leave
     * the screen exactly as pale as it was, which is the same bug this app already fixed once for a tick
     * that never moved.
     */
    private var themeMode by mutableIntStateOf(Engine.THEME_PHONE)

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Denied is survivable - the alarms still fire and the phone still vibrates through the
        // notification channel being silent, but nothing would be readable, so Settings says so.
        refresh()
    }

    /**
     * What is waiting behind a prompt that is not the ordinary gate: run it, or say why it did not run.
     *
     * The two ways it can fail do not read the same to the person and so get two handlers. There is no
     * credential on this phone to ask for, which is a fact about the device and will still be true in a
     * minute; and the check was started and did not finish, which is a thing that just happened and can
     * be tried again straight away.
     */
    private class Reauthorize(
        val run: () -> Unit,
        val noCredential: (String) -> Unit,
        val backedOut: (String) -> Unit,
    )

    /**
     * A second, sharper use for the one prompt: sending a copy of the log out of this phone, or
     * deleting it. Only ever one action, only in memory, cleared the moment the prompt stops.
     */
    private var pendingAction: Reauthorize? = null

    private val prompt by lazy {
        BiometricPrompt(
        this, ContextCompat.getMainExecutor(this),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                val waiting = pendingAction
                pendingAction = null
                if (waiting != null) {
                    // Proving who you are in order to be allowed to destroy something is not the same
                    // as proving who you are in order to read something. The log is left exactly as it
                    // was; the action decides whether it stays open.
                    waiting.run()
                    return
                }
                unlocked = App.vault.unlock()
                if (!unlocked) gateMessage = App.dbError ?: "The log would not open."
                App.engine.flushIfOpen()
                refresh()
            }

            override fun onAuthenticationFailed() {
                // Wrong finger or unreadable face: the system prompt stays up and invites another try,
                // so an action that is waiting stays waiting rather than being cancelled.
                if (pendingAction == null) gateMessage = "Not recognised. Try again."
            }

            override fun onAuthenticationError(code: Int, message: CharSequence) {
                val waiting = pendingAction
                // Cancelled, timed out, or locked out. Whatever was waiting leaves with the prompt, or
                // the next successful unlock - which may not be this person's - would carry it out.
                pendingAction = null
                if (waiting != null) {
                    // Cancelled, timed out, locked out after too many tries. None of those is the
                    // person saying no to the action, so the wording says the check did not finish
                    // rather than blaming anybody - and says plainly that the data is untouched.
                    waiting.backedOut(message.toString())
                    return
                }
                gateMessage = message.toString()
            }
        },
        )
    }

    // The one thing in this window that reaches for a picture is the test hook two lines below, and the
    // thread warning is switched off for this method so that hook does not fail the build. Being exact
    // about what that does and does not excuse, because "lint was complaining" is not a reason: the
    // warning is correct that this method can reach code asking for a worker thread, and it is blind to
    // two things - that the picture work in the probe is handed to a thread of its own before it runs,
    // and that the first line of `handleDebugExtras` turns down every one of those hooks unless the
    // installed APK carries the debuggable bit, which a build on someone's own phone does not.
    // Neither of those is something a static check can be told, and leaving the error standing would mean
    // a release that always fails its own checks, which is how a genuine one comes to be ignored. Nothing
    // else here is excused: this is `onCreate`, so its own work belongs on the screen thread regardless.
    @SuppressLint("ThreadConstraint")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A full-screen-intent launch arrives while the phone is still locked. Showing over the
        // keyguard is the point; the BiometricPrompt renders on top of the lock screen, so the
        // person can authenticate and answer the reminder without unlocking anything first.
        showOverKeyguard(intent.getBooleanExtra(EXTRA_FULLSCREEN, false))
        // Test hook, debug builds only. Reboots are slow and this phone is someone's only phone, so
        // `adb shell am start -n … --ez rearm 1` re-runs exactly what the boot receiver runs. The
        // gate reads the installed APK's DEBUGGABLE bit instead of BuildConfig, so a release build
        // cannot inherit the hook by forgetting a buildConfig toggle.
        cameFromReminder = intent.getBooleanExtra(EXTRA_FULLSCREEN, false)
        handleDebugExtras(intent)
        handleOpen(intent)
        // The vault handle, not a flag belonging to this window, decides what is drawn. Rotating the
        // phone, switching to dark mode, changing the system font size and splitting the screen all
        // destroy this activity and build another while the app is still in the person's hands; a new
        // instance starting from `unlocked = false` would put the lock card back and ask for the
        // fingerprint for the crime of turning the phone round.
        unlocked = App.vault.isOpen
        termsSeen = App.engine.disclaimerAck().isNotBlank()
        themeMode = App.engine.themeMode()
        dressTheWindow(Look.wantsDark(this, themeMode))
        setContent {
            val dark = when (themeMode) {
                Engine.THEME_LIGHT -> false
                Engine.THEME_DARK -> true
                // The phone's own answer, and asked of Compose rather than of the configuration: inside a
                // composition that is the one that gets watched, so an app left open turns dark when the
                // phone turns dark at sunset, with no help from `recolour`.
                else -> isSystemInDarkTheme()
            }
            MaterialTheme(colorScheme = if (dark) Look.dark() else Look.light()) {
                Surface {
                    // The terms read before the fingerprint, not after: nobody should have to put a
                    // finger down just to be told what they are being asked to accept. The exception is
                    // a launch from a reminder, which always wins - a screen about liability must never
                    // be what stands between a person and a dose they have not taken.
                    when {
                        // After a Start over this is the only screen that can be trusted: every other
                        // one reads stores that have been sealed, so it would show an empty Today and
                        // invite somebody to write into a database that no longer exists.
                        wiped -> ClearedCard(wipeFailures) { startAgain() }
                        !termsSeen && !cameFromReminder -> DisclaimerGate(this) { acceptTerms() }
                        unlocked -> DoseRoot(revision, focus)
                        else -> LockCard(message = gateMessage, onUnlock = { authenticate() })
                    }
                }
            }
        }
        // The prompt is raised from onResume, never from here: the biometric service rejects a
        // caller that is not yet foreground, and the device-credential path recreates this activity,
        // so prompting from onCreate can produce an endless lock screen. asked survives that.
        asked = savedInstanceState?.getBoolean(KEY_ASKED) == true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_ASKED, true)
    }

    /**
     * The tap on the terms screen. Writing it down is the whole point of the screen; the state is read
     * back from the store afterwards rather than assumed, so an unwritable store does not end up with a
     * person inside an app whose own record says they never agreed.
     */
    private fun acceptTerms() {
        App.engine.acknowledgeDisclaimer()
        termsSeen = App.engine.disclaimerAck().isNotBlank()
        // The unlock prompt would normally have been raised already, in onResume, and that ship has
        // sailed for this resume - so ask here, once, now that they are through.
        if (!App.vault.isOpen) {
            asked = true
            authenticate()
        }
    }

    override fun onResume() {
        super.onResume()
        // Re-stated on every resume rather than set once at launch, because this window may have been
        // built by a reminder two hours ago and be reopened now for an ordinary reason.
        showOverKeyguard(cameFromReminder)
        // Nothing has been deleted, so the app still knows how to open the log; a prompt here would be
        // asking for a finger to read a file that is gone.
        if (wiped) return
        // No biometric prompt on top of the terms. Nobody is being asked to prove who they are before
        // they have been told what the app is.
        if (!termsSeen && !cameFromReminder) return
        // Asked again because the lock card is showing, not because a previous window happened to
        // have remembered being unlocked. The database handle is the only honest answer to "is the
        // log open right now"; asking the vault keeps a rebuilt activity from either prompting twice
        // or trusting a flag that outlived the lock.
        if (App.vault.isOpen) {
            unlocked = true
            // The log is open, so the schedule can be read: fill in any dose that should be on today's
            // list and is not - a med added while the app was shut down, or a slot whose alarm went
            // off while the process was dead. Rows only; no alarm is touched here, so this can run on
            // every resume without anybody hearing it.
            App.engine.syncToday()
            refresh()
        } else if (!asked) {
            asked = true
            authenticate()
        }
    }

    /**
     * Re-lock on leaving, not on a timer. The history is the part worth protecting; a timeout in the
     * background is unenforceable anyway (the process can be killed at any moment regardless), while
     * closing the database handle in [onStop] is real: after that, the key is not in this process.
     */
    override fun onStop() {
        super.onStop()
        // A configuration change is not the app being put away. Android stops this activity and
        // starts another one when the phone rotates, when dark mode kicks in at sunset, when the font
        // size changes, and when the screen is split - and locking there meant the log shut itself in
        // the middle of someone's hands, for a reason they could not see. Home, app switch, and
        // screen-off still come here without that flag, and still lock.
        if (isChangingConfigurations) return
        // The reminder moment is over: the app is being put away, and the next time this window is
        // opened it should be an ordinary opening, not one that draws over somebody's lock screen.
        cameFromReminder = false
        // One exception, and a narrow one: this app handing the phone to the camera to photograph a
        // pill. Locking there cost a fingerprint prompt on the way back and, behind it, the editor -
        // times and half-taken photograph - being thrown away for no protection at all. See
        // [App.expectCameraTrip]: the pass is set only by asking for the camera, it is worth two
        // minutes, and it is withdrawn the instant the camera answers. Everything else still comes
        // here and still locks.
        if (App.inCameraTrip()) return
        App.vault.lock()
        unlocked = false
        gateMessage = ""
    }

    /**
     * Whether this window may draw on top of the keyguard, and may turn the screen on to do it.
     *
     * Only the reminder path wants true, and something has to put it back: this activity is `singleTask`
     * and lives for hours, so the window that woke the phone at 07:15 is very likely the same window
     * the person opens from the launcher in the evening. A leaked flag is not harmless - it is the
     * difference between the app waiting behind the PIN and the app appearing the moment the screen is
     * raised.
     */
    private fun showOverKeyguard(show: Boolean) {
        // Both APIs landed in Android 8.1, and this app's floor is 8.0. Calling them straight on Oreo
        // is a NoSuchMethodError, and it happens on the one screen whose whole job is to arrive: a
        // reminder going off would crash instead of waking anybody.
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(show)
            setTurnScreenOn(show)
        } else {
            @Suppress("DEPRECATION")
            val flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            if (show) window.addFlags(flags) else window.clearFlags(flags)
        }
    }

    /**
     * Asks the system, in its own trusted UI, who is holding the phone.
     *
     * With no action waiting this is the ordinary gate, and success opens the vault. With an action it
     * is the confirmation in front of something irreversible - see [reauthorize]. The prompt is
     * deliberately shared rather than built twice: two `BiometricPrompt` instances on one activity is a
     * known way to get a prompt that never dismisses.
     *
     * What happens on the PIN path is worth knowing: allowing `DEVICE_CREDENTIAL` means the system may
     * walk this window through a full stop and rebuild to reach its own credential screen. [pendingAction]
     * is not carried across that, so a person who pays the PIN and comes back finds the app as they left
     * it, button still there, nothing done. That is the correct direction for the mistake to go in: a
     * gesture this app did not see must not delete or send anything.
     */
    private fun authenticate(
        subtitle: String = "Unlock your medication log",
        unavailable: String = "This device has no fingerprint or PIN set, so there is nothing to lock " +
            "the log behind. Set one in system security settings, then reopen Dose.",
        waiting: Reauthorize? = null,
    ) {
        val capability = BiometricManager.from(this)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL)
        if (capability != BiometricManager.BIOMETRIC_SUCCESS) {
            if (waiting == null) gateMessage = unavailable else waiting.noCredential(unavailable)
            return
        }
        pendingAction = waiting
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.app_name))
            .setSubtitle(subtitle)
            // No negative button: with DEVICE_CREDENTIAL allowed the system supplies "Use PIN".
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            .build()
        prompt.authenticate(info)
    }

    /**
     * Prove it is really you, then do [then]. Asked immediately before a file leaves this phone or the
     * log is destroyed, and never satisfied by the unlock that already happened: this window can have
     * been open for an hour on a table with other people round it, which is exactly the situation the
     * prompt exists for.
     *
     * [unavailable] answers a device with no credential to ask for; [refused] answers a person who
     * backed out of the prompt or took too long.
     */
    fun reauthorize(
        why: String,
        unavailable: (String) -> Unit,
        refused: (String) -> Unit,
        then: () -> Unit,
    ) {
        authenticate(
            subtitle = why,
            unavailable = "This device has no fingerprint or PIN set, so there is nothing to check " +
                "this against. Set one in system security settings and try again.",
            waiting = Reauthorize(then, unavailable, refused),
        )
    }

    /**
     * Draws the card that admits the log has been erased, from the Settings screen that asked for it.
     *
     * Not a navigation event - every screen in this window reads from the two databases, and after a
     * Start over there is nothing to read, so the log tabs are not merely empty but meaningless. The
     * flag is checked before any of them is composed. The unlock is dropped as well: there is no vault
     * left to be unlocked *from*, and leaving that state true would be a lie the next screen could
     * still act on.
     */
    fun cleared(failures: List<String>) {
        unlocked = false
        wipeFailures = failures
        wiped = true
    }

    /**
     * Repaints this window after the person chose Follow the phone, Day or Night in Setup.
     *
     * That screen's own refresh cannot do it: it redraws the list, and what changed is the colour of the
     * screen the list is sitting on. So the engine writes the choice down and the window that has to wear
     * it is told here, window background included - a night app that opens with a flash of pale is not a
     * night app, whatever it draws a beat later.
     */
    fun recolour() {
        themeMode = App.engine.themeMode()
        dressTheWindow(Look.wantsDark(this, themeMode))
    }

    /**
     * The two things that have to be set outside the composition for the look chosen to be the look that
     * actually arrives: the background the system paints before Compose has made a first frame, and the
     * colour of the phone's own icons along the top, which on a dark screen have to be pale or the clock
     * up there disappears.
     *
     * The fingerprint box and the shade are drawn by other processes and keep the phone's look; this
     * window's edge is as far as this app's colours reach, and Setup says so.
     */
    private fun dressTheWindow(dark: Boolean) {
        window.setBackgroundDrawable(Look.windowBackground(dark).toDrawable())
        val bars = WindowInsetsControllerCompat(window, window.decorView)
        bars.isAppearanceLightStatusBars = !dark
        bars.isAppearanceLightNavigationBars = !dark
    }

    /**
     * The one button on the cleared card.
     *
     * The task is taken out of recents and then the process is stopped dead. Anything milder leaves a
     * live process holding a keystore key for a database that no longer exists, with [ActiveStore]
     * sealed underneath every screen - so the person would be wandering an app that reads empty and
     * logs write failures that are not failures. This is the rare case where exiting is the honest
     * thing to do, and the card says so before the button is pressed.
     */
    private fun startAgain() {
        finishAndRemoveTask()
        Log.i("dose.engine", "Start over: closing this process so that nothing can write back to disk.")
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    /** Bumping this is the whole refresh story: every screen is `remember`ed off it. */
    private fun refresh() {
        revision++
        askPermissionsIfNeeded()
    }

    private fun askPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /**
     * `--es level soft|firm|insistent`, and no change at all when the extra is absent or unreadable: a
     * probe that quietly defaulted to one level would leave somebody's phone set to a knock they never
     * chose, which is the sort of thing a debug hook must not do to a real medication record.
     */
    private fun applyKnockLevel(i: Intent) {
        val word = i.getStringExtra(EXTRA_LEVEL) ?: return
        val value = when (word.lowercase()) {
            "soft" -> Engine.KNOCK_SOFT
            "firm" -> Engine.KNOCK_FIRM
            "insistent" -> Engine.KNOCK_INSISTENT
            else -> null
        }
        if (value == null) {
            Log.w("dose.engine", "unknown knock level '$word' - the setting stays where it was")
            return
        }
        App.engine.setKnockLevel(value)
        Log.i("dose.engine", "knock level set to '$word' by probe")
    }

    /**
     * Debug builds only, driven by `adb shell am start -n com.local.dose.debug/com.local.dose.MainActivity
     * --es test wake`. Both onCreate and onNewIntent call it: `am start` against an already-running
     * activity delivers to onNewIntent and never touches onCreate, which is exactly the path a test
     * harness takes. Production behaviour is unchanged - the extras are absent and the whole block is
     * skipped outside a debuggable build. One of them, `shot`, decodes a picture, which is why the thread
     * warning is switched off at `onCreate`; the reason and the limits of that are written out there.
     */
    private fun handleDebugExtras(i: Intent) {
        // Worth one line every launch of a debug build: when a test hook appears to do nothing, the
        // answer is either the extra never arrived or the gate refused it, and those look identical
        // from outside.
        val dbg = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        Log.i("dose.engine", "debug extras: test=${i.getStringExtra(EXTRA_TEST)} " +
            "rearm=${i.getBooleanExtra(EXTRA_REARM, false)} debuggable=$dbg")
        if (!dbg) return
        if (i.getBooleanExtra(EXTRA_REARM, false)) App.engine.reArmAll()
        when (i.getStringExtra(EXTRA_TEST)) {
            "wake" -> App.engine.debugArmWakePrompt(45_000L)
            "clear" -> App.engine.debugClearWakePrompt()
            // "--es test tone" makes a sound and shows what the voice on this phone says at the first
            // knock; --ei tier N moves down the ladder, --ei tone N chooses the voice first, so both
            // pools can be read out from a phone nobody is holding.
            "tone" -> {
                if (i.hasExtra(EXTRA_TONE)) App.engine.setTone(i.getIntExtra(EXTRA_TONE, 0))
                applyKnockLevel(i)
                App.engine.preview(i.getIntExtra(EXTRA_TIER, 1))
            }
            // `--es test knock --es level soft|firm|insistent` sets a knock and asks once, at the first
            // rung. Judging a knock means hearing it against the other two, so the phone has to be able to
            // produce each one without anybody holding it - and the log line says which one was in use,
            // because "it was too quiet" is unanswerable three days later otherwise.
            "knock" -> {
                applyKnockLevel(i)
                App.engine.preview(1)
            }
            // Silent and total: every voice at every rung, printed. The ladder is the part of this that
            // nobody can proofread in advance, so it gets proofread on demand instead. With --ei tone N
            // it switches voice first, which is how you read a ladder through on someone else's phone
            // and leave the setting exactly where you found it, without making it sing.
            "lines" -> {
                if (i.hasExtra(EXTRA_TONE)) App.engine.setTone(i.getIntExtra(EXTRA_TONE, 0))
                // Every rung there is, not the first four: the complaint was that the ladder stopped
                // escalating, and a sample capped where the old build capped cannot show that it now
                // keeps going. Still silent - this prints words, it does not post anything.
                for (t in 0..2) for (k in 1..App.engine.maxTier())
                    Log.i("dose.engine", "voice $t ask $k: ${App.engine.toneSample(t, k)}")
                Log.i("dose.engine", "this phone is set to voice ${App.engine.tone()}")
            }
            // Firing the real wake ask is the only way to see what an ask actually looks like on a real
            // phone. It is also the probe that leaves marks: on a day whose wake bundle has not happened
            // yet, the prompt "fires at its own moment", so the slots it creates are stamped with the
            // instant it ran. Left alone they sit on the real person's real day and close as missed doses
            // of pills that were never due. So the probe remembers what the day held before it fired and
            // takes back, afterwards, only the slots it invented and nobody has answered - which is what
            // makes it safe to run on a phone that is somebody's actual medication record.
            "prompt" -> {
                val dayKey = dayKeyOf(System.currentTimeMillis())
                val before = App.active.due(dayKey).mapTo(mutableSetOf()) { "${it.medId}@${it.dueAt}" }
                App.engine.debugFireNow()
                val invented = App.active.due(dayKey).filter {
                    it.state == State.PENDING && "${it.medId}@${it.dueAt}" !in before
                }
                val gone = invented.count { App.active.dropUnaskedRow(it.medId, it.dueAt) }
                if (invented.isNotEmpty()) {
                    Log.i("dose.engine", "prompt probe: it invented ${invented.size} slot(s) stamped at " +
                        "${java.time.Instant.ofEpochMilli(System.currentTimeMillis()).atZone(zone()).toLocalTime()} " +
                        "and $gone of them came back off, so the day is left holding what it held before")
                }
            }
            "quiet" -> Notifier.postQuiet(App.ctx, "Dose can reach you", "Notifications are arriving.")
            // Both of these exist so a complaint reported from a phone that is not in front of me can
            // be answered with what the app actually has, instead of a guess about it.
            "err" -> Log.i("dose.engine", "recorded failure: ${App.engine.lastFailure()}")
            // "the pill photos are not working" - answered from the phone itself, in one line, without
            // needing anybody's medication and without waiting for a camera round trip. It writes three
            // bytes under a medication id that cannot exist and deletes them again in the same breath,
            // so the store is left exactly as it was found. What it proves is the thing that is actually
            // in doubt when photos silently do nothing: that the pictures table exists in the store a
            // reminder reads, and that a write, a read, a picture being carried from one time to
            // another and a deletion all go through - every bit of it under a medication id that cannot
            // exist, and every bit of it undone again before the line is logged.
            "photos" -> {
                val scratch = 900_000_001L
                App.active.setPhoto(scratch, 1, byteArrayOf(1, 2, 3))
                val back = App.active.photo(scratch, 1)?.size
                App.active.deletePhoto(scratch, 1)
                // Carrying a picture along with a time that has been moved is proved here as well,
                // because that is the part a person cannot see going wrong until a reminder is showing
                // somebody else's pills. Two moves in one Save - 8 -> 9 and 9 -> 10 - which is exactly
                // what pressing Save after shifting a whole afternoon looks like. Each picture has to
                // finish beside the time it was taken for; the single-byte values below say which pill
                // is where, so a mix-up is readable straight off the log.
                val eight = 8 * 60 + 1
                val nine = 9 * 60 + 1
                val ten = 10 * 60 + 1
                App.active.setPhoto(scratch, eight, byteArrayOf(8))
                App.active.setPhoto(scratch, nine, byteArrayOf(9))
                PhotoEdit(-1, null, emptyList(), listOf(eight to nine, nine to ten)).apply(scratch)
                val atEight = App.active.photo(scratch, eight)?.firstOrNull()
                val atNine = App.active.photo(scratch, nine)?.firstOrNull()
                val atTen = App.active.photo(scratch, ten)?.firstOrNull()
                // And taking a picture away takes that one away, the time it belongs to untouched.
                PhotoEdit(nine, null, listOf(nine, ten)).apply(scratch)
                val leftNine = App.active.photo(scratch, nine)?.firstOrNull()
                val leftTen = App.active.photo(scratch, ten)?.firstOrNull()
                Log.i(
                    "dose.engine",
                    "photos: wrote 3 bytes, read back $back, cleared again. Two times moved in one " +
                        "save: 8am=$atEight, 9am=$atNine, 10am=$atTen (want null, 8, 9). After removing " +
                        "the picture on 9am: 9am=$leftNine, 10am=$leftTen (want null, null). " +
                        "Recorded failure: ${App.engine.lastFailure()}"
                )
            }
            // The promise about photographs that a screen cannot show either way: that the camera's own
            // file is never kept, only a smaller picture made out of it, with the coordinates the shot was
            // taken at thrown away along with the rest of the camera's notes. So this one is settled with
            // numbers. It makes a stand-in for a file a phone camera has just written - 320x120 pixels,
            // with a note saying it has to be shown turned by 90 degrees, and with a pair of coordinates
            // written into it - and sends it into the store by both roads. The ordinary road, where this
            // app has had its turn at the file first. And the road that used to be open: Save arriving
            // while what is in the draft is still the camera's frame, run exactly as the button runs it
            // and with nothing prepared beforehand. The answers then read against each other. What has to
            // come back both times is the small plain picture: fewer bytes than the camera wrote,
            // 120x320 rather than 320x120 because the turning has been put into the pixels instead of left
            // as a note somebody else is trusted to obey, and no coordinates anybody could read out.
            //
            // No camera, nobody's medication and no fingerprint: the picture is drawn rather than taken,
            // so what it should measure is known before the test runs instead of depending on whatever
            // camera app is installed here. The medication id cannot exist, and the two pictures and both
            // files are gone before the line is logged.
            //
            // And it runs on a thread of its own, for the same reason the app keeps picture work off the
            // tap everywhere else: everything in here is decoding a picture, and lint - rightly, since
            // every other road into that code goes through a background dispatcher - refuses to let the
            // screen be the one calling it. So the answer arrives a moment after the command rather than
            // in the middle of it, which is all a test of bytes can afford to be.
            "shot" -> Thread({
                val scratch = 900_000_003L
                val fileA = File(cacheDir, "dose-probe-shot-a.jpg")
                val fileB = File(cacheDir, "dose-probe-shot-b.jpg")
                val madeA = runCatching { DebugPill.cameraFile(fileA) }.getOrNull()
                val madeB = runCatching { DebugPill.cameraFile(fileB) }.getOrNull()
                if (madeA == null || madeB == null) {
                    Log.i("dose.engine", "shot probe: nothing was measured - this build carried no " +
                        "stand-in camera picture, which is a build with no test picture to look at")
                } else {
                    val camera = DebugPill.describeStored(runCatching { fileA.readBytes() }.getOrNull())
                    val morning = PillPhotos.slotOf(7 * 60)
                    runCatching {
                        PillPhotos.writePrepared(fileA)
                        PhotoEdit(PillPhotos.MED_SLOT, fileA.absolutePath, emptyList()).apply(scratch)
                        val ordinaryRoad =
                            DebugPill.describeStored(App.active.photo(scratch, PillPhotos.MED_SLOT))
                        PhotoEdit(morning, fileB.absolutePath, emptyList()).apply(scratch)
                        val earlySave = DebugPill.describeStored(App.active.photo(scratch, morning))
                        val leftBehind = listOf(fileA, fileB).count { it.exists() }
                        App.active.deletePhoto(scratch, PillPhotos.MED_SLOT)
                        App.active.deletePhoto(scratch, morning)
                        Log.i("dose.engine", "shot probe: what a camera writes: $camera. Kept, by the " +
                            "ordinary road: $ordinaryRoad. Kept, when Save came before that picture could " +
                            "be made: $earlySave. Camera files still on the phone afterwards: $leftBehind " +
                            "(want 0). Recorded failure: ${App.engine.lastFailure()}")
                    }.onFailure {
                        runCatching { fileA.delete() }
                        runCatching { fileB.delete() }
                        App.active.deletePhoto(scratch, PillPhotos.MED_SLOT)
                        App.active.deletePhoto(scratch, morning)
                        Log.e("dose.engine", "shot probe: did not finish - ${it::class.simpleName} " +
                            "${it.message}. Recorded failure: ${App.engine.lastFailure()}")
                    }
                }
            }, "dose-shot-probe").start()
            // Does the export door open, answered without anybody's medication and without showing a
            // file to any app. The one thing about this route that cannot be settled by reading the
            // code is whether the provider authority and the configured paths agree with each other, so
            // this writes a pair of invented lines into the private send folder, asks for an address for
            // them, and says whether the provider recognised the folder. Whatever it makes is deleted by
            // the same purge that runs at every start. Logged under the engine tag like every other
            // probe, so the usual one-line dump catches it.
            "export" -> Log.i("dose.engine", "export probe: ${Export.debugCheckSharePath(this)}")
            // The picture in the reminder, proved on this phone without anybody's medication. What is
            // in doubt is not the store - `photos` above settles that - it is two things nobody can
            // see without a screen: that the notification system draws a picture of a pill beside the
            // ask at all, and what a locked phone is left holding once the picture has been taken off
            // it. So this posts the ask with a picture, under a medication id that cannot exist, and
            // deletes the scratch row again before the line is logged. The picture comes from
            // DebugPill, which is in the debug build only and is a tablet drawn by hand rather than a
            // photograph:
            // unmistakably not anyone's real pills, which matters as soon as a screenshot of it ends up
            // in a bug report. Reading it and decoding it is the same pair of calls a real reminder
            // makes, so this probe exercises the path rather than a drawing of the path.
            "pill" -> {
                val scratch = 900_000_002L
                val id: Int? = DebugPill.raw
                val bytes = id?.let { rid ->
                    runCatching { App.ctx.resources.openRawResource(rid).use { it.readBytes() } }.getOrNull()
                }
                if (bytes == null) {
                    Log.i("dose.engine", "pill probe: there is no drawn test picture in this build - " +
                        "only a debug build carries one, and this said it found none")
                } else {
                    App.active.setPhoto(scratch, PillPhotos.MED_SLOT, bytes)
                    // The same lookup a reminder makes, asked of a dose that has no picture of its own:
                    // 8:15 must fall back to the medication's.
                    val found = App.active.photoFor(scratch, 8 * 60 + 15)?.size
                    // Discretion left exactly as it ships - on - because the question this answers is
                    // what a locked phone shows, and that question has a different answer for every
                    // setting.
                    Notifier.postPrompt(
                        context = App.ctx,
                        title = "Dose - one dose waiting",
                        body = "Test reminder. This picture was drawn by the app, not taken by anybody.",
                        medNames = listOf("zzq test pill"),
                        tier = 1,
                        discreet = true,
                        photo = bytes,
                    )
                    App.active.deletePhoto(scratch, PillPhotos.MED_SLOT)
                    Log.i(
                        "dose.engine",
                        "pill probe: picture is ${bytes.size} bytes, photoFor found $found through " +
                            "the medication's own picture, ask posted with it, scratch row removed. " +
                            "Recorded failure: ${App.engine.lastFailure()}"
                    )
                }
            }
            "sound" -> Log.i("dose.engine", "reminder sound: ${App.engine.soundUri()}")
            // Every slot the phone believes today holds, in words, read-only. "the list looks wrong" is
            // answerable from nothing else: `audit` prints rules and `next` prints intentions, this is
            // the day itself. Yesterday comes with it, because a day that will not close shows up as
            // slots carried into today and that is only visible from both days at once.
            "rows" -> {
                val now = System.currentTimeMillis()
                listOf(dayKeyOf(now), dayKeyOf(now - 86_400_000L)).distinct().forEach { k ->
                    val rows = App.active.due(k)
                    Log.i("dose.engine", "rows $k: ${rows.size} slot(s), " +
                        "${rows.count { it.state == State.PENDING }} still open")
                    rows.forEach { r ->
                        val at = java.time.Instant.ofEpochMilli(r.dueAt).atZone(zone())
                        Log.i(
                            "dose.engine",
                            "  $k ${r.medName}: ${fmtHourMinute(at.hour, at.minute)} " +
                                (if (r.dueAt <= now) "already past, " else "still to come, ") +
                                "${r.kind}, ${r.state}, asked ${r.promptCount} time(s)"
                        )
                    }
                }
            }
            // Slots that exist purely because a debug probe fired the wake prompt in the small hours.
            // Such a slot is stamped with the instant the probe ran, and whoever is trying to silence
            // the noise it posted often answers it on the way - so the day ends up holding doses of
            // somebody's real medication, taken at 1am, that were never due. They are not his doses and
            // not this day's, so they come off: out of the mirror and out of the permanent record
            // together, never one without the other. Taking back the answer instead would leave a dose
            // nobody can answer for the day to close as missed, which trades one wrong number for
            // another. Run without `confirm` first - it prints the list and changes nothing.
            "phantoms" -> {
                val day = today()
                val dayKey = dayKeyOfDay(day)
                val from = startOfDay(day)
                val until = day.atStartOfDay(zone()).plusHours(6).toInstant().toEpochMilli()
                val window = LongRange(from, until - 1)
                fun clock(at: Long): String =
                    java.time.Instant.ofEpochMilli(at).atZone(zone()).toLocalTime().toString()
                val hits = App.active.due(dayKey).filter { r ->
                    r.kind == Kind.WAKE && r.dueAt in window &&
                        r.answeredAt != null && r.answeredAt in window
                }
                Log.i(
                    "dose.engine",
                    "phantoms: ${hits.size} slot(s) on $dayKey stamped AND answered between midnight " +
                        "and 6 am - the small hours, when nothing of his is due"
                )
                hits.forEach { r ->
                    Log.i(
                        "dose.engine",
                        "  ${r.medName}: stamped ${clock(r.dueAt)}, answered ${clock(r.answeredAt ?: r.dueAt)} " +
                            "as ${r.state}"
                    )
                }
                when {
                    hits.isEmpty() -> Log.i("dose.engine", "phantoms: the day is clean")
                    !i.getBooleanExtra(EXTRA_CONFIRM, false) ->
                        Log.i("dose.engine", "phantoms: nothing deleted. Send it again with " +
                            "--ez confirm true once that list has been read - it takes them out of the " +
                            "encrypted log as well as off Today")
                    else -> {
                        val open = App.vault.isOpen
                        hits.forEach { r ->
                            val gone = App.active.dropRow(r.medId, r.dueAt)
                            if (open) App.vault.deleteDueRow(r.medId, r.dueAt)
                            Log.i("dose.engine", "  ${r.medName} at ${clock(r.dueAt)}: off Today=$gone, " +
                                if (open) "out of the log" else "STILL IN THE LOG - vault was shut")
                        }
                        if (!open) Log.i("dose.engine", "phantoms: the vault was shut, so the permanent " +
                            "record still holds these - unlock the app and run it again with confirm")
                        Log.i("dose.engine", "phantoms: ${App.active.due(dayKey).size} slot(s) left on " +
                            "$dayKey. Recorded failure: ${App.engine.lastFailure()}")
                    }
                }
            }
            // "why did that day not alert" should be answerable from the log, not from the source.
            "days" -> App.engine.dayPlan().forEach { Log.i("dose.engine", "plan: $it") }
            // "are you still going to ask me, and when" - answered from the device. Reads nothing out
            // of the vault, writes nothing, so it is safe to run while the person is watching.
            "next" -> App.engine.debugNextAsks().forEach { Log.i("dose.engine", "next: $it") }
            // Not read-only, unlike its neighbours: it makes one real ask, at the rung a ladder that was
            // already running should have been at. The sound it makes is the measurement, so this one is
            // sent at a phone that can be heard.
            "join" -> App.engine.debugLadderJoin().forEach { Log.i("dose.engine", it) }
            // Not read-only either, but the only thing it touches is how this app is drawn - no dose, no
            // record, no alarm. `--es test theme --es look night`. It exists because dark defaults on a
            // real phone are not the same question as dark defaults in my head: the fixed colours in this
            // app, the status icons, the first frame of the window, all of them are only answerable by
            // looking, and looking should not need somebody's thumb on a radio button at 3 am.
            "theme" -> {
                val chosen = when (i.getStringExtra(EXTRA_LOOK)?.lowercase()?.trim()) {
                    "day", "light", "pale" -> Engine.THEME_LIGHT
                    "night", "dark" -> Engine.THEME_DARK
                    "phone", "follow", "auto" -> Engine.THEME_PHONE
                    else -> null
                }
                if (chosen == null) {
                    // Asked of the engine, not of the field this window is holding: a probe arrives in
                    // onCreate, before anything has been copied out of the store, and printing the field
                    // here would report the default as if it were the person's choice.
                    Log.i("dose.engine", "theme: drawing " + Look.name(App.engine.themeMode()) +
                        "; the phone itself is " + (if (Look.systemIsDark(this)) "dark" else "light") +
                        " - say which to draw with --es test theme --es look day|night|phone")
                } else {
                    App.engine.setThemeMode(chosen)
                    recolour()
                    Log.i("dose.engine", "theme: now drawing " + Look.name(chosen) + "; the phone itself is " +
                        (if (Look.systemIsDark(this)) "dark" else "light") + ". This window only - the " +
                        "shade, the fingerprint box and every other app keep the phone's own look.")
                }
            }
            // Read-only, for the same reason as `undo` being written to put things back: it never edits
            // the record it is looking at.
            "oldlines" -> App.engine.debugOrphanLog().forEach { Log.i("dose.engine", it) }
            "audit" -> App.engine.scheduleAudit().forEach { Log.i("dose.engine", it) }
            // "I answered by mistake and cannot get it back" - answered from the log, at both stores,
            // from the same phone, instead of from somebody re-reading the write paths at 2am.
            "undo" -> App.engine.debugUndoProbe().forEach { Log.i("dose.engine", it) }
            // "my dosage is daily" - said once, applied once, to every reminder there is. It goes in
            // through the same vault write the day picker uses, so it mirrors and re-arms like any
            // edit the person made themselves, and says so in the log.
            "daily" -> if (!App.vault.isOpen) {
                Log.i("dose.engine", "daily: the vault is shut until you unlock - open the app, " +
                    "then send it again")
            } else {
                val anchor = today().toEpochDay()
                App.vault.schedules().forEach {
                    App.vault.updateSchedule(
                        it.copy(
                            weekdays = Schedule.ALL_DAYS,
                            everyDays = 1,
                            enabled = true,
                            anchorDay = anchor,
                        )
                    )
                }
                App.engine.reArmAll()
                Log.i("dose.engine", "daily: every reminder set to every day, days on, from " +
                    dayKeyOfDay(today()))
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        cameFromReminder = intent.getBooleanExtra(EXTRA_FULLSCREEN, false)
        handleDebugExtras(intent)
        handleOpen(intent)
    }

    /**
     * A tap on a notification button. When the app is already open nothing here reaches onCreate, so
     * without this the tap visibly does nothing - and a reminder button that does nothing is worse
     * than no button, because the person then stops trusting the ones that do work.
     */
    private fun handleOpen(i: Intent) {
        val slot = i.getStringExtra(EXTRA_OPEN) ?: return
        Log.i("dose.engine", "notification opened the app: $slot")
        // Tapping the card is the gesture somebody makes when something is screaming at them, and until
        // now that gesture left the screaming running: opening the app is not an answer, so the tone went
        // on playing while they unlocked and read. The noise ends with the tap, the ask stays in the
        // shade and on Today, and nothing is recorded - the same promise screen-on makes.
        Notifier.stopSounding(App.ctx)
        focus++
        refresh()
    }

    companion object {
        /** Set when the notification's full-screen intent launched this. */
        const val EXTRA_FULLSCREEN = "fullscreen"

        /**
         * Which route out of the notification launched this: `open:<day>`, `full:<day>`, `quiet`. The
         * day it names is the one the Today screen should be showing, and tapping the card - rather than
         * any button on it - is how a person gets to the doses themselves.
         */
        const val EXTRA_OPEN = "open"

        private const val KEY_ASKED = "asked"

        /** Debug builds only: re-run the boot re-arm synchronously. */
        const val EXTRA_REARM = "rearm"

        /** Debug builds only: the value chooses a probe - see the `when` that reads it, and Engine. */
        const val EXTRA_TEST = "test"

        /** Debug builds only, with test=tone: which voice to switch to before showing one. */
        const val EXTRA_TONE = "tone"

        /** Debug builds only, with test=tone: which rung of the ladder to show. */
        const val EXTRA_TIER = "tier"

        /** `soft`, `firm` or `insistent`: how hard the first ask knocks. Debug probes only. */
        const val EXTRA_LEVEL = "level"

        /** `day`, `night` or `phone`: what this app should draw, with test=theme. Debug probes only. */
        const val EXTRA_LOOK = "look"

        /**
         * Debug builds only, with test=phantoms: the go-ahead to delete. Without it that probe prints
         * what it found and lays a hand on nothing, so the destructive half always follows a read of
         * the list it is about to act on.
         */
        const val EXTRA_CONFIRM = "confirm"
    }
}

/**
 * Which window owns the biometric prompt, given whatever Compose happens to be holding.
 *
 * Compose hands out a context that may be wrapped several times, so asking it directly for an activity
 * is a coin toss; walking the wrappers is not. Null means the answer genuinely is not [MainActivity],
 * and every caller treats that as "do not do the irreversible thing", never as "skip the check".
 */
internal fun Context.doseActivity(): MainActivity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is MainActivity) return c
        c = c.baseContext
    }
    return this as? MainActivity
}

/**
 * What to tell somebody who started a check and did not finish it.
 *
 * The system's own words travel with the sentence because they are worth telling apart - backing out,
 * timing out and being locked out after too many tries are different problems with different next steps
 * - but the system has no idea what was riding on the check, and in this app that is the half that
 * matters: nothing was deleted, nothing was sent. [done] is the past participle of the ask, "deleted"
 * or "sent".
 */
internal fun checkNotFinished(done: String, systemSaid: String): String {
    val said = systemSaid.trim().removeSuffix(".")
    return "The check did not finish, so nothing was $done" + (if (said.isEmpty()) "." else " ($said).")
}

internal fun securitySettingsIntent(): Intent =
    Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
