package com.local.dose

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Whether an ask is allowed to make its noise, and whether it is allowed to fill the screen.
 *
 * This file exists because of one `true`. In `Notifier.build`, the notification was built with
 * `setOnlyAlertOnce(alertOnce)` and then, a few lines later, asked to fill the screen with
 * `setFullScreenIntent(intent, true)`. In the platform those two calls write the **same field**, and the
 * second one runs later, so the literal `true` won. Every ask on the loud rung - tier 3 and above, the ones
 * meant to wake someone out of sleep - posted with alert-once set, on precisely the phones where the owner
 * had granted the permission. The ladder escalates by reposting over the same notification id, and an update
 * carrying that flag does not replay its sound. So the loudest ask in the app was silent on the handsets it
 * was written for, while the knock rungs below it - which never reach that line - sounded normally.
 *
 * Nothing in the log showed it: the only sound line the app writes is `sound=silent`, and that is printed
 * for the unrelated cut-off case.
 *
 * The extraction this test covers is deliberately faithful to that shipped behaviour, so the first run of
 * this file failed. That failure is the evidence, and the number in its name is what was wrong.
 */
class AskAlertPolicyTest {

    /** The rung the screen is allowed to be asked from, and every rung above it. */
    private val loudRung = 3

    @Test
    fun `the loud rung still makes its noise on a phone that allows filling the screen`() {
        val ask = askAlertPolicy(tier = loudRung, cuttingOff = false, fullScreenAllowed = true)
        assertEquals(true, ask.fillScreen)
        // The bug: this came back true, because the same call that asked for the screen also silenced
        // the sound. Granting the permission had the side effect of muting the loudest ask in the app.
        assertEquals(false, ask.onlyAlertOnce)
    }

    @Test
    fun `the noise a post makes is decided once, whatever the screen does`() {
        // The invariant the shipped code broke: `onlyAlertOnce` answers exactly one question - is this
        // post only new words over a noise that is already going? Being on a loud rung, and being
        // allowed to fill the screen, are different questions.
        for (tier in 1..5) {
            for (allowed in listOf(false, true)) {
                for (cuttingOff in listOf(false, true)) {
                    val ask = askAlertPolicy(tier, cuttingOff, allowed)
                    assertEquals(
                        "tier=$tier fullScreenAllowed=$allowed cuttingOff=$cuttingOff",
                        cuttingOff, ask.onlyAlertOnce,
                    )
                }
            }
        }
    }

    @Test
    fun `only the loud rung ever asks to fill the screen`() {
        for (tier in 1..5) {
            assertEquals(
                "tier=$tier with the permission granted",
                tier >= loudRung,
                askAlertPolicy(tier, cuttingOff = false, fullScreenAllowed = true).fillScreen,
            )
            // A phone that has not granted it never gets asked at all, on any rung. That is the branch
            // the Setup screen states out loud, because the system itself would not say either way.
            for (quiet in 1..5) {
                assertEquals(
                    "tier=$tier without the permission",
                    false,
                    askAlertPolicy(quiet, cuttingOff = false, fullScreenAllowed = false).fillScreen,
                )
            }
        }
    }

    @Test
    fun `an ask that would interrupt a noise that is still going makes none itself`() {
        // Deliberate, from 2026-11-28: a softer ask that lands while a louder one is mid-tone updates
        // its words and keeps quiet, so the louder ask finishes what it started. That rule must survive
        // the fix above, which is why it is tested on the loud rung too rather than only below it.
        assertEquals(
            true,
            askAlertPolicy(tier = 1, cuttingOff = true, fullScreenAllowed = false).onlyAlertOnce,
        )
        assertEquals(
            true,
            askAlertPolicy(tier = loudRung, cuttingOff = true, fullScreenAllowed = true).onlyAlertOnce,
        )
    }
}
