package io.github.ringlink.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StillnessSpo2Test {

    @Test fun `the motion floor comes from the data and tolerates outliers`() {
        val motions = List(10) { 95 } + listOf(900, 150)
        assertEquals(105, Stillness.max(motions))
        assertNull(Stillness.max(emptyList()))
    }

    @Test fun `a low confidence or a moving epoch is not a saturation reading`() {
        // 05:41 z 79%: confidence 9-10, bezruch — zostaje.
        assertTrue(Spo2Rules.usable(confidence = 10, motion = 100, stillMax = 105))
        // 08:32 z 87%: confidence 2, ruch 175 — artefakt.
        assertFalse(Spo2Rules.usable(confidence = 2, motion = 175, stillMax = 105))
        // 09:23 z 86%: confidence 1, ruch 264 — artefakt.
        assertFalse(Spo2Rules.usable(confidence = 1, motion = 264, stillMax = 105))
        // Dobra pewność, ale ręka w ruchu — też nie.
        assertFalse(Spo2Rules.usable(confidence = 9, motion = 300, stillMax = 105))
    }
}
