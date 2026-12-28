package com.colortrace.engine

import com.colortrace.engine.np3.*
import com.colortrace.poc.ui.withNp3Value
import org.junit.Assert.*
import org.junit.Test

class Np3ColorTest {
    private fun grade(hue: Int, chroma: Int = 60) =
        Np3Recipe("test", colorGrading = Np3ColorGrading(
            midTone = Np3ColorGradingValues(hue, chroma)))

    private fun render(r: Np3Recipe, l: Float = 50f, a: Float = 0f, b: Float = 0f) =
        applyStyleSegment(l, a, b, StyleOps.buildStyleParams(r)!!)

    @Test fun neutralCanBeTintedAndWheelWraps() {
        val red = render(grade(0))
        assertTrue(red.second > 0 && red.third > 0)
        assertEquals(red, render(grade(360)))
        assertTrue(render(grade(240)).third < 0)
        assertTrue(render(grade(180)).second < 0)
        assertNull(StyleOps.buildStyleParams(grade(120, 0)))
    }

    @Test fun outOfGamutTintShortensTheVectorWithoutRotatingIt() {
        val params = StyleOps.buildStyleParams(grade(150, 100))!!
        val strong = render(grade(150, 100))
        val weight = params[4 + 32 + 5]
        val da = params[4 + 32 + 18] * weight
        val db = params[4 + 32 + 25] * weight
        assertTrue(strong.second < -20f && strong.second > da)
        assertEquals(db / da, strong.third / strong.second, 0.0001f)
        val orange = render(grade(210, 100), 35.68f, 33.63f, 44.44f)
        assertTrue(orange.second < 0f && orange.third > 20f)
        assertEquals(Triple(0f, 0f, 0f), render(grade(150, 100), 0f))
    }

    @Test fun legacyAndOrdinaryEditsStayIdenticalWhileNewFilesUseNxResponse() {
        val r = grade(210).copy(colorBlender = Np3ColorBlender(
            red = Np3ColorBlenderValues(hue = -25)))
        val loaded = Np3Codec.parse(Np3Codec.write(r))
        val edit = mapOf("grading.midTone.hue" to 210f, "grading.midTone.chroma" to 60f,
            "blender.red.hue" to -25f)
        assertArrayEquals(StyleOps.buildStyleParams(edit),
            StyleOps.buildStyleParams(loaded.copy(gradingVersion = 1)), 0f)
        assertEquals(render(r), render(loaded))
        assertTrue(render(loaded).second < 0)
        assertTrue(render(loaded.copy(gradingVersion = 1)).second > 0)
    }

    @Test fun nxZoneOffsetsAreIndependentOfWriter() {
        val bytes = Np3Codec.write(Np3Recipe("fixed"))
        byteArrayOf(0x80.toByte(), 0xd2.toByte(), 0x9e.toByte(), 0x80.toByte()).copyInto(bytes, 0x170)
        val parsed = Np3Codec.parse(bytes)
        assertEquals(Np3ColorGradingValues(210, 30), parsed.colorGrading.shadows)
        assertEquals(Np3ColorGradingValues(), parsed.colorGrading.highlights)
        assertEquals(0f, render(parsed, 85f).third, 0.1f)
        assertTrue(render(parsed, 20f).third < -4f)
        assertArrayEquals(bytes, Np3Codec.write(parsed))
        val edited = parsed.withNp3Value("grading.highlights.chroma", 15f)
        assertEquals(2, edited.gradingVersion)
        assertEquals(143, Np3Codec.write(edited)[0x17a].toInt() and 255)
        assertEquals(edited, Np3Codec.parse(Np3Codec.write(edited)))
    }

    @Test fun unrelatedFamilyCannotUndoRedAndNeutralsStayNeutral() {
        val red = Np3ColorBlenderValues(hue = 80, brightness = 50)
        val r = Np3Recipe("test", colorBlender = Np3ColorBlender(red = red))
        val both = r.copy(colorBlender = r.colorBlender.copy(blue = red))
        val result = render(r, 50f, 80f, 67f)
        assertTrue(result.first > 54f && result.third > 67f)
        assertEquals(result, render(both, 50f, 80f, 67f))
        assertEquals(Triple(50f, 0f, 0f), render(both))
    }

    @Test fun legacyZoneWeightsSumToOne() {
        val v = Np3ColorGradingValues(240, 50, 10)
        for (blend in listOf(0, 50, 100)) for (balance in listOf(-100, 0, 100)) {
            val r = Np3Recipe("test", gradingVersion = 1, colorGrading = Np3ColorGrading(v, v, v, blend, balance))
            for (i in 0..100) {
                val (l, a, b) = render(r, i.toFloat())
                assertEquals(i + 1.2f, l, 0.00002f)
                assertEquals(144f, a*a + b*b, 0.0001f)
            }
        }
    }

    @Test fun balanceAndBlendMoveZoneBoundaries() {
        fun blue(balance: Int, blend: Int) = render(Np3Recipe("test", colorGrading =
            Np3ColorGrading(highlights = Np3ColorGradingValues(240, 60),
                balance = balance, blending = blend)), 55f).third
        assertTrue(blue(100, 50) < blue(-100, 50))
        assertTrue(blue(0, 100) < blue(0, 0))
    }

    @Test fun calibratedStrongWheelAndBlendAreContinuous() {
        for (h in listOf(0, 60, 120, 150, 210, 270, 330, 360)) {
            assertEquals(render(grade(h, 100)), render(grade(h + 360, 100)))
        }
        val sample = grade(195, 75)
        fun adjusted(balance: Int, blend: Int, level: Float) = render(sample.copy(
            colorGrading = sample.colorGrading.copy(balance = balance, blending = blend)), level)
        for (balance in listOf(-100, -50, 0, 50, 100)) {
            for (blend in listOf(0, 25, 50, 75, 100)) {
                assertEquals(Triple(100f, 0f, 0f), adjusted(balance, blend, 100f))
                for (level in 10..90 step 10) {
                    val left = adjusted(balance, blend, level - 0.001f)
                    val right = adjusted(balance, blend, level + 0.001f)
                    assertEquals(left.third, right.third, 0.5f)
                }
            }
        }
    }

    @Test fun middleCorrectionStaysInsideMeasuredBalanceInterval() {
        val r = grade(210, 85)
        fun extra(balance: Int) = StyleOps.buildStyleParams(r.copy(
            colorGrading = r.colorGrading.copy(balance = balance)))!!.takeLast(22)
        assertTrue(extra(0).any { it != 0f })
        assertEquals(extra(0).map { it * 0.5f }, extra(25))
        for (balance in listOf(-100, -50, 50, 100)) {
            assertTrue(extra(balance).all { it == 0f })
        }
    }
}
