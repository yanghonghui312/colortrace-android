package com.colortrace.engine.np3

/**
 * 曲线编辑器 v2 的引擎侧数学（纯 Kotlin，无 Android 依赖，Np3CurveEditTest 锁定）。
 *
 * **职责边界**：NP3 文件/渲染只认 `Np3ToneCurve.raw`（257 点 15bit LUT，渲染器
 * curveStage 唯一权威输入）；`points` 是 GUI 表示（≤20 控制点，0..255）。编辑器
 * 改点后用 [buildRaw] 重建 raw——ssssota 库只做编解码（raw/points 原样往返，
 * 无 points→raw 生成），插值口径由本应用定义并记录如下：
 *
 * **插值 = Fritsch–Carlson 单调三次 Hermite（PCHIP）**：平滑且保单调（色调曲线
 * 非单调会产生反直觉的暗部/高光抖动与 banding）；端点斜率用 3 点单侧抛物线
 * 估计（scipy pchip 口径，带符号修正与 3× 限幅）。采样 i∈0..256 的输入域映射
 * `xIn = i×255/256`（与渲染器 LUT 消费端 `pos = x×256/255` 互逆），输出
 * `raw[i] = round(y×32767/255)`。
 *
 * **恒等特例**：全部点在对角线上（x==y）→ raw 直接取精确公式
 * `round(i×32767/256)`——与 Np3Renderer.identityRaw 逐位一致，保证
 * "加了曲线但没动"的曲线不触发渲染（active() 的 ±1 判定稳过）。
 */
object Np3CurveEdit {

    /** 控制点上限（与 Np3Codec.writeToneCurve 的 MAX_POINTS 同口径）。 */
    const val MAX_POINTS = 20

    /** 渲染器恒等 LUT 的精确公式（Np3Renderer.identityRaw 同式，逐位一致）。 */
    fun identityRaw(i: Int): Int = Math.round(i * 32767.0 / 256.0).toInt()

    /** 标准恒等点集（编辑器新建曲线的起点）。 */
    fun identityPoints(): List<Np3ToneCurvePoint> =
        listOf(Np3ToneCurvePoint(0, 0), Np3ToneCurvePoint(255, 255))

    /** 点集是否全在对角线上（恒等判定）。 */
    fun isIdentityPoints(points: List<Np3ToneCurvePoint>): Boolean =
        points.isNotEmpty() && points.all { it.x == it.y }

    /**
     * 清洗点集：clamp 到 0..255、按 x 稳定排序、同 x 去重（保 y 大者——
     * 与拖动约束"最后落位"直觉一致）、丢弃完全重复点。编辑器拖动路径已保证
     * x 严格递增，此处是加载预设/异常输入的最后防线。
     */
    fun sanitize(points: List<Np3ToneCurvePoint>): List<Np3ToneCurvePoint> {
        val clamped = points.asSequence()
            .map { Np3ToneCurvePoint(it.x.coerceIn(0, 255), it.y.coerceIn(0, 255)) }
            .sortedWith(compareBy({ it.x }, { it.y }))
            .toList()
        val out = ArrayList<Np3ToneCurvePoint>(clamped.size)
        for (p in clamped) {
            val last = out.lastOrNull()
            if (last == null) { out.add(p); continue }
            if (p == last) continue                          // 完全重复
            if (p.x == last.x) out[out.size - 1] = p         // 同 x：保 y 大者
            else out.add(p)
        }
        return out
    }

    /**
     * 控制点 → 257 点 raw LUT（0..32767）。
     * n≤1 或全对角 → 精确恒等公式；否则 PCHIP 采样（见文件头）。
     */
    fun buildRaw(points: List<Np3ToneCurvePoint>): IntArray {
        val pts = sanitize(points)
        if (pts.size < 2 || isIdentityPoints(pts)) {
            return IntArray(257) { identityRaw(it) }
        }
        val xs = FloatArray(pts.size) { pts[it].x.toFloat() }
        val ys = FloatArray(pts.size) { pts[it].y.toFloat() }
        val n = pts.size
        val h = FloatArray(n - 1) { xs[it + 1] - xs[it] }
        val delta = FloatArray(n - 1) { (ys[it + 1] - ys[it]) / h[it] }

        // 一阶导数（PCHIP：单调保形的 Fritsch–Carlson 权重式）
        val d = FloatArray(n)
        if (n == 2) {
            d[0] = delta[0]; d[1] = delta[0]
        } else {
            // 端点：3 点单侧抛物线（scipy pchip 口径 + 符号修正 + 3× 限幅）
            d[0] = endSlope(h[0], h[1], delta[0], delta[1])
            d[n - 1] = endSlope(h[n - 2], h[n - 3], delta[n - 2], delta[n - 3])
            for (k in 1 until n - 1) {
                d[k] = if (delta[k - 1] * delta[k] <= 0f) 0f else {
                    val w1 = 2f * h[k] + h[k - 1]
                    val w2 = h[k] + 2f * h[k - 1]
                    (w1 + w2) / (w1 / delta[k - 1] + w2 / delta[k])
                }
            }
        }

        // 采样 257 点（Hermite 基函数；输入域与渲染消费端互逆：i ↔ i×255/256）
        val raw = IntArray(257)
        var seg = 0
        for (i in 0..256) {
            val xIn = i * 255f / 256f
            while (seg < n - 2 && xIn > xs[seg + 1]) seg++
            val t = ((xIn - xs[seg]) / h[seg]).coerceIn(0f, 1f)
            val t2 = t * t
            val t3 = t2 * t
            val y = (2f * t3 - 3f * t2 + 1f) * ys[seg] +
                    (t3 - 2f * t2 + t) * h[seg] * d[seg] +
                    (-2f * t3 + 3f * t2) * ys[seg + 1] +
                    (t3 - t2) * h[seg] * d[seg + 1]
            val y8 = y.coerceIn(0f, 255f)
            raw[i] = Math.round(y8 * 32767.0 / 255.0).toInt().coerceIn(0, 32767)
        }
        return raw
    }

    /** PCHIP 端点斜率：h0 为靠端点区段宽、h1 为次区段宽。 */
    private fun endSlope(h0: Float, h1: Float, d0: Float, d1: Float): Float {
        val s = ((2f * h0 + h1) * d0 - h0 * d1) / (h0 + h1)
        return when {
            s * d0 <= 0f -> 0f                       // 符号与近端割线相反 → 0
            d0 * d1 <= 0f && Math.abs(s) > 3f * Math.abs(d0) -> 3f * d0
            else -> s
        }
    }
}
