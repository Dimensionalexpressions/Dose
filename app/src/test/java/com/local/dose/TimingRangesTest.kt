package com.local.dose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The numbers a Timings box offers are the numbers the app keeps.
 *
 * Why this file exists. The Setup screen used to carry its own ranges (`Setup.kt:529-551`) and
 * `Engine.setTiming` carried others (`Engine.kt:1219-1226`). Two hand-written lists in two files, and
 * nothing anywhere compared them, so they had drifted - which produced two failures on 2026-11-29,
 * both found by reading the shipped code and both proven by this file having failed against it:
 *
 *  - **The box offered a number the engine refused.** The nag box started at 2 minutes; `setTiming`
 *    clamped to at least 5. Typing 3 put 5 in the box and said nothing about why.
 *  - **The box kept showing a number that was never stored.** `Stepper` called `onChange` only when
 *    what was typed was already inside its own range, so typing 300 into "Minutes between reminders"
 *    wrote nothing, re-armed nothing, and went on displaying 300 while the app ran on the old value.
 *    A setting that does nothing while looking like it took is the worst kind of bug in an app whose
 *    entire job is a person believing a number.
 *
 * What the two sides said on 2026-11-29, kept here because it is the evidence for this test existing:
 *
 *     offered: wakeGap 1..24   lead 0..180   retry 5..240   nag 2..120   hours 0..23
 *     kept:    wakeGap 1..72   lead 0..240   retry 5..360   nag 5..240   hours 0..23
 *
 * After the fix there is one list (`TimingLimits`), so these assertions read production code rather
 * than a transcription of it by whoever wrote the test.
 */
class TimingRangesTest {

    /**
     * The seven settings, each with the way to put a number into that one field of a [Timing] and read
     * it back. Names have to match `TimingLimits.all`, which one assertion below checks, so a setting
     * added on one side cannot quietly stop being covered here.
     */
    private class Field(
        val name: String,
        val range: IntRange,
        val put: Timing.(Int) -> Timing,
        val read: (Timing) -> Int,
    )

    private val fields: List<Field> = listOf(
        Field("wakeGapHours", TimingLimits.wakeGapHours, { copy(wakeGapHours = it) }, { it.wakeGapHours }),
        Field("leadMinutes", TimingLimits.leadMinutes, { copy(leadMinutes = it) }, { it.leadMinutes }),
        Field("retryMinutes", TimingLimits.retryMinutes, { copy(retryMinutes = it) }, { it.retryMinutes }),
        Field("nagMinutes", TimingLimits.nagMinutes, { copy(nagMinutes = it) }, { it.nagMinutes }),
        Field("askByHour", TimingLimits.askByHour, { copy(askByHour = it) }, { it.askByHour }),
        Field("quietFromHour", TimingLimits.quietFromHour, { copy(quietFromHour = it) }, { it.quietFromHour }),
        Field("quietToHour", TimingLimits.quietToHour, { copy(quietToHour = it) }, { it.quietToHour }),
    )

    /**
     * A box and the engine have to agree, or the screen is lying about what it stored.
     *
     * Checked where it can actually break, per setting: the range offered is the range kept; a number
     * at either edge of the offered range survives the engine's clamp untouched; and a number just
     * outside either edge comes out *on* that edge rather than vanishing or becoming something from a
     * different list. Only one shared table makes all three true at once.
     */
    @Test fun every_edge_a_box_offers_is_an_edge_the_app_keeps() {
        assertEquals(
            "TimingLimits.all and this test have stopped describing the same settings",
            TimingLimits.all.keys.toSet(), fields.map { it.name }.toSet(),
        )
        for (field in fields) {
            val offered = TimingLimits.all.getValue(field.name)
            val kept = TimingLimits.kept.getValue(field.name)
            assertEquals("${field.name}: the box and the engine disagree about the allowed numbers", offered, kept)
            assertEquals("${field.name}: the range in `all` and the range the box is given disagree",
                offered, field.range)

            for (edge in listOf(offered.first, offered.last)) {
                val clamped = TimingLimits.clamp(field.put(ShippedDefaults, edge))
                assertEquals(
                    "${field.name}: the clamp moved the perfectly allowed number $edge",
                    edge, field.read(clamped),
                )
            }

            val below = offered.first - 1
            assertEquals(
                "${field.name}: typing $below has to land on ${offered.first}, not be discarded",
                offered.first, field.read(TimingLimits.clamp(field.put(ShippedDefaults, below))),
            )
            val above = offered.last + 1
            assertEquals(
                "${field.name}: typing $above has to land on ${offered.last}, not be discarded",
                offered.last, field.read(TimingLimits.clamp(field.put(ShippedDefaults, above))),
            )
        }
    }

    /**
     * The nag floor is a decision, so it sits where a person has to disagree with it deliberately.
     *
     * On 2026-11-29 the box said 2 and the engine said 5 at the same time. The floor stayed 5: at
     * two-minute spacing the loud rung of the ladder is going more or less continuously. Anyone who
     * wants a faster nag changes one number in one file (`TimingLimits.nagMinutes`), and the screen and
     * the engine both follow it. This test exists to make that change a decision rather than an accident.
     */
    @Test fun the_fastest_nag_a_box_offers_is_the_fastest_the_app_will_run() {
        assertEquals("nag floor decided once, in TimingLimits", 5, TimingLimits.nagMinutes.first)
    }

    /**
     * The numbers the app ships with have to be numbers its own boxes can display.
     *
     * The defaults come out of the shipping code (`Engine.DEFAULT_*`, the fallbacks used by
     * `Engine.timing()`), so if a default changes this says whether the new one is a number a person
     * can reach by hand. The quiet hours are the exception: they are inline `22L` / `6L` in
     * `Engine.timing()`, with no named constant, so they are asserted as literals - which is also the
     * remaining weakness, since nothing but this test ties them to the boxes.
     *
     * These are also the numbers the owner of this phone has been living with, untouched: read off his
     * handset on 2026-11-29 as 7 / 60 / 60 / 30 / 12 / 22 / 6.
     */
    @Test fun the_shipped_defaults_are_numbers_the_boxes_can_show() {
        val shippedDefaults = mapOf(
            "wakeGapHours" to (Engine.DEFAULT_WAKE_GAP_MIN / 60).toInt(),
            "leadMinutes" to Engine.DEFAULT_LEAD_MIN.toInt(),
            "retryMinutes" to Engine.DEFAULT_RETRY_MIN.toInt(),
            "nagMinutes" to Engine.DEFAULT_NAG_MIN.toInt(),
            "askByHour" to Engine.DEFAULT_ASK_BY_HOUR.toInt(),
            "quietFromHour" to 22,
            "quietToHour" to 6,
        )
        assertEquals(
            "the defaults a fresh install starts with",
            mapOf(
                "wakeGapHours" to 7, "leadMinutes" to 60, "retryMinutes" to 60, "nagMinutes" to 30,
                "askByHour" to 12, "quietFromHour" to 22, "quietToHour" to 6,
            ),
            shippedDefaults,
        )
        for ((setting, value) in shippedDefaults) {
            val offered = TimingLimits.all.getValue(setting)
            assertTrue("$setting default $value is outside the offered range $offered", value in offered)
        }
        // And the clamp has to leave them exactly where they are: a fresh install must not be moved
        // by its own validation.
        assertEquals("the clamp moves a shipped default", ShippedDefaults, TimingLimits.clamp(ShippedDefaults))
    }

    private companion object {
        /** What the app runs with before anybody has touched a setting, as the owner's handset shows it. */
        val ShippedDefaults = Timing(
            wakeGapHours = 7, leadMinutes = 60, retryMinutes = 60, nagMinutes = 30,
            askByHour = 12, quietFromHour = 22, quietToHour = 6,
        )
    }
}
