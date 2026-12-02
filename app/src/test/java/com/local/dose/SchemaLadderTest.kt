package com.local.dose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ladder that takes `user_version` from wherever an existing install's file sits to the version this
 * app understands.
 *
 * The reason this is tested at all: every statement in [Schema] is `CREATE TABLE IF NOT EXISTS`, which
 * does nothing whatever to a table that is already there. So the ordinary-looking way to add a column -
 * write it into `Schema.base` - changes nothing on an existing install, and every query naming the new
 * column then fails on the one phone in the world that had the app before the column existed. Both stores
 * answer *empty* when a read throws, so the result is a person looking at an app with no medications in
 * it, on a phone that has years of them. [Schema.ready] refuses to carry on when the rung is missing;
 * these tests are what makes that refusal hold once someone is in a hurry.
 *
 * Some of these pass by being vacuous while [Schema.upgradeSteps] is empty - a rung with a hole under it
 * cannot exist yet. That is the point of writing them before the first rung rather than after.
 */
class SchemaLadderTest {

    @Test
    fun `a file this app already understands asks for nothing`() {
        // Not "null" and not a non-empty plan: an app that re-ran work, or re-stamped, on every open would
        // look healthy while quietly rewriting a person's database each time it woke up.
        assertEquals(emptyList<String>(), Schema.upgradePlan(Schema.VERSION))
    }

    @Test
    fun `every version this app has ever written has a way forward`() {
        // Whatever version a file on a phone carries, there must be a plan for it. This loop is what
        // catches the mistake of bumping VERSION and forgetting to write the rung.
        for (v in 1..Schema.VERSION) {
            assertNotNull("no way forward from schema $v", Schema.upgradePlan(v))
        }
    }

    @Test
    fun `a file from a future version is not walked backwards`() {
        // An older app finding a newer file can usually still read it - it simply does not name the extra
        // columns. What it must never do is "upgrade" it back down and destroy what the newer one stored.
        assertNull(Schema.upgradePlan(Schema.VERSION + 1))
        assertNull(Schema.upgradePlan(99))
    }

    @Test
    fun `a file with no stamp at all is not treated as up to date`() {
        // An empty plan would mean "you are current". A file with nothing stamped on it is not current,
        // it is unstamped, and [Schema.ready] creates it instead of asking for a plan - so asking gets
        // "no plan", which is the honest answer.
        assertNull(Schema.upgradePlan(0))
        assertNull(Schema.upgradePlan(-1))
    }

    @Test
    fun `no rung of the ladder destroys anything`() {
        // Red line, and it is worth stating in a test because these files are encrypted and hold the only
        // copy anyone has: an upgrade may add, and may copy into something new, but the person's existing
        // records leave the statement exactly as they entered it.
        Schema.upgradeSteps.forEach { (from, rung) ->
            rung.forEachIndexed { i, statement ->
                val s = statement.uppercase()
                for (forbidden in listOf("DROP TABLE", "DROP COLUMN", "DROP INDEX", "DELETE FROM",
                        "TRUNCATE", "REPLACE INTO", "ALTER TABLE", "RENAME")) {
                    if (forbidden == "ALTER TABLE") {
                        // ALTER is how a rung adds a column, so it is allowed - but only that form of it.
                        if (s.contains("ALTER TABLE")) {
                            assertTrue("rung $from statement $i must only add: $statement",
                                s.contains("ADD COLUMN"))
                        }
                    } else {
                        assertTrue("rung $from statement $i destroys data ($forbidden): $statement",
                            !s.contains(forbidden))
                    }
                }
            }
        }
    }

    @Test
    fun `every rung sits on a version this app can reach`() {
        // A rung keyed 4 while VERSION is 1 would never run, and a rung keyed at VERSION would overshoot
        // the last version that ever existed. Both are silent mistakes without this.
        Schema.upgradeSteps.keys.forEach { from ->
            assertTrue("rung keyed $from is unreachable below VERSION=${Schema.VERSION}",
                from >= 1 && from < Schema.VERSION)
        }
    }

    @Test
    fun `a plan walks its rungs in order without skipping any`() {
        // The shape of a multi-rung plan, expressed without needing a ladder to exist: from any version,
        // the plan must contain every rung between there and here, in ascending order, and nothing else.
        val rungs = Schema.upgradeSteps.toSortedMap()
        rungs.forEach { (from, _) ->
            if (from < Schema.VERSION) {
                val plan = Schema.upgradePlan(from)
                assertNotNull(plan)
                val expected = (from until Schema.VERSION).flatMap { rungs[it] ?: emptyList() }
                assertEquals("plan from $from", expected, plan)
            }
        }
    }

    @Test
    fun `the version this app writes is a version it can open`() {
        // Guards the one number everything else is keyed on: it has to be a real stamp, not zero (which
        // means "unstamped") and not negative.
        assertTrue(Schema.VERSION > 0)
        // Every schema version that has ever been written by a release of this app. There has been one.
        // When VERSION moves, the plan for 1 must exist before this line is touched - that is the whole
        // discipline of the ladder, and this list is where forgetting shows up.
        val shipped = listOf(1)
        shipped.forEach { v -> assertNotNull("schema $v cannot be opened", Schema.upgradePlan(v)) }
    }
}
