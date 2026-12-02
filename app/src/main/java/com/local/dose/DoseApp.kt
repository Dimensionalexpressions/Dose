package com.local.dose

import android.app.Application
import android.content.Context
import android.os.SystemClock

class DoseApp : Application() {
    override fun onCreate() {
        super.onCreate()
        App.init(this)
    }
}

/**
 * Process-wide container. No DI framework: there are five objects and one process, and every
 * entry point (activity, alarm, boot, screen broadcast, notification button) is a cold start
 * where Application.onCreate has already run.
 */
object App {
    @JvmStatic lateinit var ctx: Context
        private set
    lateinit var active: ActiveStore
        private set
    lateinit var vault: VaultStore
        private set
    lateinit var engine: Engine
        private set

    /** Set if a database could not be opened. Surfaced in Settings instead of dying silently. */
    @Volatile var dbError: String? = null

    /**
     * Until what moment this app stepping out of view is its own doing, and not somebody putting it away.
     *
     * Asking the phone to take a picture of a pill stops this window. It used to re-lock the log on the
     * way out, so the person came back to a fingerprint prompt - and behind it an empty screen, because
     * the lock card replaces the editor they were working in, and the photograph they had just taken was
     * in it, waiting to be saved. That is not a safer app, it is a camera that eats pictures.
     *
     * So [com.local.dose.MainActivity.onStop] skips the re-lock inside this window. It is not a licence
     * to stay open: it is set at the instant the camera is asked, it runs out after two minutes whether
     * the camera ever came back or not, and nothing else sets it. Home, the app switcher, another app
     * and the screen going off all still reach [onStop] outside the window and still lock, exactly as
     * before.
     */
    @Volatile private var stepOutUntil: Long = 0L

    /** Called by the one thing that has to leave: [com.local.dose.PillPhotos] asking the camera app. */
    fun expectCameraTrip() {
        stepOutUntil = SystemClock.elapsedRealtime() + CAMERA_TRIP_MS
    }

    /** Whether this step out of view is the camera's, in which case the log stays open through it. */
    fun inCameraTrip(): Boolean = SystemClock.elapsedRealtime() < stepOutUntil

    /**
     * Withdraws the pass. Called the moment the camera comes back, so that the exception lives exactly
     * as long as the camera is in front of this app and no longer, and also when asking for the camera
     * turned out to be impossible and nothing ever left.
     */
    fun endCameraTrip() {
        stepOutUntil = 0L
    }

    /** Two minutes: long enough to line up a pill, take the shot, and press the tick. */
    private const val CAMERA_TRIP_MS = 120_000L

    fun init(context: Context) {
        if (::ctx.isInitialized) return
        val app = context.applicationContext
        ctx = app
        active = ActiveStore(app)
        vault = VaultStore(app, active)
        engine = Engine(app, active, vault, Lines())
        // Before anything can format a time: the notification text is built on a cold start from a
        // receiver, and it must not fall back to 24-hour for someone whose phone reads 8:30 pm.
        initClock(app, engine.clockMode())
        Notifier.init(app)
        // An ask that turned the alarm volume up, or borrowed the phone's silence, and died mid-tone
        // leaves the slider up or the phone playing everything it had been asked to hold back. First
        // thing after the notifier can be talked to, both debts are checked and paid. See
        // Notifier.reclaimOwedAsk.
        Notifier.reclaimOwedAsk(app)
        // A CSV written for the chooser is a copy of this person's medical history sitting in this
        // app's cache while some other app decides whether to take it. This app cannot know whether it
        // was taken, so it keeps none: whatever the last session left behind is deleted on the next
        // start, before anything can be written.
        runCatching { Export.purgeShare(app) }
    }
}
