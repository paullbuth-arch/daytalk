package com.daytalk.app.ui

import com.daytalk.app.ui.components.DotMatrixGlyphs
import com.daytalk.app.ui.components.PrecisionDotMatrixGlyphs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DotMatrixGlyphsTest {

    @Test
    fun allNumericAndMetricSymbolsAre5x7Matrices() {
        val expected = listOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', '%', ':', '/', '.')
        for (ch in expected) {
            val rows = DotMatrixGlyphs.map[ch]
            assertTrue("Missing glyph for '$ch'", rows != null)
            assertEquals("Glyph '$ch' must have 7 rows", 7, rows!!.size)
            assertTrue("Glyph '$ch' rows must all be 5 cols", rows.all { it.length == 5 })
        }
        assertTrue(DotMatrixGlyphs.dotCountFor("96%") > 25)
        assertTrue(DotMatrixGlyphs.dotCountFor("01:28") > 30)
        assertEquals(0, DotMatrixGlyphs.dotCountFor(""))
    }

    @Test
    fun precisionMicroDotMatrixGlyphsHaveUniform9RowGeometry() {
        val expected = listOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', '%', ':', '.', '-', '/')
        for (ch in expected) {
            val rows = PrecisionDotMatrixGlyphs.map[ch]
            assertTrue("Missing precision glyph for '$ch'", rows != null)
            assertEquals("Precision glyph '$ch' must have 9 rows", 9, rows!!.size)
            val width = rows.first().length
            assertTrue("Precision glyph '$ch' must have consistent row width", rows.all { it.length == width })
        }
        assertTrue(PrecisionDotMatrixGlyphs.dotCountFor("112") > 30)
        assertTrue(PrecisionDotMatrixGlyphs.dotCountFor("90%") > 40)
        assertEquals(0, PrecisionDotMatrixGlyphs.dotCountFor(""))
    }
}
