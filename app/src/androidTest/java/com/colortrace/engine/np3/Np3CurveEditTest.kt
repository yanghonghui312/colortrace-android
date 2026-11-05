package com.colortrace.engine.np3

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader

/**
 * 曲线编辑器 v2 引擎锚（M13 曲线 v2）：Np3CurveEdit 的插值语义与数据防线。
 *
 * ① 恒等特例：全对角点集 → raw 与渲染器恒等公式**逐位相等**（保证
 *    "加了曲线没动"不触发渲染——active() 的 ±1 判定稳过）；
 * ② 过点性：PCHIP 曲线在控制点处精确过点（raw 换算回 0..255 域 ≤1）；
 * ③ 单调性：单调点集 → raw 单调不减（PCHIP 保形——防 banding 的核心承诺）；
 * ④ 渲染联动：编辑产物（离对角）→ Np3Renderer.active()=true；
 * ⑤ sanitizer：乱序/越界/同 x 重复的防线行为；
 * ⑥ 退化为 n<2 → 恒等。
 */
@RunWith(AndroidJUnit4::class)
class Np3CurveEditTest {

    @Before
    fun setUp() {
        assertTrue("OpenCV native 加载失败", OpenCVLoader.initLocal())
    }

    @Test
    fun identityPointsGiveExactIdentityRaw() {
        val raw = Np3CurveEdit.buildRaw(Np3CurveEdit.identityPoints())
        assertEquals(257, raw.size)
        for (i in 0..256) {
            assertEquals("raw[$i] 与渲染器恒等公式逐位一致",
                         Np3CurveEdit.identityRaw(i), raw[i])
        }
        // 对角线上多点同理（编辑过程中间态）
        val raw2 = Np3CurveEdit.buildRaw(listOf(
            Np3ToneCurvePoint(0, 0), Np3ToneCurvePoint(64, 64),
            Np3ToneCurvePoint(192, 192), Np3ToneCurvePoint(255, 255)))
        for (i in 0..256) assertEquals(Np3CurveEdit.identityRaw(i), raw2[i])
    }

    @Test
    fun curvePassesThroughControlPoints() {
        // 控制点 (64, 80)：raw 域期望 = 80×32767/255 = 10287.7；渲染器消费端在
        // pos = x×256/255 = 64.25 处线性插值 raw[64]/raw[65]——过点性按该式断言
        val pts = listOf(Np3ToneCurvePoint(0, 0), Np3ToneCurvePoint(64, 80),
                         Np3ToneCurvePoint(255, 255))
        val raw = Np3CurveEdit.buildRaw(pts)
        val expect = 80.0 * 32767.0 / 255.0
        val pos = 64.0 * 256.0 / 255.0
        val i0 = pos.toInt()
        val f = pos - i0
        val v = raw[i0] * (1 - f) + raw[i0 + 1] * f
        // 容差 130 raw units（≈1 u8）：采样点与控制点错开 ≤0.5 输入单位，
        // 段斜率 ≤2 ⇒ 偏差 ≤1 y 单位；渲染本身 u8 量化，1 u8 内即"过点"
        assertTrue("x=64 处应过点（v=$v expect=$expect）", Math.abs(v - expect) <= 130.0)
        // 第二个内部点
        val pts2 = listOf(Np3ToneCurvePoint(0, 0), Np3ToneCurvePoint(128, 40),
                          Np3ToneCurvePoint(255, 255))
        val raw2 = Np3CurveEdit.buildRaw(pts2)
        val expect2 = 40.0 * 32767.0 / 255.0
        val pos2 = 128.0 * 256.0 / 255.0
        val v2 = raw2[128] * (1 - (pos2 - 128)) + raw2[129] * (pos2 - 128)
        assertTrue("x=128 处应过点（v2=$v2 expect2=$expect2）",
                   Math.abs(v2 - expect2) <= 130.0)
    }

    @Test
    fun monotonePointsStayMonotone() {
        // 单调点集（提亮暗部 + 压高光）→ raw 必须单调不减（PCHIP 保形）
        val pts = listOf(Np3ToneCurvePoint(0, 0), Np3ToneCurvePoint(64, 96),
                         Np3ToneCurvePoint(128, 150), Np3ToneCurvePoint(192, 200),
                         Np3ToneCurvePoint(255, 230))
        val raw = Np3CurveEdit.buildRaw(pts)
        for (i in 1..256) {
            assertTrue("raw[$i]=${raw[i]} < raw[${i - 1}]=${raw[i - 1]} 破坏单调性",
                       raw[i] >= raw[i - 1])
        }
        // 端点斜率修正语义：S 形（暗部提亮+亮部压暗）也不许越 0..32767
        // （buildRaw 内已 coerce；此处锁"不越界"承诺）
        val raw2 = Np3CurveEdit.buildRaw(listOf(
            Np3ToneCurvePoint(0, 30), Np3ToneCurvePoint(85, 200),
            Np3ToneCurvePoint(170, 20), Np3ToneCurvePoint(255, 240)))
        assertEquals(-1, raw2.indexOfFirst { it < 0 || it > 32767 })
    }

    @Test
    fun editedCurveActivatesRenderer() {
        // 编辑产物（离对角）→ 渲染器 active；恒等 → 不激活（联动语义闭环）
        val edited = listOf(Np3ToneCurvePoint(0, 0), Np3ToneCurvePoint(128, 180),
                            Np3ToneCurvePoint(255, 255))
        val r1 = Np3Recipe(name = "t", toneCurve = Np3ToneCurve(
            Np3CurveEdit.buildRaw(edited), edited))
        assertTrue("编辑后的曲线必须激活渲染", Np3Renderer.active(r1))
        val r2 = Np3Recipe(name = "t", toneCurve = Np3ToneCurve(
            Np3CurveEdit.buildRaw(Np3CurveEdit.identityPoints()),
            Np3CurveEdit.identityPoints()))
        assertFalse("恒等曲线不得激活渲染", Np3Renderer.active(r2))
    }

    @Test
    fun sanitizeClampsSortsDedupes() {
        val out = Np3CurveEdit.sanitize(listOf(
            Np3ToneCurvePoint(255, 255),          // 乱序
            Np3ToneCurvePoint(300, -5),           // 越界 → clamp (255,0)
            Np3ToneCurvePoint(64, 80),
            Np3ToneCurvePoint(64, 20),            // 同 x：保 y 大者 (64,80)
            Np3ToneCurvePoint(64, 80),            // 完全重复：丢弃
            Np3ToneCurvePoint(-3, 400),           // 越界 → (0,255)
        ))
        // 排序后：(-3,400)→(0,255)，(64,20)与(64,80)同 x 保 80，(300,-5)→(255,0)
        // 与 (255,255) 同 x → 保 y 大者 255
        assertEquals(listOf(Np3ToneCurvePoint(0, 255), Np3ToneCurvePoint(64, 80),
                            Np3ToneCurvePoint(255, 255)), out)
    }

    @Test
    fun fewerThanTwoPointsFallBackToIdentity() {
        val raw0 = Np3CurveEdit.buildRaw(emptyList())
        val raw1 = Np3CurveEdit.buildRaw(listOf(Np3ToneCurvePoint(120, 90)))
        for (i in 0..256) {
            assertEquals(Np3CurveEdit.identityRaw(i), raw0[i])
            assertEquals(Np3CurveEdit.identityRaw(i), raw1[i])
        }
    }
}
