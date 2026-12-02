package com.local.dose

/**
 * Every answer to one question - **how long is this ask going to be making a noise** - in one place.
 *
 * The reason this file exists is a measurement, not a theory. On the owner's phone on 2026-11-28, in his
 * own `logcat`, three callers each kept their own arithmetic for that question and they disagreed:
 *
 *  - the real ask asked the phone how long the chosen tone was (`loud ask tone measured at 6714ms`) and
 *    allowed that much time;
 *  - the Setup preview of that same tone allowed a flat twenty seconds instead, so the alarm slider was
 *    left at maximum for **20 518 ms** (raised 16:26:46.879, returned 16:27:07.397) while the sound it was
 *    previewing had been stopped after three seconds - seventeen seconds of silence at full alarm volume,
 *    on a phone whose own alarm clock goes off at 00:00;
 *  - and the sound itself was cut off at a hardcoded three seconds, whatever it was: the tone on that
 *    phone is 6 714 ms, so the button called "Hear it" played less than half of the ask it was offered
 *    as a trial of.
 *
 * So the numbers live here now, derived from the length of the sound rather than guessed per-caller. The
 * tests in `app/src/test/java/com/local/dose/AskSoundTest.kt` are the reason they cannot quietly drift
 * apart again - this app had no automated tests at all until these numbers were measured off a real
 * handset, which is how three of them disagreed in the first place.
 *
 * Nothing in here touches Android: it takes numbers and returns numbers, which is what makes it testable
 * without a phone. The measuring is done by the caller (`Notifier`) and by the phone.
 */
internal object AskSound {

    /** The longest knock is about a second and a half; rounded up, and shared by all three rungs. */
    const val KNOCK_MS = 2_000L

    /**
     * What the loud ask is allowed for its tone when the phone will not say how long the sound it was
     * given actually is. Ten seconds of tone was measured on the phone this was written on, so this is
     * too long rather than too short: the failure this exists to prevent is cutting an ask short, and a
     * window that overshoots only ever leaves a knock to the next rung.
     */
    const val LOUD_ASK_MS = 20_000L

    /** A little room at the end, so a knock never lands in the pause between a tone and its own turn. */
    const val SOUND_MARGIN_MS = 500L

    /**
     * What a preview used to stop its own sound at, from the first version of this app until 2026-11-28:
     * three seconds, regardless of what was being played. Nothing uses it any more. It stays because the
     * release notes and the tests quote the number, and a history that has been edited is not a history.
     */
    const val PREVIEW_CLIP_MS = 3_000L

    /**
     * How long the loud ask is to be treated as busy making a noise.
     *
     * [toneLengthMs] is the length of the chosen tone as the phone reported it, or `null` when there is no
     * chosen tone at all - which means the loud ask is playing one of the knocks and cannot be busy for
     * longer than a knock is - or `0` when a tone was chosen but the phone would not say how long it is,
     * which is where [LOUD_ASK_MS] earns its keep. [buzzSumMs] is the length of the vibration pattern:
     * an ask is still busy while it is buzzing even if its tone is shorter than that.
     */
    fun loudWindowMs(toneLengthMs: Long?, buzzSumMs: Long): Long = when {
        toneLengthMs == null -> KNOCK_MS + SOUND_MARGIN_MS
        toneLengthMs > 0L -> maxOf(toneLengthMs, buzzSumMs) + SOUND_MARGIN_MS
        else -> maxOf(LOUD_ASK_MS, buzzSumMs) + SOUND_MARGIN_MS
    }

    /** How long a rung of the ladder that knocks is busy for: the knock, plus the margin. */
    fun knockWindowMs(): Long = KNOCK_MS + SOUND_MARGIN_MS

    /**
     * When the borrowed alarm volume - and any borrowed silence - goes back, measured from the moment the
     * ask went up. Restoring the instant the notification is posted would turn the ask back down while it
     * is still playing, because stream volume is applied live and the 14:50 recording on the owner's
     * handset shows the player running a full second after the post. So: the window the sound was allowed,
     * plus the margin, and nothing else. This is one rule for the real ask and for every preview, which
     * is the whole point: a preview whose window is not the ask's window is not a preview of the ask.
     */
    fun restoreDelayMs(windowMs: Long): Long = windowMs + SOUND_MARGIN_MS

    /** The preview of a knock: same rule as a real knock ask, so the same delay it would get. */
    fun previewKnockRestoreDelayMs(): Long = restoreDelayMs(knockWindowMs())

    /**
     * How long a preview of the owner's own tone holds the borrowed alarm volume: the window the ask itself
     * would be allowed for that sound, plus the margin a restore is owed. Asked of [loudWindowMs], the one
     * function the ask is asked - so a preview cannot drift away from the thing it is a preview of, which
     * is exactly what the 20 518 ms in this file's header was.
     *
     * [toneLengthMs] is null when no tone has been chosen, which means the loud ask is knocking and the
     * preview is a knock too: two and a half seconds, not twenty.
     */
    fun previewToneRestoreDelayMs(toneLengthMs: Long?, buzzSumMs: Long): Long =
        restoreDelayMs(loudWindowMs(toneLengthMs, buzzSumMs))

    /**
     * How long a preview is allowed to play before the app stops it: all of the sound it is a preview of,
     * and never past the end of the window the ask it previews would have borrowed the volume for.
     *
     * Until 2026-11-28 this returned [PREVIEW_CLIP_MS] regardless, so the button that offers a person a
     * trial of the noise they are meant to wake to played three seconds of a sound of six and a half.
     * Where the phone will not size the sound - [toneLengthMs] of 0 - the fallback is the ask's own
     * allowance: a guess is allowed to be too long and is not allowed to be too short.
     */
    fun clipMs(toneLengthMs: Long?, buzzSumMs: Long): Long {
        val wholeSound = when {
            toneLengthMs == null -> knockWindowMs()
            toneLengthMs > 0L -> toneLengthMs + SOUND_MARGIN_MS
            else -> LOUD_ASK_MS
        }
        return minOf(loudWindowMs(toneLengthMs, buzzSumMs), wholeSound)
    }

    /**
     * When a restore is due, given whether one is already standing.
     *
     * One restore is ever owed - one volume was raised, one silence was lifted, one put-back returns both.
     * So an overlapping ask or preview may only ever move that due time **later**, never sooner: the second
     * sound to borrow the volume needs it for at least as long as the first, and a due time that moves
     * earlier hands the phone back its own volume while a sound is still playing on the borrowed one.
     *
     * Until 2026-11-28 this ignored the pending window and returned the new one, and the owner's log says
     * so four times in three seconds: `alarm volume already at the top (7 of 7) - nothing to raise` at
     * 16:26:38, 39, 39 and 40, with a debt of 4 standing from 16:26:36.
     *
     * A pending due time already in the past is not extended: that restore is overdue and will run when the
     * looper next gets to it, and the new window is the one that matters from now.
     */
    fun restoreDueMs(nowMs: Long, pendingDueMs: Long?, newDueMs: Long): Long =
        if (pendingDueMs == null || pendingDueMs <= nowMs) newDueMs else maxOf(pendingDueMs, newDueMs)
}
