package com.colortrace.engine.np3

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.engine.NativeKernels
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.io.File

/** 色块只用于逐点颜色运算，禁止在压紧的色块上测试锐化、清晰度等空间算子。 */
@RunWith(AndroidJUnit4::class)
class Np3CalibrationTest {
    private fun recipes(): List<Np3Recipe> {
        val points = listOf(Np3ToneCurvePoint(0, 0), Np3ToneCurvePoint(128, 146),
            Np3ToneCurvePoint(255, 255))
        val cool = Np3ColorGradingValues(210, 30)
        val warm = Np3ColorGradingValues(45, 30)
        val chromaDrop = Np3ColorBlenderValues(chroma = -35)
        return listOf(
            Np3Recipe("neutral"),
            // 名称沿用第一阶段，固定原始字节及对应的 NX 显影，避免改变测试输入。
            Np3Recipe("shadow210", colorGrading = Np3ColorGrading(highlights = cool)),
            Np3Recipe("high210", colorGrading = Np3ColorGrading(shadows = cool)),
            Np3Recipe("high45", colorGrading = Np3ColorGrading(shadows = warm)),
            Np3Recipe("contrast", contrast = 25),
            Np3Recipe("saturation", saturation = 25),
            Np3Recipe("shadows", shadows = 30),
            Np3Recipe("highlights", highlights = -30),
            Np3Recipe("orange", colorBlender = Np3ColorBlender(orange = chromaDrop)),
            Np3Recipe("redC", colorBlender = Np3ColorBlender(red = chromaDrop)),
            Np3Recipe("yellowC", colorBlender = Np3ColorBlender(yellow = chromaDrop)),
            Np3Recipe("greenC", colorBlender = Np3ColorBlender(green = chromaDrop)),
            Np3Recipe("cyanC", colorBlender = Np3ColorBlender(cyan = chromaDrop)),
            Np3Recipe("blueC", colorBlender = Np3ColorBlender(blue = chromaDrop)),
            Np3Recipe("purpleC", colorBlender = Np3ColorBlender(purple = chromaDrop)),
            Np3Recipe("magentaC", colorBlender = Np3ColorBlender(magenta = chromaDrop)),
            Np3Recipe("mid45", colorGrading = Np3ColorGrading(midTone = warm)),
            Np3Recipe("mid210low", colorGrading = Np3ColorGrading(midTone = cool.copy(chroma = 10))),
            Np3Recipe("mid210high", colorGrading = Np3ColorGrading(midTone = cool.copy(chroma = 50))),
            Np3Recipe("blue", colorBlender = Np3ColorBlender(blue = Np3ColorBlenderValues(hue = 30))),
            Np3Recipe("curve", toneCurve = Np3ToneCurve(Np3CurveEdit.buildRaw(points), points)),
            Np3Recipe("holdout", contrast = 12, saturation = -10,
                colorBlender = Np3ColorBlender(orange = Np3ColorBlenderValues(chroma = -20)),
                colorGrading = Np3ColorGrading(highlights = Np3ColorGradingValues(200, 15),
                    shadows = Np3ColorGradingValues(42, 12)))
        ) + (0 until 360 step 30).map { hue ->
            Np3Recipe("mid$hue", colorGrading = Np3ColorGrading(midTone = cool.copy(hue = hue)))
        } + listOf("s" to Np3ColorGrading(shadows = cool), "m" to Np3ColorGrading(midTone = cool),
            "h" to Np3ColorGrading(highlights = cool)).flatMap { (zone, g) ->
            listOf(0, 100).map { Np3Recipe("${zone}Mix$it", colorGrading = g.copy(blending = it)) } +
                listOf(-100, -50, 50, 100).map {
                    Np3Recipe("${zone}Bal$it", colorGrading = g.copy(balance = it))
                }
        } + listOf(0, 60, 120, 150, 210, 270, 330).map {
            Np3Recipe("strong$it", colorGrading = Np3ColorGrading(midTone = Np3ColorGradingValues(it, 100)))
        } + listOf(
            Np3Recipe("testStrong", colorGrading = Np3ColorGrading(midTone = Np3ColorGradingValues(195, 75))),
            Np3Recipe("testMix", colorGrading = Np3ColorGrading(shadows = warm, highlights = cool, blending = 25)),
            Np3Recipe("testBal", colorGrading = Np3ColorGrading(shadows = cool, midTone = warm, balance = 35)),
            Np3Recipe("testCombo", colorGrading = Np3ColorGrading(shadows = cool.copy(chroma = 65),
                midTone = warm.copy(chroma = 15), highlights = Np3ColorGradingValues(325, 40),
                blending = 80, balance = -65)),
            Np3Recipe("checkWarm", colorGrading = Np3ColorGrading(midTone = Np3ColorGradingValues(28, 80))),
            Np3Recipe("checkBlue", colorGrading = Np3ColorGrading(midTone = Np3ColorGradingValues(225, 85))),
            Np3Recipe("checkGreen", colorGrading = Np3ColorGrading(midTone = Np3ColorGradingValues(135, 65))),
            Np3Recipe("checkPortrait", colorGrading = Np3ColorGrading(shadows = Np3ColorGradingValues(215, 28),
                midTone = Np3ColorGradingValues(32, 18), highlights = Np3ColorGradingValues(48, 20),
                blending = 60, balance = 15)),
            Np3Recipe("checkSplit", colorGrading = Np3ColorGrading(shadows = Np3ColorGradingValues(265, 60),
                highlights = Np3ColorGradingValues(40, 55), blending = 35, balance = -25))
        )
    }

    @Test fun measure() {
        val mode = InstrumentationRegistry.getArguments().getString("calibration")
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "np3-cal")
        if (mode != null) check(dir.isDirectory || dir.mkdirs())
        val input = if (mode == "render") {
            assertTrue(OpenCVLoader.initLocal())
            assertTrue(NativeKernels.useNative)
            File(dir, "input.rgb").readBytes().also { require(it.size in 3..300000 && it.size % 3 == 0) }
        } else null
        for (recipe in recipes()) {
            val data = Np3Codec.write(recipe)
            val parsed = Np3Codec.parse(data)
            assertEquals(recipe, parsed)
            if (mode == "prepare") File(dir, recipe.name + ".NP3").writeBytes(data)
            if (input == null) continue
            assertArrayEquals(data, File(dir, recipe.name + ".NP3").readBytes())
            render(dir, recipe.name, parsed, input)
            // 模拟第一阶段按当时字段名保存的无版本 JSON，单独校验旧作品外观。
            val zones = parsed.colorGrading
            val old = Np3Codec.toJson(parsed.copy(colorGrading = zones.copy(
                shadows = zones.highlights, highlights = zones.shadows)))
            old.remove("gradingVersion")
            render(dir, recipe.name + "-legacy", Np3Codec.fromJson(old), input)
            // 仅诊断两个单区配方，原始文件、解析结果和生产路径均不改写。
            if (recipe.name == "shadow210" || recipe.name == "high45") {
                val g = parsed.colorGrading
                render(dir, recipe.name + "-swapped", parsed.copy(colorGrading = g.copy(
                    shadows = g.highlights, highlights = g.shadows)), input)
            }
        }
    }

    private fun render(dir: File, name: String, parsed: Np3Recipe, input: ByteArray) {
        val pixels = FloatArray(input.size) { (input[it].toInt() and 255) / 255f }
        val mat = Mat(1, pixels.size / 3, CvType.CV_32FC3)
        try {
            mat.put(0, 0, pixels)
            Np3Renderer.apply(mat, parsed, 1f)
            mat.get(0, 0, pixels)
            val result = ByteArray(pixels.size) {
                check(pixels[it].isFinite())
                (pixels[it].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            }
            if (name == "neutral") assertArrayEquals(input, result)
            File(dir, name + ".rgb").writeBytes(result)
        } finally { mat.release() }
    }
}
