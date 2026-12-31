package com.all.yt.net

import org.junit.Assert.assertEquals
import org.junit.Test

class TpsTest {
    @Test
    fun tpsUsesDecodeWindowAfterValidTtft() {
        assertEquals(100.0, calculateTps(100, 3_000, 2_000, cacheHit = false), 0.001)
    }

    @Test
    fun unknownTtftDoesNotTreatWholeDurationAsDecode() {
        assertEquals(0.0, calculateTps(100, 3_000, 0, cacheHit = false), 0.0)
        assertEquals(0.0, calculateTps(100, 3_000, 3_000, cacheHit = false), 0.0)
        assertEquals(0.0, calculateTps(100, 3_000, 4_000, cacheHit = false), 0.0)
    }

    @Test
    fun cacheHitAndEmptyCompletionHaveNoTps() {
        assertEquals(0.0, calculateTps(100, 3_000, 1_000, cacheHit = true), 0.0)
        assertEquals(0.0, calculateTps(0, 3_000, 1_000, cacheHit = false), 0.0)
        assertEquals(50.0, calculateTps(50, 2_000, 1_000, cacheHit = false), 0.001)
    }
}
