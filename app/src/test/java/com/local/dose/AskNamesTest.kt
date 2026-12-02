package com.local.dose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * Whether an ask tells the person *when* the dose it is asking about was due.
 *
 * It did not. The card was "1 med due", then a sentence from the ladder's pool, then a list of names - and
 * nothing about the minute. So a card at 09:14 for an 08:00 dose, which is a knock a few minutes late, is
 * indistinguishable from a card at 14:14 for an 08:00 dose, which is someone having missed the whole
 * morning; and when several medicines sit at several times, the list says nothing about which is which.
 * The clock in the corner of the screen is not the answer, because it says when this card arrived and the
 * ladder reposts the card every time it climbs a rung.
 *
 * [Lines.askNames] is pure and [timeOf] is injected, so all of this is checkable without a phone. The
 * fake clock below is deliberately not a real formatter - what matters is what the wording does with
 * whatever the phone's clock words turn out to be, including the case where the phone declines to give
 * any.
 */
class AskNamesTest {

    /** A clock that prints a fixed string per moment, the way the phone's own format would. */
    private val clock: (Long) -> String = { ms ->
        when (ms) {
            at(8, 0) -> "8:00 am"
            at(8, 30) -> "8:30 am"
            at(20, 0) -> "8:00 pm"
            else -> "???"
        }
    }

    private fun at(h: Int, m: Int): Long =
        LocalDateTime.of(2026, 11, 29, h, m).toInstant(ZoneOffset.UTC).toEpochMilli()

    @Test
    fun `a card that names a medicine also says when it was due`() {
        val names = Lines().askNames(listOf("Metformin 500" to at(8, 0)), clock)
        assertEquals(1, names.size)
        assertTrue("says when: $names", names[0].contains("8:00 am"))
        assertTrue("still says what: $names", names[0].contains("Metformin 500"))
    }

    @Test
    fun `doses that share a minute are told once instead of shouted beside every name`() {
        val names = Lines().askNames(
            listOf("Metformin 500" to at(8, 0), "Vitamin D" to at(8, 0), "Statin" to at(8, 0)), clock,
        )
        assertEquals(3, names.size)
        assertEquals("only one of the three carries a minute: $names", 1, names.count { it.contains("8:00 am") })
        assertTrue("the minute is on the line the eye lands on: $names", names[2].contains("8:00 am"))
        assertTrue("and it says it covers all of them: $names", names[2].contains("all due"))
    }

    @Test
    fun `doses at different minutes each carry their own minute`() {
        val names = Lines().askNames(
            listOf("Metformin 500" to at(8, 0), "Statin" to at(20, 0)), clock,
        )
        assertEquals(2, names.size)
        assertTrue("morning named with morning: $names", names[0].contains("8:00 am"))
        assertTrue("evening named with evening: $names", names[1].contains("8:00 pm"))
        assertTrue("no claim that they share a minute: $names", names.none { it.contains("all due") })
    }

    @Test
    fun `a dose with no minute of its own takes the minutes off the whole card`() {
        // A wake dose before anybody has woken up has no minute. Showing a minute beside two of three
        // names invites the reading that the third has none, which is a guess about someone's medication
        // - and this app's rule is that a fact it does not have is not put on the card.
        val names = Lines().askNames(
            listOf("Metformin 500" to at(8, 0), "Vitamin D" to at(8, 0), "Wake dose" to 0L), clock,
        )
        assertEquals(3, names.size)
        assertTrue("no minute anywhere: $names", names.none { it.contains("due") })
        assertEquals(listOf("Metformin 500", "Vitamin D", "Wake dose"), names.map { it.trim() })
    }

    @Test
    fun `a phone that gives no clock words leaves the card exactly as it was`() {
        val blank = Lines().askNames(listOf("Metformin 500" to at(8, 0))) { "  " }
        assertEquals(listOf("Metformin 500"), blank)
    }

    @Test
    fun `the clock is never asked about a moment that does not exist`() {
        // Asking would print a midnight that nobody scheduled.
        var asked = 0
        val names = Lines().askNames(listOf("Wake dose" to 0L)) { _ -> asked++; "12:00 am" }
        assertEquals(0, asked)
        assertEquals(listOf("Wake dose"), names)
    }

    @Test
    fun `an empty ask is not given a minute`() {
        assertEquals(emptyList<String>(), Lines().askNames(emptyList(), clock))
    }

    @Test
    fun `one entry per dose, whatever the wording does with minutes`() {
        // The card counts doses by counting these entries - it decides "1 med due" vs "3 meds due" and it
        // is what the locked-screen copy counts. Wording must never change the count.
        val cases = listOf(
            listOf("A" to at(8, 0)),
            listOf("A" to at(8, 0), "B" to at(8, 0)),
            listOf("A" to at(8, 0), "B" to at(8, 30), "C" to at(20, 0)),
            listOf("A" to at(8, 0), "B" to 0L),
        )
        cases.forEach { items ->
            assertEquals("$items", items.size, Lines().askNames(items, clock).size)
        }
    }
}
