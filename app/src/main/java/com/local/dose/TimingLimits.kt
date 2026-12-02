package com.local.dose

/**
 * Every Timings number, written down once.
 *
 * Until 2026-11-29 the ranges lived in two files. The Setup screen offered one set
 * (`Setup.kt:529-551`) and `Engine.setTiming` kept another (`Engine.kt:1220-1226`), both typed by
 * hand, and nothing anywhere compared them. They drifted, and both halves of the drift hurt a
 * different person's trust:
 *
 * - the nag box offered 2 minutes while the engine refused anything under 5, so typing 3 put 5 in
 *   the box with no explanation;
 * - `Stepper` only stored what was already inside its own range (`Setup.kt:621`), so typing 25 in a
 *   1..24 box stored nothing at all and left 25 displayed. A setting that does nothing while
 *   looking like it took is the worst kind of bug in an app whose entire job is being believed.
 *
 * `TimingRangesTest` holds both failures as the machine reported them.
 *
 * One rule from here: **the range a box offers is the range the app keeps**, and a number outside it
 * is moved onto the nearest edge instead of vanishing. Want a nag loop faster than five minutes?
 * That is `nagMinutes` below, one number, and the screen and the engine both follow it.
 */
object TimingLimits {

    /** Hours with no unlock at all before a wake counts as waking up. */
    val wakeGapHours = 1..24

    /** Minutes after the first unlock before the prompt goes out. */
    val leadMinutes = 0..180

    /** Minutes between reminders, before the ladder starts nagging. */
    val retryMinutes = 5..240

    /**
     * Minutes between reminders once the ladder has asked twice. The floor is 5 rather than 2
     * because below it the loud rung of the ladder is on more or less continuously: two minutes was
     * offered by the box for a while and refused by the engine, which is how the disagreement got
     * made. If a faster nag is wanted, change it here and say so out loud.
     */
    val nagMinutes = 5..120

    /** Hour of day by which the day's first prompt has to have gone out. */
    val askByHour = 0..23

    /** First hour of the quiet window. */
    val quietFromHour = 0..23

    /** First hour after the quiet window. */
    val quietToHour = 0..23

    /** Every setting, by the name a failure message can use, and the range that governs it. */
    val all: Map<String, IntRange> = linkedMapOf(
        "wakeGapHours" to wakeGapHours,
        "leadMinutes" to leadMinutes,
        "retryMinutes" to retryMinutes,
        "nagMinutes" to nagMinutes,
        "askByHour" to askByHour,
        "quietFromHour" to quietFromHour,
        "quietToHour" to quietToHour,
    )

    /**
     * What the app will actually store for these settings. Same ranges as the screen offers, by
     * construction rather than by anybody remembering to keep two files in step.
     */
    val kept: Map<String, IntRange> get() = all

    /** What the app stores for a number typed into one of these boxes: never nothing, always inside. */
    fun accept(range: IntRange, typed: Int): Int = typed.coerceIn(range.first, range.last)

    /** Clamp a whole [Timing] the way `setTiming` stores it. Used by the engine and by the tests. */
    fun clamp(t: Timing): Timing = Timing(
        wakeGapHours = accept(wakeGapHours, t.wakeGapHours),
        leadMinutes = accept(leadMinutes, t.leadMinutes),
        retryMinutes = accept(retryMinutes, t.retryMinutes),
        nagMinutes = accept(nagMinutes, t.nagMinutes),
        askByHour = accept(askByHour, t.askByHour),
        quietFromHour = accept(quietFromHour, t.quietFromHour),
        quietToHour = accept(quietToHour, t.quietToHour),
    )
}
