package com.colortrace.engine.np3

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.colortrace.engine.DevelopSpec
import com.colortrace.poc.ui.DEV_TONE_TO_NP3
import com.colortrace.poc.ui.NP3_BASIC_SPECS
import com.colortrace.poc.ui.NP3_BLENDER_ATTRS
import com.colortrace.poc.ui.NP3_GRADING_ATTRS
import com.colortrace.poc.ui.NP3_GRADING_EXTRA
import com.colortrace.engine.np3.np3Value
import com.colortrace.poc.ui.quantizeToStep
import com.colortrace.poc.ui.withNp3Value
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 云创参数面板规格表 ↔ Np3Recipe 字段域对齐锁定（M12e）。
 *
 * 规格表（UI 侧）与配方模型（engine 侧）分居两处——滑杆范围/步进若与字段域漂移，
 * 拖出来的值会被 coerce 静默截断或写不进配方。这里锁三件事：
 * ①每条规格的默认值都在范围内且**落格**（步进量化幂等）；②withNp3Value∘np3Value
 * 全键位往返一致（含混色器 8 族 × 分级 3 区）；③曲线哨兵参数集 = 机内语义五项。
 */
@RunWith(AndroidJUnit4::class)
class Np3PanelSpecTest {

    private val defaults = Np3Recipe(name = "spec")

    @Test
    fun basicSpecsContainDefaultsOnGrid() {
        for (s in NP3_BASIC_SPECS) {
            val def = defaults.np3Value(s.key)
            assertTrue("${s.key} 默认值 $def 应在 [${s.min}, ${s.max}]",
                       s.min <= def && def <= s.max)
            assertEquals("${s.key} 默认值应落在步进格点上", def,
                         quantizeToStep(def, s), 1e-4f)
        }
    }

    @Test
    fun basicSpecsRoundTripAcrossRange() {
        for (s in NP3_BASIC_SPECS) {
            for (t in listOf(s.min, (s.min + s.max) / 2f, s.max)) {
                val v = quantizeToStep(t, s)
                val back = defaults.withNp3Value(s.key, v).np3Value(s.key)
                assertEquals("${s.key} 写读往返（t=$t）", v, back, 1e-4f)
            }
        }
    }

    @Test
    fun curveSentinelSetMatchesCameraSemantics() {
        // 机内语义：配方带自定义曲线时，对比/高光/阴影/白/黑五项不可调
        // （Np3Codec 解析时有曲线即恒 0——两处必须同集，否则 UI 与文件语义漂移）
        val expected = setOf("contrast", "highlights", "shadows",
                             "whiteLevel", "blackLevel")
        assertEquals(expected,
                     NP3_BASIC_SPECS.filter { it.curveSentinel }.map { it.key }.toSet())
    }

    @Test
    fun blenderAndGradingAllKeysRoundTrip() {
        val families = listOf("red", "orange", "yellow", "green",
                              "cyan", "blue", "purple", "magenta")
        val zones = listOf("highlights", "midTone", "shadows")
        for (f in families) for (a in NP3_BLENDER_ATTRS) {
            val key = "blender.$f.${a.key}"
            for (t in listOf(a.min, (a.min + a.max) / 2f, a.max)) {
                val v = quantizeToStep(t, a)
                val back = defaults.withNp3Value(key, v).np3Value(key)
                assertEquals("$key 往返（t=$t）", v, back, 1e-4f)
            }
        }
        for (z in zones) for (a in NP3_GRADING_ATTRS) {
            val key = "grading.$z.${a.key}"
            for (t in listOf(a.min, (a.min + a.max) / 2f, a.max)) {
                val v = quantizeToStep(t, a)
                val back = defaults.withNp3Value(key, v).np3Value(key)
                assertEquals("$key 往返（t=$t）", v, back, 1e-4f)
            }
        }
        for (s in NP3_GRADING_EXTRA) {
            val key = "grading.${s.key}"
            val v = quantizeToStep((s.min + s.max) / 2f, s)
            assertEquals(key, v, defaults.withNp3Value(key, v).np3Value(key), 1e-4f)
        }
        // 分级默认值：混合 50 / 平衡 0（机内"标准"档口径）
        assertEquals(50f, defaults.np3Value("grading.blending"), 0f)
        assertEquals(0f, defaults.np3Value("grading.balance"), 0f)
    }

    @Test
    fun quantizeSnapsToQuarterForSharpening() {
        val sharp = NP3_BASIC_SPECS.first { it.key == "sharpning" }
        assertEquals(0.25f, sharp.step, 0f)
        assertEquals(2.25f, quantizeToStep(2.26f, sharp), 1e-4f)
        assertEquals(-3f, quantizeToStep(-99f, sharp), 1e-4f)
        assertEquals(9f, quantizeToStep(99f, sharp), 1e-4f)
    }

    @Test
    fun devToneRoutingKeysExistAndShareScale() {
        // 微调整合（M12e+）键位路由锁定：云创会话由配方接管的 develop 键
        // 必须两侧都存在、**同刻度**（Np3Renderer 阶段②直映 DevelopSpec 的前提），
        // 集合恰为影调五项 + 饱和度——键位/范围漂移会在这里炸而不是静默截断。
        val expected = mapOf("contrast" to "contrast", "highlights" to "highlights",
                             "shadows" to "shadows", "whites" to "whiteLevel",
                             "blacks" to "blackLevel", "saturation" to "saturation")
        assertEquals(expected, DEV_TONE_TO_NP3)
        for ((devKey, np3Key) in DEV_TONE_TO_NP3) {
            val d = DevelopSpec.BY_KEY[devKey]!!
            val s = NP3_BASIC_SPECS.first { it.key == np3Key }
            assertEquals("$devKey ↔ $np3Key min 应同刻度", d.min, s.min, 0f)
            assertEquals("$devKey ↔ $np3Key max 应同刻度", d.max, s.max, 0f)
            // 写读往返穿过路由键（云创会话滑杆 → recipe 的路径）
            assertEquals("$devKey ↔ $np3Key 往返", 50f,
                         defaults.withNp3Value(np3Key, 50f).np3Value(np3Key), 1e-4f)
        }
    }
}
