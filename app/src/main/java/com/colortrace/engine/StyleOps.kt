package com.colortrace.engine

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * 风格段公共内核（M14c 追色×云创调整底层共用）：色调曲线查表、USM 锐化、
 * 混色器/分级的参数打包。从 Np3Renderer 提出（M14c 拍板：两条路线的调整
 * 底层共用同一实现，数学单源——Np3Renderer 六阶段与追色 develop 扩展段
 * 对同一参数逐位同源）。
 *
 *  - [curveStage]：RGB gamma 域 YCrCb 只换 Y、保 Cb/Cr（**不保饱和**，机内
 *    语义：horshack 逆向结论"压暗增饱和"）；257 点 raw → 256 项 u8 LUT。
 *  - [usmY]：Y 通道多级 USM（σ, gain），一次 YCrCb 往返串行三级（级间依赖
 *    保持原序：每级 blur 作用在前级更新后的 Y 上）；gain<0 = 柔化。
 *  - [buildStyleParams]：devValues 风格键 → np3LabCore prm 打包（与
 *    Np3Renderer.buildLabKernelParams 同格式同常量），develop 内核 style 段
 *    与 NP3 lab 阶段共用同一 native 数学（kernels.cpp np3LabStyleOne）。
 *
 * 近似声明同 Np3Renderer（无尼康官方规范，风格重演而非直出复刻）。
 */
object StyleOps {

    /** 混合器 8 色相族中心（LAB a/b 平面角度，度；a+=红/b+=黄 的 OpenCV Lab）。 */
    val BLENDER_HUES = linkedMapOf(
        "red" to 0.0, "orange" to 30.0, "yellow" to 60.0, "green" to 120.0,
        "cyan" to 180.0, "blue" to 240.0, "purple" to 285.0, "magenta" to 330.0,
    )
    val BLENDER_FAMILIES: List<String> = BLENDER_HUES.keys.toList()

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
    const val GRADING_HUE_DEG = 12.0
    const val GRADING_CHROMA = 0.30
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
    fun curveStage(mat: Mat, raw: IntArray) {
        if (raw.size < 257) return
        val lut = curveLut256(raw)
        val lutMat = Mat(1, 256, CvType.CV_8UC1)
        lutMat.put(0, 0, lut)
        val ycc = Mat()
        try {
            Imgproc.cvtColor(mat, ycc, Imgproc.COLOR_RGB2YCrCb)
            val ch = ArrayList<Mat>(3)
            Core.split(ycc, ch)
            val y8 = Mat()
            ch[0].convertTo(y8, CvType.CV_8UC1, 255.0)          // Y 0..1 → 0..255
            val yLut = Mat()
            Core.LUT(y8, lutMat, yLut)                           // 查曲线（gamma 域）
            val yNew = Mat()
            yLut.convertTo(yNew, CvType.CV_32FC1, 1.0 / 255.0)
            ch[0].release(); ch[0] = yNew
            Core.merge(ch, ycc)
            Imgproc.cvtColor(ycc, mat, Imgproc.COLOR_YCrCb2RGB)
            y8.release(); yLut.release(); yNew.release()
            for (m in ch) m.release()
        } finally {
            ycc.release(); lutMat.release()
        }
    }

    /** USM on Y（多级共享一次 YCrCb 往返；(σ, gain) 序列，gain=0 跳过该级）。 */
    fun usmY(mat: Mat, usms: List<Pair<Double, Double>>) {
        if (usms.isEmpty()) return
        yChannelPass(mat) { y ->
            for ((sigma, gain) in usms) {
                if (gain == 0.0) continue
                val blur = Mat()
                val detail = Mat()
                try {
                    Imgproc.GaussianBlur(y, blur, Size(0.0, 0.0), sigma)
                    // Y' = Y + gain*(Y - blur)
                    Core.subtract(y, blur, detail)
                    Core.addWeighted(y, 1.0, detail, gain, 0.0, y)
                } finally {
                    blur.release(); detail.release()
                }
            }
        }
    }

    /**
     * 曲线 + 多级 USM 融合段（2026-10-12 性能轮）：一次 YCrCb 往返内串行完成
     * 「Y 查曲线 LUT → 多级 USM」——替代 [curveStage]+[usmY] 两次独立往返
     * （追色链曲线与锐化相邻，合并省 2×cvtColor + 1×split + 1×merge，20.7MP
     * 导出实测约省 130~220ms/张）。串行语义不变：每级 blur 作用在前级更新后
     * 的 Y 上。与两段式相比少了中间 RGB↔YCrCb 往返的 f32 噪声（≪ u8 量化步，
     * 量化后逐位一致或 ±1 LSB——StyleOpsFusionTest 锚定）。
     * raw 长度不足 257（未启用曲线）时退化为纯 [usmY]。
     */
    fun curveAndUsmY(mat: Mat, raw: IntArray?, usms: List<Pair<Double, Double>>) {
        if (raw == null || raw.size < 257) { usmY(mat, usms); return }
        if (usms.isEmpty()) { curveStage(mat, raw); return }
        val lut = curveLut256(raw)
        val lutMat = Mat(1, 256, CvType.CV_8UC1)
        lutMat.put(0, 0, lut)
        try {
            yChannelPass(mat) { y ->
                val y8 = Mat()
                val yLut = Mat()
                try {
                    y.convertTo(y8, CvType.CV_8UC1, 255.0)     // Y 0..1 → 0..255
                    Core.LUT(y8, lutMat, yLut)                  // 查曲线（gamma 域）
                    yLut.convertTo(y, CvType.CV_32FC1, 1.0 / 255.0)
                } finally {
                    y8.release(); yLut.release()
                }
                for ((sigma, gain) in usms) {
                    if (gain == 0.0) continue
                    val blur = Mat()
                    val detail = Mat()
                    try {
                        Imgproc.GaussianBlur(y, blur, Size(0.0, 0.0), sigma)
                        Core.subtract(y, blur, detail)
                        Core.addWeighted(y, 1.0, detail, gain, 0.0, y)
                    } finally {
                        blur.release(); detail.release()
                    }
                }
            }
        } finally {
            lutMat.release()
        }
    }

    /**
     * Y 通道一趟通行（本文件内部共用骨架）：RGB→YCrCb → split → 对 Y 通道
     * 就地执行 [block] → merge → YCrCb→RGB。把 curveStage/usmY/curveAndUsmY
     * 的往返样板收成一处（改坏一处 = 三处全错的结构性防呆）。
     */
    private inline fun yChannelPass(mat: Mat, block: (Mat) -> Unit) {
        val ycc = Mat()
        try {
            Imgproc.cvtColor(mat, ycc, Imgproc.COLOR_RGB2YCrCb)
            val ch = ArrayList<Mat>(3)
            Core.split(ycc, ch)
            try {
                block(ch[0])
                Core.merge(ch, ycc)
                Imgproc.cvtColor(ycc, mat, Imgproc.COLOR_YCrCb2RGB)
            } finally {
                for (m in ch) m.release()
            }
        } finally {
            ycc.release()
        }
    }

    /**
     * devValues 风格键（M14c develop 扩展，键名与 Np3Recipe 字段同构）→
     * np3LabCore prm 打包。键：`blender.<fam>.<hue|chroma|brightness>` /
     * `grading.<zone>.<hue|chroma|brightness>` / `grading.blending` / `grading.balance`。
     * 打包：`[famCount, (centerRad, hueRadPerW, chromaK1PerW, dLPerW, polarFlag)×
     * famCount, blending, balance, zonesActive, (…)×3]`——族只收非全零（内核同跳过）；
     * polarFlag = hue≠0（hue 分支一律极坐标重写，含 w=0 角重置语义）；区序
     * shadows/midTone/highlights（全零区 = 系数全 0 精确空操作）。
     * 返回 null = 无任何风格参数（develop 内核走 legacy 17 参数路径）。
     */
    fun buildStyleParams(values: Map<String, Float>): FloatArray? {
        val famList = ArrayList<FloatArray>(BLENDER_HUES.size)
        for ((name, centerDeg) in BLENDER_HUES) {
            val hue = values["blender.$name.hue"] ?: 0f
            val chroma = values["blender.$name.chroma"] ?: 0f
            val bri = values["blender.$name.brightness"] ?: 0f
            if (hue == 0f && chroma == 0f && bri == 0f) continue
            famList.add(floatArrayOf(
                (centerDeg * Math.PI / 180.0).toFloat(),
                (Math.PI / 180.0 * BLENDER_HUE_DEG * hue / 100.0).toFloat(),
                (BLENDER_CHROMA * chroma / 100.0).toFloat(),
                (BLENDER_BRIGHT_L * bri / 100.0).toFloat(),
                if (hue != 0f) 1f else 0f))
        }
        val zonesOn = GRADING_ZONES.any { z ->
            ((values["grading.$z.hue"] ?: 0f) != 0f ||
                    (values["grading.$z.chroma"] ?: 0f) != 0f ||
                    (values["grading.$z.brightness"] ?: 0f) != 0f)
        }
        if (famList.isEmpty() && !zonesOn) return null
        val prm = FloatArray(1 + famList.size * 5 + 2 + 1 + 3 * 4)
        prm[0] = famList.size.toFloat()
        var i = 1
        for (f in famList) {
            System.arraycopy(f, 0, prm, i, 5)
            i += 5
        }
        prm[i++] = values["grading.blending"] ?: 50f
        prm[i++] = values["grading.balance"] ?: 0f
        prm[i++] = if (zonesOn) 1f else 0f
        for (z in GRADING_ZONES) {
            val hue = values["grading.$z.hue"] ?: 0f
            prm[i++] = (Math.PI / 180.0 * GRADING_HUE_DEG * hue / 100.0).toFloat()
            prm[i++] = (GRADING_CHROMA * (values["grading.$z.chroma"] ?: 0f) / 100.0).toFloat()
            prm[i++] = (GRADING_BRIGHT_L * (values["grading.$z.brightness"] ?: 0f) / 100.0).toFloat()
            prm[i++] = if (hue != 0f) 1f else 0f
        }
        return prm
    }
}
