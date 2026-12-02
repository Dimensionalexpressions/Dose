package com.local.dose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the app is allowed to claim after it asks the phone to put the alarm volume at maximum.
 *
 * The loud rung is a knock of about two seconds and it gets one attempt, so before posting it the app
 * raises the alarm stream and promises to put it back afterwards (Notifier.raiseAlarmVolume). On this
 * Pixel, on 2026-11-30 at 11:00:01, Android refused - and logged the refusal itself:
 *
 *   W/AS.HardeningEnforcer: AudioHardening volume control for api 100 ignored for com.local.dose
 *                           (10245), level: partial usage: 0 exemption: 4
 *
 * The refused call does not throw. So the old code took its success branch: it wrote down the level to
 * "restore" and logged "alarm volume raised for the ask: 4 -> 6", a sentence about something that had not
 * happened, seven seconds later logged the put-back as well, and left the person listening to a knock at
 * the level they had never chosen. The ask was quieter than the log said it was.
 *
 * So the rule this file pins down: the phone is believed only after it has been read back. If the number
 * did not move, the app says so in its own words, plays at the level it has, and owes no restore for a
 * change it never made - because a standing restore marker for a phantom change is one more thing that
 * writes to the alarm volume later, for no reason.
 */
class AlarmVolumeMoveTest {

    @Test
    fun `a volume the phone actually moved is a debt worth putting back`() {
        val move = alarmVolumeMove(was = 4, max = 6, after = 6)
        assertTrue("the level to return to when the noise ends is 4: ${move.owed}", move.owed == 4)
        assertTrue("says what it did: ${move.line}", move.line.contains("4 -> 6"))
        assertTrue("says it is coming back: ${move.line}", move.line.contains("back to 4"))
    }

    @Test
    fun `a volume the phone ignored is not claimed as raised`() {
        val move = alarmVolumeMove(was = 4, max = 6, after = 4)
        assertNull("nothing was changed, so nothing is owed: $move", move.owed)
        assertTrue("does not claim a raise: ${move.line}", !move.line.contains("4 -> 6"))
        assertTrue("names the level the knock will really play at: ${move.line}",
            move.line.contains("4 of 6"))
        assertTrue("says it was the phone that would not allow it: ${move.line}",
            move.line.contains("would not let"))
    }

    @Test
    fun `a volume already at the top is not written down as a debt`() {
        // Recording 6 as the level to go back to would strand the slider at maximum for good - the
        // restore would be restoring the value the app itself had just refused to change.
        val move = alarmVolumeMove(was = 6, max = 6, after = 6)
        assertNull(move.owed)
        assertTrue("says there was nothing to raise: ${move.line}", move.line.contains("already at the top"))
    }

    @Test
    fun `a phone that moves the volume somewhere unexpected is told about honestly`() {
        // Not the two levels we asked about - a partial move is still a phone that did not do what we
        // asked, and the person is owed the number it landed on rather than the one we wanted.
        val move = alarmVolumeMove(was = 2, max = 6, after = 3)
        assertTrue("it did move, so it must be put back to 2: ${move.owed}", move.owed == 2)
        assertTrue("tells the truth about where it landed: ${move.line}", move.line.contains("2 -> 3"))
        assertTrue("and that it fell short of the ask: ${move.line}", move.line.contains("of 6"))
    }

    @Test
    fun `the sentence never reads like a success when nothing was gained`() {
        // The shipped bug in one line: the old wording was built before the phone was read back, so the
        // only honest test is that a no-move never produces the word "raised".
        val move = alarmVolumeMove(was = 4, max = 6, after = 4)
        assertTrue("no claim of raising: ${move.line}", !move.line.contains("raised"))
    }
}
