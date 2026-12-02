package com.local.dose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The arithmetic of how long a Dose ask is busy making a noise.
 *
 * Read this file as a record, not only as a test. Every number quoted below is a number the app produced
 * on the owner's Pixel on 2026-11-28, from his own `logcat`, not a number anyone decided. Three of them
 * were wrong, and each of the three is written down here twice: the number the app made then, in the
 * comment, beside the number it makes now.
 *
 * The tone measured on that phone is 6 714 ms (`loud ask tone measured at 6714ms`). That is the sound the
 * owner chose as his ask, so it is the sound every one of these windows is about.
 */
class AskSoundTest {

    /** The length of the vibration pattern the loud ask channel is built with, in milliseconds. */
    private val buzzSumMs = 4_700L

    /**
     * What the real ask does, and does correctly. Measured end to end on 2026-11-28: an ask was posted at
     * 16:26:15.948 and its volume returned at 16:26:23.097, which is 7 149 ms - the 7 214 ms this rule
     * produces, less the few milliseconds between the measurement and the log line.
     */
    @Test
    fun `a real ask is allowed the tone it was given, or the buzz, whichever is longer`() {
        assertEquals(7_214L, AskSound.loudWindowMs(toneLengthMs = 6_714L, buzzSumMs = buzzSumMs))
        assertEquals(2_500L, AskSound.loudWindowMs(toneLengthMs = null, buzzSumMs = buzzSumMs))
        assertEquals(20_500L, AskSound.loudWindowMs(toneLengthMs = 0L, buzzSumMs = buzzSumMs))
        assertEquals(5_200L, AskSound.loudWindowMs(toneLengthMs = 1_000L, buzzSumMs = buzzSumMs))
    }

    @Test
    fun `a restore is owed a margin after the window it belongs to`() {
        assertEquals(7_714L, AskSound.restoreDelayMs(7_214L))
        assertEquals(3_000L, AskSound.restoreDelayMs(2_500L))
    }

    /** The knock preview is the one preview that already matches the thing it previews: 2 500 + 500. */
    @Test
    fun `the knock preview holds the slider for a knock and a half second more`() {
        assertEquals(3_000L, AskSound.previewKnockRestoreDelayMs())
    }

    // ---- the windows as they stand, each one a bug proved on the owner's phone on 2026-11-28 ----------

    @Test
    fun `BUG 1 fixed on 2026-11-28 - the tone preview holds the volume for the tone, not for twenty seconds`() {
        // It was 20 500 ms, whatever the sound: raised at 16:26:46.879, returned at 16:27:07.397, three
        // seconds of that sound. Seventeen seconds of the alarm stream sitting at its maximum with nothing
        // playing on it - and his own alarm clock is set for 00:00, so an ask in the half minute before
        // midnight would have handed the alarm a volume it was never given.
        assertEquals(7_714L, AskSound.previewToneRestoreDelayMs(6_714L, buzzSumMs))
        // Chosen no tone at all means the loud ask is knocking, and a knock was never allowed twenty
        // seconds either. That is what the `null` below is: the ask playing one of this app's own knocks.
        assertEquals(3_000L, AskSound.previewToneRestoreDelayMs(toneLengthMs = null, buzzSumMs = buzzSumMs))
    }

    @Test
    fun `BUG 2 fixed on 2026-11-28 - a preview plays the whole of the sound it is a preview of`() {
        // It was 3 000 ms however long the sound was. The owner's ask is 6 714 ms, so the button called
        // "Hear it" played under half of the noise he was being asked to trust, and the ask itself played
        // all of it: a preview that is not the sound is not a preview of the sound.
        assertEquals(7_214L, AskSound.clipMs(6_714L, buzzSumMs))
        assertEquals(1_990L, AskSound.clipMs(1_490L, buzzSumMs))
        // A knock is this app's own file and is played all of it too, margin included, and not stretched
        // to the loud ask's window when it is shorter than that.
        assertEquals(2_500L, AskSound.clipMs(toneLengthMs = null, buzzSumMs = buzzSumMs))
    }

    @Test
    fun `BUG 3 fixed on 2026-11-28 - an overlapping preview cannot shorten the window already open`() {
        // It was 13 000: both preview functions called `removeCallbacksAndMessages(null)` on the one
        // handler that restores the volume, so the restore due at 23 000 was thrown away and the one due at
        // 13 000 ran. The volume went back under a sound still playing on it - and four lines of his log
        // say so at 16:26:38, 39, 39 and 40: `alarm volume already at the top (7 of 7) - nothing to raise`,
        // while the debt standing from 16:26:36 was 4 of 7.
        assertEquals(23_000L, AskSound.restoreDueMs(nowMs = 10_000L, pendingDueMs = 23_000L, newDueMs = 13_000L))
    }

    // ---- the rules those three numbers broke, written down first and failing before they were fixed ----

    /**
     * The rule whose absence produced the 20 518 ms above. A preview exists so a person can hear what an
     * ask will do, so for the same sound it has to be the same window to the millisecond - no second
     * number, no second guess, one function asked twice.
     */
    @Test
    fun `the tone preview is the ask for that tone, to the millisecond`() {
        assertEquals(
            AskSound.restoreDelayMs(AskSound.loudWindowMs(6_714L, buzzSumMs)),
            AskSound.previewToneRestoreDelayMs(6_714L, buzzSumMs),
        )
        // And in numbers, for the tone on the owner's phone: seven and a half seconds, not twenty.
        assertEquals(7_714L, AskSound.previewToneRestoreDelayMs(6_714L, buzzSumMs))
        // A tone shorter than the buzz is sized to the buzz, exactly as a real ask is: never twenty seconds
        // for a sound that lasts one, whatever the phone was told to play.
        assertEquals(AskSound.restoreDelayMs(AskSound.loudWindowMs(1_000L, buzzSumMs)),
                     AskSound.previewToneRestoreDelayMs(1_000L, buzzSumMs))
    }

    /**
     * Two properties, both broken at 16:26 on 2026-11-28: a preview must play all of the sound it is a
     * preview of, and it must not outlive the volume it borrowed to play it. Where the phone will not say
     * how long a sound is, the fallback is the ask's own allowance - long rather than short.
     */
    @Test
    fun `a preview plays the whole of its sound, and never more than the ask is allowed`() {
        val clip = AskSound.clipMs(6_714L, buzzSumMs)
        assertTrue("a preview cut the ask short: played $clip ms of a 6714 ms tone", clip >= 6_714L)
        assertTrue("a preview outlived the volume it borrowed: $clip ms past a ${AskSound.loudWindowMs(6_714L, buzzSumMs)} ms ask",
            clip <= AskSound.loudWindowMs(6_714L, buzzSumMs))
        // The knocks, which the same button plays: never cut off, never stretched to the whole window.
        assertTrue(AskSound.clipMs(1_490L, buzzSumMs) >= 1_490L)
        // A sound the phone will not size: the ask's fallback allowance, which is long rather than short.
        assertEquals(20_000L, AskSound.clipMs(0L, buzzSumMs))
    }

    /**
     * The bug the four `already at the top` lines are the symptom of, written as the rule that prevents it.
     * An overlapping preview must extend the window that is open, so that the volume goes back once, after
     * the last sound that borrowed it, to the value the first one recorded.
     */
    @Test
    fun `the rule that has to hold - an open window is only ever extended`() {
        assertEquals(23_000L, AskSound.restoreDueMs(nowMs = 10_000L, pendingDueMs = 23_000L, newDueMs = 13_000L))
        assertEquals(30_000L, AskSound.restoreDueMs(nowMs = 10_000L, pendingDueMs = 23_000L, newDueMs = 30_000L))
        assertEquals(15_000L, AskSound.restoreDueMs(nowMs = 10_000L, pendingDueMs = null, newDueMs = 15_000L))
        // A restore that is already owed before now is overdue, and the new window is what matters.
        assertEquals(30_000L, AskSound.restoreDueMs(nowMs = 40_000L, pendingDueMs = 39_000L, newDueMs = 30_000L))
    }
}
