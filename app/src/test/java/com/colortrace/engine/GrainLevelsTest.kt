package com.colortrace.engine

import com.colortrace.poc.ExportSize
import org.junit.Assert.*
import org.junit.Test

class GrainLevelsTest {
    @Test fun strongerLevelsPreserveExistingRecipes() {
        for (style in FilmLayer.grainStyles.indices) {
            val amounts = (1..6).map { GrainLevels.preset(style, it).getValue("grain_amount") }
            assertEquals(35f, amounts.first())
            assertTrue(amounts.last() in 95f..100f)
            assertTrue(amounts.zipWithNext().all { (a,b) -> b-a >= 12f })
        }
        for (key in GrainLevels.controls)
            assertEquals(FilmLayer.DEFAULTS[key], FilmLayer.SPEC_BY_KEY.getValue(key).def)
        val old = FilmLayer.normalize(mapOf("grain_on" to 1f, "grain_style" to 1f, GrainLevels.LEVEL to 3f))
        assertEquals(listOf(35f,30f,45f), GrainLevels.controls.map { old[it] })
        assertNull(GrainLevels.selected(old))
        assertEquals(old, FilmLayer.normalize(old))
    }

    @Test fun allStylesRoundTripAndKeepIntensity() {
        assertEquals(3, GrainLevels.selected(FilmLayer.DEFAULTS))
        for (style in FilmLayer.grainStyles.indices) {
            var last = 0f
            for (level in 1..6) {
                val values = FilmLayer.normalize(GrainLevels.preset(style, level))
                assertEquals(level, GrainLevels.selected(values))
                assertTrue(values.getValue("grain_amount") > last)
                last = values.getValue("grain_amount")
                val next = GrainLevels.switchStyle(values, (style+1)%5)
                assertEquals(level, GrainLevels.selected(next))
            }
        }
    }

    @Test fun customValuesAndOldSnapshotsAreNotSnapped() {
        val old = mapOf("grain_on" to 1f, "grain_amount" to 41.2f)
        val restored = FilmLayer.normalize(old)
        assertEquals(0f, restored["grain_style"])
        assertNull(GrainLevels.selected(restored))
        val custom = FilmLayer.normalize(GrainLevels.preset(2, 5) + ("grain_size" to 31.5f))
        val changed = custom + GrainLevels.switchStyle(custom, 4)
        assertNull(GrainLevels.selected(changed))
        assertEquals(31.5f, changed["grain_size"])
        assertEquals(5, GrainLevels.last(changed))
    }

    @Test fun exportBoundsFollowOrientationAndCap() {
        assertEquals(1920 to 2560, ExportSize.SOCIAL.dimensions(3072, 4096))
        assertEquals(2560 to 1920, ExportSize.SOCIAL.dimensions(4096, 3072))
        assertEquals(960 to 720, ExportSize.SOCIAL.dimensions(960, 720))
        assertEquals(4024 to 6048, ExportSize.ORIGINAL.dimensions(4024, 6048))
        val (w,h) = ExportSize.ORIGINAL.dimensions(12000, 9000)
        assertTrue(w.toLong()*h <= 60000000)
    }
}
