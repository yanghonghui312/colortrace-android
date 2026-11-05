package com.colortrace.engine.np3

import com.colortrace.DebugLog
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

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
 *  ⑤ 色彩混合器：LAB a/b 平面 8 色相族线性角度权重（±60°），hue 旋转 +
 *     chroma 缩放 + L 偏移（全向量化，零逐像素 Kotlin 循环）。
 *  ⑥ 色彩分级：L 三区（暗/中/高，阈值 33/66 + blending 宽度 + balance 偏移）
 *     分区 hue 旋转/chroma/L 调整。
 *
 * **近似声明**（无尼康官方规范，风格重演而非直出复刻——期望管理同调研 §0）：
 * 曲线 Y 用 Rec.601（OpenCV YCrCb 内建）；清晰度/锐化半径为固定像素（不随
 * 分辨率缩放）；混合器色相中心与权重衰减、分级阈值均为工程近似。
 */
object Np3Renderer {

    /** 混合器 8 色相族中心（LAB a/b 平面角度，度；a+=红/b+=黄 的 OpenCV Lab）。 */
    private val BLENDER_HUES = linkedMapOf(
        "red" to 0.0, "orange" to 30.0, "yellow" to 60.0, "green" to 120.0,
        "cyan" to 180.0, "blue" to 240.0, "purple" to 285.0, "magenta" to 330.0,
    )

    private const val CLARITY_SIGMA = 6.0
    private const val SHARPEN_SIGMA = 1.0
    private const val MID_SHARPEN_SIGMA = 3.0
    private const val CLARITY_GAIN = 0.08      // NP3 ±5 → USM 增益 ±0.40
    private const val SHARPEN_GAIN = 0.15      // NP3 -3~9 → 增益 -0.45~1.35
    private const val BLENDER_HUE_DEG = 10.0   // ±100 → ±10° 色相旋转
    private const val BLENDER_CHROMA = 0.40    // ±100 → a/b 幅度 ±40%
    private const val BLENDER_BRIGHT_L = 10.0  // ±100 → L ±10（0~100 制）
    private const val GRADING_HUE_DEG = 12.0
    private const val GRADING_CHROMA = 0.30
    private const val GRADING_BRIGHT_L = 12.0

    /** 配方是否非默认（任一参数动过）——决定渲染阶段是否跳过。 */
    fun active(r: Np3Recipe): Boolean {
        if (r.sharpning != 2.0 || r.midRangeSharpning != 1.0 || r.clarity != 0.5) return true
        if (r.contrast != 0 || r.highlights != 0 || r.shadows != 0 ||
            r.whiteLevel != 0 || r.blackLevel != 0 || r.saturation != 0) return true
        if (r.colorGrading.blending != 50 || r.colorGrading.balance != 0) return true
        for (v in listOf(r.colorGrading.highlights, r.colorGrading.midTone,
                         r.colorGrading.shadows)) {
            if (v.hue != 0 || v.chroma != 0 || v.brightness != 0) return true
        }
        for (v in listOf(r.colorBlender.red, r.colorBlender.orange, r.colorBlender.yellow,
                         r.colorBlender.green, r.colorBlender.cyan, r.colorBlender.blue,
                         r.colorBlender.purple, r.colorBlender.magenta)) {
            if (v.hue != 0 || v.chroma != 0 || v.brightness != 0) return true
        }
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

        curveStage(mat, recipe)
        lap("curve")
        toneStage(mat, recipe)
        lap("tone")

        // 清晰度/锐化三级 USM 合并（2026-10-11 性能轮）：共享一次 YCrCb 往返
        // （原实现每级独立 RGB→YCrCb→改 Y→RGB，三级最多 3 套全图转换）。
        // 串行依赖保持原序（每级 blur 作用在前级更新后的 Y 上）；合并消掉的
        // 只是级间 YCrCb↔RGB 往返的 f32 噪声（≪ u8 量化步），u8 产物一致。
        val usms = buildList {
            if (recipe.clarity != 0.5)
                add(CLARITY_SIGMA to ((recipe.clarity - 0.5) * 2.0 * CLARITY_GAIN))
            if (recipe.sharpning != 2.0)
                add(SHARPEN_SIGMA to ((recipe.sharpning - 2.0) * SHARPEN_GAIN))
            if (recipe.midRangeSharpning != 1.0)
                add(MID_SHARPEN_SIGMA to ((recipe.midRangeSharpning - 1.0) *
                        SHARPEN_GAIN * 0.6))
        }
        usmY(mat, usms)
        lap("usm")

        // 混色器与分级共享一次 Lab 往返（两者各自 RGB2Lab/Lab2RGB 也是
        // 两套全图转换；合并后 Lab 输入少了级间往返噪声，u8 产物一致）
        val blenderOn = blenderActive(recipe.colorBlender)
        val gradingOn = gradingActive(recipe.colorGrading)
        if (blenderOn || gradingOn) {
            val lab = Mat()
            try {
                Imgproc.cvtColor(mat, lab, Imgproc.COLOR_RGB2Lab)
                val ch = ArrayList<Mat>(3)
                Core.split(lab, ch)
                // lab 阶段单趟 native 内核（2026-10-11 性能轮正解）：混色器+分级
                // 的全部 Mat 链合成一趟逐像素循环 + 多线程（20MP 真机 lab
                // 5.5~6.6s → 预期 <1s）。L/a/b 指针直传零 Java 拷贝；失败/关闭
                // 回退 Mat 链（= 对拍基准，useNative=false 时测试走这条）
                var nativeOk = false
                if (com.colortrace.engine.NativeKernels.useNative) {
                    val prm = buildLabKernelParams(recipe, blenderOn, gradingOn)
                    nativeOk = com.colortrace.engine.NativeKernels.np3LabApply(
                        ch[0].dataAddr(), ch[1].dataAddr(), ch[2].dataAddr(),
                        mat.cols(), mat.rows(), prm)
                    if (!nativeOk)
                        DebugLog.e("np3| lab native 内核失败→本次回退 Mat 链")
                }
                if (!nativeOk) {
                    if (blenderOn) blenderStageOn(ch, recipe.colorBlender)
                    if (gradingOn) gradingStageOn(ch, recipe.colorGrading)
                }
                Core.merge(ch, lab)
                Imgproc.cvtColor(lab, mat, Imgproc.COLOR_Lab2RGB)
                for (m in ch) m.release()
            } finally {
                lab.release()
            }
        }
        lap("lab")

        if (map != null) {
            blendWithKeepMap(mat, pre!!, map, strength, keepGain)
            pre?.release()
        } else if (pre != null) {
            val s = strength.coerceIn(0f, 1f)
            Core.addWeighted(pre, 1.0 - s, mat, s.toDouble(), 0.0, mat)
            pre.release()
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
    private fun blendWithKeepMap(mat: Mat, pre: Mat, keepMap: Mat,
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
            DebugLog.i("keepmap| native blend")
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

    // ---- ③④ 清晰度 / 锐化（USM on Y，多级共享一次 YCrCb 往返） ----

    /** 依次对 Y 施加多级 USM（M14c 委托公共内核 [StyleOps.usmY]）。 */
    private fun usmY(mat: Mat, usms: List<Pair<Double, Double>>) {
        com.colortrace.engine.StyleOps.usmY(mat, usms)
    }

    // ---- ⑤ 色彩混合器（LAB a/b 色相族；在共享的 Lab 通道上就地改写） ----

    private fun blenderActive(b: Np3ColorBlender): Boolean =
        BLENDER_HUES.keys.any { k ->
            val v = blenderValues(b, k)
            v.hue != 0 || v.chroma != 0 || v.brightness != 0
        }

    /** 在已 split 的 Lab 通道（ch[0]=L, ch[1]=a, ch[2]=b）上就地应用混色器。 */
    private fun blenderStageOn(ch: ArrayList<Mat>, b: Np3ColorBlender) {
        val l = ch[0]; val a = ch[1]; val bb = ch[2]
        val phase = Mat()
        try {
            Core.phase(a, bb, phase)                         // 全图色相角 0..2π
            for ((center, v, key) in BLENDER_HUES.entries.mapNotNull { (k, c) ->
                val v = blenderValues(b, k)
                if (v.hue != 0 || v.chroma != 0 || v.brightness != 0)
                    Triple(c, v, k) else null
            }) {
                val w = familyWeight(phase, center)          // 0..1 角度权重
                // 色相旋转与幅度缩放同为极坐标操作——同时动时合并为一趟
                // polarToCart（amp×scale、ang+w·Δ；2026-10-11 性能轮：分设
                // 两支共 ~8 趟全图运算 → 合并 5 趟）
                if (v.hue != 0 && v.chroma != 0) {
                    val k = 1.0 + BLENDER_CHROMA * v.chroma / 100.0
                    val scale = Mat()
                    Core.multiply(w, Scalar(k - 1.0), scale)
                    Core.add(scale, Scalar(1.0), scale)      // 1 + w*(k-1)
                    val amp = Mat()
                    Core.magnitude(a, bb, amp)
                    Core.multiply(amp, scale, amp)
                    val dRad = Mat()
                    Core.multiply(w, Scalar(Math.PI / 180.0 * BLENDER_HUE_DEG *
                            v.hue / 100.0), dRad)
                    val ang2 = Mat()
                    Core.add(phase, dRad, ang2)
                    val aN = Mat(); val bN = Mat()
                    Core.polarToCart(amp, ang2, aN, bN)
                    aN.copyTo(a); bN.copyTo(bb)
                    scale.release(); amp.release(); dRad.release(); ang2.release()
                    aN.release(); bN.release()
                } else if (v.hue != 0) {
                    // 色相旋转：极坐标相位 +Δ（Δ = w * hueK），polarToCart 还原
                    val dRad = Mat()
                    Core.multiply(w, Scalar(Math.PI / 180.0 * BLENDER_HUE_DEG *
                            v.hue / 100.0), dRad)
                    val ang2 = Mat()
                    Core.add(phase, dRad, ang2)
                    val amp = Mat()
                    Core.magnitude(a, bb, amp)
                    val aN = Mat(); val bN = Mat()
                    Core.polarToCart(amp, ang2, aN, bN)
                    aN.copyTo(a); bN.copyTo(bb)
                    dRad.release(); ang2.release(); amp.release()
                    aN.release(); bN.release()
                } else if (v.chroma != 0) {
                    // 幅度缩放：amp' = amp * (1 + w*k)；a/b 同比放大
                    val k = 1.0 + BLENDER_CHROMA * v.chroma / 100.0
                    val scale = Mat()
                    Core.multiply(w, Scalar(k - 1.0), scale)
                    Core.add(scale, Scalar(1.0), scale)      // 1 + w*(k-1)
                    val aS = Mat(); val bS = Mat()
                    Core.multiply(a, scale, aS); Core.multiply(bb, scale, bS)
                    aS.copyTo(a); bS.copyTo(bb)
                    aS.release(); bS.release(); scale.release()
                }
                if (v.brightness != 0) {
                    val dL = Mat()
                    Core.multiply(w, Scalar(BLENDER_BRIGHT_L * v.brightness / 100.0), dL)
                    Core.add(l, dL, l)
                    dL.release()
                }
                w.release()
                DebugLog.i("np3| blender $key applied")
            }
        } finally {
            phase.release()
        }
    }

    private fun blenderValues(b: Np3ColorBlender, key: String): Np3ColorBlenderValues =
        when (key) {
            "red" -> b.red; "orange" -> b.orange; "yellow" -> b.yellow
            "green" -> b.green; "cyan" -> b.cyan; "blue" -> b.blue
            "purple" -> b.purple; else -> b.magenta
        }

    /**
     * lab 阶段单趟内核（[com.colortrace.engine.NativeKernels.np3LabApply]）的
     * 参数打包：`[famCount, (centerRad, hueRadPerW, chromaK1PerW, dLPerW,
     * polarFlag)×famCount, blending, balance, (hueRadPerW, chromaK1PerW,
     * dLPerW, polarFlag)×3]`。族顺序 = [BLENDER_HUES] 声明序（Mat 链同序），
     * **只收非全零族**（Mat 链同跳过）；polarFlag = hue≠0（hue 分支一律极坐标
     * 重写，含 w=0 的角重置语义——见 kernels.cpp np3LabCore 注释）；
     * 区序 = shadows/midTone/highlights（含全零区——内核里系数全 0 = 精确空操作）。
     */
    internal fun buildLabKernelParams(r: Np3Recipe, blenderOn: Boolean,
                                      gradingOn: Boolean): FloatArray {
        val famList = ArrayList<FloatArray>(BLENDER_HUES.size)
        if (blenderOn) {
            for ((name, centerDeg) in BLENDER_HUES) {
                val v = blenderValues(r.colorBlender, name)
                if (v.hue == 0 && v.chroma == 0 && v.brightness == 0) continue
                famList.add(floatArrayOf(
                    (centerDeg * Math.PI / 180.0).toFloat(),
                    (Math.PI / 180.0 * BLENDER_HUE_DEG * v.hue / 100.0).toFloat(),
                    (BLENDER_CHROMA * v.chroma / 100.0).toFloat(),
                    (BLENDER_BRIGHT_L * v.brightness / 100.0).toFloat(),
                    if (v.hue != 0) 1f else 0f))
            }
        }
        val prm = FloatArray(1 + famList.size * 5 + 2 + 3 * 4)
        prm[0] = famList.size.toFloat()
        var i = 1
        for (f in famList) {
            System.arraycopy(f, 0, prm, i, 5)
            i += 5
        }
        prm[i++] = r.colorGrading.blending.toFloat()
        prm[i++] = r.colorGrading.balance.toFloat()
        val zones = listOf(r.colorGrading.shadows, r.colorGrading.midTone,
                           r.colorGrading.highlights)
        for (v in zones) {
            prm[i++] = (Math.PI / 180.0 * GRADING_HUE_DEG * v.hue / 100.0).toFloat()
            prm[i++] = (GRADING_CHROMA * v.chroma / 100.0).toFloat()
            prm[i++] = (GRADING_BRIGHT_L * v.brightness / 100.0).toFloat()
            prm[i++] = if (v.hue != 0) 1f else 0f
        }
        return prm
    }

    /** 角度族权重：环形距离 ≤60° 线性衰减到 0。
     *  环形距离闭式：ring = π − |π − |d||（|d|≤π 取 |d|，>π 取 2π−|d|，同式）——
     *  absdiff 两趟替代 subtract/neg/max 六趟（2026-10-11 性能轮：lab 阶段
     *  7-8.5s/20MP 为导出大头，逐族逐趟全图 Mat 运算都在省）。
     *  避免 setTo(Mat,mask)（OpenCV Java 的 setTo value 只收 Scalar 型 Mat，
     *  传全尺寸 Mat 直接 CvException，2026-10-10 真机实测）。 */
    private fun familyWeight(phase: Mat, centerDeg: Double): Mat {
        val center = centerDeg * Math.PI / 180.0
        val absD = Mat()
        Core.absdiff(phase, Scalar(center), absD)            // |d| ∈ [0, 2π)
        val t = Mat()
        Core.absdiff(absD, Scalar(Math.PI), t)               // |π − |d||
        val ring = Mat()
        val pi = Mat(absD.size(), absD.type(), Scalar(Math.PI))
        Core.subtract(pi, t, ring)                           // π − |π − |d|| ∈ [0, π]
        val span = Math.PI / 3.0                             // ±60°
        val w = Mat()
        Core.multiply(ring, Scalar(-1.0 / span), w)
        Core.add(w, Scalar(1.0), w)                          // 1 − ring/span
        val one = Mat(w.size(), w.type(), Scalar(1.0))
        val zero = Mat(w.size(), w.type(), Scalar(0.0))
        Core.min(w, one, w)
        Core.max(w, zero, w)                                 // 0..1
        absD.release(); t.release(); pi.release(); ring.release()
        one.release(); zero.release()
        return w
    }

    // ---- ⑥ 色彩分级（L 三区；在共享的 Lab 通道上就地改写） ----

    private fun gradingActive(g: Np3ColorGrading): Boolean =
        // 只看三区（blending/balance 仅调制区权重——三区全 0 时原实现 zones
        // 为空直接返回，blending/balance 单独动本就无效果，不白跑 Lab 往返）
        listOf(g.shadows, g.midTone, g.highlights).any {
            it.hue != 0 || it.chroma != 0 || it.brightness != 0
        }

    /** 在已 split 的 Lab 通道（ch[0]=L, ch[1]=a, ch[2]=b）上就地应用分级。 */
    private fun gradingStageOn(ch: ArrayList<Mat>, g: Np3ColorGrading) {
        val l = ch[0]; val a = ch[1]; val b = ch[2]
        val zones = listOfNotNull(
            if (g.shadows.hue != 0 || g.shadows.chroma != 0 || g.shadows.brightness != 0)
                (g.shadows to "shadows") else null,
            if (g.midTone.hue != 0 || g.midTone.chroma != 0 || g.midTone.brightness != 0)
                (g.midTone to "midTone") else null,
            if (g.highlights.hue != 0 || g.highlights.chroma != 0 ||
                g.highlights.brightness != 0) (g.highlights to "highlights") else null,
        )
        if (zones.isEmpty()) return
        // L 0..100（32F Lab 输出即 0..100）；三区权重（blending 控过渡宽度、
        // balance 平移中点）
        val width = 10.0 + g.blending.coerceIn(0, 100) * 0.40   // 10~50
        val mid = 50.0 + g.balance.coerceIn(-100, 100) * 0.25   // 25~75
        val wS = zoneWeight(l, mid - width, mid - width / 2, descending = true)
        val wH = zoneWeight(l, mid + width / 2, mid + width, descending = false)
        val one = Mat(l.size(), l.type(), Scalar(1.0))
        val wS2 = Mat(); Core.multiply(wS, wS, wS2)              // 平方过渡更自然
        val wH2 = Mat(); Core.multiply(wH, wH, wH2)
        val wM = Mat(); Core.subtract(one, wS2, wM); Core.subtract(wM, wH2, wM)
        Core.max(wM, Scalar(0.0), wM)
        try {
            for ((v, key) in zones) {
                val w = when (key) {
                    "shadows" -> wS2; "midTone" -> wM; else -> wH2
                }
                applyGradingZone(l, a, b, w, v)
            }
        } finally {
            wS.release(); wH.release(); wS2.release(); wH2.release(); wM.release()
            one.release()
        }
    }

    /** L 区间权重：descending=true 时 L<lo 为 1、>hi 为 0（反之为升序）。 */
    private fun zoneWeight(l: Mat, lo: Double, hi: Double, descending: Boolean): Mat {
        // t = clamp((l - lo) / (hi - lo), 0, 1)；descending 取 1-t
        val t = Mat()
        Core.subtract(l, Scalar(lo), t)
        Core.multiply(t, Scalar(1.0 / (hi - lo)), t)
        val one = Mat(l.size(), l.type(), Scalar(1.0))
        val zero = Mat(l.size(), l.type(), Scalar(0.0))
        Core.min(t, one, t)
        Core.max(t, zero, t)
        val w = Mat()
        if (descending) {
            Core.subtract(one, t, w)
        } else {
            t.copyTo(w)
        }
        t.release(); one.release(); zero.release()
        return w
    }

    private fun applyGradingZone(l: Mat, a: Mat, b: Mat, w: Mat,
                                 v: Np3ColorGradingValues) {
        // 色相旋转与幅度缩放同为极坐标操作——同时动时合并为一趟 polarToCart
        //（与混色器同款合并，2026-10-11 性能轮）
        if (v.hue != 0 && v.chroma != 0) {
            val dRad = Mat()
            Core.multiply(w, Scalar(Math.PI / 180.0 * GRADING_HUE_DEG *
                    v.hue / 100.0), dRad)
            val ang = Mat(); Core.phase(a, b, ang)
            val ang2 = Mat(); Core.add(ang, dRad, ang2)
            val k = 1.0 + GRADING_CHROMA * v.chroma / 100.0
            val scale = Mat()
            Core.multiply(w, Scalar(k - 1.0), scale)
            Core.add(scale, Scalar(1.0), scale)
            val amp = Mat(); Core.magnitude(a, b, amp)
            Core.multiply(amp, scale, amp)
            val aN = Mat(); val bN = Mat()
            Core.polarToCart(amp, ang2, aN, bN)
            aN.copyTo(a); bN.copyTo(b)
            dRad.release(); ang.release(); ang2.release(); scale.release()
            amp.release(); aN.release(); bN.release()
        } else if (v.hue != 0) {
            // 极坐标旋转（同 blender；Δ = w * hueK）
            val dRad = Mat()
            Core.multiply(w, Scalar(Math.PI / 180.0 * GRADING_HUE_DEG *
                    v.hue / 100.0), dRad)
            val ang = Mat(); Core.phase(a, b, ang)
            val ang2 = Mat(); Core.add(ang, dRad, ang2)
            val amp = Mat(); Core.magnitude(a, b, amp)
            val aN = Mat(); val bN = Mat()
            Core.polarToCart(amp, ang2, aN, bN)
            aN.copyTo(a); bN.copyTo(b)
            dRad.release(); ang.release(); ang2.release(); amp.release()
            aN.release(); bN.release()
        } else if (v.chroma != 0) {
            val k = 1.0 + GRADING_CHROMA * v.chroma / 100.0
            val scale = Mat()
            Core.multiply(w, Scalar(k - 1.0), scale)
            Core.add(scale, Scalar(1.0), scale)
            val aS = Mat(); val bS = Mat()
            Core.multiply(a, scale, aS); Core.multiply(b, scale, bS)
            aS.copyTo(a); bS.copyTo(b)
            aS.release(); bS.release(); scale.release()
        }
        if (v.brightness != 0) {
            val dL = Mat()
            Core.multiply(w, Scalar(GRADING_BRIGHT_L * v.brightness / 100.0), dL)
            Core.add(l, dL, l)
            dL.release()
        }
    }
}
