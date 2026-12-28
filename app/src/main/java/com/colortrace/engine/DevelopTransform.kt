package com.colortrace.engine

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 手动微调参数层（桌面 `methods/develop.py` 的 Kotlin 移植，P2.6）。
 *
 * 全部逐像素点态（CIELAB 域）：影调组只作用 L 通道、色彩平衡组作用 a/b、
 * 分离色调按 L 高/低权重给 a/b 着色——因此可与自动追色串联（develop 在后）
 * 且天然适配 TiledPipeline 的按段处理。
 *
 * 数值口径（与桌面逐式对应，金标 develop_vectors.json 锁 ≤1/255）：
 * exposure ±5 EV（L 幂变换，+1EV ≈ Ln^0.5）、contrast/高光/阴影/白色/黑色
 * ±100、temp/tint ±100（LAB a/b ±20）、饱和/自然饱和 ±100、色相 ±180°、
 * 分离色调色相 0~360°、饱和 0~100（最大彩度 30）、平衡 ±100（±0.4 分界）、
 * gamma 0.1~3.0（>1 压暗）。
 */
object DevelopSpec {
    data class Param(val key: String, val cn: String, val en: String,
                     val min: Float, val max: Float, val def: Float,
                     val decimals: Int)

    val ALL = listOf(
        Param("exposure", "曝光", "Exposure", -5.0f, 5.0f, 0.0f, 2),
        Param("contrast", "对比度", "Contrast", -100.0f, 100.0f, 0.0f, 0),
        Param("highlights", "高光", "Highlights", -100.0f, 100.0f, 0.0f, 0),
        Param("shadows", "阴影", "Shadows", -100.0f, 100.0f, 0.0f, 0),
        Param("whites", "白色", "Whites", -100.0f, 100.0f, 0.0f, 0),
        Param("blacks", "黑色", "Blacks", -100.0f, 100.0f, 0.0f, 0),
        Param("temp", "色温", "Temp", -100.0f, 100.0f, 0.0f, 0),
        Param("tint", "色调", "Tint", -100.0f, 100.0f, 0.0f, 0),
        Param("saturation", "饱和度", "Saturation", -100.0f, 100.0f, 0.0f, 0),
        Param("vibrance", "自然饱和度", "Vibrance", -100.0f, 100.0f, 0.0f, 0),
        Param("hue_shift", "色相偏移", "Hue", -180.0f, 180.0f, 0.0f, 0),
        Param("split_high_hue", "高光色相", "Highlights Hue", 0.0f, 360.0f, 30.0f, 0),
        Param("split_high_sat", "高光饱和度", "Highlights Sat", 0.0f, 100.0f, 0.0f, 0),
        Param("split_low_hue", "阴影色相", "Shadows Hue", 0.0f, 360.0f, 210.0f, 0),
        Param("split_low_sat", "阴影饱和度", "Shadows Sat", 0.0f, 100.0f, 0.0f, 0),
        Param("split_balance", "平衡", "Balance", -100.0f, 100.0f, 0.0f, 0),
        Param("gamma", "伽马", "Gamma", 0.1f, 3.0f, 1.0f, 2),
        // ---- M14c 风格扩展（追色会话云创同款参数，机内同域同基线；键名与
        //      Np3Recipe 字段同构（camelCase 的 midTone 有意保留）——面板双路由
        //      共享同一份规格，键位漂移在路由测试处炸）。锐化基线 = NP3 机内
        //      "标准"档（sharpen 2 / mid 1 / clarity 0.5 = 未调，渲染按差值换算）。
        //      追色 devValues 是 JSON 浮点，无二进制 1/4 单位存储约束 → 不做
        //      0.25 步进量化（云创滑杆的量化是 NP3 文件格式约束，非数学约束）。
        Param("sharpen", "快速锐化", "Sharpen", -3.0f, 9.0f, StyleOps.SHARPEN_BASE, 2),
        Param("mid_sharpen", "中间调锐化", "Mid Sharpen", -5.0f, 5.0f, StyleOps.MID_SHARPEN_BASE, 2),
        Param("clarity", "清晰度", "Clarity", -5.0f, 5.0f, StyleOps.CLARITY_BASE, 2),
    ) + StyleOps.BLENDER_FAMILIES.flatMap { fam ->
        listOf(
            Param("blender.$fam.hue", "色相", "Hue", -100f, 100f, 0f, 0),
            Param("blender.$fam.chroma", "饱和度", "Saturation", -100f, 100f, 0f, 0),
            Param("blender.$fam.brightness", "明度", "Brightness", -100f, 100f, 0f, 0))
    } + StyleOps.GRADING_ZONES.flatMap { zone ->
        listOf(
            Param("grading.$zone.hue", "色相", "Hue", 0f, 360f, 0f, 0),
            Param("grading.$zone.chroma", "饱和度", "Saturation", -100f, 100f, 0f, 0),
            Param("grading.$zone.brightness", "明度", "Brightness", -100f, 100f, 0f, 0))
    } + listOf(
        Param("grading.blending", "混合", "Blending", 0f, 100f, 50f, 0),
        Param("grading.balance", "平衡", "Balance", -100f, 100f, 0f, 0),
        Param("skin_on", "纹理保留磨皮", "Skin smoothing", 0f, 1f, 0f, 0),
        Param("skin_amount", "磨皮强度", "Smoothing", 0f, 100f, 45f, 0),
    )
    val BY_KEY = ALL.associateBy { it.key }
    val DEFAULTS = ALL.associate { it.key to it.def }

    fun clamp(values: Map<String, Float>): Map<String, Float> =
        DEFAULTS.toMutableMap().also { out ->
            for ((key, v) in values) {
                val spec = BY_KEY[key] ?: continue
                out[key] = v.coerceIn(spec.min, spec.max)
            }
        }

    fun isIdentity(values: Map<String, Float>): Boolean =
        ALL.all { abs((values[it.key] ?: it.def) - it.def) < 1e-6f }
}

private const val SPLIT_MAX_CHROMA = 30.0f

/** values 为全键 Map（缺键取默认）；数学逐式对应桌面 _map（float32 语义）。 */
class DevelopTransform(values: Map<String, Float> = emptyMap()) {

    companion object {
        /**
         * native 参数字向量的键序——必须与 `kernels.cpp` 的 developMapLab
         * 顶部注释 p[0..16] 逐一对应（顺序写错不会崩，只会算错）。
         */
        val PARAM_VECTOR_KEYS = listOf(
            "exposure", "contrast", "highlights", "shadows", "whites", "blacks",
            "temp", "tint", "saturation", "vibrance", "hue_shift",
            "split_high_hue", "split_high_sat", "split_low_hue", "split_low_sat",
            "split_balance", "gamma")
    }

    private val p = DevelopSpec.clamp(values)
    // 磨皮独立作用于调色后的图像，不能仅因开启磨皮而引入额外 Lab 往返。
    private val identity = DevelopSpec.isIdentity(p - "skin_on" - "skin_amount")

    /** [NativeKernels.developApply] 的参数向量（键序 = [PARAM_VECTOR_KEYS]，
     *  后接 M14c 风格段打包（[StyleOps.buildStyleParams]，famCount 领头的
     *  变长段；无风格参数时恒 17 长度——legacy 兼容，kernels.cpp 按长度判别）。 */
    internal val paramVector: FloatArray = run {
        val base = FloatArray(PARAM_VECTOR_KEYS.size) { p[PARAM_VECTOR_KEYS[it]] ?: 0f }
        val style = StyleOps.buildStyleParams(p) ?: return@run base
        floatArrayOf(*base, *style)
    }

    fun isIdentity(): Boolean = identity

    /**
     * 交错 RGB float32 [0,1] → 追加微调后的 RGB（identity 时原样返回副本）。
     *
     * native 可用时走 [NativeKernels.developApply]（`kernels.cpp` 的 developCore：
     * RGB→LAB→mapLab→RGB 合成一趟 C++ 循环，1 次 JNI 调用、无 Java 中间数组）；
     * 返回 false 或 native 不可用时回退 [applyKotlin]，绝不静默产出错值。
     */
    fun apply(image: FloatArray): FloatArray {
        if (isIdentity()) return image.copyOf()
        if (NativeKernels.useNative) {
            val out = FloatArray(image.size)
            if (NativeKernels.developApply(image, paramVector, out)) return out
        }
        return applyKotlin(image)
    }

    /** 写入调用方复用的独立段缓冲；native 失败仍按 Kotlin 原式重算整段。 */
    internal fun applyInto(image: FloatArray, out: FloatArray) {
        require(image.size == out.size && image !== out)
        if (identity) {
            image.copyInto(out)
        } else if (!NativeKernels.useNative || !NativeKernels.developApply(image, paramVector, out)) {
            applyKotlin(image).copyInto(out)
        }
    }

    /**
     * 纯 Kotlin 参考实现（native 的对拍基准，也是回退路径）。
     * 刻意用 [LabConv.rgbToLabKotlin] / [LabConv.labToRgbKotlin]——不含任何
     * native 成分，A/B 关卡比较的才是同一件事。
     */
    internal fun applyKotlin(image: FloatArray): FloatArray {
        if (isIdentity()) return image.copyOf()
        return LabConv.labToRgbKotlin(mapLab(LabConv.rgbToLabKotlin(image)))
    }

    /** LAB（交错 L,a,b）→ 微调后的 LAB；纯逐像素，分块管线按段调用。 */
    fun mapLab(lab: FloatArray): FloatArray {
        val out = lab.copyOf()
        val n = out.size / 3

        // 标量门控（与桌面一致：参数为 0 时整段跳过）
        val ev = p["exposure"] ?: 0f
        val contrast = p["contrast"] ?: 0f
        val shadows = p["shadows"] ?: 0f
        val highlights = p["highlights"] ?: 0f
        val whites = p["whites"] ?: 0f
        val blacks = p["blacks"] ?: 0f
        val gamma = p["gamma"] ?: 1f
        val temp = p["temp"] ?: 0f
        val tint = p["tint"] ?: 0f
        val saturation = p["saturation"] ?: 0f
        val vibrance = p["vibrance"] ?: 0f
        val hueShift = p["hue_shift"] ?: 0f
        val splitHighSat = p["split_high_sat"] ?: 0f
        val splitHighHue = p["split_high_hue"] ?: 30f
        val splitLowSat = p["split_low_sat"] ?: 0f
        val splitLowHue = p["split_low_hue"] ?: 210f
        val splitBalance = p["split_balance"] ?: 0f

        val evExp = Math.pow(2.0, -ev.toDouble()).toFloat()
        val conK = 1.0f + (contrast / 100.0f) * 0.8f
        val shAmp = (shadows / 100.0f) * 0.35f
        val hiAmp = (highlights / 100.0f) * 0.35f
        val whAmp = (whites / 100.0f) * 0.18f
        val blAmp = (blacks / 100.0f) * 0.18f
        val bal = (splitBalance / 100.0f) * 0.4f
        var hueCa = 1f; var hueSa = 0f
        if (abs(hueShift) > 1e-9f) {
            val th = Math.toRadians(hueShift.toDouble())
            hueCa = cos(th).toFloat(); hueSa = sin(th).toFloat()
        }
        var cHigh = 0f; var hcCos = 1f; var hcSin = 0f
        if (abs(splitHighSat) > 1e-9f) {
            val th = Math.toRadians(splitHighHue.toDouble())
            cHigh = splitHighSat / 100.0f * SPLIT_MAX_CHROMA
            hcCos = cos(th).toFloat(); hcSin = sin(th).toFloat()
        }
        var cLow = 0f; var lcCos = 1f; var lcSin = 0f
        if (abs(splitLowSat) > 1e-9f) {
            val th = Math.toRadians(splitLowHue.toDouble())
            cLow = splitLowSat / 100.0f * SPLIT_MAX_CHROMA
            lcCos = cos(th).toFloat(); lcSin = sin(th).toFloat()
        }

        // ---- M14c 风格段参数（混色器/分级）——单源打平为 stylePrm，
        // 逐像素段由 applyStyleSegment 内部从 prm 解析（此处不再预展开） ----
        val stylePrm = StyleOps.buildStyleParams(p)

        for (i in 0 until n) {
            var a = out[3 * i + 1]
            var b = out[3 * i + 2]
            var ln = (out[3 * i] / 100.0f).coerceIn(0.0f, 1.0f)

            // ---- 基础影调（L 通道） ----
            if (abs(ev) > 1e-9f) {
                ln = maxOf(ln, 1e-6f).pow(evExp)
            }
            if (abs(contrast) > 1e-9f) {
                ln = (0.5f + (ln - 0.5f) * conK).coerceIn(0.0f, 1.0f)
            }
            if (abs(shadows) > 1e-9f) {
                val w = 1.0f - smoothstep(0.0f, 0.5f, ln)
                ln = (ln + shAmp * w).coerceIn(0.0f, 1.0f)
            }
            if (abs(highlights) > 1e-9f) {
                val w = smoothstep(0.5f, 1.0f, ln)
                ln = (ln + hiAmp * w).coerceIn(0.0f, 1.0f)
            }
            if (abs(whites) > 1e-9f) {
                ln = (ln + whAmp * (ln * ln)).coerceIn(0.0f, 1.0f)
            }
            if (abs(blacks) > 1e-9f) {
                ln = (ln + blAmp * ((1.0f - ln) * (1.0f - ln))).coerceIn(0.0f, 1.0f)
            }
            if (abs(gamma - 1.0f) > 1e-9f) {
                ln = maxOf(ln, 1e-6f).pow(gamma)
            }

            // ---- 色彩平衡（a/b 通道） ----
            if (abs(temp) > 1e-9f) b += (temp / 100.0f) * 20.0f
            if (abs(tint) > 1e-9f) a += (tint / 100.0f) * 20.0f
            if (abs(saturation) > 1e-9f) {
                val k = 1.0f + saturation / 100.0f
                a *= k; b *= k
            }
            if (abs(vibrance) > 1e-9f) {
                val chroma = sqrt(a * a + b * b)
                val w = 1.0f - (chroma / 60.0f).coerceIn(0.0f, 1.0f)
                val k = 1.0f + (vibrance / 100.0f) * w
                a *= k; b *= k
            }
            if (abs(hueShift) > 1e-9f) {
                val na = a * hueCa - b * hueSa
                b = a * hueSa + b * hueCa
                a = na
            }

            // ---- 分离色调 ----
            if (abs(splitHighSat) > 1e-9f || abs(splitLowSat) > 1e-9f) {
                val x = (ln + bal).coerceIn(0.0f, 1.0f)
                val wHigh = x * x
                val wLow = (1.0f - x) * (1.0f - x)
                if (abs(splitHighSat) > 1e-9f) {
                    a += cHigh * hcCos * wHigh
                    b += cHigh * hcSin * wHigh
                }
                if (abs(splitLowSat) > 1e-9f) {
                    a += cLow * lcCos * wLow
                    b += cLow * lcSin * wLow
                }
            }

        // ---- M14c 风格段（混色器 + 分级；L 以 0~100 制进入，np3LabCore 同式。
        //      注意：develop 链有 ±127 clamp（既有语义），NP3 lab 段无——极端
        //      参数下的截断差异由对拍测试用非饱和参数规避） ----
        var lOut = (ln * 100.0f).coerceIn(0.0f, 100.0f)
        var aOut = a
        var bOut = b
        if (stylePrm != null) {
            val (l2, a2, b2) = applyStyleSegment(lOut, a, b, stylePrm)
            lOut = l2; aOut = a2; bOut = b2
        }

        out[3 * i] = lOut.coerceIn(0.0f, 100.0f)
        out[3 * i + 1] = aOut.coerceIn(-127.0f, 127.0f)
        out[3 * i + 2] = bOut.coerceIn(-127.0f, 127.0f)
    }
    return out
}

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / maxOf(e1 - e0, 1e-6f)).coerceIn(0.0f, 1.0f)
        return t * t * (3.0f - 2.0f * t)
    }
}

/**
 * M14c 风格段（混色器 + 分级）——np3LabCore 同式逐像素（Kotlin 参考/回退路径）。
 * [l] 为 0~100 制 L；a/b 就地改写；打包格式见 [StyleOps.buildStyleParams]。
 */
internal fun applyStyleSegment(
    l: Float, a0: Float, b0: Float, prm: FloatArray,
): Triple<Float, Float, Float> {
    var l2 = l
    var av = a0
    var bv = b0
    val count = prm[0].toInt()
    val base = 1 + count * 6
    val pi = Math.PI.toFloat()
    if (count > 0) {
        val phase = kotlin.math.atan2(bv, av)
        // 低色度时平滑退出，避免灰阶因微小色偏被混色器改亮度。
        val gate = ((av * av + bv * bv) / 64f).coerceAtMost(1f)
        var rotation = 0f
        var gain = 1f
        for (f in 0 until count) {
            val k = 1 + f * 6
            var d = phase - prm[k]
            if (d < -pi) d += 2f * pi
            if (d > pi) d -= 2f * pi
            val w = gate * (1f - abs(d) * prm[k + if (d < 0) 1 else 2]).coerceAtLeast(0f)
            rotation += w * prm[k + 3]
            gain += w * prm[k + 4]
            l2 += w * prm[k + 5]
        }
        val cs = kotlin.math.cos(rotation) * gain
        val sn = kotlin.math.sin(rotation) * gain
        av = a0 * cs - b0 * sn
        bv = a0 * sn + b0 * cs
    }
    if (prm[base + 2] != 0f) {
        // 与 np3LabStyleOne 同步。NP3 v2 的中间调独立叠加，旧路径保持权重和为 1。
        val calibrated = prm[base + 2] == 2f
        val startL = l2
        val startA = av
        val startB = bv
        var compress = 0f
        if (calibrated) {
            val x = (startL * 0.1f).coerceIn(0f, 10f)
            val i = x.toInt().coerceAtMost(9)
            val a = startA / 80f
            val b = startB / 80f
            val y = (startL - 50f) / 50f
            fun response(j: Int) = prm[j] + a*prm[j+1] + b*prm[j+2] + a*b*prm[j+3] +
                a*a*prm[j+4] + b*b*prm[j+5] + y*prm[j+6]
            fun middle(j: Int) = a*y*prm[j] + b*y*prm[j+1] + y*y*prm[j+2] +
                a*a*a*prm[j+3] + b*b*b*prm[j+4] + a*a*b*prm[j+5] + b*b*a*prm[j+6]
            for (z in 0..2) {
                val k = base + 3 + 32*z
                val w = prm[k+i] + (x-i) * (prm[k+i+1] - prm[k+i])
                if (w == 0f) continue
                l2 += w * response(k + 11)
                av += w * response(k + 18)
                bv += w * response(k + 25)
                if (z == 1) {
                    val extra = base + 3 + 3*32
                    compress = prm[extra + 21] * w.coerceAtMost(1f)
                    l2 += w * middle(extra)
                    av += w * middle(extra + 7)
                    bv += w * middle(extra + 14)
                }
            }
        } else {
            val half = 4f + prm[base] * 0.24f
            val level = l2 + prm[base + 1] * 0.20f
            val s = smoothZone((33f + half - level) / (2f * half))
            val h = smoothZone((level - 67f + half) / (2f * half))
            for (z in 0..2) {
                val k = base + 3 + z * 3
                val w = when (z) { 0 -> s; 1 -> 1f - s - h; else -> h }
                av += w * prm[k]
                bv += w * prm[k + 1]
                l2 += w * prm[k + 2]
            }
        }
        // 仅对超出 sRGB 安全范围的分级结果缩短位移，保留混色器的起点。
        if (calibrated && !gradingInGamut(l2, av, bv)) {
            val anchorL = startL + compress * (l2 - startL)
            val anchorA = startA * (1f - compress)
            val anchorB = startB * (1f - compress)
            val dl = l2 - anchorL
            val da = av - anchorA
            val db = bv - anchorB
            var scale = 0f
            var step = 0.5f
            repeat(6) {
                val t = scale + step
                if (gradingInGamut(anchorL + t*dl, anchorA + t*da, anchorB + t*db)) scale = t
                step *= 0.5f
            }
            l2 = if (scale > 0f) anchorL + scale*dl else startL
            av = if (scale > 0f) anchorA + scale*da else startA
            bv = if (scale > 0f) anchorB + scale*db else startB
        }
    }
    return Triple(l2, av, bv)
}

private fun gradingInGamut(l: Float, a: Float, b: Float): Boolean {
    fun inv(t: Float) = if (t > 6f/29f) t*t*t else (t - 4f/29f) * (108f/841f)
    val fy = (l + 16f) / 116f
    val x = 0.95047f * inv(fy + a / 500f)
    val y = inv(fy)
    val z = 1.08883f * inv(fy - b / 200f)
    fun inside(c: Float) = c >= 0.0007f && c <= 0.983f
    return inside(3.2404542f*x - 1.5371385f*y - 0.4985314f*z) &&
        inside(-0.969266f*x + 1.8760108f*y + 0.041556f*z) &&
        inside(0.0556434f*x - 0.2040259f*y + 1.0572252f*z)
}

private fun smoothZone(x: Float): Float {
    val t = x.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}
