package com.colortrace.engine.np3

import com.colortrace.DebugLog
import org.opencv.core.Core
import com.colortrace.engine.StyleOps
import com.colortrace.engine.applyStyleSegment
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import com.colortrace.engine.BandWorkers
import java.util.concurrent.atomic.AtomicInteger

/**
 * NP3 配方渲染器（M12b）：把 [Np3Recipe] 应用到 f32 RGB [0,1] 全图 Mat
 * （TiledPipeline 的 outF32 通道形态，develop 之后、film 之前）。
 *
 * 六阶段（顺序固定，默认参数级跳过）：
 *  ① 色调曲线：RGB gamma 域 YCrCb——只换 Y、保 Cb/Cr（**不保饱和**，与机内
 *     一致：horshack 逆向结论"压暗增饱和"由此而来）；257 点 raw → 256 项 u8
 *     LUT（输入 x/255*256 线性插值）。
 *  ② 基础影调：contrast/highlights/shadows/whiteLevel/blackLevel/saturation
 *     → 复用 [com.colortrace.engine.DevelopTransform]（同刻度直映，精修面板
 *     同一套数学）。
 *  ③ 清晰度：大半径 USM on Y（σ=6）。
 *  ④ 锐化 / 中间调锐化：小半径（σ=1）/ 中半径（σ=3）USM on Y；负值=柔化。
 *  ⑤ 混色器：Lab 色相邻域按相邻锚点插值，低色度衰减。
 *  ⑥ 分级：新文件采用 NX 合成色卡近似，保留旧 JSON 的分级响应。
 */
object Np3Renderer {

    /** 配方是否非默认（任一参数动过）——决定渲染阶段是否跳过。 */
    fun active(r: Np3Recipe): Boolean =
        hasPreLabStages(r) || StyleOps.buildStyleParams(r) != null

    internal fun labOnlyParams(r: Np3Recipe): FloatArray? =
        if (hasPreLabStages(r)) null else StyleOps.buildStyleParams(r)

    private fun hasPreLabStages(r: Np3Recipe): Boolean {
        if (r.sharpning != 2.0 || r.midRangeSharpning != 1.0 || r.clarity != 0.5) return true
        if (r.contrast != 0 || r.highlights != 0 || r.shadows != 0 ||
            r.whiteLevel != 0 || r.blackLevel != 0 || r.saturation != 0) return true
        val c = r.toneCurve ?: return false
        for (i in 0..256) {
            if (kotlin.math.abs(c.raw[i] - identityRaw(i)) > 1) return true
        }
        return false
    }

    private fun identityRaw(i: Int): Int =
        kotlin.math.round(i.toDouble() * 32767.0 / 256.0).toInt()

    /**
     * 就地应用配方。mat = CV_32FC3 RGB（0..1，sRGB gamma 域成品）。
     * @param strength 风格层整体强度 0~1（与调用前状态线性混合）。
     * @param keepMap 可选的**保留权重图**（CV_32FC1 全分辨率，0=全风格、1=保留
     *        原图，M12f 分区保护）：逐像素风格强度变为
     *        `s_p = clamp(strength × (1 − keepGain × keepMap_p), 0, 1)`，
     *        六阶段照跑、只在最终混合处按像素加权——与标量强度的语义完全同构
     *        （"区内效果强度衰减"，调研 §5.1 M12f）。null 或 keepGain≤0 时
     *        走标量路径（与旧实现逐位一致）。
     * @return 是否实际渲染（false = 配方为默认值，跳过）。
     */
    fun apply(mat: Mat, recipe: Np3Recipe, strength: Float = 1f,
              keepMap: Mat? = null, keepGain: Float = 0f): Boolean {
        if (!active(recipe)) return false
        val map = keepMap?.takeIf { it.size() == mat.size() && keepGain > 0f }
        if (keepMap != null && map == null && keepMap.size() != mat.size())
            // keepGain≤0 = 用户把保护强度拉到 0 的合法状态（标量路径即旧实现），
            // 静默；尺寸不匹配 = 接线 bug，必须喊出来（真机日志 04:21 分级教训）
            DebugLog.e("np3| keepMap 尺寸不匹配——保护退化为标量强度（接线 bug）")
        val lapAll = Lap()
        var lapT = System.nanoTime()
        fun lap(name: String) {
            val now = System.nanoTime()
            DebugLog.i("np3| stage $name ${(now - lapT) / 1e6}ms")
            lapT = now
        }
        val pre = if (strength < 1f || map != null) mat.clone() else null
        try {
            curveStage(mat, recipe)
            lap("curve")
            toneStage(mat, recipe)
            lap("tone")

            // 清晰度/锐化三级 USM 合并（2026-10-11 性能轮）：共享一次 YCrCb 往返
            // （原实现每级独立 RGB→YCrCb→改 Y→RGB，三级最多 3 套全图转换）。
            // 串行依赖保持原序（每级 blur 作用在前级更新后的 Y 上）；合并消掉的
            // 只是级间 YCrCb↔RGB 往返的 f32 噪声（≪ u8 量化步），u8 产物一致。
            StyleOps.usmY(mat, StyleOps.usmsFromSharpen(
                recipe.sharpning.toFloat(), recipe.midRangeSharpning.toFloat(), recipe.clarity.toFloat()))
            lap("usm")

            StyleOps.buildStyleParams(recipe)?.let { applyLabBands(mat, it) }
            lap("lab")

            if (map != null) {
                blendWithKeepMap(mat, pre!!, map, strength, keepGain)
            } else if (pre != null) {
                val s = strength.coerceIn(0f, 1f)
                Core.addWeighted(pre, 1.0 - s, mat, s.toDouble(), 0.0, mat)
            }
        } finally {
            pre?.release()
        }
        DebugLog.i("np3| render total ${lapAll.ms()}ms strength=$strength" +
                (if (map != null) " keepGain=${keepGain.coerceIn(0f, 1f)}" else ""))
        return true
    }

    /**
     * 分块空间混合（M12f）：`out = pre×(1−a) + mat×a`，
     * `a = clamp(strength × (1 − keepGain × map_p), 0, 1)`。与 toneStage 同款
     * 分块纪律——rowRange 视图 + 原生 Core 运算按段处理，Java 堆零大数组，
     * 额外内存只有进入本函数前已存在的 `pre` 克隆（native 侧）。
     * keepMap 尺寸不匹配直接抛（迁移期生成，恒为全分辨率，错配 = 接线 bug）。
     */
    internal fun blendWithKeepMap(mat: Mat, pre: Mat, keepMap: Mat,
                                 strength: Float, keepGain: Float) {
        require(keepMap.size() == mat.size()) {
            "keepMap 尺寸不匹配: ${keepMap.size()} vs ${mat.size()}" }
        val w = mat.cols()
        val h = mat.rows()
        // native 快路径（2026-10-11 tone 性能轮续）：三指针直传、一趟
        // parallelFor——替代 OpenCV 链的 9 次全段遍历 + 临时 Mat（20.7MP
        // ≈2GB 流量/120 分配，~0.8-1.0s）。乘加序与原链逐式同序 ⇒ 逐位
        // 一致（对拍锁定）；校验失败 false 时 Mat 未改写（回退安全）。
        if (com.colortrace.engine.NativeKernels.useNative &&
            com.colortrace.engine.NativeKernels.blendKeepMapMat(
                mat.dataAddr(), pre.dataAddr(), keepMap.dataAddr(),
                w * h, strength, keepGain)
        ) {
            return
        }
        val bandPixels = 1 shl 19                       // 与 toneStage 同量级（≈6MB f32）
        val rows = maxOf(1, bandPixels / w)
        val s = strength.coerceIn(0f, 1f)
        val g = keepGain.coerceIn(0f, 1f)
        var y = 0
        while (y < h) {
            val rh = minOf(rows, h - y)
            // a = s×(1 − g×map) = s − s·g·map（map∈[0,1] ⇒ a∈[s(1−g), s] ⊆ [0,1]；
            // map 可能有 float 归一化噪声轻微越界 ⇒ 仍钳到 [0, s]）
            val mapRow = keepMap.rowRange(y, y + rh)
            val a1 = Mat()
            Core.multiply(mapRow, Scalar((-s * g).toDouble()), a1)
            Core.add(a1, Scalar(s.toDouble()), a1)
            Core.min(a1, Scalar(s.toDouble()), a1)
            Core.max(a1, Scalar(0.0), a1)
            val a3 = Mat()
            Core.merge(arrayListOf(a1, a1, a1), a3)      // 1ch → 3ch 广播
            val matRow = mat.rowRange(y, y + rh)
            val preRow = pre.rowRange(y, y + rh)
            // out = pre + a×(mat − pre)（乘加序固定，测试以 Kotlin 参考式对拍）
            val d = Mat()
            Core.subtract(matRow, preRow, d)
            Core.multiply(d, a3, d)
            Core.add(preRow, d, d)
            d.copyTo(matRow)
            d.release(); a3.release(); a1.release()
            matRow.release(); preRow.release(); mapRow.release()
            y += rh
        }
    }

    private class Lap {
        private val t0 = System.nanoTime()
        fun ms(): Double = (System.nanoTime() - t0) / 1e6
    }

    // ---- ① 色调曲线（YCrCb：换 Y 保色度） ----

    private fun curveStage(mat: Mat, r: Np3Recipe) {
        val raw = r.toneCurve?.raw ?: return
        if (raw.size < 257) return
        if ((0..256).all { kotlin.math.abs(raw[it] - identityRaw(it)) <= 1 }) return
        com.colortrace.engine.StyleOps.curveStage(mat, raw)   // M14c：公共内核
    }

    // ---- ② 基础影调（复用精修数学） ----

    private fun toneStage(mat: Mat, r: Np3Recipe) {
        val dev = linkedMapOf<String, Float>()
        if (r.contrast != 0) dev["contrast"] = r.contrast.toFloat()
        if (r.highlights != 0) dev["highlights"] = r.highlights.toFloat()
        if (r.shadows != 0) dev["shadows"] = r.shadows.toFloat()
        if (r.whiteLevel != 0) dev["whites"] = r.whiteLevel.toFloat()
        if (r.blackLevel != 0) dev["blacks"] = r.blackLevel.toFloat()
        if (r.saturation != 0) dev["saturation"] = r.saturation.toFloat()
        if (dev.isEmpty()) return
        val t = com.colortrace.engine.DevelopTransform(dev)
        if (t.isIdentity()) return
        // native 快路径（2026-10-11 tone 性能轮）：dataAddr 直传、全图一趟
        // parallelFor、零 Java 数组中转——替代下面的 40 段 get/put 桥
        //（20.7MP ≈ 1.2GB Java 堆流量 + 每段 6MB×2 分配）。与数组版同一
        // developCore ⇒ 逐位一致；可失败点全在改写前，false 时回退分块桥。
        if (com.colortrace.engine.NativeKernels.useNative &&
            com.colortrace.engine.NativeKernels.developMat(
                mat.dataAddr(), mat.cols() * mat.rows(), t.paramVector)
        ) {
            DebugLog.i("tone| native mat")
            return
        }
        // 分块桥接（2026-10-11 修全尺寸导出 OOM 第二处）：此前整图 get 一次 =
        // 20MP × 12B ≈ 248MB Java 分配（堆上限 256MB 必死）。DevelopTransform
        // 是逐像素映射（developCore 一趟 C++ 循环，无邻域依赖）——按段
        // get/apply/put，Java 堆峰值 ≈ 段大小（Np3RendererTest 跨段对拍锁定
        // "分段 ≡ 整段"）。段大小与 TiledPipeline.BAND_PIXELS 同量级（engine
        // 包不依赖 poc，就地定义）。
        val w = mat.cols()
        val h = mat.rows()
        val bandPixels = 1 shl 19                       // 512K 像素/段（≈6MB f32）
        val rows = maxOf(1, bandPixels / w)
        val nMax = w * rows
        val f = FloatArray(nMax * 3)
        var y = 0
        while (y < h) {
            val rh = minOf(rows, h - y)
            val n = w * rh
            val seg = if (n == nMax) f else f.copyOf(n * 3)   // 末段裁剪（put 须等长）
            mat.get(y, 0, seg)
            val out = t.apply(seg)
            mat.put(y, 0, out)
            y += rh
        }
    }

    // 独立条带一趟完成 RGB→Lab、分级、Lab→RGB。每条不超过 JNI 的单线程粒度，
    // 同时避免各条嵌套启动 OpenCV 的大图并行。原样保留单线程及非原生路径。
    internal fun applyLabBands(mat: Mat, prm: FloatArray, workers: Int = BandWorkers.lanes) {
        val width = mat.cols()
        val height = mat.rows()
        val parallel = workers > 1 && BandWorkers.lanes > 1 && width <= 16384 && height > 1 &&
            mat.total() >= 262144L && com.colortrace.engine.NativeKernels.useNative
        val rows = maxOf(1, (if (parallel) 16384 else 524288) / width)
        val next = AtomicInteger()
        if (!parallel) return runBands(mat, prm, rows, next)
        BandWorkers.run(workers) { runBands(mat, prm, rows, next) }
    }

    private fun runBands(mat: Mat, prm: FloatArray, rows: Int, next: AtomicInteger) {
        val height = mat.rows()
        val lab = Mat()
        try {
            while (true) {
                val y = next.getAndAdd(rows)
                if (y >= height) break
                val band = mat.rowRange(y, minOf(y + rows, height))
                try {
                    gradeBand(band, lab, prm)
                } finally {
                    band.release()
                }
            }
        } finally {
            lab.release()
        }
    }

    internal fun gradeBand(band: Mat, lab: Mat, prm: FloatArray) {
        Imgproc.cvtColor(band, lab, Imgproc.COLOR_RGB2Lab)
        val n = band.rows() * band.cols()
        val native = com.colortrace.engine.NativeKernels.useNative && lab.isContinuous
        if (!native || !com.colortrace.engine.NativeKernels.np3LabMat(lab.dataAddr(), n, prm)) {
            if (native) Imgproc.cvtColor(band, lab, Imgproc.COLOR_RGB2Lab)
            val pixels = FloatArray(n * 3)
            lab.get(0, 0, pixels)
            for (i in pixels.indices step 3) {
                val (l, a, b) = applyStyleSegment(pixels[i], pixels[i + 1], pixels[i + 2], prm)
                pixels[i] = l
                pixels[i + 1] = a
                pixels[i + 2] = b
            }
            lab.put(0, 0, pixels)
        }
        Imgproc.cvtColor(lab, band, Imgproc.COLOR_Lab2RGB)
    }
}
