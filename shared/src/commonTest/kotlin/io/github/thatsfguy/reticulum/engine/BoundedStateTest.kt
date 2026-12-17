package io.github.thatsfguy.reticulum.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** SPEC §16: per-destination maps in the engine stay bounded. */
class BoundedStateTest {

    @Test fun `putBounded evicts the least recently written key`() {
        val m = mutableMapOf<Int, Int>()
        for (i in 0 until MAX_TRACKED_DESTINATIONS) m.putBounded(i, i)
        m.putBounded(0, 99)  // rewrite moves key 0 to the newest end
        m.putBounded(-1, -1) // one over the cap
        assertEquals(MAX_TRACKED_DESTINATIONS, m.size)
        assertTrue(0 in m, "a recently rewritten key survives")
        assertFalse(1 in m, "the oldest untouched key is evicted")
    }

    @Test fun `addBounded caps the set and reports duplicates`() {
        val s = mutableSetOf<Int>()
        for (i in 0..MAX_TRACKED_DESTINATIONS) assertTrue(s.addBounded(i))
        assertEquals(MAX_TRACKED_DESTINATIONS, s.size)
        assertFalse(s.addBounded(MAX_TRACKED_DESTINATIONS), "already present")
    }
}
