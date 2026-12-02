package com.local.dose

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The plan for making a keystore key, in the one place it can be argued about.
 *
 * Why this is a test at all: on 2026-11-28 the emulator — a device with no StrongBox chip — crashed at
 * process start, twice, `StrongBoxUnavailableException: Failed to generate key` from `DoseApp.onCreate`
 * (`.dose-evidence/2026-11-28-emulator/strongbox-crash.log`). `Keys.generate` claims a two-step attempt
 * for exactly that device, with a comment saying so. The two steps were not two steps: both were built
 * from one `KeyGenParameterSpec.Builder`, and the first step sets the StrongBox flag *on that builder*,
 * so the "fallback" asked for StrongBox as well. On a phone with the chip nothing ever showed this,
 * because the first attempt succeeds and the second is never reached.
 *
 * A plan is a list of "does this attempt ask for the secure chip?" in the order the attempts run. The
 * bug is visible in it: a device that has no chip still has to be offered an attempt that does not
 * ask for one, otherwise there is no fallback and the app cannot start anywhere except a Pixel.
 */
class KeyGenPlanTest {

    /**
     * A phone without the secure chip gets one attempt, and it does not ask for the chip.
     *
     * This is the assertion that could not pass against the code as it was written: that code offered
     * the chip-bearing spec first and then a second spec built from the same, already-flagged builder,
     * which is two attempts at the same impossible thing.
     */
    @Test fun a_device_without_the_chip_is_never_asked_for_it() {
        val plan = Keys.keyGenAttempts(strongBoxSdk = false)
        assertEquals(listOf(false), plan)
    }

    /**
     * A phone with the chip is asked for it first — the strong guarantee — and only if that fails is the
     * ordinary keystore key made. The second attempt must not carry the flag, or the fallback is a
     * duplicate of the attempt that just failed.
     */
    @Test fun a_phone_with_the_chip_is_asked_first_and_given_a_real_fallback_second() {
        val plan = Keys.keyGenAttempts(strongBoxSdk = true)
        assertEquals(listOf(true, false), plan)
    }

    /**
     * Whatever the plan is, at least one attempt exists and only one of them can be the chip-free one,
     * so "the last attempt failed" still means "the key could not be made at all" rather than "the
     * strong one failed and we never tried the one that works".
     */
    @Test fun there_is_always_an_attempt_that_works_without_the_chip() {
        listOf(false, true).forEach { sdkHasChip ->
            val plan = Keys.keyGenAttempts(strongBoxSdk = sdkHasChip)
            assertEquals(true, plan.isNotEmpty())
            assertEquals("no chip-free attempt in $plan", true, plan.contains(false))
        }
    }
}
