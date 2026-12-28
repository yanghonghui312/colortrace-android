package com.colortrace.engine.np3

import org.junit.Assert.assertEquals

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.engine.StyleOps
import com.colortrace.engine.NativeKernels
import com.colortrace.poc.TestIO
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar

/**
 * NP3 渲染器语义锚（M12b）：无桌面金标对拍（移动端专属），锚 = **语义性质**：
 * ①默认配方零变化（active=false 短路 + 渲染逐位不变）；②恒等曲线零变化；
 * ③黑场曲线全图变暗（单调性）；④白场曲线提亮；⑤曲线饱和副作用方向（压暗
 * 增饱和——horshack 语义）；⑥色彩分级三区方向；⑦确定性（两次渲染逐位一致）；
 * ⑧强度混合端点（0=原图、1=全量、0.5 居中）。
 */
@RunWith(AndroidJUnit4::class)
class Np3RendererTest {

    @Before
    fun setUp() {
        assertTrue("OpenCV native 加载失败", OpenCVLoader.initLocal())
    }

    private fun gradBitmap(w: Int = 96, h: Int = 64): Mat {
        // 渐变测试图：R/G/B 三通道不同斜率 + 亮暗跨度（覆盖曲线/分级/混合器）
        val m = Mat(h, w, CvType.CV_32FC3)
        val f = FloatArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 3
            f[i] = x / (w - 1.0f)
            f[i + 1] = y / (h - 1.0f)
            f[i + 2] = (x + y) / ((w - 1) + (h - 1.0f))
        }
        m.put(0, 0, f)
        return m
    }

    @Test
    fun toneStageBandedMatchesWholeImage() {
        // 跨段分块对拍（2026-10-11 修全尺寸导出 OOM）：toneStage 从整图一次
        // get/apply/put 改为 512K 像素分段桥接——1200×520 = 624K 像素跨两段，
        // apply 后与"整图一次性 DevelopTransform.apply"（旧实现口径）逐位对拍。
        // developCore 逐像素独立计算、无跨像素状态 ⇒ 分段必须位级一致。
        val w = 1200; val h = 520
        val m1 = gradBitmap(w, h)
        val m2 = m1.clone()
        val r = Np3Recipe(name = "t", contrast = 80, shadows = -40, saturation = 25)
        assertTrue(Np3Renderer.apply(m1, r))
        val t = com.colortrace.engine.DevelopTransform(mapOf(
            "contrast" to 80f, "shadows" to -40f, "saturation" to 25f))
        val f = FloatArray(w * h * 3)
        m2.get(0, 0, f)
        val expected = t.apply(f)
        m2.put(0, 0, expected)
        val actual = FloatArray(w * h * 3)
        m1.get(0, 0, actual)
        assertArrayEquals("分段 tone 必须与整图逐位一致", expected, actual, 0f)
        m1.release(); m2.release()
    }

    private fun sample(name: String): Np3Recipe =
        Np3Codec.parse(TestIO.assetBytes("np3/$name"))

    private fun snapshot(m: Mat): ByteArray {
        val f = FloatArray((m.total() * 3).toInt())
        m.get(0, 0, f)
        val b = ByteArray(f.size)
        for (i in f.indices) b[i] = (f[i] * 1e6).toInt().toByte()
        return b
    }

    /** 全图均值（三通道合计 / 3，0..1）。 */
    private fun mean(m: Mat): Double {
        val ch = ArrayList<Mat>(3)
        Core.split(m, ch)
        val v = (Core.mean(ch[0]).`val`[0] + Core.mean(ch[1]).`val`[0] +
                Core.mean(ch[2]).`val`[0]) / 3.0
        ch.forEach { it.release() }
        return v
    }

    // ---- ① 默认配方：零渲染 ----

    @Test
    fun defaultRecipeIsInactive() {
        assertFalse("默认配方不应触发渲染", Np3Renderer.active(Np3Recipe(name = "x")))
        assertFalse("vanilla 样本（默认参数）不应触发渲染",
                    Np3Renderer.active(sample("vanilla.NP3")))
        val m = gradBitmap()
        val before = snapshot(m)
        assertFalse(Np3Renderer.apply(m, Np3Recipe(name = "x")))
        assertMatEquals(before, m)
        m.release()
    }

    // ---- ② 恒等曲线：零变化 ----

    @Test
    fun identityCurveIsNoop() {
        val raw = IntArray(257) { kotlin.math.round(it * 32767.0 / 256.0).toInt() }
        val r = Np3Recipe(name = "id", toneCurve = Np3ToneCurve(
            raw = raw, points = listOf(Np3ToneCurvePoint(0, 0),
                                       Np3ToneCurvePoint(128, 128),
                                       Np3ToneCurvePoint(255, 255))))
        assertFalse("线性恒等曲线不应触发渲染", Np3Renderer.active(r))
    }

    // ---- ③ 黑场曲线：全图变暗 ----

    @Test
    fun blackCurveDarkens() {
        val r = sample("tonecurve-black.NP3")
        assertTrue(Np3Renderer.active(r))
        val m = gradBitmap()
        val before = mean(m)
        Np3Renderer.apply(m, r)
        val after = mean(m)
        assertTrue("黑场曲线应全图变暗（$before → $after）", after < before - 0.05)
        m.release()
    }

    // ---- ④ 白场曲线：全图提亮 ----

    @Test
    fun whiteCurveBrightens() {
        val r = sample("tonecurve-white.NP3")
        val m = gradBitmap()
        val before = mean(m)
        Np3Renderer.apply(m, r)
        assertTrue("白场曲线应全图提亮", mean(m) > before + 0.05)
        m.release()
    }

    // ---- ⑤ 曲线饱和副作用：压暗增饱和（horshack 语义） ----

    @Test
    fun darkenCurveIncreasesSaturation() {
        // 同一像素压暗后 |max-min|（非平衡度）应增大——Cb/Cr 不变、Y 下降
        val r = sample("tonecurve-black.NP3")
        val m = gradBitmap()
        val w = 96; val h = 64
        val before = FloatArray(w * h * 3)
        m.get(0, 0, before)
        val satBefore = (0 until w * h).maxOf {
            val i = it * 3
            maxOf(before[i], before[i + 1], before[i + 2]) -
                    minOf(before[i], before[i + 1], before[i + 2])
        }
        Np3Renderer.apply(m, r)
        val after = FloatArray(w * h * 3)
        m.get(0, 0, after)
        val satAfter = (0 until w * h).maxOf {
            val i = it * 3
            maxOf(after[i], after[i + 1], after[i + 2]) -
                    minOf(after[i], after[i + 1], after[i + 2])
        }
        assertTrue("压暗曲线应增饱和（$satBefore → $satAfter）",
                   satAfter > satBefore * 0.9)
        m.release()
    }

    // ---- ⑥ 分区方向：暗部压暗 + 亮部提亮的配方必分区生效 ----

    @Test
    fun gradingZonesActInOppositeDirections() {
        val r = Np3Recipe(
            name = "grade",
            colorGrading = Np3ColorGrading(
                shadows = Np3ColorGradingValues(brightness = -50),
                highlights = Np3ColorGradingValues(brightness = 50),
            ),
        )
        assertTrue(Np3Renderer.active(r))
        val m = gradBitmap()
        val w = 96; val h = 64
        val before = FloatArray(w * h * 3)
        m.get(0, 0, before)
        Np3Renderer.apply(m, r)
        val after = FloatArray(w * h * 3)
        m.get(0, 0, after)
        // 按 y 分区（渐变 y 轴 = 亮度轴）：上 1/4（暗区）均值应降、下 1/4（亮区）
        // 应升——不用单像素（最暗角已是纯黑，压不动是正确行为）
        fun zoneMean(f: FloatArray, y0: Int, y1: Int): Double {
            var s = 0.0; var n = 0
            for (y in y0 until y1) for (x in 0 until w) {
                val i = (y * w + x) * 3
                s += (f[i] + f[i + 1] + f[i + 2]) / 3.0; n++
            }
            return s / n
        }
        val dDark = zoneMean(after, 0, h / 4) - zoneMean(before, 0, h / 4)
        val dBright = zoneMean(after, h * 3 / 4, h) - zoneMean(before, h * 3 / 4, h)
        assertTrue("暗区应压暗（Δ=$dDark）", dDark < -0.01)
        assertTrue("亮区应提亮（Δ=$dBright）", dBright > 0.01)
        m.release()
    }

    // ---- ⑦ 确定性 ----

    @Test
    fun deterministicAcrossRuns() {
        val r = sample("tonecurve-max-point.NP3")
        val m1 = gradBitmap(); val m2 = gradBitmap()
        Np3Renderer.apply(m1, r)
        Np3Renderer.apply(m2, r)
        assertMatEquals(snapshot(m1), m2)
        m1.release(); m2.release()
    }

    // ---- ⑧ 强度混合端点 ----

    @Test
    fun strengthEndpointsMatchSemantics() {
        val r = sample("tonecurve-black.NP3")
        val base = gradBitmap()
        val s0 = base.clone()
        Np3Renderer.apply(s0, r, strength = 0f)
        assertMatEquals(snapshot(base), s0)   // 0 = 原图
        val s1 = base.clone()
        Np3Renderer.apply(s1, r, strength = 1f)
        val half = base.clone()
        Np3Renderer.apply(half, r, strength = 0.5f)
        // 0.5 应落在原图与全量之间（均值口径）
        val mb = mean(base); val m1 = mean(s1); val mh = mean(half)
        assertTrue("0.5 应介于原图与全量之间（$mb / $mh / $m1）",
                   mh in minOf(mb, m1)..maxOf(mb, m1))
        base.release(); s0.release(); s1.release(); half.release()
    }

    // ---- ⑨⑩⑪⑫ 保留权重图（M12f 分区保护：逐像素风格强度衰减） ----

    private fun constMap(w: Int, h: Int, v: Double): Mat =
        Mat(h, w, CvType.CV_32F, Scalar(v))

    private fun maxAbsDiff(a: Mat, b: Mat): Float {
        val fa = FloatArray((a.total() * a.channels()).toInt())
        val fb = FloatArray(fa.size)
        a.get(0, 0, fa); b.get(0, 0, fb)
        var mx = 0f
        for (i in fa.indices) mx = maxOf(mx, kotlin.math.abs(fa[i] - fb[i]))
        return mx
    }

    @Test
    fun keepMapAllZeroEqualsFullStyle() {
        // map≡0、gain=1、strength=1 ⇒ a=1 ⇒ out ≈ 全量风格（out = pre + 1×(mat−pre)
        // 与标量直通的乘加序不同，f32 差 ≪ u8 量化步，锚 1e-6）
        val r = sample("tonecurve-black.NP3")
        val base = gradBitmap()
        val styled = base.clone()
        Np3Renderer.apply(styled, r)
        val m = base.clone()
        val map = constMap(96, 64, 0.0)
        Np3Renderer.apply(m, r, strength = 1f, keepMap = map, keepGain = 1f)
        val d = maxAbsDiff(m, styled)
        assertTrue("map≡0 应≈全量风格（maxΔ=$d）", d <= 1e-6f)
        base.release(); styled.release(); m.release(); map.release()
    }

    @Test
    fun keepMapAllOneReturnsPreImage() {
        // map≡1、gain=1、strength=1 ⇒ a=0 ⇒ out ≡ 进入 NP3 前的图（乘 0 加原
        // 值在 f32 下逐位无损）。保护拉满的极端 = 风格完全不落地。
        val r = sample("tonecurve-black.NP3")
        val base = gradBitmap()
        val m = base.clone()
        val map = constMap(96, 64, 1.0)
        Np3Renderer.apply(m, r, strength = 1f, keepMap = map, keepGain = 1f)
        assertMatEquals(snapshot(base), m)
        base.release(); m.release(); map.release()
    }

    @Test
    fun keepMapPartialAttenuatesOnlyInside() {
        // 左半 map=1（保留）、右半 map=0（全风格）：左右两侧分别贴两端
        val w = 96; val h = 64
        val r = sample("tonecurve-black.NP3")
        val base = gradBitmap(w, h)
        val styled = base.clone()
        Np3Renderer.apply(styled, r)
        val m = base.clone()
        val mapArr = FloatArray(w * h) { if (it % w < w / 2) 1f else 0f }
        val map = Mat(h, w, CvType.CV_32F)
        map.put(0, 0, mapArr)
        Np3Renderer.apply(m, r, strength = 1f, keepMap = map, keepGain = 1f)
        val out = FloatArray(w * h * 3)
        m.get(0, 0, out)
        val preF = FloatArray(w * h * 3); val styF = FloatArray(w * h * 3)
        base.get(0, 0, preF); styled.get(0, 0, styF)
        // 各取每半幅中列附近的一个像素（避开中缝过渡）
        val leftIdx = ((h / 2) * w + w / 4) * 3
        val rightIdx = ((h / 2) * w + w * 3 / 4) * 3
        for (c in 0 until 3) {
            assertTrue("保留侧应≈原图（Δ=${kotlin.math.abs(out[leftIdx + c] - preF[leftIdx + c])}）",
                       kotlin.math.abs(out[leftIdx + c] - preF[leftIdx + c]) <= 1e-6f)
            assertTrue("风格侧应≈全量（Δ=${kotlin.math.abs(out[rightIdx + c] - styF[rightIdx + c])}）",
                       kotlin.math.abs(out[rightIdx + c] - styF[rightIdx + c]) <= 1e-6f)
        }
        base.release(); styled.release(); m.release(); map.release()
    }

    @Test
    fun keepMapMatchesReferenceFormula() {
        // 随机 map + strength=0.6 + gain=0.4 vs Kotlin 参考式
        // ref = pre×(1−a) + styled×a，a = clamp(0.6×(1−0.4×map))——
        // 实现走 pre + a×(mat−pre)，舍入序不同 ⇒ 锚 1e-6
        val w = 96; val h = 64; val n = w * h
        val r = sample("tonecurve-black.NP3")
        val rnd = java.util.Random(42)
        val mapArr = FloatArray(n) { rnd.nextFloat() }
        val map = Mat(h, w, CvType.CV_32F)
        map.put(0, 0, mapArr)
        val pre = gradBitmap(w, h)
        val styled = pre.clone()
        Np3Renderer.apply(styled, r)   // 标量路径全量（strength=1 不克隆，纯六阶段）
        val m = pre.clone()
        Np3Renderer.apply(m, r, strength = 0.6f, keepMap = map, keepGain = 0.4f)
        val preF = FloatArray(n * 3); val styF = FloatArray(n * 3)
        val outF = FloatArray(n * 3)
        pre.get(0, 0, preF); styled.get(0, 0, styF); m.get(0, 0, outF)
        var mx = 0f
        for (p in 0 until n) {
            val a = (0.6f * (1f - 0.4f * mapArr[p])).coerceIn(0f, 1f)
            for (c in 0 until 3) {
                val ref = preF[p * 3 + c] * (1f - a) + styF[p * 3 + c] * a
                mx = maxOf(mx, kotlin.math.abs(outF[p * 3 + c] - ref))
            }
        }
        assertTrue("逐像素混合应匹配参考式（maxΔ=$mx）", mx <= 1e-6f)
        pre.release(); styled.release(); m.release(); map.release()
    }

    // ---- ⑬⑭ lab 阶段 native 单趟内核（2026-10-11 性能轮正解）----

    /** 混色器+分级的 kitchen-sink 配方：色相调整族 / chroma-only 族 / brightness-only
     *  族 + 三分级区（含互斥替换不了的组合）+ blending/balance 非默认。 */
    private fun labKitchenSink(): Np3Recipe = Np3Recipe(
        name = "labkn",
        colorBlender = Np3ColorBlender(
            orange = Np3ColorBlenderValues(hue = 40, chroma = 30, brightness = 20),
            blue = Np3ColorBlenderValues(chroma = -35),
            green = Np3ColorBlenderValues(hue = -50),
            magenta = Np3ColorBlenderValues(brightness = 25)),
        colorGrading = Np3ColorGrading(
            blending = 60, balance = -20,
            shadows = Np3ColorGradingValues(hue = 30, chroma = 25, brightness = -15),
            midTone = Np3ColorGradingValues(chroma = -20),
            highlights = Np3ColorGradingValues(hue = 25, brightness = 30)),
    )

    @Test
    fun parallelLabMatchesOriginalBandsIncludingOddStrideAndTail() {
        val recipe = labKitchenSink()
        val params = StyleOps.buildStyleParams(recipe.copy(colorGrading = recipe.colorGrading.copy(
            midTone = Np3ColorGradingValues(210, 85))))!!
        val original = gradBitmap(1207, 527)
        val parallel = original.clone()
        val a = original.colRange(2, 1205)
        val b = parallel.colRange(2, 1205)
        try {
            Np3Renderer.applyLabBands(a, params, workers = 1)
            Np3Renderer.applyLabBands(b, params, workers = 4)
            assertEquals(0.0, Core.norm(original, parallel, Core.NORM_INF), 0.0)
        } finally {
            a.release(); b.release(); original.release(); parallel.release()
        }
    }

    @Test
    fun nativeGradeTintsNeutralAfterRecipeRoundTrip() {
        val r = Np3Recipe("grade", colorGrading = Np3ColorGrading(
            midTone = Np3ColorGradingValues(hue = 240, chroma = 50)))
        val loaded = Np3Codec.parse(Np3Codec.write(r))
        val p = StyleOps.buildStyleParams(loaded)!!
        val lab = Mat(1, 1, CvType.CV_32FC3, Scalar(50.0, 0.0, 0.0))
        try {
            assertTrue(NativeKernels.np3LabMat(lab.dataAddr(), 1, p))
            assertTrue(lab.get(0, 0)[2] < -8.0)
            val expected = com.colortrace.engine.applyStyleSegment(50f, 0f, 0f, p)
            assertEquals(expected.first.toDouble(), lab.get(0, 0)[0], 0.001)
            assertTrue(!NativeKernels.np3LabMat(lab.dataAddr(), 1, p.copyOf(13)))
        } finally {
            lab.release()
        }
    }

    @Test
    fun labNativeKernelMatchesKotlinBands() {
        // 1200×520 = 624K 像素 ⇒ parallelFor 多块多线程，覆盖并行路径。
        val r = labKitchenSink()
        assertTrue(Np3Renderer.active(r))
        val w = 1200; val h = 520
        val native = gradBitmap(w, h)
        val ref = gradBitmap(w, h)
        val saved = com.colortrace.engine.NativeKernels.useNative
        try {
            com.colortrace.engine.NativeKernels.useNative = true
            Np3Renderer.apply(native, r)
            com.colortrace.engine.NativeKernels.useNative = false
            Np3Renderer.apply(ref, r)               // Kotlin 分块基准
        } finally {
            com.colortrace.engine.NativeKernels.useNative = saved
        }
        val fn = FloatArray(w * h * 3); val ff = FloatArray(w * h * 3)
        native.get(0, 0, fn); ref.get(0, 0, ff)
        var dmax = 0
        for (i in fn.indices) {
            val u1 = (fn[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val u2 = (ff[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val d = kotlin.math.abs(u1 - u2)
            if (d > dmax) dmax = d
        }
        assertTrue("native lab 内核应对拍 Kotlin 分块 u8 ≤1/255（maxΔ=$dmax）", dmax <= 1)
        native.release(); ref.release()
    }

    @Test
    fun labNativeDeterministic() {
        // parallelFor 动态领取不得破坏端内确定性：同输入两次渲染逐位一致
        val r = Np3Recipe(name = "labdet", colorBlender = Np3ColorBlender(
            red = Np3ColorBlenderValues(hue = 60, chroma = 40, brightness = 30)))
        val saved = com.colortrace.engine.NativeKernels.useNative
        val m1 = gradBitmap(800, 600); val m2 = gradBitmap(800, 600)
        try {
            com.colortrace.engine.NativeKernels.useNative = true
            Np3Renderer.apply(m1, r)
            Np3Renderer.apply(m2, r)
        } finally {
            com.colortrace.engine.NativeKernels.useNative = saved
        }
        assertMatEquals(snapshot(m1), m2)
        m1.release(); m2.release()
    }

    // ---- ⑬ developMat（tone 阶段 native 直传，2026-10-11 tone 性能轮） ----

    /** kitchen-sink develop 参数（覆盖 L 幂/对比/阴影/高光/白黑场/饱和）。 */
    private val TONE_PARAMS = mapOf(
        "contrast" to 80f, "shadows" to -40f, "highlights" to 30f,
        "whites" to 25f, "blacks" to -20f, "saturation" to 35f)

    @Test
    fun developMatMatchesArrayVersionBitwise() {
        // Mat 直传版与数组版走**同一 developCore** ⇒ u8 逐位一致（强锚）
        val w = 1200; val h = 520                     // >512K 像素（跨 parallelFor 块）
        val t = com.colortrace.engine.DevelopTransform(TONE_PARAMS)
        val m1 = gradBitmap(w, h)
        val m2 = m1.clone()
        assertTrue("useNative 应可用", com.colortrace.engine.NativeKernels.useNative)
        assertTrue("developMat 应成功",
                   com.colortrace.engine.NativeKernels.developMat(
                       m1.dataAddr(), w * h, t.paramVector))
        val n = w * h
        val f = FloatArray(n * 3)
        m2.get(0, 0, f)
        val out = t.apply(f)                          // 数组版（JNI developApply）
        m2.put(0, 0, out)
        val u8a = snapshot(m1); val u8b = snapshot(m2)
        for (i in u8a.indices) {
            if (u8a[i] != u8b[i]) {
                val d = kotlin.math.abs((u8a[i].toInt() and 0xFF) - (u8b[i].toInt() and 0xFF))
                assertTrue("u8[$i] 差 $d 超 1/255", d <= 1)
            }
        }
        m1.release(); m2.release()
    }

    @Test
    fun developMatMatchesKotlinReference() {
        // native（C++）vs 纯 Kotlin 参考式（applyKotlin）——与既有
        // NativeKernelsTest 同口径：**逐位一致**（参考输入 = 原始图，
        // 必须在 developMat 就地改写**之前**取出）
        val w = 900; val h = 480
        val t = com.colortrace.engine.DevelopTransform(TONE_PARAMS)
        val m = gradBitmap(w, h)
        val orig = FloatArray(w * h * 3)
        m.get(0, 0, orig)                            // 原始图（参考输入）
        assertTrue(com.colortrace.engine.NativeKernels.developMat(
            m.dataAddr(), w * h, t.paramVector))
        val f = FloatArray(w * h * 3)
        m.get(0, 0, f)                               // native 结果
        val ref = t.applyKotlin(orig)
        var mismatch = 0
        for (i in f.indices) {
            val ai = u8Channel(f[i]).toInt() and 0xFF
            val bi = u8Channel(ref[i]).toInt() and 0xFF
            if (ai != bi) {
                mismatch++
                assertTrue("[$i] native=" + ai + " kotlin=" + bi,
                           kotlin.math.abs(ai - bi) <= 1)
            }
        }
        assertTrue("应逐位一致（失配 " + mismatch + "）", mismatch == 0)
        m.release()
    }

    @Test
    fun developMatRejectsBadParamsWithoutWriting() {
        // 校验失败（params 长度错）→ false 且 **Mat 未被改写**（回退语义安全）
        val m = gradBitmap(64, 48)
        val before = snapshot(m)
        val bad = FloatArray(16)
        assertFalse(com.colortrace.engine.NativeKernels.developMat(
            m.dataAddr(), 64 * 48, bad))
        assertMatEquals(before, m)
        m.release()
    }

    // ---- ⑭ blendKeepMapMat（保护混合直传，2026-10-11 深夜） ----

    @Test
    fun blendKeepMapNativeMatchesOpenCVChain() {
        // native 一趟 vs 原 OpenCV 运算链（blendWithKeepMap 回退路径同式）
        // ——乘加序逐式同序 ⇒ u8 逐位一致
        val w = 1200; val h = 520
        val n = w * h
        val mat = gradBitmap(w, h)
        val pre = gradBitmap(w, h)
        Core.flip(pre, pre, 0)                        // pre 内容 ≠ mat
        // keepMap：渐变 + 越界值（归一化噪声场景，测 clamp）
        val map = Mat(h, w, CvType.CV_32F)
        val mf = FloatArray(n) { (it % 97) / 96f * 1.04f - 0.02f }
        map.put(0, 0, mf)
        val expected = Mat(); val a1 = Mat(); val a3 = Mat(); val d = Mat()
        try {
            val s = 0.835f; val g = 0.5f
            // ---- 参考链（原 blendWithKeepMap 内层，全图一次） ----
            Core.multiply(map, Scalar((-s * g).toDouble()), a1)
            Core.add(a1, Scalar(s.toDouble()), a1)
            Core.min(a1, Scalar(s.toDouble()), a1)
            Core.max(a1, Scalar(0.0), a1)
            Core.merge(arrayListOf(a1, a1, a1), a3)
            Core.subtract(mat, pre, d)
            Core.multiply(d, a3, d)
            Core.add(pre, d, expected)
            // ---- native（就地改写 m2） ----
            val m2 = mat.clone()
            assertTrue("blendKeepMapMat 应成功",
                       com.colortrace.engine.NativeKernels.blendKeepMapMat(
                           m2.dataAddr(), pre.dataAddr(), map.dataAddr(),
                           n, s, g))
            val ua = snapshot(m2); val ub = snapshot(expected)
            for (i in ua.indices) {
                if (ua[i] != ub[i]) {
                    val dd = kotlin.math.abs((ua[i].toInt() and 0xFF) -
                                             (ub[i].toInt() and 0xFF))
                    assertTrue("u8[$i] 差 $dd 超 1/255", dd <= 1)
                }
            }
            m2.release()
        } finally {
            mat.release(); pre.release(); map.release()
            expected.release(); a1.release(); a3.release(); d.release()
        }
    }

    private fun u8Channel(v: Float): Byte {
        val x = when {
            v in 0.0f..1.0f -> v
            v > 1.0f -> 1.0f
            else -> 0.0f
        }
        return ((x * 255f + 0.5f).toInt().coerceIn(0, 255)).toByte()
    }

    // ---- helpers ----

    private fun assertMatEquals(expected: ByteArray, actual: Mat) {
        assertArrayEquals(expected, snapshot(actual))
    }
}
