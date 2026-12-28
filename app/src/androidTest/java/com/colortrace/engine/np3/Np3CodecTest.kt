package com.colortrace.engine.np3

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.poc.TestIO
import org.json.JSONArray
import org.json.JSONObject
import com.colortrace.poc.ui.withNp3Value
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/**
 * NP3 编解码金标关卡（M12a）：金标 = ssssota/nikon-flexible-color-picture-control
 * （MIT）官方 13 样本 + 其 TS 解析器输出的期望值 JSON（由
 * output/ref/ssssota-np3/gen_goldens.mjs 从 TS 源生成，零转录）。
 *
 * 关卡：①解析逐字段对拍 TS；②**写出逐字节等于原样本**（byte-exact 往返）；
 * ③parse∘write 幂等；④默认配方写出 == vanilla 模板；⑤emoji 注释 256 code
 * units 截断（悬空高代理回退，官方 App 同口径）；⑥畸形输入防御。
 */
@RunWith(AndroidJUnit4::class)
class Np3CodecTest {
    @Test fun unversionedJsonKeepsNamedZonesAcrossEditsAndReloads() {
        val current = Np3Recipe("zones", colorGrading = Np3ColorGrading(
            shadows = Np3ColorGradingValues(210, 30)))
        val json = Np3Codec.toJson(current)
        assertEquals(current, Np3Codec.fromJson(json))
        json.remove("gradingVersion")
        val legacy = Np3Codec.fromJson(json)
        assertEquals(current.copy(gradingVersion = 1), legacy)
        val edited = legacy.withNp3Value("grading.shadows.chroma", 20f)
        assertEquals(1, edited.gradingVersion)
        assertEquals(edited, Np3Codec.fromJson(Np3Codec.toJson(edited)))
    }

    @Test fun invalidJsonCurveFailsBeforeRendering() {
        val raw = JSONArray()
        val recipe = JSONObject().put("toneCurve", JSONObject()
            .put("raw", raw).put("points", JSONArray()))
        assertThrows(IllegalArgumentException::class.java) { Np3Codec.fromJson(recipe) }
        repeat(257) { raw.put(it) }
        assertEquals(257, Np3Codec.fromJson(recipe).toneCurve!!.raw.size)
        raw.put(0, -1)
        assertThrows(IllegalArgumentException::class.java) { Np3Codec.fromJson(recipe) }
    }


    private val samples = listOf(
        "vanilla.NP3", "comment-a.NP3", "comment-ab.NP3", "comment-abcde.NP3",
        "comment-hello-in-jp.NP3", "longest-comment.NP3", "longest-comment-emj.NP3",
        "longest-comment-jp.NP3", "tonecurve-noop.NP3", "comment-a-tonecurve.NP3",
        "tonecurve-black.NP3", "tonecurve-white.NP3", "tonecurve-max-point.NP3",
    )

    private fun sample(name: String): ByteArray = TestIO.assetBytes("np3/$name")
    private fun expected(): JSONObject = JSONObject(TestIO.assetText("np3/expected.json"))

    private val BLENDER_KEYS = listOf(
        "red", "orange", "yellow", "green", "cyan", "blue", "purple", "magenta")
    private val GRADING_KEYS = listOf("highlights", "midTone", "shadows")

    // ---- ① 解析逐字段对拍 TS 期望值 ----

    @Test
    fun parseMatchesTsGolden_forAllSamples() {
        val expected = expected()
        for (name in samples) {
            val r = Np3Codec.parse(sample(name))
            val e = expected.getJSONObject(name)
            assertEquals("$name.name", e.getString("name"), r.name)
            assertEquals("$name.comment",
                         if (e.isNull("comment")) null else e.getString("comment"),
                         r.comment)
            assertEquals("$name.sharpning", e.getDouble("sharpning"), r.sharpning, 0.0)
            assertEquals("$name.midRangeSharpning",
                         e.getDouble("midRangeSharpning"), r.midRangeSharpning, 0.0)
            assertEquals("$name.clarity", e.getDouble("clarity"), r.clarity, 0.0)
            for (k in listOf("contrast", "highlights", "shadows", "whiteLevel",
                             "blackLevel", "saturation")) {
                assertEquals("$name.$k", e.getInt(k), intField(r, k))
            }
            for (k in BLENDER_KEYS) {
                val b = e.getJSONObject("colorBlender").getJSONObject(k)
                val v = blenderField(r, k)
                assertEquals("$name.blender.$k.hue", b.getInt("hue"), v.hue)
                assertEquals("$name.blender.$k.chroma", b.getInt("chroma"), v.chroma)
                assertEquals("$name.blender.$k.brightness",
                             b.getInt("brightness"), v.brightness)
            }
            for (k in GRADING_KEYS) {
                val g = e.getJSONObject("colorGrading").getJSONObject(k)
                val v = gradingField(r, k)
                assertEquals("$name.grading.$k.hue", g.getInt("hue"), v.hue)
                assertEquals("$name.grading.$k.chroma", g.getInt("chroma"), v.chroma)
                assertEquals("$name.grading.$k.brightness",
                             g.getInt("brightness"), v.brightness)
            }
            assertEquals("$name.grading.blending",
                         e.getJSONObject("colorGrading").getInt("blending"),
                         r.colorGrading.blending)
            assertEquals("$name.grading.balance",
                         e.getJSONObject("colorGrading").getInt("balance"),
                         r.colorGrading.balance)
            if (e.isNull("toneCurve")) {
                assertNull("$name.toneCurve 应为 null", r.toneCurve)
            } else {
                val t = e.getJSONObject("toneCurve")!!
                val curve = r.toneCurve!!
                val raw = t.getJSONArray("raw")
                assertEquals("$name.curve.raw.size", raw.length(), curve.raw.size)
                for (i in 0 until raw.length()) {
                    assertEquals("$name.curve.raw[$i]", raw.getInt(i), curve.raw[i])
                }
                val pts = t.getJSONArray("points")
                assertEquals("$name.curve.points.size", pts.length(), curve.points.size)
                for (i in 0 until pts.length()) {
                    val p = pts.getJSONObject(i)
                    assertEquals("$name.curve.points[$i].x", p.getInt("x"),
                                 curve.points[i].x)
                    assertEquals("$name.curve.points[$i].y", p.getInt("y"),
                                 curve.points[i].y)
                }
            }
        }
    }

    // ---- ② 写出逐字节 == 原样本（最强金标） ----

    @Test
    fun serializeIsByteExact_forAllSamples() {
        for (name in samples) {
            val r = Np3Codec.parse(sample(name))
            assertArrayEquals("$name: write(parse(buf)) 必须逐字节等于原文件",
                              sample(name), Np3Codec.write(r))
        }
    }

    @Test
    fun roundTripParseWriteParseIsStable() {
        for (name in samples) {
            val r1 = Np3Codec.parse(sample(name))
            val r2 = Np3Codec.parse(Np3Codec.write(r1))
            assertEquals("$name: parse∘write∘parse 应与一次 parse 相等", r1, r2)
        }
    }

    // ---- ④ 默认配方写出 == vanilla 模板 ----

    @Test
    fun writerDefaultsMatchVanillaTemplate() {
        val bytes = Np3Codec.write(Np3Recipe(name = "vanilla"))
        assertArrayEquals("默认配方写出应逐字节等于 vanilla.NP3",
                          sample("vanilla.NP3"), bytes)
    }

    // ---- ⑤ 注释截断边界（官方 App 同口径） ----

    @Test
    fun emojiCommentTrimmedLikeOfficialApp() {
        val sample = sample("longest-comment-emj.NP3")
        // 24 个家庭 emoji（264 code units）→ 截到 256，悬空低代理不做特殊处理、
        // 高代理回退一位——官方 App 行为（ssssota samples.test.ts 同款断言）
        val r = Np3Recipe(name = "longest-comment-emj",
                          comment = "👨‍👩‍👧‍👦".repeat(24))
        assertArrayEquals("超长 emoji 注释的截断字节必须与官方样本一致",
                          sample, Np3Codec.write(r))
    }

    @Test
    fun overlongCommentClampedTo256CodeUnits() {
        val jp = "あいうえおかきくけこさしすせそたちつてと"
        val r = Np3Codec.parse(Np3Codec.write(
            Np3Recipe(name = "long-comment-trip", comment = jp.repeat(130))))
        assertEquals(jp.repeat(13).substring(0, 256), r.comment)
        assertEquals(256, r.comment!!.length)
    }

    // ---- ⑥ 防御（有意偏差：TS 静默 NaN，这里显式抛） ----

    @Test
    fun shortBufferRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            Np3Codec.parse(ByteArray(100))
        }
    }

    @Test
    fun nameTooLongRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            Np3Codec.write(Np3Recipe(name = "12345678901234567890"))   // 20 字符
        }
    }

    // ---- 反射式字段访问（断言助手） ----

    private fun intField(r: Np3Recipe, key: String): Int = when (key) {
        "contrast" -> r.contrast
        "highlights" -> r.highlights
        "shadows" -> r.shadows
        "whiteLevel" -> r.whiteLevel
        "blackLevel" -> r.blackLevel
        "saturation" -> r.saturation
        else -> throw IllegalArgumentException(key)
    }

    private fun blenderField(r: Np3Recipe, key: String): Np3ColorBlenderValues =
        when (key) {
            "red" -> r.colorBlender.red
            "orange" -> r.colorBlender.orange
            "yellow" -> r.colorBlender.yellow
            "green" -> r.colorBlender.green
            "cyan" -> r.colorBlender.cyan
            "blue" -> r.colorBlender.blue
            "purple" -> r.colorBlender.purple
            "magenta" -> r.colorBlender.magenta
            else -> throw IllegalArgumentException(key)
        }

    private fun gradingField(r: Np3Recipe, key: String): Np3ColorGradingValues =
        when (key) {
            "highlights" -> r.colorGrading.highlights
            "midTone" -> r.colorGrading.midTone
            "shadows" -> r.colorGrading.shadows
            else -> throw IllegalArgumentException(key)
        }
}
