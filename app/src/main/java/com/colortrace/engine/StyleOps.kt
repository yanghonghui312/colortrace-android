package com.colortrace.engine

import com.colortrace.engine.np3.Np3Recipe
import com.colortrace.engine.np3.np3Value

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc

/**
 * 风格段公共内核（M14c 追色×云创调整底层共用）：色调曲线查表、USM 锐化、
 * 混色器/分级的参数打包。从 Np3Renderer 提出（M14c 拍板：两条路线的调整
 * 底层共用同一实现，数学单源——Np3Renderer 六阶段与追色 develop 扩展段
 * 共用运算，NP3 的分级响应由配方版本指定）。
 *
 *  - [curveStage]：RGB gamma 域 YCrCb 只换 Y、保 Cb/Cr（**不保饱和**，机内
 *    语义：horshack 逆向结论"压暗增饱和"）；257 点 raw → 256 项 u8 LUT。
 *  - [usmY]：Y 通道多级 USM（σ, gain），一次 YCrCb 往返串行三级（级间依赖
 *    保持原序：每级 blur 作用在前级更新后的 Y 上）；gain<0 = 柔化。
 *  - [buildStyleParams]：NP3 和追色精修共用参数布局及 Lab 运算。
 *
 * 近似声明同 Np3Renderer（无尼康官方规范，风格重演而非直出复刻）。
 */
object StyleOps {

    val BLENDER_FAMILIES = listOf("red", "orange", "yellow", "green",
        "cyan", "blue", "purple", "magenta")

    // sRGB HSV(S=V=1) 每 15° 采样一次，OpenCV D65 Lab atan2(b,a)，跨红色展开。
    // 仅作为色轮方向锚点；混合器和分级增益仍需用 NX Studio 色卡标定。
    private val wheel = doubleArrayOf(
        40.0, 44.68, 59.78, 82.97, 102.85, 117.63, 128.37, 134.2,
        136.02, 139.36, 148.65, 165.64, 196.37, 247.24, 285.02, 301.19,
        306.29, 307.58, 311.67, 318.82, 328.23, 341.7, 362.95, 386.71, 400.0)
    private val centers = intArrayOf(0, 2, 4, 8, 12, 16, 19, 20).map { wheel[it] }

    private fun labAngle(hue: Float): Double {
        val x = (hue.toDouble() % 360.0 + 360.0) % 360.0 / 15.0
        val i = x.toInt()
        return Math.toRadians(wheel[i] + (wheel[i + 1] - wheel[i]) * (x - i))
    }

    /** 分级区键（打包序 = shadows/midTone/highlights，np3LabCore 同）。 */
    val GRADING_ZONES = listOf("shadows", "midTone", "highlights")

    const val CLARITY_SIGMA = 6.0
    const val SHARPEN_SIGMA = 1.0
    const val MID_SHARPEN_SIGMA = 3.0
    const val CLARITY_GAIN = 0.08      // ±5 → USM 增益 ±0.40
    const val SHARPEN_GAIN = 0.15      // -3~9 → 增益 -0.45~1.35
    const val BLENDER_HUE_DEG = 10.0   // ±100 → ±10° 色相旋转
    const val BLENDER_CHROMA = 0.40    // ±100 → a/b 幅度 ±40%
    const val BLENDER_BRIGHT_L = 10.0  // ±100 → L ±10（0~100 制）
    private const val TINT_AB = 24.0
    const val GRADING_BRIGHT_L = 12.0

    /** 锐化三连的"未调"基线（NP3 机内标准档口径；追色键同域同基线——
     *  sharpen=2 / mid_sharpen=1 / clarity=0.5 表示不锐化，渲染按差值换算）。 */
    const val SHARPEN_BASE = 2.0f
    const val MID_SHARPEN_BASE = 1.0f
    const val CLARITY_BASE = 0.5f

    /** 锐化三连 → USM (σ, gain) 序列（顺序 clarity→sharpen→mid，Np3Renderer 同款；
     *  串行依赖：每级 blur 作用在前级更新后的 Y 上）。 */
    fun usmsFromSharpen(sharpen: Float, midSharpen: Float, clarity: Float):
            List<Pair<Double, Double>> = buildList {
        if (clarity != CLARITY_BASE)
            add(CLARITY_SIGMA to ((clarity - CLARITY_BASE) * 2.0 * CLARITY_GAIN))
        if (sharpen != SHARPEN_BASE)
            add(SHARPEN_SIGMA to ((sharpen - SHARPEN_BASE) * SHARPEN_GAIN))
        if (midSharpen != MID_SHARPEN_BASE)
            add(MID_SHARPEN_SIGMA to ((midSharpen - MID_SHARPEN_BASE) *
                    SHARPEN_GAIN * 0.6))
    }

    /** 257 点 raw 曲线 → 256 项 u8 查表（线性插值 + 量化）。[curveStage] 与
     *  [curveAndUsmY] 共用——插值/量化式改动只改这里（StyleOpsFusionTest 逐位锚定）。 */
    private fun curveLut256(raw: IntArray): ByteArray {
        val lut = ByteArray(256)
        for (x in 0..255) {
            val pos = x.toDouble() * 256.0 / 255.0
            val i0 = pos.toInt().coerceIn(0, 256)
            val i1 = minOf(i0 + 1, 256)
            val f = pos - i0
            val v = raw[i0] * (1 - f) + raw[i1] * f
            lut[x] = (v / 32767.0 * 255.0 + 0.5).toInt().coerceIn(0, 255).toByte()
        }
        return lut
    }

    /** 曲线段：257 点 raw LUT → Y 通道查表（[curve] 为 Np3CurveEdit.buildRaw 产物，
     *  长度 <257 或与恒等一致时由调用方跳过——这里只做防越界短路）。 */
    fun curveStage(mat: Mat, raw: IntArray) = curveAndUsmY(mat, raw, emptyList())

    fun usmY(mat: Mat, usms: List<Pair<Double, Double>>) = curveAndUsmY(mat, null, usms)

    /** 曲线和多级 USM 共享 Y 通道。只保留亮度与模糊两张单通道图，
     *  色度留在原 Mat 中。每一级都读取上一级更新完的亮度。 */
    fun curveAndUsmY(mat: Mat, raw: IntArray?, usms: List<Pair<Double, Double>>) {
        val curve = raw?.takeIf { it.size >= 257 }
        if (curve == null && usms.isEmpty()) return
        val y = Mat(mat.rows(), mat.cols(), CvType.CV_32F)
        val blur = Mat()
        try {
            transferY(mat, y, true)
            if (curve != null) {
                val lut = Mat(1, 256, CvType.CV_8UC1)
                val bytes = Mat()
                try {
                    lut.put(0, 0, curveLut256(curve))
                    y.convertTo(bytes, CvType.CV_8U, 255.0)
                    Core.LUT(bytes, lut, bytes)
                    bytes.convertTo(y, CvType.CV_32F, 1.0 / 255.0)
                } finally { bytes.release(); lut.release() }
            }
            for ((sigma, gain) in usms) {
                if (gain == 0.0) continue
                gaussianPass(y, blur, sigma)
                Core.subtract(y, blur, blur)
                Core.addWeighted(y, 1.0, blur, gain, 0.0, y)
            }
            transferY(mat, y, false)
        } finally { blur.release(); y.release() }
    }

    // 原地 cvtColor 会复制输入，按行限制这份临时缓冲区。
    private fun transferY(mat: Mat, y: Mat, extract: Boolean) {
        val rows = maxOf(1, 65536 / mat.cols())
        val bands = (mat.rows() + rows - 1) / rows
        val count = minOf(bands, BandWorkers.lanes)
        BandWorkers.run(count) { lane ->
            for (i in lane until bands step count) {
                val start = i * rows
                val end = minOf(start + rows, mat.rows())
                val color = mat.rowRange(start, end)
                val plane = y.rowRange(start, end)
                try {
                    if (extract) {
                        Imgproc.cvtColor(color, color, Imgproc.COLOR_RGB2YCrCb)
                        Core.extractChannel(color, plane, 0)
                    } else {
                        Core.insertChannel(plane, color, 0)
                        Imgproc.cvtColor(color, color, Imgproc.COLOR_YCrCb2RGB)
                    }
                } finally { color.release(); plane.release() }
            }
        }
    }

    private val strongHues = intArrayOf(0, 60, 120, 150, 210, 270, 330, 360)

    // 每区打包 11 个亮度权重及 3×7 项。中间调修正的 3×7 项放在三区之后。
    private fun packZone(p: FloatArray, offset: Int, zone: Int, hue: Float, chroma: Float,
                         light: Float, blending: Float, balance: Float) {
        if (chroma == 0f && light == 0f) return
        val h = (hue % 360f + 360f) % 360f
        val x = h / 30f
        val lo = x.toInt()
        val hi = (lo + 1) % 12
        val right = strongHues.indexOfFirst { it > h }
        val left = right - 1
        val t = (h - strongHues[left]) / (strongHues[right] - strongHues[left])
        val residual = ((chroma - 30f) / 70f).coerceIn(0f, 1f)
        fun sample(wheel: FloatArray, strong: FloatArray, stride: Int, j: Int): Float {
            val a = wheel[lo * stride + j]
            val b = strong[left * stride + j]
            return (a + (wheel[hi * stride + j] - a) * (x - lo)) * (chroma / 30f) +
                (b + (strong[(right % 7) * stride + j] - b) * t) * residual
        }
        // 扩展色轮只在平衡为 0 时测量，修正权重在相邻采样点 ±50 处归零。
        val mid = if (zone == 1 && chroma > 0f)
            1f - (kotlin.math.abs(balance) / 50f).coerceAtMost(1f) else 0f
        // 中间调高强度越界时，向目标亮度的中性轴压缩，避免单通道卡住所有变化。
        if (zone == 1) p[offset + 64 + 21] = 0.5f * mid * ((chroma - 30f) / 30f).coerceIn(0f, 1f)
        for (j in 0 until 21) {
            val original = sample(Np3GradingData.wheel, Np3GradingData.strongResidual, 21, j)
            p[offset + 11 + j] = original
            if (mid > 0f) {
                val k = (j / 7) * 14 + j % 7
                val wheel = Np3GradingData.middle
                val strong = Np3GradingData.middleResidual
                p[offset + 11 + j] += (sample(wheel, strong, 42, k) - original) * mid
                p[offset + 64 + j] = sample(wheel, strong, 42, k + 7) * mid
            }
        }
        p[offset + 11] += (GRADING_BRIGHT_L * light / 100).toFloat()
        val row = balance.coerceIn(-100f, 100f) / 50f + 2f
        val low = row.toInt().coerceAtMost(3)
        val mix = (blending.coerceIn(0f, 100f) - 50f) / 50f
        val table = Np3GradingData.zones
        for (j in 0..10) {
            val start = zone * 77 + j
            val a = table[start + low * 11]
            val v = a + (table[start + (low + 1) * 11] - a) * (row - low)
            val delta = table[start + (if (mix < 0f) 55 else 66)] - table[start + 22]
            p[offset + j] = (v + delta * kotlin.math.abs(mix) *
                (1f - kotlin.math.abs(row - 2f) * 0.5f)).coerceIn(0f, 1.5f)
        }
    }

    internal fun buildStyleParams(recipe: Np3Recipe): FloatArray? =
        buildStyleParams(recipe.gradingVersion == 2, recipe::np3Value)

    fun buildStyleParams(values: Map<String, Float>): FloatArray? =
        buildStyleParams { values[it] ?: if (it == "grading.blending") 50f else 0f }

    // JNI 格式：族数，活跃族×[中心、左右半宽倒数、旋转、色度增量、ΔL]，
    // 混合、平衡、分级开关，暗中亮×[旧版 3 项或新版 32 项]。存档保留原参数。
    private fun buildStyleParams(calibrated: Boolean = false, value: (String) -> Float): FloatArray? {
        val p = FloatArray(1 + 8 * 6 + 3 + if (calibrated) 96 + 22 else 9)
        var i = 1
        for ((f, name) in BLENDER_FAMILIES.withIndex()) {
            val hue = value("blender.$name.hue")
            val chroma = value("blender.$name.chroma")
            val light = value("blender.$name.brightness")
            if (hue == 0f && chroma == 0f && light == 0f) continue
            val center = centers[f]
            val left = centers.getOrNull(f - 1) ?: (centers.last() - 360)
            val right = centers.getOrNull(f + 1) ?: (centers.first() + 360)
            p[0]++
            p[i++] = Math.toRadians(center).toFloat()
            p[i++] = (1 / Math.toRadians(center - left)).toFloat()
            p[i++] = (1 / Math.toRadians(right - center)).toFloat()
            p[i++] = Math.toRadians(BLENDER_HUE_DEG * hue / 100).toFloat()
            p[i++] = (BLENDER_CHROMA * chroma / 100).toFloat()
            p[i++] = (BLENDER_BRIGHT_L * light / 100).toFloat()
        }
        p[i++] = value("grading.blending")
        p[i++] = value("grading.balance")
        val flag = i++
        for ((index, zone) in GRADING_ZONES.withIndex()) {
            val chroma = value("grading.$zone.chroma")
            val light = value("grading.$zone.brightness")
            if (chroma != 0f || light != 0f) p[flag] = if (calibrated) 2f else 1f
            val hue = value("grading.$zone.hue")
            if (calibrated) {
                packZone(p, i, index, hue, chroma, light, p[flag - 2], p[flag - 1])
                i += 32
                continue
            }
            val c = chroma * TINT_AB / 100
            val angle = labAngle(hue)
            p[i++] = (c * kotlin.math.cos(angle)).toFloat()
            p[i++] = (c * kotlin.math.sin(angle)).toFloat()
            p[i++] = (GRADING_BRIGHT_L * light / 100).toFloat()
        }
        return if (p[0] == 0f && p[flag] == 0f) null else p.copyOf(if (calibrated) i + 22 else i)
    }
}
