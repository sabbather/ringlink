package io.github.ringlink.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetSpaceTest {

    @Test fun `a tall widget fits two tile rows`() {
        assertTrue(WidgetSpace.twoTileRows(maxHeightDp = 720, rows = 1, hasTiles = true))
    }

    @Test fun `a short widget keeps one tile row`() {
        assertFalse(WidgetSpace.twoTileRows(maxHeightDp = 420, rows = 1, hasTiles = true))
    }

    @Test fun `without tiles there is nothing to stack`() {
        assertFalse(WidgetSpace.twoTileRows(maxHeightDp = 720, rows = 1, hasTiles = false))
    }

    @Test fun `two rows cost exactly one tile height`() {
        val one = WidgetSpace.availableDp(720, 1, tileRows = 1)
        val two = WidgetSpace.availableDp(720, 1, tileRows = 2)
        assertEquals(WidgetSpace.TILE_ROW_DP, one - two)
    }
}
