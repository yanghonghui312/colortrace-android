package com.colortrace.engine

import com.colortrace.DebugLog
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.min

/**
 * 胶片质感层（柔光 / 光晕 / 颗粒）的安卓渲染（桌面 `methods/film.py` 移植，
 * 2026-10-02，用户点单）。
 *
 * 与桌面的口径关系（用户拍板）：
 *  - 柔光/光晕是纯确定性算法，与桌面**同式同序**（float32；模糊用同一 OpenCV
 *    家族的 `Imgproc.GaussianBlur`）——u8 出图按 ≤1/255 金标协议对拍
 *    （`FilmTest.softBloomMatchesDesktop`）；
 *  - 经典颗粒是随机纹理：**不与桌面逐位**（两端各自确定性、算法/观感同构）——
 *    同款"粗网格高斯噪声 INTER_LINEAR 上采样 + 封顶 35% 像素级细噪声 +
 *    全图 std 归一（幅度 = σ·数量）"，RNG 用端内自有 splitmix64+Box-Muller，
 *    种子由 [filmSeed] 从 (h, w, 粗糙, 大小) 派生 ⇒ **端内同图同参逐位可复现**。
 *  - Android V2 用共享多尺度纹理和随明暗变化的幅度，原地叠加到浮点 RGB。
 *    位置仅由尺寸和坐标决定，调整数量、粗糙度和大小时不重新抽取随机位置。
 *
 * 接入点（性能设计，真机基线 5.5MP 单张 ~1.2s）：
 *  - film 关闭：渲染路径**零变化**（[active] 为 false 时不分配任何额外缓冲）；
 *  - film 开启：render 输出改写**全图 f32 Mat**（预览 ~9MB / 预压缩 ~66MB，
 *    迁移会话同期释放，60MP 原始档净内存反而更低），本对象按**效果分轮 +
 *    行段 apron** 处理——柔光/光晕的高斯模糊核窗跨段（apron = 4σ+2 行），
 *    apron 内必须是本效果**未处理**的数据，故三效果各跑一轮段循环（与桌面
 *    `_map` 的 soft→bloom→grain 顺序一致）；颗粒是点态，最后跟段顺带完成。
 *  - 模糊/上采样在 Kotlin 层走 OpenCV（与桌面同实现家族）；逐像素算子与
 *    颗粒在 native（`film_kernels.cpp`）。任一环节失败会记日志并传出失败状态，
 *    保留产物时提示效果可能不完整。
 *  - **内存口径（2026-10-03 OOM 修复）**：段缓冲与颗粒噪声一律留 native——
 *    `Mat.dataAddr()` 数据指针直传 JNI、行窗偏移在 native 侧算，Java 堆零
 *    大分配。旧实现的 Java 堆段数组在 5011×3341 全尺寸导出必 OOM（堆上限
 *    256MB）→「整层跳过」静默出无效果图，真机三连复现后改为指针版内核
 *    （与数组版核心共用、逐位同算子同序，金标继续锁数组版）。
 */
object FilmLayer {

    // ---- 桌面 film.py 的同款常量 ----
    private const val SOFT_SIGMA0 = 0.002f
    private const val SOFT_SIGMA1 = 0.022f
    private const val SOFT_T_HI = 0.85f
    private const val SOFT_T_LO = 0.15f
    private const val SOFT_BAND = 0.18f
    private const val BLOOM_SIGMA_FRAC = 0.01f
    private const val GRAIN_SIGMA_L = 2.2f
    private const val GRAIN_FINE_MAX = 0.35f
    private const val GRAIN_SIZE_K = 3.0f
    private const val GRAIN_STRIP = 1024

    private val oldGrain = mapOf("grain_amount" to 35f, "grain_rough" to 45f, "grain_size" to 30f)

    /** 新编辑和重置跟随彩负标准档，旧快照缺失的参数仍使用历史默认值。 */
    val DEFAULTS: Map<String, Float> = mapOf(
        "soft_on" to 0f, "soft_strength" to 30f, "soft_range" to 60f,
        "soft_radius" to 50f,
        "bloom_on" to 0f, "bloom_strength" to 40f, "bloom_tint" to 40f,
        "grain_on" to 0f,
    ) + GrainLevels.preset(1, 3)

    /** 滑杆规格（UI 与测试共用）。*_on 三键是开关，不进滑杆表。 */
    data class Spec(val key: String, val cn: String, val min: Float,
                    val max: Float, val def: Float, val decimals: Int)

    val SPEC: List<Spec> = listOf(
        Spec("soft_strength", "柔光强度", 0f, 100f, 30f, 0),
        Spec("soft_range", "柔光范围", 0f, 100f, 60f, 0),
        Spec("soft_radius", "柔光半径", 0f, 100f, 50f, 0),
        Spec("bloom_strength", "光晕强度", 0f, 100f, 40f, 0),
        Spec("bloom_tint", "光晕色调", 0f, 100f, 40f, 0),
        Spec("grain_amount", "颗粒数量", 0f, 100f, DEFAULTS.getValue("grain_amount"), 0),
        Spec("grain_rough", "颗粒粗糙程度", 0f, 100f, DEFAULTS.getValue("grain_rough"), 0),
        Spec("grain_size", "颗粒大小", 0f, 100f, DEFAULTS.getValue("grain_size"), 0),
    )
    val SPEC_BY_KEY: Map<String, Spec> = SPEC.associateBy { it.key }

    /** 页面分组（组名 → 组内键，首键 = 该组启用开关）。 */
    val GROUPS: List<Pair<String, List<String>>> = listOf(
        "柔光" to listOf("soft_on", "soft_strength", "soft_range", "soft_radius"),
        "光晕" to listOf("bloom_on", "bloom_strength", "bloom_tint"),
        "颗粒" to listOf("grain_on", "grain_amount", "grain_rough", "grain_size"),
    )

    // 存档 ID 固定。0 沿用旧 Lab 算法，1..4 对应原生 V2 的四个风格。
    val grainStyles = listOf("经典", "彩负", "人像", "黑白", "高感")
    fun grainStyle(value: Float?): Int = value?.toInt()?.takeIf {
        it in grainStyles.indices && it.toFloat() == value
    } ?: 0

    /** 不带风格的旧胶片快照仍按经典路径渲染。 */
    fun normalize(params: Map<String, Float>?): Map<String, Float> {
        if (params.isNullOrEmpty()) return DEFAULTS
        val out = HashMap<String, Float>(DEFAULTS)
        out.putAll(oldGrain)
        for ((k, v) in params) if (k in out) out[k] = v
        out["grain_style"] = grainStyle(params["grain_style"]).toFloat()
        if (GrainLevels.selected(params) == null)
            out[GrainLevels.LEVEL] = -GrainLevels.last(params).toFloat()
        return out
    }

    /** V2 数量为零时不渲染。经典颗粒保留旧版对粗糙度的判断。 */
    fun active(params: Map<String, Float>?): Boolean {
        if (params == null) return false
        val p = normalize(params)
        fun on(k: String) = (p[k] ?: 0f) >= 0.5f
        fun v(k: String) = p[k] ?: 0f
        return (on("soft_on") && v("soft_strength") > 0f) ||
                (on("bloom_on") && v("bloom_strength") > 0f) ||
                (on("grain_on") && grainEnabled(p))
    }

    private fun grainEnabled(p: Map<String, Float>) = p.getValue("grain_amount") > 0f ||
        (p.getValue("grain_style") == 0f && p.getValue("grain_rough") > 0f)

    /** 端内确定性种子（与桌面字符串格式无关——颗粒两端各自随机）。 */
    fun filmSeed(h: Int, w: Int, rough: Float, size: Float): Long {
        val src = "colortrace-film|$h x$w|r=${Math.round(rough)}|s=${Math.round(size)}"
        val d = MessageDigest.getInstance("SHA-256").digest(src.toByteArray())
        var v = 0L
        for (i in 0 until 8) v = v or ((d[i].toLong() and 0xFF) shl (8 * i))
        return v
    }

    /**
     * 对全图 f32 RGB [mat]（CV_32FC3，[0,1]，就地修改）施加三效果。
     * 返回 false = 处理失败；原地处理可能已完成部分效果，不保证回滚。
     * 调用方若保留产物，必须提示效果可能不完整。
     */
    fun apply(mat: Mat, params: Map<String, Float>): Boolean =
        applyPreview(mat, params, mat.cols(), mat.rows())

    /** 目标尺寸只用于颗粒采样，不写入用户参数、历史或批量任务。 */
    internal fun applyPreview(mat: Mat, params: Map<String, Float>, targetW: Int, targetH: Int): Boolean =
        try {
            val p = normalize(params)
            val w = mat.cols()
            val h = mat.rows()
            val tAll0 = System.nanoTime()
            var softMs = 0.0; var bloomMs = 0.0; var grainMs = 0.0
            if ((p["soft_on"] ?: 0f) >= 0.5f && (p["soft_strength"] ?: 0f) > 0f) {
                val sigma = min(h, w) * (SOFT_SIGMA0 + SOFT_SIGMA1 * (p["soft_radius"] ?: 50f) / 100f)
                val t0 = SOFT_T_HI + (SOFT_T_LO - SOFT_T_HI) * ((p["soft_range"] ?: 60f) / 100f)
                val t = System.nanoTime()
                softPass(mat, sigma, t0, SOFT_BAND, (p["soft_strength"] ?: 0f) / 100f,
                         stepFor(h, w, sigma))
                softMs = (System.nanoTime() - t) / 1e6
            }
            if ((p["bloom_on"] ?: 0f) >= 0.5f && (p["bloom_strength"] ?: 0f) > 0f) {
                val t = System.nanoTime()
                bloomPass(mat, min(h, w) * BLOOM_SIGMA_FRAC,
                          (p["bloom_strength"] ?: 0f) / 100f,
                          (p["bloom_tint"] ?: 0f) / 100f,
                          stepFor(h, w, min(h, w) * BLOOM_SIGMA_FRAC))
                bloomMs = (System.nanoTime() - t) / 1e6
            }
            if ((p["grain_on"] ?: 0f) >= 0.5f && grainEnabled(p)) {
                val t = System.nanoTime()
                val style = grainStyle(p["grain_style"])
                if (style == 0) {
                    val factor = maxOf(targetW.toFloat()/w, targetH.toFloat()/h)
                    val classic = if (factor <= 1f) p else classicPreview(p, factor)
                    grainPass(mat, classic, filmSeed(h, w, p.getValue("grain_rough"),
                              p.getValue("grain_size")), stepFor(h, w, 0f))
                } else {
                    require(mat.type() == CvType.CV_32FC3 && mat.isContinuous)
                    fun unit(key: String) = p.getValue(key).coerceIn(0f, 100f) / 100f
                    check(NativeKernels.filmGrainV2(mat.dataAddr(), w, h, style,
                        unit("grain_amount"), unit("grain_size"), unit("grain_rough"), targetW, targetH))
                }
                grainMs = (System.nanoTime() - t) / 1e6
            }
            DebugLog.i("film| total=${"%.0f".format((System.nanoTime() - tAll0) / 1e6)}ms " +
                    "soft=${"%.0f".format(softMs)} bloom=${"%.0f".format(bloomMs)} " +
                    "grain=${"%.0f".format(grainMs)} ${w}x${h}")
            true
        } catch (e: Throwable) {
            DebugLog.e("胶片质感层处理失败（效果可能不完整）", e)
            false
        }

    /**
     * 半分辨率高斯模糊（2026-10-02 用户拍板，**两端同步口径**，与桌面
     * `film._gaussian_blur_half` 同式）：INTER_AREA 缩半 → blur(σ/2) →
     * INTER_LINEAR 放回。真机探针 blur 步骤 ~6×（374→60ms @2880×1920），
     * 与全分辨率差异 maxΔ 1.4/255（u8 亚阈）。金标
     * （film_out_*.png）为同口径重锚版——`FilmTest.softBloomMatchesDesktop`
     * 继续锁两端一致。
     */
    private fun blurHalf(src: Mat, dst: Mat, sigma: Double, sm: Mat, bd: Mat) {
        Imgproc.resize(src, sm,
                       Size((src.cols() * 0.5).coerceAtLeast(1.0),
                            (src.rows() * 0.5).coerceAtLeast(1.0)),
                       0.0, 0.0, Imgproc.INTER_AREA)
        gaussianPass(sm, bd, sigma / 2)
        Imgproc.resize(bd, dst,
                       Size(src.cols().toDouble(), src.rows().toDouble()),
                       0.0, 0.0, Imgproc.INTER_LINEAR)
    }

    /**
     * film 轮的段高：与 render 段高解耦——段越小 apron 重叠浪费越大（原实现
     * 13 段 × rows≈147 行时 apron 2×102 行 = **2.4×** blur 面积纯浪费）。取
     * max(4×apron, ~1.2M 像素行数)：重叠占比 ≤25%、段缓冲 ~14MB 级；整图小于
     * 该值时一段跑完（与全图一次模糊同效）。
     */
    private fun stepFor(h: Int, w: Int, sigma: Float): Int {
        val apron = (ceil(4.0 * sigma) + 2).toInt()
        return min(h, maxOf(apron * 4, (1_200_000 + w - 1) / w))
    }

    // ---- 柔光：段 + apron 高斯 → native screen/mask 混合（就地写回段） ----
    //
    // 全部中间数据留 native（2026-10-03 OOM 修复）：模糊输出是 Mat、逐像素核
    // 吃 `Mat.dataAddr()` 数据指针 + 行窗偏移——Java 堆零大分配。apron 子阵走
    // rowRange 连续视图（免拷贝，GaussianBlur 直接吃）。

    private fun softPass(mat: Mat, sigma: Float, t0: Float, band: Float,
                         soft: Float, step: Int) {
        val w = mat.cols()
        val h = mat.rows()
        val apron = (ceil(4.0 * sigma) + 2).toInt()
        val dst = Mat(); val sm = Mat(); val bd = Mat()
        try {
            for (y0 in 0 until h step step) {
                val r = min(step, h - y0)
                val yA = maxOf(0, y0 - apron)
                val yB = min(h, y0 + r + apron)
                val a = y0 - yA
                val view = mat.rowRange(yA, yB)
                try { blurHalf(view, dst, sigma.toDouble(), sm, bd) }
                finally { view.release() }
                NativeKernels.filmSoftBandMat(mat.dataAddr(), y0, dst.dataAddr(), a,
                                              r, w, soft, t0, band)
            }
        } finally {
            dst.release(); sm.release(); bd.release()
        }
    }

    // ---- 光晕：高光提取（native 直写 Mat）→ apron 高斯 → tint + screen 混合 ----

    private fun bloomPass(mat: Mat, sigma: Float, bloom: Float, tint: Float,
                          step: Int) {
        val w = mat.cols()
        val h = mat.rows()
        val apron = (ceil(4.0 * sigma) + 2).toInt()
        val masked = Mat(); val sm = Mat(); val bd = Mat()
        try {
            for (y0 in 0 until h step step) {
                val r = min(step, h - y0)
                val yA = maxOf(0, y0 - apron)
                val yB = min(h, y0 + r + apron)
                val a = y0 - yA
                val rowsSub = yB - yA
                masked.create(rowsSub, w, CvType.CV_32FC3)
                NativeKernels.filmBloomMaskMat(mat.dataAddr(), yA, masked.dataAddr(),
                                               0L, rowsSub, w)  // 不生成未使用的单通道 mask。
                // 缩小后不再读取原来的高光图，放大结果可写回同一块内存。
                blurHalf(masked, masked, sigma.toDouble(), sm, bd)
                NativeKernels.filmBloomApplyMat(mat.dataAddr(), y0, masked.dataAddr(), a,
                                                r, w, bloom, tint)
            }
        } finally {
            masked.release(); sm.release(); bd.release()
        }
    }

    // ---- 颗粒：base 网格（native 正态直写 Mat）→ INTER_LINEAR 上采样 →
    //      细噪声条带 → 全图 std 归一 → 逐段 L 通道加噪（LAB 往返在 native） ----
    // 噪声全程驻留 noiseMat（native，w×h）——旧的 FloatArray(w·h) + noiseMat
    // 双份是全尺寸导出 OOM 的另一大头。

    // 经典路径保持 Lab 生成器。按粗颗粒相关长度和细噪声的面积平均估算缩图方差。
    private fun classicPreview(p: Map<String, Float>, ratio: Float): Map<String, Float> {
        val size = p.getValue("grain_size") / 100f
        val scale = 1f + GRAIN_SIZE_K * size * size
        val fine = GRAIN_FINE_MAX * p.getValue("grain_rough") / 100f
        val spread = kotlin.math.sqrt(1f + (ratio * ratio - 1f) / (scale * scale))
        val coarse = (1f - fine) * (1f - fine)
        val gain = kotlin.math.sqrt((coarse / (spread * spread) + fine * fine / (ratio * ratio)) /
            (coarse + fine * fine))
        return p + mapOf("grain_amount" to p.getValue("grain_amount") * gain,
            "grain_size" to 100f * kotlin.math.sqrt(maxOf(0f, scale / ratio - 1f) / GRAIN_SIZE_K))
    }

    private fun grainPass(mat: Mat, p: Map<String, Float>, seed: Long, step: Int) {
        val w = mat.cols()
        val h = mat.rows()
        val amount = (p["grain_amount"] ?: 35f) / 100f
        val rough = (p["grain_rough"] ?: 45f) / 100f
        val size = (p["grain_size"] ?: 30f) / 100f
        val k = 1.0 + GRAIN_SIZE_K * size * size
        val hk = maxOf(2, ceil(h / k).toInt())
        val wk = maxOf(2, ceil(w / k).toInt())

        val noiseMat = Mat()
        try {
            val base = if (hk == h && wk == w) noiseMat else Mat()
            try {
                base.create(hk, wk, CvType.CV_32FC1)
                NativeKernels.filmGrainBaseMat(seed, base.dataAddr(), hk * wk)
                if (base !== noiseMat) {
                    Imgproc.resize(base, noiseMat, Size(w.toDouble(), h.toDouble()),
                                   0.0, 0.0, Imgproc.INTER_LINEAR)
                }
            } finally { if (base !== noiseMat) base.release() }

            val fine = GRAIN_FINE_MAX * rough
            if (fine > 0f) {
                NativeKernels.filmGrainScaleMat(noiseMat.dataAddr(), w * h, 1f - fine)
                NativeKernels.filmGrainBandsMat(seed, (h + GRAIN_STRIP - 1) / GRAIN_STRIP,
                                                GRAIN_STRIP, w, h, fine,
                                                noiseMat.dataAddr())
            }
            NativeKernels.filmGrainNormalizeMat(noiseMat.dataAddr(), w * h,
                                                GRAIN_SIGMA_L * amount)

            // 逐段 L 通道加噪（点态、就地写回；噪声按同行窗直读 noiseMat）
            for (y0 in 0 until h step step) {
                val r = min(step, h - y0)
                NativeKernels.filmGrainBandMat(mat.dataAddr(), y0, noiseMat.dataAddr(),
                                               r, w)
            }
        } finally { noiseMat.release() }
    }
}
