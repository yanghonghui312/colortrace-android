package com.colortrace.engine.np3

/**
 * NP3（柔性色彩优化校准 / Flexible Color Picture Control）数据模型。
 *
 * 字段名与取值域与 ssssota/nikon-flexible-color-picture-control（MIT）逐一对齐，
 * 保证金标对拍口径一致；Kotlin 侧全部显式非空（解析器保证补全）。
 *
 * 曲线应用语义（渲染侧，horshack 逆向结论）：UDC 的输入输出都在 sRGB 1/2.4
 * gamma（非线性）域、作用在加权 RGB 亮度上且**不保饱和**——与机内管线同源，
 * 见 docs/tether-np3-research-2026-10-09.md §3.1。
 */

/** 色彩混合器单色参数（各 -100~100）。 */
data class Np3ColorBlenderValues(
    val hue: Int = 0,
    val chroma: Int = 0,
    val brightness: Int = 0,
)

/** 色彩混合器：8 色相族。 */
data class Np3ColorBlender(
    val red: Np3ColorBlenderValues = Np3ColorBlenderValues(),
    val orange: Np3ColorBlenderValues = Np3ColorBlenderValues(),
    val yellow: Np3ColorBlenderValues = Np3ColorBlenderValues(),
    val green: Np3ColorBlenderValues = Np3ColorBlenderValues(),
    val cyan: Np3ColorBlenderValues = Np3ColorBlenderValues(),
    val blue: Np3ColorBlenderValues = Np3ColorBlenderValues(),
    val purple: Np3ColorBlenderValues = Np3ColorBlenderValues(),
    val magenta: Np3ColorBlenderValues = Np3ColorBlenderValues(),
)

/** 色彩分级单区参数（hue 0~360，chroma/brightness -100~100）。 */
data class Np3ColorGradingValues(
    val hue: Int = 0,
    val chroma: Int = 0,
    val brightness: Int = 0,
)

/** 色彩分级：暗/中/高三区 + 混合(0~100)+平衡(-100~100)。 */
data class Np3ColorGrading(
    val highlights: Np3ColorGradingValues = Np3ColorGradingValues(),
    val midTone: Np3ColorGradingValues = Np3ColorGradingValues(),
    val shadows: Np3ColorGradingValues = Np3ColorGradingValues(),
    val blending: Int = 50,
    val balance: Int = 0,
)

/** 曲线控制点（0~255）。 */
data class Np3ToneCurvePoint(val x: Int, val y: Int)

/**
 * 用户自定义色调曲线：257 点亮度 LUT（输入 0~256 步进、输出 0~32767，15bit）
 * + ≤20 个样条控制点（GUI 表示）。空白 LUT 整数公式 input*128-((input-1)/128)。
 */
data class Np3ToneCurve(
    val raw: IntArray,
    val points: List<Np3ToneCurvePoint>,
) {
    override fun equals(other: Any?): Boolean =
        other is Np3ToneCurve && raw.contentEquals(other.raw) && points == other.points

    override fun hashCode(): Int = raw.contentHashCode() * 31 + points.hashCode()
}

/**
 * 一份 NP3 配方（解析产物 / 序列化入参）。默认值 = 机内"标准"档口径
 * （锐化 2 / 中间调锐化 1 / 清晰度 0.5 / 分级混合 50），与 ssssota 写侧一致。
 */
data class Np3Recipe(
    /** 1~19 字符（ASCII）。 */
    val name: String,
    /** UTF-8 注释（≤256 UTF-16 code units），null = 无。 */
    val comment: String? = null,
    /** 锐化 -3.0~9.0（0.25 步进）。 */
    val sharpning: Double = 2.0,
    /** 中间调锐化 -5.0~5.0。 */
    val midRangeSharpning: Double = 1.0,
    /** 清晰度 -5.0~5.0。 */
    val clarity: Double = 0.5,
    /** 对比度 -100~100（有曲线时恒 0——文件内是哨兵语义）。 */
    val contrast: Int = 0,
    /** 高光 -100~100（有曲线时恒 0）。 */
    val highlights: Int = 0,
    /** 阴影 -100~100（有曲线时恒 0）。 */
    val shadows: Int = 0,
    /** 白色色阶 -100~100（有曲线时恒 0）。 */
    val whiteLevel: Int = 0,
    /** 黑色色阶 -100~100（有曲线时恒 0）。 */
    val blackLevel: Int = 0,
    /** 饱和度 -100~100。 */
    val saturation: Int = 0,
    val colorBlender: Np3ColorBlender = Np3ColorBlender(),
    val colorGrading: Np3ColorGrading = Np3ColorGrading(),
    val toneCurve: Np3ToneCurve? = null,
    /** 无版本的旧 JSON 沿用原始分级响应。新 NP3 使用 NX 色卡标定。 */
    val gradingVersion: Int = 2,
)
