package com.colortrace.poc

import android.graphics.Bitmap
import com.colortrace.DebugLog
import com.colortrace.engine.ContentModel
import com.colortrace.engine.DevelopTransform
import com.colortrace.engine.FilmLayer
import com.colortrace.engine.np3.Np3Recipe
import com.colortrace.engine.np3.Np3Renderer
import com.colortrace.engine.EncoderEngine
import com.colortrace.engine.LabConv
import com.colortrace.engine.Lut3D
import com.colortrace.engine.NativeKernels
import com.colortrace.engine.RegionEngine
import com.colortrace.engine.RegionStatEngine
import com.colortrace.engine.SkinWeight
import com.colortrace.engine.StatEngine
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.dnn.Net

/**
 * 全分辨率分块管线：Bitmap（任意 MP）→ 追色 → Bitmap，Java 堆上只存在
 * 段级数组（~0.5M 像素/段 ≈ 12MB），全分辨率大缓冲都在 OpenCV 原生内存。
 *
 * **两阶段（P2.7）**：
 *  - [migrate]：在**缩略/一次性**开销上完成内容 LUT、语义分割、全分辨率权重，
 *    并把「LUT 全强度输出」物化进 `mapped` Mat——**与 strength/develop 无关**，
 *    因此可作为会话缓存复用（对应桌面 `_mapped_full` 缓存纪律）；
 *  - [render]：逐段读 `src`+`mapped`，按 mode 重放 withStrength→融合→LAB 锚定，
 *    再叠 develop、出 u8。**拖微调/拖强度只走这里**，不重跑分割/权重。
 *
 * 逐像素数学与整图路径完全一致（引擎的点态运算原样复用），逐位一致性由
 * TiledTest 的 0 残差关卡锁住（含 `render∘migrate ≡ process`）。内存口径
 * （20MP）：原生侧 src32 240MB + mapped 240MB + 权重 Mat 4×80MB + 输出
 * Bitmap 80MB；Java 堆峰值 ~30MB。
 */
class TiledPipeline(private val model: ContentModel,
                    private val selfieNet: Net?,
                    private val applyFilm: (Mat, Map<String, Float>) -> Boolean = FilmLayer::apply) {
    /** encoder 会话的既有调用点零改动（P2.13 起主构造吃 [ContentModel]）。 */
    constructor(engine: EncoderEngine, selfieNet: Net?) :
            this(ContentModel.Encoder(engine), selfieNet)

    companion object {
        // ~0.5M 像素/段：float 段 ≈6MB；applyBand 峰值同时活 ~10 个段数组，
        // 192MB 的应用堆要留足余量（12MP ≈ 24 段，循环开销可忽略）
        const val BAND_PIXELS = 1 shl 19
        // 超大图软顶（50MP+ 的传感器图）：超出按比例降到这里，避免原生内存失控
        const val MAX_PIXELS = 60_000_000L

        private const val TAG = "colortrace"
        // 迁移期构造 RegionEngine 时用的占位值：prepareTiled 不使用 protect
        // 字段（保护强度只作用于 apply 期，见 render 的 protect 参数）
        private const val PROTECT_UNUSED = 1f

        private fun fmt(ms: Double): String =
            String.format(java.util.Locale.US, "%.1f", ms)
    }

    /** 阶段计时（System.nanoTime；只在段/阶段边界调用，零逐像素开销）。 */
    private class Lap {
        private var t = System.nanoTime()
        fun ms(): Double {
            val n = System.nanoTime()
            val d = (n - t) / 1e6
            t = n
            return d
        }
    }

    /**
     * 迁移会话（可缓存）：源图 float Mat + LUT 全强度输出 float Mat（+REGION
     * 档的全分辨率权重 Mat）。strength / develop 都不参与迁移——缓存后拖微调、
     * 拖强度只需重跑 [render]。内含原生内存，用完必须 [release]。
     *
     * 2026-10-12：恒等迁移（NP3 会话）下 [mapped] 与 [src] 是**同一 Mat 的
     * 别名**（恒等语义下逐位相等；全程只读，[release] 对同一对象二次释放
     * 是 OpenCV no-op）。
     */
    class Migration internal constructor(
        val src: Mat,          // CV_32FC3 归一化源图（withStrength 的 base）
        val mapped: Mat,       // CV_32FC3 LUT 全强度输出（与 strength 无关；恒等迁移时 == src）
        val tiled: RegionEngine.Tiled?,  // REGION 档的 4 区权重；其余档为 null
        val regionStat: RegionStatEngine.Plan?,  // 分区统计档的每区映射参数（P2.15）
        val w: Int, val h: Int,
        val mode: ProtectMode,
        val rows: Int, val bands: Int,
        /** M12f：NP3 会话的保护权重图（CV_32FC1 全分辨率，0..1）——REGION=语义
         *  皮肤权重（RegionEngine.skinWeightFull）、CHROMA=肤色隶属度
         *  （SkinWeight，与 chroma 档 apply 同式同源）；OFF 或追色迁移恒 null。
         *  归本 Migration 所有，[release] 释放；导出路径用 [takeSkinMask] 偷走。 */
        var skinMask: Mat? = null,
        /** 恒等迁移（NP3 会话）：mapped=src ⇒ apply 段一律走直通混合（不进
         *  chroma 锚定分支——对恒等映射是无意义开销 + LAB 往返浮点噪声）。 */
        val identity: Boolean = false,
    ) {
        fun release() {
            src.release(); mapped.release(); tiled?.release()
            skinMask?.release(); skinMask = null
        }

        /** NP3 轮前偷走 mask（迁移会话随后整体释放——免克隆一份全图 1ch）。 */
        fun takeSkinMask(): Mat? = skinMask.also { skinMask = null }
    }

    /**
     * 恒等迁移（NP3 风格层单独用，M12b）：mapped=src ⇒ 强度混合无效果，
     * render 只跑 develop/NP3/film。仅预览路径（导出走 processToJpeg 独立链，
     * 其内部 migrate 对无预设会话本就是恒等）。
     *
     * 2026-10-11 修全尺寸批量 OOM：此前整图 `getPixels` + `FloatArray(n*3)`
     * 一次分配（20MP ≈ 248MB），而进程 Java 堆上限只有 256MB（无 largeHeap）
     * ——全尺寸导出必死（预压缩档数组 ~31MB 所以一直没暴露）。改为与
     * [migrate] 源段循环**同构的分块流式**：段缓冲复用，堆上峰值 ≈ 段大小；
     * 大 Mat 在 native 侧（不受 Java 堆限制）。
     */
    fun identityMigration(bitmap: Bitmap, mode: ProtectMode = ProtectMode.OFF): Migration {
        val w = bitmap.width
        val h = bitmap.height
        val rows = maxOf(1, BAND_PIXELS / w)
        val bands = (h + rows - 1) / rows
        val src = Mat(h, w, CvType.CV_32FC3)
        // M12f：REGION 保护需要 u8 源（语义分割输入）——与 migrate 的 useRegion
        // 分支同构，在源段循环里顺带产出（免二次全图扫描）
        val wantRegionMask = mode == ProtectMode.REGION && selfieNet != null
        if (mode == ProtectMode.REGION && selfieNet == null)
            DebugLog.e("region 档但分割网不可用→NP3 保护退肤色锁定")
        // 段缓冲提出循环：完整段用 nMax 尺寸、最后不完整段用精确尺寸——
        // Mat.put 的 float 版没有 offset 重载，数组必须与段严格等长（P2.12 口径）
        val nMax = w * rows
        val nLast = w * (h - (bands - 1) * rows)
        val intsF = IntArray(nMax); val fbF = FloatArray(nMax * 3)
        val intsT = IntArray(nLast); val fbT = FloatArray(nLast * 3)
        val bbF = if (wantRegionMask) ByteArray(nMax * 3) else null
        val bbT = if (wantRegionMask) ByteArray(nLast * 3) else null
        var src8: Mat? = null
        for (b in 0 until bands) {
            val y0 = b * rows
            val rh = if (b == bands - 1) h - y0 else rows
            val full = rh == rows
            val ints = if (full) intsF else intsT
            val fb = if (full) fbF else fbT
            bitmap.getPixels(ints, 0, w, 0, y0, w, rh)
            val n = w * rh
            for (i in 0 until n) {
                val p = ints[i]
                fb[i * 3] = ((p shr 16) and 0xFF) / 255f
                fb[i * 3 + 1] = ((p shr 8) and 0xFF) / 255f
                fb[i * 3 + 2] = (p and 0xFF) / 255f
            }
            if (bbF != null) {
                val bb = if (full) bbF else bbT!!
                for (p in 0 until n) {
                    val v = ints[p]
                    bb[3 * p] = ((v shr 16) and 0xFF).toByte()
                    bb[3 * p + 1] = ((v shr 8) and 0xFF).toByte()
                    bb[3 * p + 2] = (v and 0xFF).toByte()
                }
                val m8 = src8 ?: Mat(h, w, CvType.CV_8UC3).also { src8 = it }
                m8.put(y0, 0, bb, 0, n * 3)   // byte[] 有 offset 重载
            }
            src.put(y0, 0, fb)   // fb 与该段严格等长（完整段/末段各自精确分配）
        }
        // M12f：NP3 会话的保护权重图（追色迁移不走这里——其 tiled.wSkin 已同源；
        // 大 Mat 全在 native，Java 堆只有段级数组）
        var skinMask: Mat? = null
        when {
            wantRegionMask -> {
                val t0 = System.nanoTime()
                skinMask = RegionEngine(model, selfieNet!!, PROTECT_UNUSED)
                    .skinWeightFull(src8!!, w, h)
                src8?.release()
                DebugLog.i("migrate| np3 skin mask ${fmt((System.nanoTime() - t0) / 1e6)}ms " +
                        "mode=$mode ${w}x${h}")
            }
            mode == ProtectMode.CHROMA -> {
                val t0 = System.nanoTime()
                skinMask = chromaSkinMask(src, w, h, rows)
                DebugLog.i("migrate| np3 skin mask ${fmt((System.nanoTime() - t0) / 1e6)}ms " +
                        "mode=$mode ${w}x${h}")
            }
        }
        // 2026-10-12 内存/提速优化：恒等迁移 mapped 与 src **同一 Mat（别名）**——
        // 恒等语义下两者本就逐位相等，此前 src.clone() 白付一份全图 f32（20MP
        // 预览 ~240MB / 60MP 导出 ~720MB 原生内存 + 一次全图 memcpy）。mapped
        // 在整条管线里只读（applyBandCore/render/processToJpeg 全部 get），别名
        // 安全；release() 对同一对象二次 release 是 OpenCV no-op。
        return Migration(src, src, null, null, w, h, mode, rows, bands,
                         skinMask, identity = true)
    }

    /**
     * 肤色隶属度图（CV_32FC1 全分辨率；M12f NP3 会话的肤色锁定 mask）——
     * 逐段 rgbToLab + [SkinWeight.of]，与 chroma 档 apply 的权重同式同源。
     * 分块读写：Java 堆只有段级数组。
     */
    private fun chromaSkinMask(src: Mat, w: Int, h: Int, rows: Int): Mat {
        val dst = Mat(h, w, CvType.CV_32F)
        val nMax = w * rows
        val rgbF = FloatArray(nMax * 3)
        var y = 0
        while (y < h) {
            val rh = minOf(rows, h - y)
            val n = w * rh
            val rgb = if (n == nMax) rgbF else FloatArray(n * 3)
            src.get(y, 0, rgb)
            dst.put(y, 0, SkinWeight.of(LabConv.rgbToLab(rgb)))
            y += rh
        }
        return dst
    }

    /**
     * 迁移阶段：Bitmap → src（全分辨率 float）+ 缩略内容 LUT / 语义权重 +
     * 物化全强度 LUT 输出到 `mapped`。`onProgress(done, total)` 只在 mapped
     * 填充循环上报（total=bands）。
     */
    fun migrate(bitmap: Bitmap, mode: ProtectMode,
                onProgress: (Int, Int) -> Unit = { _, _ -> }): Migration {
        val lapAll = Lap()
        var w = bitmap.width
        var h = bitmap.height
        val src: Bitmap = if (w.toLong() * h > MAX_PIXELS) {
            val scale = kotlin.math.sqrt(MAX_PIXELS.toDouble() / (w.toLong() * h))
            val nw = (w * scale).toInt().coerceAtLeast(1)
            val nh = (h * scale).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(bitmap, nw, nh, true)
            w = nw; h = nh
            scaled
        } else bitmap

        val rows = maxOf(1, BAND_PIXELS / w)
        val bands = (h + rows - 1) / rows
        // 恒等模型（NP3 风格会话，M12b）：不跑统计/编码器，mapped=src 恒等
        if (model is ContentModel.None) return identityMigration(bitmap, mode)
        // P2.15：REGION 的语义随基档而不同——
        //   - encoder / 统计类（plain）：全局映射 + 语义皮肤保护（applyBandMapped）；
        //   - RegionStat（分区预设）：每区独立统计映射（桌面 `apply_region` 不忽略
        //     mask），走 RegionStatEngine。预设本色是 REGION（UI 载入时默认选中），
        //     但**档位仍可切**：CHROMA/OFF 退化为"全局映射 (+肤色锁定)"（不做分区
        //     追踪）——与 UI 选择一致，不静默忽略。P2.15 移除了旧的"统计类不支持
        //     REGION"require。
        val useRegion = mode == ProtectMode.REGION && selfieNet != null
        // 全局统计/全局映射的基档：RegionStat 取 global（lab_stats/ot_linear）
        val statModel: ContentModel? = when (model) {
            is ContentModel.LabStats, is ContentModel.OtLinear -> model
            is ContentModel.RegionStat -> model.global
            else -> null
        }

        val src32 = Mat(h, w, CvType.CV_32FC3)
        var src8: Mat? = null
        try {
            // ---- 源段：全分辨率像素 → src32（float）+ src8（u8，仅 REGION 需要） ----
            // 段缓冲提出循环：60MP 时每段 ~10MB、百余段的分配churn在内存压力下
            // 会被 GC 放大（P2.12）。完整段用 nMax 尺寸复用缓冲，最后不完整段
            // 用精确尺寸缓冲——Mat.get/put 的 float/int 版没有 offset 重载，
            // 数组必须与段严格等长。
            val nMax = w * rows
            val nLast = w * (h - (bands - 1) * rows)
            val intsF = IntArray(nMax); val fbF = FloatArray(nMax * 3)
            val intsT = IntArray(nLast); val fbT = FloatArray(nLast * 3)
            val bbF = if (useRegion) ByteArray(nMax * 3) else null
            val bbT = if (useRegion) ByteArray(nLast * 3) else null
            // 统计类在源段循环里顺带累加（免额外全图扫描；float64 归约）。
            // LabStats：单遍 Σx/Σx²（std=sqrt(max(Σx²/n−mean²,0))，与桌面两遍式
            // 在 double 下差 ≪ u8 量化，金标锁）；ot 的协方差需先有全图均值 ⇒
            // outer 在物化循环（第二遍读 src32）里累加。
            val labSum = if (statModel is ContentModel.LabStats) DoubleArray(3) else null
            val labSq = if (statModel is ContentModel.LabStats) DoubleArray(3) else null
            val rgbSum = if (statModel is ContentModel.OtLinear) DoubleArray(3) else null
            val nPxTotal = w.toLong() * h
            val labMean = DoubleArray(3)
            val labStd = DoubleArray(3)
            val lapSrc = Lap()
            for (b in 0 until bands) {
                val y0 = b * rows
                val r = minOf(rows, h - y0)
                val full = (r == rows)
                val n = w * r
                val ints = if (full) intsF else intsT
                val fb = if (full) fbF else fbT
                src.getPixels(ints, 0, w, 0, y0, w, r)
                val bb: ByteArray? = if (bbF != null) (if (full) bbF else bbT!!) else null
                if (NativeKernels.useNative &&
                    NativeKernels.argbToRgbF32(ints, n, fb, bb)) {
                    // native 快路径（2026-10-01 性能轮）：ARGB → RGB f32 (+RGB u8)
                    // 一趟 C 循环，逐位同式（通道 /255f + RGB 序）；失败原样走下式
                } else {
                    for (p in 0 until n) {
                        val v = ints[p]
                        fb[3 * p] = (v shr 16 and 0xFF) / 255f
                        fb[3 * p + 1] = (v shr 8 and 0xFF) / 255f
                        fb[3 * p + 2] = (v and 0xFF) / 255f
                    }
                    if (bb != null) {
                        for (p in 0 until n) {
                            val v = ints[p]
                            bb[3 * p] = (v shr 16 and 0xFF).toByte()
                            bb[3 * p + 1] = (v shr 8 and 0xFF).toByte()
                            bb[3 * p + 2] = (v and 0xFF).toByte()
                        }
                    }
                }
                src32.put(y0, 0, fb)
                if (labSum != null) {
                    // reinhard：LAB 统计（当前图自身的 src 侧统计量）。
                    // native 优先（2026-10-02 性能轮）：rgbToLab + Σ/Σ² 分块并行
                    // 一趟；失败回退 Kotlin 参考循环。
                    val sq = labSq!!                     // 与 labSum 同条件非空（编译器看不到）
                    val buf6 = DoubleArray(6)
                    if (NativeKernels.useNative && NativeKernels.statSumLab(fb, buf6)) {
                        for (c in 0 until 3) {
                            labSum[c] += buf6[c]
                            sq[c] += buf6[3 + c]
                        }
                    } else {
                        val lab = LabConv.rgbToLab(fb)
                        for (p in 0 until n) {
                            for (c in 0 until 3) {
                                val x = lab[3 * p + c].toDouble()
                                labSum[c] += x
                                sq[c] += x * x
                            }
                        }
                    }
                }
                if (rgbSum != null) {
                    // ot：RGB 均值（协方差在物化循环第二遍累加）。native 优先。
                    val buf3 = DoubleArray(3)
                    if (NativeKernels.useNative && NativeKernels.statSumRgb(fb, buf3)) {
                        for (c in 0 until 3) rgbSum[c] += buf3[c]
                    } else {
                        for (p in 0 until n) {
                            rgbSum[0] += fb[3 * p].toDouble()
                            rgbSum[1] += fb[3 * p + 1].toDouble()
                            rgbSum[2] += fb[3 * p + 2].toDouble()
                        }
                    }
                }
                if (bb != null) {
                    val m8 = src8 ?: Mat(h, w, CvType.CV_8UC3).also { src8 = it }
                    m8.put(y0, 0, bb, 0, n * 3)
                }
            }
            if (labSum != null) {
                val sq = labSq!!
                for (c in 0 until 3) {
                    labMean[c] = labSum[c] / nPxTotal
                    labStd[c] = maxOf(
                        kotlin.math.sqrt(sq[c] / nPxTotal - labMean[c] * labMean[c]),
                        1e-6)
                }
            }
            val srcMs = lapSrc.ms()
            if (src !== bitmap) src.recycle()

            // ---- 引擎准备（按模型分发）：encoder=LUT/分割；统计类=内容统计 → 映射参数 ----
            var thumbLutMs = 0.0; var segMs = 0.0; var weightsMs = 0.0; var toFullMs = 0.0
            var statMs = 0.0; var regionStatMs = 0.0
            val lut: Lut3D?
            val tiled: RegionEngine.Tiled?
            var otT: Array<DoubleArray>? = null
            var otMuSrc: DoubleArray? = null
            var otCov: Array<DoubleArray>? = null
            var regionPlan: RegionStatEngine.Plan? = null
            when (model) {
                is ContentModel.None ->
                    throw IllegalStateException("unreachable：None 已在 migrate 开头恒等早退")
                is ContentModel.Encoder -> {
                    if (useRegion) {
                        val region = RegionEngine(model.engine, selfieNet!!, PROTECT_UNUSED)
                        tiled = region.prepareTiled(src32, src8!!) { name, ms ->
                            when (name) {
                                "thumb+lut" -> thumbLutMs = ms
                                "seg" -> segMs = ms
                                "weights" -> weightsMs = ms
                                "toFull" -> toFullMs = ms
                            }
                        }
                        lut = tiled.lut
                    } else {
                        if (mode == ProtectMode.REGION)   // 静默降级会伪装成"保护没生效"
                            DebugLog.e("region 档但分割网不可用→回退 chroma 点态锁定")
                        val lapT = Lap()
                        lut = model.engine.lutFor(model.engine.thumbFromMat(src32))
                        thumbLutMs = lapT.ms()
                        tiled = null
                    }
                }
                is ContentModel.RegionStat -> {
                    // P2.15：分区统计档——分割 + 权重 + 全分辨率类图（hard 掩码来源）
                    tiled = if (useRegion) RegionEngine(model, selfieNet!!, PROTECT_UNUSED)
                        .prepareTiled(src32, src8!!, withLut = false,
                                      withHardMasks = true) { name, ms ->
                            when (name) {
                                "seg" -> segMs = ms
                                "weights" -> weightsMs = ms
                                "toFull" -> toFullMs = ms
                            }
                        } else {
                        // 只有「要分区却拿不到分割」才是降级；OFF/CHROMA 本就只走全局
                        if (mode == ProtectMode.REGION)
                            DebugLog.e("分区统计档但分割网不可用→回退 chroma 点态锁定")
                        null
                    }
                    lut = null
                }
                is ContentModel.LabStats, is ContentModel.OtLinear -> {
                    if (useRegion) {
                        // 统计类分区保护：分割+权重照跑（withLut=false，不建 encoder LUT），
                        // mapped 由下方物化循环给统计类仿射——融合层与基方法无关
                        val region = RegionEngine(model, selfieNet!!, PROTECT_UNUSED)
                        tiled = region.prepareTiled(src32, src8!!, withLut = false) { name, ms ->
                            when (name) {
                                "seg" -> segMs = ms
                                "weights" -> weightsMs = ms
                                "toFull" -> toFullMs = ms
                            }
                        }
                    } else {
                        if (mode == ProtectMode.REGION)   // 静默降级会伪装成"保护没生效"
                            DebugLog.e("region 档但分割网不可用→回退 chroma 点态锁定")
                        tiled = null
                    }
                    lut = null
                }
            }
            // ot 全局协方差（第二遍扫描：有了全图均值才能累加；桌面 _mean_cov 两遍式）
            if (statModel is ContentModel.OtLinear) {
                val lapS = Lap()
                val mu = DoubleArray(3) { rgbSum!![it] / nPxTotal }
                val outer = Array(3) { DoubleArray(3) }
                val scanF = FloatArray(nMax * 3)
                val scanT = FloatArray(nLast * 3)
                val outer6 = DoubleArray(6)
                for (b in 0 until bands) {
                    val y0 = b * rows
                    val r = minOf(rows, h - y0)
                    val full = (r == rows)
                    val n = w * r
                    val seg = if (full) scanF else scanT
                    src32.get(y0, 0, seg)
                    // native 优先（2026-10-02 性能轮）：分块并行协方差累加
                    if (NativeKernels.useNative &&
                        NativeKernels.statOuterRgb(seg, mu, outer6)) {
                        // 快路径
                    } else {
                        for (p in 0 until n) {
                            val d0 = seg[3 * p].toDouble() - mu[0]
                            val d1 = seg[3 * p + 1].toDouble() - mu[1]
                            val d2 = seg[3 * p + 2].toDouble() - mu[2]
                            outer6[0] += d0 * d0; outer6[1] += d0 * d1
                            outer6[2] += d0 * d2; outer6[3] += d1 * d1
                            outer6[4] += d1 * d2; outer6[5] += d2 * d2
                        }
                    }
                }
                outer[0][0] = outer6[0]; outer[0][1] = outer6[1]
                outer[0][2] = outer6[2]; outer[1][1] = outer6[3]
                outer[1][2] = outer6[4]; outer[2][2] = outer6[5]
                val inv = 1.0 / maxOf(nPxTotal - 1, 1)
                val cov = Array(3) { r0 -> DoubleArray(3) { c0 ->
                    (if (r0 <= c0) outer[r0][c0] else outer[c0][r0]) * inv +
                            (if (r0 == c0) 1e-6 else 0.0)   // RIDGE（桌面同值）
                } }
                otT = StatEngine.otLinearMap(cov, statModel.refCov)
                otMuSrc = mu
                otCov = cov
                statMs = lapS.ms()
            }
            src8?.release(); src8 = null

            // ---- P2.15：分区统计档的内容各区统计 → 渲染计划（每区映射参数） ----
            if (model is ContentModel.RegionStat) {
                val clsFull = tiled?.clsFull
                if (clsFull != null) {
                    val lapR = Lap()
                    val acc = StatEngine.RegionStatAccumulator(statModel is ContentModel.LabStats)
                    if (statModel is ContentModel.LabStats) {
                        RegionEngine.regionStats(clsFull, src32, acc, rows)
                        val (srcMean, srcStd) = acc.labStats(labMean, labStd)
                        regionPlan = RegionStatEngine.buildPlan(model, srcMean, srcStd, null)
                    } else {
                        // ot：第一遍各区均值 → 第二遍各区协方差（桌面 _mean_cov 两遍式）
                        RegionEngine.regionStats(clsFull, src32, acc, rows)
                        val means = acc.means(otMuSrc!!)
                        RegionEngine.regionStats(clsFull, src32, acc, rows, means)
                        val (srcMu, srcCov) = acc.otStats(otMuSrc!!, otCov!!)
                        regionPlan = RegionStatEngine.buildPlan(model, srcMu, null, srcCov)
                    }
                    regionStatMs = lapR.ms()
                }
                tiled?.releaseCls()   // 类图只在统计期用，别让它驻留整个会话
            }

            // ---- 物化全强度输出（与 strength 无关；render 复用，避免重算） ----
            val lapMap = Lap()
            val mapped = Mat(h, w, CvType.CV_32FC3)
            try {
                var segF: FloatArray? = null
                var segT: FloatArray? = null
                for (b in 0 until bands) {
                    val y0 = b * rows
                    val r = minOf(rows, h - y0)
                    if (statModel == null && lut!!.tryApplyMatBand(src32, mapped, y0, r)) {
                        onProgress(b + 1, bands)
                        continue
                    }
                    // 统计档或 native 回退才分配段数组；源 Mat 从未被 LUT 改写。
                    val seg = if (r == rows) {
                        segF ?: FloatArray(nMax * 3).also { segF = it }
                    } else {
                        segT ?: FloatArray(nLast * 3).also { segT = it }
                    }
                    src32.get(y0, 0, seg)
                    // 全局映射（与 strength 无关）：statModel==null ⇒ encoder 档走 LUT
                    val outSeg: FloatArray = when (statModel) {
                        is ContentModel.LabStats -> StatEngine.mapLabStats(
                            seg, statModel.refMean, statModel.refStd, labMean, labStd)
                        is ContentModel.OtLinear -> StatEngine.mapOtLinear(
                            seg, otT!!, otMuSrc!!, statModel.refMean)
                        else -> lut!!.apply(seg)          // LUT apply 返回新数组（保持原式）
                    }
                    mapped.put(y0, 0, outSeg)
                    onProgress(b + 1, bands)
                }
            } catch (e: Throwable) {
                mapped.release()
                throw e
            }
            val mapMs = lapMap.ms()
            val modelName = when (model) {
                is ContentModel.Encoder -> "encoder"
                is ContentModel.LabStats -> "lab_stats"
                is ContentModel.OtLinear -> "ot_linear"
                is ContentModel.RegionStat -> "region:${model.baseKind}"
                is ContentModel.None -> "identity"
            }
            DebugLog.i("migrate| model=$modelName total=${fmt(lapAll.ms())}ms " +
                    "src=${fmt(srcMs)} thumb+lut=${fmt(thumbLutMs)} seg=${fmt(segMs)} " +
                    "weights=${fmt(weightsMs)} toFull=${fmt(toFullMs)} " +
                    "stat=${fmt(statMs)} regionStat=${fmt(regionStatMs)} " +
                    "mapped=${fmt(mapMs)} mode=$mode " +
                    "${w}x${h} bands=$bands")
            return Migration(src32, mapped, tiled, regionPlan, w, h, mode, rows, bands)
        } catch (e: Throwable) {
            src32.release()
            src8?.release()
            throw e
        }
    }

    /** 渲染产物：位图 + film 层是否真正应用（false = 处理失败被整层跳过，日志有因；
     *  预览路径据此提示，效果不再"悄悄消失"）。 */
    class RenderResult internal constructor(val bitmap: Bitmap, val filmApplied: Boolean)

    fun render(m: Migration, strength: Float,
               develop: Map<String, Float>? = null,
               protect: Float = 1f,
               film: Map<String, Float>? = null,
               np3: Np3Recipe? = null,
               np3Strength: Float = 1f,
               devCurve: List<com.colortrace.engine.np3.Np3ToneCurvePoint>? = null,
               onProgress: (Int, Int) -> Unit = { _, _ -> }): Bitmap =
        renderResult(m, strength, develop, protect, film, onProgress,
                     np3, np3Strength, devCurve).bitmap

    /**
     * 出图阶段：从迁移会话逐段重放「withStrength → 融合 → LAB 锚定」，
     * 叠加 develop，再出 u8 Bitmap。不触碰 LUT/分割/权重计算。
     * `onProgress(done, total)` 按段上报（total=bands）。
     *
     * 与 [render] 同实现，另带 film 应用状态（2026-10-03：预览路径失败不再
     * 静默——导出路径的对应物是 [JpegExport.filmApplied]）。
     *
     * @param protect 保护强度 0~1（默认 1＝皮肤恒原色）。**只作用于本阶段**——
     *        `migrate` 不使用它（`RegionEngine.prepareTiled` 不读 protect），
     *        因此拖保护强度不会让迁移缓存失效，与 strength 同级开销。
     * @param isCancelled 协作式取消探针（2026-10-12）：每个段边界调用一次，
     *        true = 抛 CancellationException 中止（finally 释放 outF32，已出
     *        部分位图被调用方弃置）。预览拖动的"过时渲染"在下一个段边界即死，
     *        不再占满单车道调度器。产物 Bitmap 只在完整跑完时返回。
     */
    /**
     * 渲染编排前置推导**单源**（[renderResult] 与 [processToJpeg] 共用——
     * 此前两处逐行复制靠注释保持同步，改一处漏一处即静默分叉；2026-10-14
     * 质量轮收敛）：
     *  - [effDevelop] = M14c 曲线哨兵（曲线启用 = 影调五项强制清零，防历史/
     *    快照残留值静默叠加；饱和度不受影响——机内语义）；
     *  - [dev] = DevelopTransform 构造一次 + 恒等折叠（2026-10-12）；
     *  - [curveRaw] = 追色曲线（sanitize + buildRaw）；
     *  - [detailUsms] = 锐化三连 USM（云创会话走六阶段不重复 → [detailOn]）。
     *
     * 编排顺序约定（消费方各自维持）：追色链 = 迁移+强度+develop → 曲线 →
     * USM → film（LR 渲染顺序惯例：曲线在影调之后、锐化在最后，全图 Mat 段）；
     * 云创链（np3 六阶段：曲线→tone→USM→lab）不动。
     * （data class 仅为解构；**勿做相等比较**——curveRaw 是 IntArray 引用相等。）
     */
    private data class RenderStages(
        val effDevelop: Map<String, Float>?,
        val dev: DevelopTransform?,
        val curveRaw: IntArray?,
        val curveOn: Boolean,
        val detailUsms: List<Pair<Double, Double>>,
        val detailOn: Boolean,
        val filmOn: Boolean,
        val np3On: Boolean,
    )

    private fun planStages(
        develop: Map<String, Float>?,
        devCurve: List<com.colortrace.engine.np3.Np3ToneCurvePoint>?,
        film: Map<String, Float>?,
        np3: Np3Recipe?,
    ): RenderStages {
        val effDevelop = if (devCurve != null && develop != null)
            develop + listOf("contrast", "highlights", "shadows", "whites", "blacks")
                .associateWith { 0f }
        else develop
        val devT = if (effDevelop != null) DevelopTransform(effDevelop) else null
        val dev = if (devT != null && !devT.isIdentity()) devT else null
        val curveRaw = devCurve?.let { pts ->
            if (pts.size < 2) null else
                com.colortrace.engine.np3.Np3CurveEdit.buildRaw(
                    com.colortrace.engine.np3.Np3CurveEdit.sanitize(pts))
        }
        val detailUsms = com.colortrace.engine.StyleOps.usmsFromSharpen(
            effDevelop?.get("sharpen") ?: com.colortrace.engine.StyleOps.SHARPEN_BASE,
            effDevelop?.get("mid_sharpen") ?: com.colortrace.engine.StyleOps.MID_SHARPEN_BASE,
            effDevelop?.get("clarity") ?: com.colortrace.engine.StyleOps.CLARITY_BASE)
        val np3On = np3 != null && Np3Renderer.active(np3)
        return RenderStages(
            effDevelop = effDevelop, dev = dev, curveRaw = curveRaw,
            curveOn = curveRaw != null, detailUsms = detailUsms,
            detailOn = detailUsms.isNotEmpty() && !np3On,
            filmOn = FilmLayer.active(film), np3On = np3On)
    }

    fun renderResult(m: Migration, strength: Float,
                     develop: Map<String, Float>? = null,
                     protect: Float = 1f,
                     film: Map<String, Float>? = null,
                     onProgress: (Int, Int) -> Unit = { _, _ -> },
                     np3: Np3Recipe? = null,
                     np3Strength: Float = 1f,
                     devCurve: List<com.colortrace.engine.np3.Np3ToneCurvePoint>? = null,
                     isCancelled: () -> Boolean = { false }
    ): RenderResult {
        if (isCancelled()) throw kotlinx.coroutines.CancellationException(
            "render cancelled before start")
        val lapAll = Lap()
        val (effDevelop, dev, curveRaw, curveOn, detailUsms, detailOn, filmOn, np3On) =
            planStages(develop, devCurve, film, np3)
        val out = Bitmap.createBitmap(m.w, m.h, Bitmap.Config.ARGB_8888)
        val outInts = IntArray(m.w * m.rows)
        var applyMs = 0.0; var devMs = 0.0; var u8Ms = 0.0; var filmMs = 0.0
        var np3Ms = 0.0
        var curveMs = 0.0; var detailMs = 0.0
        var filmOk = true        // film 开启时由 apply 回填；跳过 = false 传给调用方
        val buf = BandBuf(m.w * m.rows)
        // film/NP3/曲线/细节开启：逐段出图改写全图 f32 Mat（这些算子的核窗
        // 跨段，不能逐段 u8），render 完成后 曲线→USM→NP3→film 分段处理再 u8
        // 回 Bitmap。预览图小（≤2MP），全图 f32 驻留 ~9-24MB。都关闭时此 Mat
        // 不分配（零变化）。
        val outF32 = if (filmOn || np3On || curveOn || detailOn)
            Mat(m.h, m.w, CvType.CV_32FC3) else null
        try {
            for (b in 0 until m.bands) {
                if (isCancelled()) throw kotlinx.coroutines.CancellationException(
                    "render cancelled at band $b/${m.bands}")
                val y0 = b * m.rows
                val r = minOf(m.rows, m.h - y0)
                val n = m.w * r
                // 完整段复用缓冲；最后不完整段用精确尺寸临时数组——
                // native fuseBand 校验所有数组等长，超配会假失败（P2.12）
                val use = if (r == m.rows) buf else BandBuf(n)
                m.src.get(y0, 0, use.rgb)
                m.mapped.get(y0, 0, use.mapped)

                var t0 = System.nanoTime()
                applyBandCore(m, y0, r, n, strength, protect, use)
                var t1 = System.nanoTime(); applyMs += (t1 - t0) / 1e6

                var resultF: FloatArray = use.outF
                if (dev != null) {
                    dev.applyInto(use.outF, use.rgb)  // 源段已消费，复用它而非每段新建数组。
                    resultF = use.rgb
                }
                var t2 = System.nanoTime(); devMs += (t2 - t1) / 1e6

                if (outF32 != null) {
                    outF32.put(y0, 0, resultF)
                    var t3 = System.nanoTime(); u8Ms += (t3 - t2) / 1e6
                    onProgress(b + 1, m.bands)
                    continue
                }
                // float → u8（与 f32ToBitmap 同式）→ 写回输出位图
                if (!NativeKernels.useNative || !NativeKernels.rgbToArgb(resultF, n, outInts)) {
                    for (p in 0 until n) {
                        fun u8(v: Float): Int = ((v.coerceIn(0f, 1f) * 255f + 0.5f).toInt())
                        outInts[p] = (0xFF shl 24) or (u8(resultF[3 * p]) shl 16) or
                                (u8(resultF[3 * p + 1]) shl 8) or u8(resultF[3 * p + 2])
                    }
                }
                out.setPixels(outInts, 0, m.w, 0, y0, m.w, r)
                var t3 = System.nanoTime(); u8Ms += (t3 - t2) / 1e6
                onProgress(b + 1, m.bands)
            }
            if (outF32 != null) {
                // M14c 追色风格段：曲线 → 细节（USM）——develop 之后、np3/film
                // 之前（LR 渲染顺序惯例）。云创会话这两段不启用（曲线/锐化走
                // 六阶段），追色会话全默认时自动跳过（逐位回到原路径）。
                // 2026-10-12：两者同开时走融合内核（一次 YCrCb 往返）。
                if (curveOn && detailOn) {
                    val tc = System.nanoTime()
                    com.colortrace.engine.StyleOps.curveAndUsmY(
                        outF32, curveRaw!!, detailUsms)
                    val t = (System.nanoTime() - tc) / 1e6
                    curveMs = t; detailMs = 0.0   // 计时并入 curve 列（日志口径注明融合）
                } else {
                    if (curveOn) {
                        val tc = System.nanoTime()
                        com.colortrace.engine.StyleOps.curveStage(outF32, curveRaw!!)
                        curveMs = (System.nanoTime() - tc) / 1e6
                    }
                    if (detailOn) {
                        val td = System.nanoTime()
                        com.colortrace.engine.StyleOps.usmY(outF32, detailUsms)
                        detailMs = (System.nanoTime() - td) / 1e6
                    }
                }
                // NP3 风格层（develop 之后、film 之前；顺序固定不做重排）。
                // M12f：分区保护 = 逐像素风格强度衰减（mask 来自迁移会话）。
                if (np3On) {
                    val tn = System.nanoTime()
                    // protect≤0 = 保护全关（合法状态）：直接不传 map，省一次引擎侧判定
                    Np3Renderer.apply(outF32, np3!!, np3Strength,
                                      keepMap = m.skinMask?.takeIf { protect > 0f },
                                      keepGain = protect)
                    np3Ms = (System.nanoTime() - tn) / 1e6
                }
                val tf = System.nanoTime()
                if (filmOn) filmOk = applyFilm(outF32, film!!)
                filmMs = (System.nanoTime() - tf) / 1e6
                // native 直接把连续 Mat 的像素窗打包为 ARGB；失败时才读回 FloatArray。
                val tu8 = System.nanoTime()
                var segF: FloatArray? = null  // 仅回退时分配。
                fun u8(v: Float): Int = ((v.coerceIn(0f, 1f) * 255f + 0.5f).toInt())
                for (b in 0 until m.bands) {
                    val y0 = b * m.rows
                    val r = minOf(m.rows, m.h - y0)
                    val n = m.w * r
                    if (!NativeKernels.useNative ||
                        !NativeKernels.rgbMatToArgb(outF32.dataAddr(), y0 * m.w, n, outInts)) {
                        val f = if (r == m.rows) {
                            segF ?: FloatArray(m.w * m.rows * 3).also { segF = it }
                        } else FloatArray(n * 3)
                        outF32.get(y0, 0, f)
                        var idx = 0
                        for (p in 0 until n) {
                            outInts[p] = (0xFF shl 24) or (u8(f[idx]) shl 16) or
                                    (u8(f[idx + 1]) shl 8) or u8(f[idx + 2])
                            idx += 3
                        }
                    }
                    out.setPixels(outInts, 0, m.w, 0, y0, m.w, r)
                }
                u8Ms += (System.nanoTime() - tu8) / 1e6
            }
            DebugLog.i("render | total=${fmt(lapAll.ms())}ms apply=${fmt(applyMs)} " +
                    "dev=${fmt(devMs)} curve=${fmt(curveMs)} detail=${fmt(detailMs)} " +
                    "np3=${fmt(np3Ms)} film=${fmt(filmMs)} u8=${fmt(u8Ms)} " +
                    "bands=${m.bands} s=${fmt(strength.toDouble())} " +
                    "protect=${fmt(protect.toDouble())} devActive=${dev != null} " +
                    "curveActive=$curveOn detailActive=$detailOn " +
                    "np3Active=$np3On filmActive=$filmOn")
            return RenderResult(out, !filmOn || filmOk)
        } finally {
            outF32?.release()
        }
    }

    /**
     * 流式 JPEG 导出（P2.12）：迁移 → 逐段出图直写 CV_8UC3 BGR Mat →
     * **先释放迁移会话再 imencode**。与旧链路（render 出全尺寸 Bitmap →
     * bitmapToMat → cvtColor → imencode）产物**逐字节一致**（u8 式与 BGR 字节序
     * 由 NativeKernelsTest / TiledTest 的流式关卡锁死），但砍掉 240MB 级
     * Bitmap 分配、setPixels/bitmapToMat 两次全图拷贝与一次全图 cvtColor——
     * 60MP 的 u8 段 17.7s 的主因就是这些拷贝在 2GB+ 原生占用触发的内存
     * 回收下被放大。迁移会话（60MP 时 src32+mapped ≈1.4GB）在编码前释放。
     *
     * **所有权转移**：调用即接管 `bitmap`——迁移完成后就地回收（成功与失败
     * 都不可再用）。调用方不要再 recycle 它。
     *
     * `onProgress(done, total)` 语义与 [process] 相同：迁移 [0,bands)、
     * 出图 [bands,2*bands)。
     */
    class JpegExport internal constructor(val bytes: ByteArray, val w: Int, val h: Int,
                                          /** false = 胶片层处理失败，效果可能不完整（日志有因；
                                           *  导出照常成功，调用方应提示用户不静默）。 */
                                          val filmApplied: Boolean = true)

    fun processToJpeg(bitmap: Bitmap, mode: ProtectMode, strength: Float,
                      develop: Map<String, Float>? = null,
                      protect: Float = 1f, quality: Int = 100,
                      film: Map<String, Float>? = null,
                      np3: Np3Recipe? = null,
                      np3Strength: Float = 1f,
                      devCurve: List<com.colortrace.engine.np3.Np3ToneCurvePoint>? = null,
                      onProgress: (Int, Int) -> Unit = { _, _ -> }): JpegExport {
        var bands = 1
        val m: Migration = try {
            migrate(bitmap, mode) { d, t ->
                bands = t
                onProgress(d, t * 2)
            }
        } catch (e: Throwable) {
            bitmap.recycle()
            throw e
        }
        bitmap.recycle()                 // 迁移不再读它；回收省一份全图驻留
        val outBgr = Mat(m.h, m.w, CvType.CV_8UC3)
        var mReleased = false
        try {
            val (effDevelop, dev, curveRaw, curveOn, detailUsms, detailOn, filmOn, np3On) =
                planStages(develop, devCurve, film, np3)
            // film/NP3/曲线/细节开启：render 输出改写全图 f32 Mat（模糊核窗与 USM 核窗跨
            // 段），循环后 曲线→细节→NP3 → FilmLayer 分段处理、再 u8 直写 outBgr。film 的
            // 内存代价由「迁移会话提前释放」抵消——60MP 时 src+mapped ~1.4GB 的
            // 释放远大于全图 f32（预压缩 66MB / 60MP 720MB）的驻留。
            val outF32 = if (filmOn || np3On || curveOn || detailOn)
                Mat(m.h, m.w, CvType.CV_32FC3) else null
            val buf = BandBuf(m.w * m.rows)
            val bgr = ByteArray(m.w * m.rows * 3)
            var applyMs = 0.0; var devMs = 0.0; var u8Ms = 0.0; var filmMs = 0.0
            var filmOk = true        // film 开启时由 apply 回填；跳过 = false 传给调用方
            val lapAll = Lap()
            for (b in 0 until m.bands) {
                val y0 = b * m.rows
                val r = minOf(m.rows, m.h - y0)
                val n = m.w * r
                val use = if (r == m.rows) buf else BandBuf(n)
                val useBgr = if (r == m.rows) bgr else ByteArray(n * 3)
                m.src.get(y0, 0, use.rgb)
                m.mapped.get(y0, 0, use.mapped)

                var t0 = System.nanoTime()
                applyBandCore(m, y0, r, n, strength, protect, use)
                var t1 = System.nanoTime(); applyMs += (t1 - t0) / 1e6

                var resultF: FloatArray = use.outF
                if (dev != null) {
                    dev.applyInto(use.outF, use.rgb)
                    resultF = use.rgb
                }
                var t2 = System.nanoTime(); devMs += (t2 - t1) / 1e6

                if (outF32 != null) {
                    outF32.put(y0, 0, resultF)
                    onProgress(m.bands + b + 1, m.bands * 2)
                    continue
                }
                // float → u8 BGR：native 优先，失败回退 Kotlin（同式）
                if (!NativeKernels.useNative ||
                    !NativeKernels.rgbToBgrU8(resultF, useBgr)) {
                    kotlinRgbToBgr(resultF, useBgr, n)
                }
                outBgr.put(y0, 0, useBgr, 0, n * 3)   // byte[] 有 offset 重载
                var t3 = System.nanoTime(); u8Ms += (t3 - t2) / 1e6
                onProgress(m.bands + b + 1, m.bands * 2)
            }
            if (outF32 != null) {
                // 迁移会话提前释放（NP3/film 轮不再读它），再跑 曲线→细节→NP3 →
                // 三效果分段 + u8。M12f 例外：NP3 保护 mask 先偷走（release 不再
                // 重复释放）——免克隆；protect≤0 = 保护全关，不偷（mask 随迁移
                // 会话正常释放）
                val keepMap = if (np3On && protect > 0f) m.takeSkinMask() else null
                m.release(); mReleased = true
                // M14c 追色风格段（曲线 → 细节，np3 之前；云创会话两段不启用）。
                // 2026-10-12：同开时融合为一次 YCrCb 往返（省 2×cvtColor +
                // 1×split + 1×merge，20.7MP 实测约省 130~220ms/张）。
                if (curveOn && detailOn) {
                    val tc = System.nanoTime()
                    com.colortrace.engine.StyleOps.curveAndUsmY(
                        outF32, curveRaw!!, detailUsms)
                    DebugLog.i("style| export render(curve+usm 融合) " +
                            "${(System.nanoTime() - tc) / 1e6}ms")
                } else {
                    if (curveOn) {
                        val tc = System.nanoTime()
                        com.colortrace.engine.StyleOps.curveStage(outF32, curveRaw!!)
                        DebugLog.i("curve| export render ${(System.nanoTime() - tc) / 1e6}ms")
                    }
                    if (detailOn) {
                        val td = System.nanoTime()
                        com.colortrace.engine.StyleOps.usmY(outF32, detailUsms)
                        DebugLog.i("detail| export render ${(System.nanoTime() - td) / 1e6}ms")
                    }
                }
                if (np3On) {
                    val tn = System.nanoTime()
                    Np3Renderer.apply(outF32, np3!!, np3Strength,
                                      keepMap = keepMap, keepGain = protect)
                    DebugLog.i("np3| export render ${(System.nanoTime() - tn) / 1e6}ms")
                }
                val tf = System.nanoTime()
                if (filmOn) filmOk = applyFilm(outF32, film!!)
                filmMs = (System.nanoTime() - tf) / 1e6
                fun toBgr(f: FloatArray, dst: ByteArray, cnt: Int) {
                    if (!NativeKernels.useNative ||
                        !NativeKernels.rgbToBgrU8(f, dst)) {
                        kotlinRgbToBgr(f, dst, cnt)
                    }
                }
                val tu8 = System.nanoTime()
                val seg = FloatArray(m.w * m.rows * 3)
                for (b in 0 until m.bands) {
                    val y0 = b * m.rows
                    val r = minOf(m.rows, m.h - y0)
                    val n = m.w * r
                    val useBgr = if (r == m.rows) bgr else ByteArray(n * 3)
                    if (r == m.rows) {
                        outF32.get(y0, 0, seg)
                        toBgr(seg, useBgr, n)
                    } else {
                        val tmp = FloatArray(n * 3)
                        outF32.get(y0, 0, tmp)
                        toBgr(tmp, useBgr, n)
                    }
                    outBgr.put(y0, 0, useBgr, 0, n * 3)
                }
                u8Ms += (System.nanoTime() - tu8) / 1e6
                outF32.release()
                // 区分关闭、成功、失败；NP3/曲线也会进入本分支。
                val filmState = when { !filmOn -> "off"; filmOk -> "on"; else -> "失败" }
                DebugLog.i("filmBgr| ${fmt(filmMs)}ms (film $filmState)")
            }
            DebugLog.i("renderBgr| total=${fmt(lapAll.ms())}ms apply=${fmt(applyMs)} " +
                    "dev=${fmt(devMs)} film=${fmt(filmMs)} u8=${fmt(u8Ms)} " +
                    "bands=${m.bands} s=${fmt(strength.toDouble())} " +
                    "protect=${fmt(protect.toDouble())} devActive=${dev != null}")

            // 编码前先释放迁移会话：60MP 时 src32+mapped ≈1.4GB，编码期只留
            // 180MB BGR + JPEG 工作集，不再双倍压内存
            m.release(); mReleased = true
            val t4 = System.nanoTime()
            val bytes = encodeJpeg444FromBgr(outBgr, quality)
            DebugLog.i("encodeJpeg| ${fmt((System.nanoTime() - t4) / 1e6)}ms q=$quality " +
                    "${m.w}x${m.h} -> ${bytes.size}B")
            return JpegExport(bytes, m.w, m.h, !filmOn || filmOk)
        } finally {
            if (!mReleased) m.release()
            outBgr.release()
        }
    }

    /** Kotlin 回退：与 render 的 u8 同式、BGR 字节序（native 不可用时）。 */
    private fun kotlinRgbToBgr(rgb: FloatArray, out: ByteArray, n: Int) {
        fun u8(v: Float): Byte = ((v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()).toByte()
        for (p in 0 until n) {
            out[3 * p] = u8(rgb[3 * p + 2])
            out[3 * p + 1] = u8(rgb[3 * p + 1])
            out[3 * p + 2] = u8(rgb[3 * p])
        }
    }

    /**
     * 段级出图核心（render / processToJpeg 共用）：src/mapped 段已由调用方
     * 读入 `use`，按档位重放 withStrength/融合/chroma 锚定 → 写 `use.outF`
     * （不含 develop——计时口径与调用方拆分保持不变）。
     */
    private class BandBuf(n: Int) {
        val rgb = FloatArray(n * 3)
        val mapped = FloatArray(n * 3)
        val outF = FloatArray(n * 3)
    }

    private fun applyBandCore(m: Migration, y0: Int, r: Int, n: Int,
                              strength: Float, protect: Float, use: BandBuf) {
        val tiled = m.tiled
        when {
            // P2.15 分区统计档：每区独立仿射 → RGB 加权融合 → L 替换 → 外层 strength
            tiled != null && m.regionStat != null -> RegionStatEngine.applyBand(
                tiled, m.regionStat, use.rgb, use.mapped, y0, r, protect, strength, use.outF)
            tiled != null -> RegionEngine.applyBandMapped(
                tiled, use.rgb, use.mapped, y0, r, protect, strength, use.outF)
            // M12f：恒等迁移（NP3 会话）一律直通——mode 只是保护档的载体，
            // 追色的 chroma 锚定对恒等映射是无意义开销 + LAB 往返浮点噪声。
            // 2026-10-12：withStrength+arraycopy（每段 6MB 临时数组 + 一次拷贝）
            // 改为与 OFF 档同款直写 outF（native strengthMix 优先）——公式逐位
            // 不变（out[i] = rgb[i]*(1f-s) + mapped[i]*s），拖强度时 20+ 段的
            // 分配 churn 归零。
            m.identity -> {
                val s = strength
                if (NativeKernels.useNative &&
                    NativeKernels.strengthMix(use.rgb, use.mapped, s, use.outF)) {
                    // native 快路径（与 OFF 档同一内核）
                } else if (s <= 0f) {
                    System.arraycopy(use.rgb, 0, use.outF, 0, n * 3)
                } else if (s >= 1f) {
                    System.arraycopy(use.mapped, 0, use.outF, 0, n * 3)
                } else {
                    val inv = 1f - s
                    for (i in 0 until n * 3) {
                        use.outF[i] = use.rgb[i] * inv + use.mapped[i] * s
                    }
                }
            }
            m.mode == ProtectMode.CHROMA || m.mode == ProtectMode.REGION -> {
                // chroma（及 region 的分割不可用回退）：全局追色 + a/b 锚回
                // ——引擎 applyChroma 的逐像素式（protect 由滑块给，默认 1）。
                // 2026-10-02 性能轮：SkinWeight+锚定+LAB 往返合成一趟 native
                // 内核（逐位对拍锁），失败回退下面的纯 Kotlin。
                val globalS = EncoderEngine.withStrength(use.rgb, use.mapped, strength)
                if (NativeKernels.chromaAnchorApply(use.rgb, globalS, protect,
                                                    use.outF)) {
                    return
                }
                val labIn = LabConv.rgbToLab(use.rgb)
                val labOut = LabConv.rgbToLab(globalS)
                val weight = SkinWeight.of(labIn)
                val anchored = LabConv.labToRgb(
                    SkinWeight.anchorChroma(labIn, labOut, weight, protect))
                System.arraycopy(anchored, 0, use.outF, 0, n * 3)
            }
            else -> {
                // OFF 档：withStrength 直写 outF（2026-10-01 性能轮）——原式每段
                // 建一个临时数组再 arraycopy；native 优先，逐位同式（inv 预计算）。
                val s = strength
                if (NativeKernels.useNative &&
                    NativeKernels.strengthMix(use.rgb, use.mapped, s, use.outF)) {
                    // native 快路径
                } else if (s <= 0f) {
                    System.arraycopy(use.rgb, 0, use.outF, 0, n * 3)
                } else if (s >= 1f) {
                    System.arraycopy(use.mapped, 0, use.outF, 0, n * 3)
                } else {
                    val inv = 1f - s
                    for (i in 0 until n * 3) {
                        use.outF[i] = use.rgb[i] * inv + use.mapped[i] * s
                    }
                }
            }
        }
    }

    /**
     * 保护区域蒙版（0~1，长度 = `m.w * m.h`）——与**实际生效的保护同源**：
     *  - NP3 会话（M12f，`skinMask != null`）：恒等迁移期算好的权重图
     *    （REGION=语义 wSkin / CHROMA=肤色隶属度），直接读；
     *  - 追色 REGION（`tiled != null`）：直接读 `tiled.wSkin`（Σ 归一 skin 权重，
     *    与 `applyBandMapped` 用的是同一张权重图，~10ms，不重跑分割）；
     *  - CHROMA / REGION 回退（`tiled == null`）：肤色隶属度 × protect，
     *    与 `render` 的 chroma 分支同式；
     *  - OFF：无保护 ⇒ 全零（诚实显示"没有保护在生效"）。
     *
     * 对应桌面 `transform.protection()`（methods/region_transfer.py:190 /
     * skin_protect.py:184）——界面只认这一个入口，不必知道是哪套机制。
     */
    fun protectionMask(m: Migration, protect: Float): FloatArray {
        val n = m.w * m.h
        if (m.mode == ProtectMode.OFF) return FloatArray(n)
        val mask = when {
            m.skinMask != null ->
                FloatArray(n).also { m.skinMask!!.get(0, 0, it) }
            m.tiled != null ->
                FloatArray(n).also { m.tiled.wSkin.get(0, 0, it) }
            else -> {
                val rgb = FloatArray(n * 3)
                m.src.get(0, 0, rgb)
                SkinWeight.of(LabConv.rgbToLab(rgb))
            }
        }
        if (protect != 1f) for (i in 0 until n) mask[i] *= protect
        return mask
    }

    /**
     * REGION 档是否真的检测到皮肤：权重图的**峰值**（皮肤像素 ≈0.7~1、
     * 无人图整张 ≈0）。UI 用它给"未检测到人物 → 建议改用肤色锁定"的提示
     * （P2.11）；追色 REGION 读 `tiled.wSkin`，NP3 会话（M12f）读 `skinMask`，
     * 两者都没有（回退档）返回 0，但提示只在 REGION 生效路径上出现，不受影响。
     * 整个 Mat 读一遍 ~3MB（预览口径），只在迁移后调用一次，不在拖动路径上。
     */
    fun regionSkinPeak(m: Migration): Float {
        m.tiled?.let { t ->
            val n = t.wSkin.cols() * t.wSkin.rows()
            if (n <= 0) return 0f
            val a = FloatArray(n)
            t.wSkin.get(0, 0, a)
            var mx = 0f
            for (v in a) if (v > mx) mx = v
            return mx
        }
        val sm = m.skinMask ?: return 0f
        val n = sm.cols() * sm.rows()
        if (n <= 0) return 0f
        val a = FloatArray(n)
        sm.get(0, 0, a)
        var mx = 0f
        for (v in a) if (v > mx) mx = v
        return mx
    }

    /**
     * 一次性全流程（保存/批量/测试用）：migrate + render，结束后释放迁移会话。
     * 缓存路径见 MainActivity 的 Effect A/B。
     */
    fun process(bitmap: Bitmap, mode: ProtectMode, strength: Float,
                develop: Map<String, Float>? = null,
                protect: Float = 1f,
                onProgress: (Int, Int) -> Unit = { _, _ -> }): Bitmap {
        // 进度语义与旧版一致：迁移映射到 [0, bands)、出图映射到 [bands, 2*bands)
        var bands = 1
        val m = migrate(bitmap, mode) { d, t ->
            bands = t
            onProgress(d, t * 2)
        }
        try {
            return render(m, strength, develop, protect) { d, _ ->
                onProgress(bands + d, bands * 2)
            }
        } finally {
            m.release()
        }
    }
}
