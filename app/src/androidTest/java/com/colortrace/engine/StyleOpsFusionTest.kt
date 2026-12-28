package com.colortrace.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Core
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import com.colortrace.engine.np3.Np3CurveEdit
import com.colortrace.engine.np3.Np3ToneCurvePoint
import kotlin.math.abs
import kotlin.random.Random

/**
 * 曲线+USM 融合内核（2026-10-12 性能轮）的对拍锚：`curveAndUsmY`（一次
 * YCrCb 往返）与两段式 `curveStage`+`usmY`（两次往返）在 u8 量化后必须
 * 一致或至多 ±1 LSB——融合只消掉中间 RGB↔YCrCb 往返的 f32 噪声，不允许
 * 引入可见差异。随机参数 × 随机图三组，覆盖"只曲线/只 USM/双开"三形态。
 */
@RunWith(AndroidJUnit4::class)
class StyleOpsFusionTest {

    @Before
    fun setUp() {
        org.junit.Assert.assertTrue("OpenCV native 加载失败", OpenCVLoader.initLocal())
    }

    private fun randomMat(w: Int, h: Int, seed: Long): Mat {
        val m = Mat(h, w, CvType.CV_32FC3)
        Core.randu(m, 0.0, 1.0)
        // randu 用的 RNG 与 seed 无关（OpenCV theRNG 线程局部）——用 Kotlin 播种回填
        val rng = Random(seed)
        val f = FloatArray(w * h * 3)
        m.get(0, 0, f)
        for (i in f.indices) f[i] = rng.nextFloat()
        m.put(0, 0, f)
        return m
    }

    @Test fun fullAndStripBlursMatchAtOddEdges() {
        for ((w, h, sigma) in listOf(Triple(907, 1381, 6.0), Triple(2033, 481, 25.0))) {
            val src = randomMat(w, h, 62L)
            val reference = Mat()
            val result = Mat()
            try {
                Imgproc.GaussianBlur(src, reference, Size(), sigma)
                gaussianPass(src, result, sigma)
                org.junit.Assert.assertEquals(0.0, Core.norm(reference, result, Core.NORM_INF), 0.0)
            } finally { src.release(); result.release(); reference.release() }
        }
    }

    @Test fun sharpenMatchesSplitChannels() {
        val rgb = randomMat(971, 1103, 79L)
        val ycc = Mat()
        val ch = ArrayList<Mat>()
        val blur = Mat()
        val detail = Mat()
        val expected = Mat()
        val levels = StyleOps.usmsFromSharpen(4f, 2f, 1.5f)
        try {
            Imgproc.cvtColor(rgb, ycc, Imgproc.COLOR_RGB2YCrCb)
            Core.split(ycc, ch)
            for ((sigma, gain) in levels) {
                Imgproc.GaussianBlur(ch[0], blur, Size(), sigma)
                Core.subtract(ch[0], blur, detail)
                Core.addWeighted(ch[0], 1.0, detail, gain, 0.0, ch[0])
            }
            Core.merge(ch, ycc)
            Imgproc.cvtColor(ycc, expected, Imgproc.COLOR_YCrCb2RGB)
            StyleOps.usmY(rgb, levels)
            org.junit.Assert.assertEquals(0.0, Core.norm(expected, rgb, Core.NORM_INF), 0.0)
        } finally {
            ch.forEach { it.release() }
            listOf(rgb, ycc, blur, detail, expected).forEach { it.release() }
        }
    }

    private fun randomCurve(seed: Long): IntArray {
        val rng = Random(seed)
        val pts = mutableListOf(Np3ToneCurvePoint(0, 0), Np3ToneCurvePoint(255, 255))
        repeat(4) { pts.add(1, Np3ToneCurvePoint(rng.nextInt(20, 235), rng.nextInt(20, 235))) }
        return Np3CurveEdit.buildRaw(Np3CurveEdit.sanitize(pts))
    }

    private fun randomUsms(seed: Long): List<Pair<Double, Double>> = listOf(
        6.0 to (0.3 * (seed % 3 - 1)),      // clarity 类
        1.0 to 0.45,                        // sharpen 类
        3.0 to -0.2,                        // mid 柔化（负 gain 路径也盖到）
    )

    /** u8 量化比较（TiledPipeline 同式 u8(v) = (clamp*255+0.5).toInt()）。 */
    private fun u8Pixels(m: Mat): IntArray {
        val f = FloatArray(m.cols() * m.rows() * 3)
        m.get(0, 0, f)
        val px = IntArray(f.size / 3)
        fun u8(v: Float): Int = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        for (p in px.indices) {
            px[p] = (u8(f[3 * p]) shl 16) or (u8(f[3 * p + 1]) shl 8) or u8(f[3 * p + 2])
        }
        return px
    }

    @Test
    fun fusedMatchesTwoPassWithinOneLsb() {
        val w = 640; val h = 480
        for (seed in 1L..3L) {
            val raw = randomCurve(seed)
            val usms = randomUsms(seed)
            val a = randomMat(w, h, seed)          // 两段式
            val b = a.clone()                       // 融合
            try {
                StyleOps.curveStage(a, raw)
                StyleOps.usmY(a, usms)
                StyleOps.curveAndUsmY(b, raw, usms)
                val pa = u8Pixels(a)
                val pb = u8Pixels(b)
                var maxD = 0
                var diffs = 0
                for (i in pa.indices) {
                    val d = maxOf(abs((pa[i] shr 16 and 0xFF) - (pb[i] shr 16 and 0xFF)),
                                  abs((pa[i] shr 8 and 0xFF) - (pb[i] shr 8 and 0xFF)),
                                  abs((pa[i] and 0xFF) - (pb[i] and 0xFF)))
                    if (d > 0) diffs++
                    if (d > maxD) maxD = d
                }
                check(maxD <= 1) {
                    "seed=$seed 融合与两段式 u8 差 $maxD（>1 LSB，diffs=$diffs）" }
            } finally {
                a.release(); b.release()
            }
        }
    }

    /** 只曲线 / 只 USM：融合函数应精确退化为对应单段（u8 逐位一致）。 */
    @Test
    fun fusedDegeneratesToSinglePass() {
        val w = 320; val h = 240
        val raw = randomCurve(7L)
        val usms = randomUsms(7L)
        // 只曲线：usms 空
        val a1 = randomMat(w, h, 11L); val b1 = a1.clone()
        try {
            StyleOps.curveStage(a1, raw)
            StyleOps.curveAndUsmY(b1, raw, emptyList())
            org.junit.Assert.assertArrayEquals("只曲线应逐位一致", u8Pixels(a1), u8Pixels(b1))
        } finally { a1.release(); b1.release() }
        // 只 USM：raw=null
        val a2 = randomMat(w, h, 12L); val b2 = a2.clone()
        try {
            StyleOps.usmY(a2, usms)
            StyleOps.curveAndUsmY(b2, null, usms)
            org.junit.Assert.assertArrayEquals("只 USM 应逐位一致", u8Pixels(a2), u8Pixels(b2))
        } finally { a2.release(); b2.release() }
    }
}
