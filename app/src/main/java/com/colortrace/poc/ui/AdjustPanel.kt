@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.colortrace.poc.ui

import androidx.compose.foundation.Canvas
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.ui.draw.scale
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.colortrace.engine.DevelopSpec
import com.colortrace.engine.np3.Np3ColorBlenderValues
import com.colortrace.engine.np3.Np3ColorGradingValues
import com.colortrace.engine.np3.Np3CurveEdit
import com.colortrace.engine.np3.Np3Recipe
import com.colortrace.engine.np3.Np3ToneCurve
import com.colortrace.engine.np3.blenderAttr
import com.colortrace.engine.np3.gradingAttr
import com.colortrace.engine.np3.np3Value
import com.colortrace.engine.np3.Np3ToneCurvePoint
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 统一微调面板（M12e+ 整合，2026-10-11 用户拍板）：把原「精修」（DevelopSpec 17 项）
 * 与「云创」（Np3Recipe 参数）两块面板合并为一个模块——一个参数只出现一次滑杆，
 * 按会话路由到正确的后端；不支持的滑块灰置 + 一行说明。
 *
 * **为什么能合并（渲染层事实，零新数学）**：Np3Renderer 阶段②把配方的
 * 对比/高光/阴影/白/黑/饱和度**直映 DevelopSpec 同名键**（whiteLevel→whites、
 * blackLevel→blacks）走同一条 LAB mapLab 数学——两边同键同刻度同数学，只是
 * 状态存放处不同（devValues map vs Np3Recipe 字段），见 [DEV_TONE_TO_NP3]。
 *
 * 路由规则（M14c 双路由定稿）：
 *  - **追色会话**：develop 键写 devValues；云创独有模块对追色开放同款键位
 *    （锐化三连/混色器/分级走 devValues 桥、曲线走 devCurve——M14c 后不再灰置）。
 *  - **云创会话**：影调六项写 recipe（develop 同名项保持默认——叠加自然消失，
 *    MainActivity 在进入云创会话时清掉 devValues 残留）；曝光/色温/色调/
 *    自然饱和度/色相偏移/伽马等 develop 独有项仍写 devValues（互补，develop
 *    段照跑）；分离色调模块由「混色器 + 分级」替换（同时显示会双重染色）。
 *  - develop 启用开关**门控面板内全部滑杆**（2026-10-14 用户拍板统一：云创
 *    配方键同样随开关锁定——UI 锁定；渲染层语义不变，`devActive()` 仍只门控
 *    develop 层，云创配方参数照常出图）。
 *
 * 复位语义：develop 路由 → 出厂默认（spec.def，与原精修面板一致）；
 * 云创路由 → **基线**（应用/导入时的配方值，"取消这项调整"）。
 */

// ---------------------------------------------------------------------------
// NP3 规格表与键位桥（规格表 ↔ Np3Recipe 字段域的唯一通道，Np3PanelSpecTest 锁定）
// ---------------------------------------------------------------------------

/** 云创滑杆规格（范围/步进/文案与 [Np3Recipe] 字段域逐一对齐）。 */
internal data class Np3SliderSpec(
    val key: String,
    val cn: String,
    val min: Float,
    val max: Float,
    val step: Float,
    val decimals: Int,
    /** 机内哨兵语义：配方带自定义曲线时该参数不可调（文件内恒 0）。 */
    val curveSentinel: Boolean = false,
)

/** NP3 基础九项的全集记录（影调六项经 [DEV_TONE_TO_NP3] 从 develop 键路由进来）。 */
internal val NP3_BASIC_SPECS = listOf(
    Np3SliderSpec("sharpning", "快速锐化", -3f, 9f, 0.25f, 2),
    Np3SliderSpec("midRangeSharpning", "中间调锐化", -5f, 5f, 0.25f, 2),
    Np3SliderSpec("clarity", "清晰度", -5f, 5f, 0.25f, 2),
    Np3SliderSpec("contrast", "对比度", -100f, 100f, 1f, 0, curveSentinel = true),
    Np3SliderSpec("highlights", "高光", -100f, 100f, 1f, 0, curveSentinel = true),
    Np3SliderSpec("shadows", "阴影", -100f, 100f, 1f, 0, curveSentinel = true),
    Np3SliderSpec("whiteLevel", "白色色阶", -100f, 100f, 1f, 0, curveSentinel = true),
    Np3SliderSpec("blackLevel", "黑色色阶", -100f, 100f, 1f, 0, curveSentinel = true),
    Np3SliderSpec("saturation", "饱和度", -100f, 100f, 1f, 0),
)

/** 混色器/分级的族内三属性（键拼成 `blender.<族>.<属性>` / `grading.<区>.<属性>`）。 */
internal val NP3_BLENDER_ATTRS = listOf(
    Np3SliderSpec("hue", "色相", -100f, 100f, 1f, 0),
    Np3SliderSpec("chroma", "饱和度", -100f, 100f, 1f, 0),
    Np3SliderSpec("brightness", "明度", -100f, 100f, 1f, 0),
)
internal val NP3_GRADING_ATTRS = listOf(
    Np3SliderSpec("hue", "色相", 0f, 360f, 1f, 0),
    Np3SliderSpec("chroma", "饱和度", -100f, 100f, 1f, 0),
    Np3SliderSpec("brightness", "明度", -100f, 100f, 1f, 0),
)
internal val NP3_GRADING_EXTRA = listOf(
    Np3SliderSpec("blending", "混合", 0f, 100f, 1f, 0),
    Np3SliderSpec("balance", "平衡", -100f, 100f, 1f, 0),
)

/**
 * 云创会话下由**配方接管**的 develop 键 → NP3 配方键。
 * 同刻度同数学（Np3Renderer 阶段②直映 DevelopSpec）；集合必须恰为
 * 影调五项（曲线哨兵）+ 饱和度——测试锁定，两边键位漂移会在这里炸。
 */
internal val DEV_TONE_TO_NP3: Map<String, String> = mapOf(
    "contrast" to "contrast",
    "highlights" to "highlights",
    "shadows" to "shadows",
    "whites" to "whiteLevel",
    "blacks" to "blackLevel",
    "saturation" to "saturation",
)

/** 云创会话下被接管键的显示名覆盖（机内同款文案；其余沿用 DevelopSpec 中文名）。 */
internal val NP3_TONE_LABELS = mapOf("whites" to "白色色阶", "blacks" to "黑色色阶")

// np3Value/blenderAttr/gradingAttr（键读取）已迁 engine/np3/Np3Codec.kt 单源
// （2026-10-14 质量轮：EditHistory 的历史 diff 同用），此处 import 使用；
// 写路径 withNp3Value/withBlenderAttr/withGradingAttr 为面板专属，留在本文件。

internal fun Np3Recipe.withNp3Value(key: String, v: Float): Np3Recipe = when {
    key.startsWith("blender.") -> {
        val fam = key.removePrefix("blender.").substringBefore('.')
        val attr = key.substringAfterLast('.')
        withBlenderAttr(fam, attr, v.roundToInt())
    }
    key.startsWith("grading.") -> when (val k = key.removePrefix("grading.")) {
        "blending" -> copy(colorGrading = colorGrading.copy(blending = v.roundToInt()))
        "balance" -> copy(colorGrading = colorGrading.copy(balance = v.roundToInt()))
        else -> withGradingAttr(k.substringBefore('.'), k.substringAfter('.'), v.roundToInt())
    }
    else -> when (key) {
        "sharpning" -> copy(sharpning = v.toDouble())
        "midRangeSharpning" -> copy(midRangeSharpning = v.toDouble())
        "clarity" -> copy(clarity = v.toDouble())
        "contrast" -> copy(contrast = v.roundToInt())
        "highlights" -> copy(highlights = v.roundToInt())
        "shadows" -> copy(shadows = v.roundToInt())
        "whiteLevel" -> copy(whiteLevel = v.roundToInt())
        "blackLevel" -> copy(blackLevel = v.roundToInt())
        "saturation" -> copy(saturation = v.roundToInt())
        else -> throw IllegalArgumentException("未知 NP3 参数键 $key")
    }
}

private fun Np3Recipe.withBlenderAttr(family: String, attr: String, v: Int): Np3Recipe {
    val b = colorBlender
    return when (family) {
        "red" -> copy(colorBlender = b.copy(red = b.red.withAttr(attr, v)))
        "orange" -> copy(colorBlender = b.copy(orange = b.orange.withAttr(attr, v)))
        "yellow" -> copy(colorBlender = b.copy(yellow = b.yellow.withAttr(attr, v)))
        "green" -> copy(colorBlender = b.copy(green = b.green.withAttr(attr, v)))
        "cyan" -> copy(colorBlender = b.copy(cyan = b.cyan.withAttr(attr, v)))
        "blue" -> copy(colorBlender = b.copy(blue = b.blue.withAttr(attr, v)))
        "purple" -> copy(colorBlender = b.copy(purple = b.purple.withAttr(attr, v)))
        "magenta" -> copy(colorBlender = b.copy(magenta = b.magenta.withAttr(attr, v)))
        else -> throw IllegalArgumentException("未知混色器色族 $family")
    }
}

private fun Np3Recipe.withGradingAttr(zone: String, attr: String, v: Int): Np3Recipe {
    val g = colorGrading
    return when (zone) {
        "highlights" -> copy(colorGrading = g.copy(highlights = g.highlights.withAttr(attr, v)))
        "midTone" -> copy(colorGrading = g.copy(midTone = g.midTone.withAttr(attr, v)))
        "shadows" -> copy(colorGrading = g.copy(shadows = g.shadows.withAttr(attr, v)))
        else -> throw IllegalArgumentException("未知分级区 $zone")
    }
}

private fun Np3ColorBlenderValues.withAttr(attr: String, v: Int) = when (attr) {
    "hue" -> copy(hue = v)
    "chroma" -> copy(chroma = v)
    "brightness" -> copy(brightness = v)
    else -> throw IllegalArgumentException("未知属性 $attr")
}

private fun Np3ColorGradingValues.withAttr(attr: String, v: Int) = when (attr) {
    "hue" -> copy(hue = v)
    "chroma" -> copy(chroma = v)
    "brightness" -> copy(brightness = v)
    else -> throw IllegalArgumentException("未知属性 $attr")
}

/** 滑杆值按规格步进量化（0.25 步进类参数必须落格——二进制格式按 1/4 单位存储）。 */
internal fun quantizeToStep(v: Float, spec: Np3SliderSpec): Float =
    ((v / spec.step).roundToInt() * spec.step).coerceIn(spec.min, spec.max)

// ---------------------------------------------------------------------------
// develop 键 → 轨道渐变（自 EditScreen.kt 迁入；键集与 DevelopSpec 对应）
// ---------------------------------------------------------------------------

/** 键 → 轨道渐变（stops 比例对应 [DevelopSpec.Param.min, .max] 区间）。 */
internal val DEVELOP_GRADIENT_STOPS: Map<String, List<Pair<Float, Color>>> = mapOf(
    // 色温：冷（蓝）→ 中性 → 暖（黄），0 在中间
    "temp" to listOf(
        0.0f to rgb(70, 120, 255), 0.5f to rgb(128, 128, 128),
        1.0f to rgb(255, 196, 40)),
    // 色调：绿 → 中性 → 品红
    "tint" to listOf(
        0.0f to rgb(40, 190, 90), 0.5f to rgb(128, 128, 128),
        1.0f to rgb(232, 70, 226)),
    // 色相偏移 ±180° 与分离色调色相 0~360°：全色环（两端同为红，环形语义）
    "hue_shift" to hueRingStops(),
    "split_high_hue" to hueRingStops(),
    "split_low_hue" to hueRingStops(),
)

/** 色相环七等分取色（与桌面 `_hue_stops` 同参：HSL L=0.62 / S=0.78）。 */
internal fun hueRingStops(): List<Pair<Float, Color>> =
    (0..6).map { i -> i / 6f to Color.hsl(i * 60f, 0.78f, 0.62f) }

// ---------------------------------------------------------------------------
// 统一面板
// ---------------------------------------------------------------------------

private enum class AdjustModule(val title: String) {
    // 文案与排序（2026-10-12 用户点单 + LR mobile 简体中文面板佐证：颜色/细节
    // 同名；色相分离 = 混色器+分级的用户口径；**排序** = 色彩类工具相邻——
    // 基础影调 → 颜色 → 色相分离 → 细节 → 曲线（LR 的 Light→Color→…→Detail 序））：
    TONE("基础影调"), COLOR("颜色"), TINTING("色相分离"), PORTRAIT("人像"),
    DETAIL("细节"),
    // 曲线（2026-10-21 用户定）：**不再是独立页签**——它只有"一行摘要 + 编辑"
    // 的体量，却和「细节」（10 行滑杆）共用同一个 pager，切过去面板要收矮一大截，
    // 这就是"切曲线会顿一下"的结构性来源。曲线本质是影调工具，入口挪到
    // 「基础影调」页底部，编辑器改为**铺在面板里**（不再贴底弹层）。
}

private val TONE_KEYS = listOf(
    "exposure", "contrast", "highlights", "shadows", "whites", "blacks", "gamma")
private val COLOR_KEYS = listOf("temp", "tint", "saturation", "vibrance", "hue_shift")
// 分离色调 5 键（split_high_hue 等）UI 已退役（M14c：色相分离页改混色器+分级），
// 键保留在 DevelopSpec——旧预设载入后仍生效；面板不再暴露滑杆（避免双重染色）。
private val SHARP_KEYS = listOf("sharpning", "midRangeSharpning", "clarity")
/** 追色会话锐化三连的 devValues 键（M14c；基线 = NP3 机内"标准"档，未调无效果）。 */
private val SHARP_DEV_KEYS = listOf("sharpen", "mid_sharpen", "clarity")
/** 曲线哨兵的 develop 键集（曲线启用时由曲线接管——机内语义五项；饱和度不受影响）。 */
private val CURVE_SENTINEL_DEV_KEYS = setOf("contrast", "highlights", "shadows",
                                            "whites", "blacks")

private fun devSpecOf(key: String) = DevelopSpec.BY_KEY[key]
    ?: throw IllegalArgumentException("未知 develop 参数键 $key")

/** 风格键读写桥：混色器/分级组件的会话无关接口（np3 = recipe 路由 / 追色 = devValues）。
 *  [gate] = 精修开关门控（2026-10-14 统一：两会话都接 developEnabled）。 */
internal class StyleBridge(
    val read: (String) -> Float,
    val resetOf: (String) -> Float,
    val write: (String, Float) -> Unit,
    val gate: Boolean,
    /** 组操作一次提交，NP3 不可逐键从同一份旧配方复制。 */
    val writeAll: (Map<String, Float>) -> Unit = { values ->
        values.forEach { (k, v) -> write(k, v) }
    },
)

private val BLENDER_FAMILIES = listOf(
    "red", "orange", "yellow", "green", "cyan", "blue", "purple", "magenta")
private val BLENDER_FAMILY_LABELS = mapOf(
    "red" to "红", "orange" to "橙", "yellow" to "黄", "green" to "绿",
    "cyan" to "青", "blue" to "蓝", "purple" to "紫", "magenta" to "洋红")
private val BLENDER_FAMILY_COLORS = mapOf(
    "red" to Color(0xFFEF5350), "orange" to Color(0xFFFB8C42),
    "yellow" to Color(0xFFFDD835), "green" to Color(0xFF66BB6A),
    "cyan" to Color(0xFF26C6DA), "blue" to Color(0xFF42A5F5),
    "purple" to Color(0xFFAB47BC), "magenta" to Color(0xFFEC407A))
private val GRADING_ZONES = listOf(
    "highlights" to "亮部", "midTone" to "中间调", "shadows" to "阴影")
private val BLENDER_KEYS = BLENDER_FAMILIES.flatMap { f ->
    NP3_BLENDER_ATTRS.map { a -> "blender.$f.${a.key}" }
}
private val GRADING_KEYS = GRADING_ZONES.flatMap { z ->
    NP3_GRADING_ATTRS.map { a -> "grading.${z.first}.${a.key}" }
} + NP3_GRADING_EXTRA.map { "grading.${it.key}" }
private val STYLE_KEYS = BLENDER_KEYS + GRADING_KEYS

@Composable
internal fun AdjustPanel(
    isNp3: Boolean,
    busy: Boolean,
    controlsLocked: Boolean = false,
    /** 内容窗口高度（随外层面板限高动态计算，EditScreen 传入）——防卡片底部被裁出屏。 */
    contentMaxHeight: Dp,
    devValues: Map<String, Float>,
    developEnabled: Boolean,
    onDevelopToggle: (Boolean) -> Unit,
    onDevelopValue: (String, Float) -> Unit,
    np3Recipe: Np3Recipe?,
    np3Baseline: Np3Recipe?,
    onNp3Change: (Np3Recipe) -> Unit,
    onNp3Reset: () -> Unit,
    /** 追色会话色调曲线（M14c develop 原生扩展）：null = 未启用；点集驱动
     *  TiledPipeline 曲线段（哨兵 = 曲线接管影调五项）。 */
    devCurve: List<Np3ToneCurvePoint>? = null,
    onDevCurve: (List<Np3ToneCurvePoint>?) -> Unit = {},
    /** 编辑历史检查点（M12e+）：滑杆拖动结束/离散操作完成后回调，入栈一步。 */
    onFinished: () -> Unit,
    /** 曲线编辑态（2026-10-22 上提到 EditScreen）：编辑时整个面板（连"调整/精修/
     *  胶片感"页签）都让位给曲线画布，状态得由外层持有。 */
    curveOpen: Boolean = false,
    onCurveOpenChange: (Boolean) -> Unit = {},
    portraitContent: @Composable () -> Unit = {},
    onDismiss: () -> Unit,
) {
    // np3 会话下 recipe 恒非空（应用条目即建）；空时用默认配方兜底、行禁用
    val recipe = np3Recipe ?: Np3Recipe(name = "")
    val baseline = np3Baseline ?: recipe
    // 曲线状态（2026-10-22）：showCurve 改为外部传入的 curveOpen，见参数注。
    val curvePoints = if (isNp3) recipe.toneCurve?.points else devCurve
    val curveBasePoints = if (isNp3) baseline.toneCurve?.points else null
    val curveCanReset = if (isNp3) recipe.toneCurve != baseline.toneCurve else devCurve != null
    val np3Live = np3Recipe != null
    val np3Adjusted = np3Recipe != null && np3Recipe != np3Baseline
    // M14c：曲线模块两会话都显示（追色曲线 = devCurve 路由）
    val modules = AdjustModule.entries.toList()

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
            // 曲线编辑态：**整个板块就是曲线编辑器**（2026-10-21 用户要求"铺满
            // 调整板块"）——头部/页签都让位，画布才放得下；收起后回到原样。
            // 2026-10-22：进出加 250/200ms 淡入淡出——此前是 if/else 直切，
            // 板块高度和内容一起"啪"地换掉。
            androidx.compose.animation.AnimatedContent(
                targetState = curveOpen,
                transitionSpec = {
                    fadeIn(tween(Motion.SWAP_MS, easing = Motion.Decelerate)) togetherWith
                            fadeOut(tween(Motion.EXIT_MS, easing = Motion.Accelerate))
                },
                label = "curvePanel",
            ) { open ->
            if (open) {
                CurvePanel(
                    points = curvePoints,
                    busy = busy,
                    controlsLocked = controlsLocked,
                    canReset = curveCanReset,
                    // 曲线面板替换的是"头部 + 页签 + 模块区"三件套，可用的不只是
                    // contentMaxHeight（那是给模块区的），补回头部/页签的固定开销
                    maxHeight = contentMaxHeight + 110.dp,
                    onPoints = { pts ->
                        if (isNp3) {
                            onNp3Change(pts?.let { recipeWithCurve(recipe, it) }
                                ?: recipeWithBaselineCurve(recipe, baseline))
                        } else onDevCurve(pts)
                    },
                    onFinished = onFinished,
                    onDismiss = { onCurveOpenChange(false) },
                )
            } else {
            // ⚠ AnimatedContent 的内容槽是**叠放**的（Box 语义）：分支里有多个
            // 兄弟节点（头部 / 页签 / 模块区）必须自己包一层 Column，否则会叠在
            // 一起（2026-10-22 真机截图："精修·曲线调·已启用…色相分离 细节 编辑" 重叠）。
            Column(Modifier.fillMaxWidth()) {
            // ---- 头部：标题 + 云创配方状态（并排省一行高度）+ develop 开关 ----
            // 2026-10-22：这一行此前被"开关 32dp + 收起按钮 48dp"撑到 ~48dp，
            // 和下面 34dp 的参数行对不上。现在整行锁 34dp，收起按钮收到 34，
            // 开关和别处一样缩到 0.88。
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.heightIn(min = CtSize.controlRow)) {
                Text("精修", style = MaterialTheme.typography.titleMedium)
                if (isNp3 && np3Live) {
                    // 2026-10-22 用户裁定：删掉「· 已调整 / 默认」后缀——左侧色条
                    // （§十一）已经承担"哪几行动过"的信号，标题后再挂一个状态词是冗余；
                    // 且与同行"已开启/已关闭"并排，一行两个状态词读起来挤。
                    // 「重置参数」保留：它是动作而不是状态，且只在真改过时出现。
                    if (np3Adjusted) {
                        Text("重置参数",
                             style = MaterialTheme.typography.bodySmall,
                             color = MaterialTheme.colorScheme.primary,
                             modifier = Modifier.padding(start = 8.dp)
                                 .clickable(enabled = !busy) {
                                     onNp3Reset(); onFinished()
                                 })
                    }
                }
                Spacer(Modifier.weight(1f))
                Text(if (developEnabled) "已开启" else "已关闭",
                     style = MaterialTheme.typography.labelLarge,
                     color = if (developEnabled) MaterialTheme.colorScheme.primary
                             else MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(6.dp))
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.material3.LocalMinimumInteractiveComponentSize
                        provides Dp.Unspecified,
                ) {
                    Switch(onCheckedChange = { onDevelopToggle(it); onFinished() }, enabled = !controlsLocked,
                           checked = developEnabled, modifier = Modifier.scale(0.88f))
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(CtSize.controlRow)) {
                    Icon(Icons.Filled.Close, contentDescription = "收起精修",
                         tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            // ---- 模块页签（2026-10-21 收敛到 PillTabs）：原来手写"胶囊 + 选中换底色
            //      + 改过换文字色"三套状态并存，选中与"改过"只差一个色号，用户分不出。
            //      现在 选中 = 底色 + primary 文字，"改过" = 右侧 5dp 圆点。----
            val tabs = modules
            val pagerState = rememberPagerState { tabs.size }
            val scope = rememberCoroutineScope()
            PillTabs(
                items = tabs.map { it.title },
                selectedIndex = pagerState.currentPage,
                onSelect = { i ->
                    // 2026-10-21 动效：给显式 spec。默认 spring 跨 2~4 页时会"飞过"
                    // 中间每一页（每页都在组合滑杆），看起来像闪；300ms 的
                    // tween + Emphasized 让跨页读作"一次位移"。
                    scope.launch {
                        pagerState.animateScrollToPage(
                            i, animationSpec = tween(Motion.SWAP_MS, easing = Motion.Emphasized))
                    }
                },
                scrollable = true,
                activeDot = { i ->
                    moduleActive(tabs[i], isNp3, devValues, recipe, baseline, np3Live,
                                 developEnabled, devCurve)
                },
                modifier = Modifier.fillMaxWidth().padding(top = CtSpace.xxs),
            )
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxWidth(),
                // ⚠ 2026-10-21 回滚 animateContentSize：pager 自己的高度在滚动过程中
                // 就在变（= 可见页的最大高度），再叠一层尺寸动画等于**两个动画互相追**，
                // 表现为"先滚完、再顿一下才收高"（用户实测：细节→曲线顿、曲线→细节顺，
                // 因为拉高在滚动一开始就发生、收矮要等高的那页离开才发生）。
                // 现在让 pager 自己报高度（一次到位），高度摆动的绝对值用页面 min 高约束。
                // 邻居页预组合：跨页时才不会边滚边首次组合，闪白/卡顿的来源
                beyondViewportPageCount = 1,
            ) { page ->
                Column(Modifier.fillMaxWidth()
                           .heightIn(max = contentMaxHeight)
                           .verticalScroll(rememberScrollState())
                           .padding(top = 4.dp)) {
                    when (tabs[page]) {
                        AdjustModule.PORTRAIT -> {
                            portraitContent()
                            val smooth = (devValues["skin_on"] ?: 0f) >= .5f
                            SettingRow(
                                title = "纹理保留磨皮",
                                subtitle = "保留细纹，身体强度减半，胶片前生效",
                                checked = smooth,
                                enabled = !controlsLocked && developEnabled,
                                onCheckedChange = {
                                    onDevelopValue("skin_on", if (it) 1f else 0f)
                                    onFinished()
                                },
                            )
                            DevKeyRow("skin_amount", false, busy, devValues,
                                smooth && developEnabled && !controlsLocked, onDevelopValue,
                                recipe, baseline, np3Live, onNp3Change, onFinished)
                        }
                        AdjustModule.TONE -> {
                            // 曲线入口（2026-10-22 三修）：**行高与下方滑杆行统一**——
                            // 之前用了 TextButton（48dp 最小高度），整行比参数行高出一截，
                            // 看着像另一个控件。现在 34dp 行高、标签列宽与滑杆一致、
                            // "编辑"降级为文字（仍可点），视觉上就是一行参数。
                            val curveFs = androidx.compose.ui.platform.LocalDensity.current
                                .fontScale.coerceIn(1f, 1.6f)
                            val curveEditable = developEnabled && (np3Live || !isNp3) && !busy
                            Row(verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().height((34f * curveFs).dp)) {
                                Text("曲线",
                                     style = MaterialTheme.typography.bodyMedium,
                                     textAlign = TextAlign.Center,
                                     color = if (developEnabled) MaterialTheme.colorScheme.onSurface
                                             else MaterialTheme.colorScheme.onSurfaceVariant,
                                     modifier = Modifier.width((76f * curveFs).dp))
                                Text(
                                    when {
                                        curvePoints == null -> "未启用"
                                        isNp3 && curvePoints == curveBasePoints ->
                                            "预设曲线 · ${curvePoints.size} 点"
                                        else -> "已启用 · ${curvePoints.size} 点"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                                )
                                Text("编辑",
                                     style = MaterialTheme.typography.labelLarge,
                                     color = if (curveEditable) MaterialTheme.colorScheme.primary
                                             else MaterialTheme.colorScheme.onSurfaceVariant,
                                     modifier = Modifier
                                         .clip(MaterialTheme.shapes.small)
                                         .clickable(enabled = curveEditable) {
                                             onCurveOpenChange(true)
                                         }
                                         // 右侧不留内边距：文字右边界 = 行右边界 =
                                         // 下方滑杆"数值列"的右边界（用户要求对齐）
                                         .padding(start = 10.dp, top = 6.dp, bottom = 6.dp))
                            }
                            // 曲线哨兵（机内同款语义）：曲线启用 = 影调五项由曲线接管
                            val curveTakes = (isNp3 && recipe.toneCurve != null) ||
                                    (!isNp3 && devCurve != null)
                            if (curveTakes) {
                                ModuleNote("启用时：对比/高光/阴影/白/黑色阶由曲线接管")
                            }
                            TONE_KEYS.forEach { DevKeyRow(it, isNp3, busy, devValues,
                                developEnabled && !controlsLocked, onDevelopValue, recipe, baseline,
                                np3Live, onNp3Change, onFinished,
                                curveOnDev = devCurve != null) }
                            ResetGroupButton(busy, onFinished = onFinished) {
                                resetDevelopGroup(TONE_KEYS, isNp3, devValues,
                                                  onDevelopValue, recipe, baseline, onNp3Change,
                                                  devCurveOn = devCurve != null)
                            }
                        }
                        AdjustModule.COLOR -> {
                            COLOR_KEYS.forEach { DevKeyRow(it, isNp3, busy, devValues,
                                developEnabled && !controlsLocked, onDevelopValue, recipe, baseline,
                                np3Live, onNp3Change, onFinished) }
                            ResetGroupButton(busy, onFinished = onFinished) {
                                resetDevelopGroup(COLOR_KEYS, isNp3, devValues,
                                                  onDevelopValue, recipe, baseline, onNp3Change)
                            }
                        }
                        AdjustModule.DETAIL -> {
                            if (isNp3) {
                                SHARP_KEYS.forEach { k ->
                                    val spec = NP3_BASIC_SPECS.first { it.key == k }
                                    Np3KeyRow(spec.key, spec, recipe, baseline,
                                              enabled = np3Live && developEnabled && !controlsLocked,
                                              resetEnabled = np3Live && developEnabled && !controlsLocked,
                                              onNp3Change = onNp3Change,
                                              onFinished = onFinished)
                                }
                                ResetGroupButton(busy, enabled = np3Live && developEnabled,
                                                 onFinished = onFinished) {
                                    var r = recipe
                                    SHARP_KEYS.forEach { k ->
                                        r = r.withNp3Value(k, baseline.np3Value(k))
                                    }
                                    if (r != recipe) onNp3Change(r)
                                }
                            } else {
                                // M14c：追色会话锐化三连（devValues 路由，云创灰置解除）
                                SHARP_DEV_KEYS.forEach { DevKeyRow(it, false, busy, devValues,
                                    developEnabled && !controlsLocked, onDevelopValue, recipe, baseline,
                                    false, onNp3Change, onFinished,
                                    curveOnDev = devCurve != null) }
                                ResetGroupButton(busy, onFinished = onFinished) {
                                    resetDevelopGroup(SHARP_DEV_KEYS, false, devValues,
                                                      onDevelopValue, recipe, baseline,
                                                      onNp3Change, devCurveOn = devCurve != null)
                                }
                            }
                        }
                        AdjustModule.TINTING -> {
                            if (isNp3) {
                                val np3Bridge = StyleBridge(
                                    read = { recipe.np3Value(it) },
                                    resetOf = { baseline.np3Value(it) },
                                    write = { k, v -> onNp3Change(recipe.withNp3Value(k, v)) },
                                    // 精修开关门控全线统一（2026-10-14 用户拍板）：
                                    // 云创配方键渲染层不受开关影响，但 UI 锁定同口径
                                    gate = developEnabled && !controlsLocked,
                                    writeAll = { values ->
                                        onNp3Change(values.entries.fold(recipe) { r, (k, v) ->
                                            r.withNp3Value(k, v)
                                        })
                                    },
                                )
                                BlenderGroup(np3Bridge, busy, onFinished)
                                GradingGroup(np3Bridge, busy, onFinished)
                            } else {
                                // M14c：追色会话混色器+分级（devValues 路由；分离色调
                                // UI 退役——旧 5 键保留生效但不再暴露，避免双重染色口径）
                                val devB = StyleBridge(
                                    read = { devValues[it] ?: devSpecOf(it).def },
                                    resetOf = { devSpecOf(it).def },
                                    write = { k, v -> onDevelopValue(k, v) },
                                    gate = developEnabled && !controlsLocked,
                                )
                                BlenderGroup(devB, busy, onFinished)
                                GradingGroup(devB, busy, onFinished)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
            }
            }
            }
        }
    }
}

// ---- 模块内构件 ----

@Composable
private fun ModuleNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall,
         color = MaterialTheme.colorScheme.onSurfaceVariant,
         modifier = Modifier.padding(bottom = 2.dp))
}

@Composable
private fun ResetGroupButton(busy: Boolean, enabled: Boolean = true,
                             onFinished: () -> Unit = {},
                             onReset: () -> Unit) {
    TextButton(onClick = { onReset(); onFinished() }, enabled = enabled && !busy) {
        Text("重置本组")
    }
}

/** 一个模块里的全部 develop 键复位（np3 路由键 → 基线，一次 onNp3Change 提交）。
 *  **曲线哨兵键跳过**（2026-10-11 用户报 bug）：曲线启用时五项影调恒 0（机内
 *  语义），组重置若把它们拉回基线非零值 = 绕过曲线锁定改画面。M14c：追色
 *  曲线（devCurveOn）同款红线。 */
private fun resetDevelopGroup(
    keys: List<String>, isNp3: Boolean, devValues: Map<String, Float>,
    onDevelopValue: (String, Float) -> Unit,
    recipe: Np3Recipe, baseline: Np3Recipe,
    onNp3Change: (Np3Recipe) -> Unit,
    devCurveOn: Boolean = false,
) {
    var r = recipe
    keys.forEach { k ->
        val np3Key = if (isNp3) DEV_TONE_TO_NP3[k] else null
        if (np3Key != null) {
            val isSentinel = NP3_BASIC_SPECS.firstOrNull { it.key == np3Key }
                ?.curveSentinel == true
            if (isSentinel && r.toneCurve != null) return@forEach   // 曲线接管中
            r = r.withNp3Value(np3Key, baseline.np3Value(np3Key))
        } else {
            if (devCurveOn && k in CURVE_SENTINEL_DEV_KEYS) return@forEach
            onDevelopValue(k, DevelopSpec.BY_KEY[k]!!.def)
        }
    }
    if (r != recipe) onNp3Change(r)
}

/** 模块是否有任何键偏离其复位基准（页签高亮，与原精修面板同语义）。
 *  M14c：DETAIL/TINTING/CURVE 的追色分支（devValues 风格键 + devCurve）。 */
private fun moduleActive(
    module: AdjustModule, isNp3: Boolean, devValues: Map<String, Float>,
    recipe: Np3Recipe, baseline: Np3Recipe, np3Live: Boolean,
    developEnabled: Boolean,
    devCurve: List<Np3ToneCurvePoint>? = null,
): Boolean = when (module) {
    AdjustModule.PORTRAIT -> developEnabled && com.colortrace.engine.SkinSmoothing.amount(devValues) > 0f
    AdjustModule.TONE -> TONE_KEYS.any {
        keyActive(it, isNp3, devValues, recipe, baseline, np3Live, developEnabled) }
    AdjustModule.COLOR -> COLOR_KEYS.any {
        keyActive(it, isNp3, devValues, recipe, baseline, np3Live, developEnabled) }
    AdjustModule.DETAIL ->
        if (isNp3 && np3Live) {
            SHARP_KEYS.any { recipe.np3Value(it) != baseline.np3Value(it) }
        } else SHARP_DEV_KEYS.any { k ->
            val spec = DevelopSpec.BY_KEY[k]!!
            developEnabled &&
                    kotlin.math.abs((devValues[k] ?: spec.def) - spec.def) > 1e-6f
        }
    AdjustModule.TINTING ->
        if (isNp3 && np3Live) {
            STYLE_KEYS.any { recipe.np3Value(it) != baseline.np3Value(it) }
        } else STYLE_KEYS.any { k ->
            val spec = DevelopSpec.BY_KEY[k]!!
            developEnabled &&
                    kotlin.math.abs((devValues[k] ?: spec.def) - spec.def) > 1e-6f
        }
}

private fun keyActive(
    devKey: String, isNp3: Boolean, devValues: Map<String, Float>,
    recipe: Np3Recipe, baseline: Np3Recipe, np3Live: Boolean,
    developEnabled: Boolean,
): Boolean {
    val np3Key = if (isNp3) DEV_TONE_TO_NP3[devKey] else null
    if (np3Key != null) {
        // 页签"已调整"高亮 = **数据指示**（值偏离基线，出图确实变了），不随
        // 精修开关变化——锁定的是交互（滑杆灰置），高亮反映画面事实，两者并存
        // 是有意设计（否则锁定时页签熄灭 = 用户看不到"这张图带着配方调整"）
        return np3Live && recipe.np3Value(np3Key) != baseline.np3Value(np3Key)
    }
    val spec = DevelopSpec.BY_KEY[devKey]!!
    return developEnabled &&
            kotlin.math.abs((devValues[devKey] ?: spec.def) - spec.def) > 1e-6f
}

/**
 * develop 键的统一渲染行：云创会话下被 [DEV_TONE_TO_NP3] 接管的键写配方
 * （同刻度，曲线哨兵禁调），其余写 devValues（追色会话全部走这里，逐位不变）。
 * `developEnabled`（精修开关）**门控全部路由**（2026-10-14 用户拍板统一：原先
 * 云创配方键不受门控 = "关闭精修仍可拖"的 bug），渲染语义不变（`devActive()`
 * 只门控 develop 层，云创配方参数照常参与出图）——关 = 标签与数值灰置、
 * 手柄灰置、不可拖；**轨道保持原色**（色调/色相可视化、琥珀轨道，见
 * [UniSliderRow] 文档）。
 */
@Composable
private fun DevKeyRow(
    devKey: String,
    isNp3: Boolean,
    busy: Boolean,
    devValues: Map<String, Float>,
    developEnabled: Boolean,
    onDevelopValue: (String, Float) -> Unit,
    recipe: Np3Recipe,
    baseline: Np3Recipe,
    np3Live: Boolean,
    onNp3Change: (Np3Recipe) -> Unit,
    onFinished: () -> Unit,
    /** M14c 追色曲线哨兵：曲线启用时影调五项由曲线接管（机内同款语义）。 */
    curveOnDev: Boolean = false,
) {
    val spec = DevelopSpec.BY_KEY[devKey]!!
    val np3Key = if (isNp3) DEV_TONE_TO_NP3[devKey] else null
    if (np3Key != null && np3Live) {
        // 饱和度不受曲线哨兵影响（机内语义：曲线只接管影调五项）
        val sentinel = np3Key != "saturation" && recipe.toneCurve != null
        // 精修开关门控**全线统一**（2026-10-14 用户拍板）：云创配方键在渲染层
        // 仍不受开关影响（developEnabled 只门控 develop 层），但 UI 锁定不区分
        // 路由——关 = 标签/数值灰置 + 手柄灰置 + 不可拖（轨道恒原色）
        UniSliderRow(
            key = "np3:$np3Key",
            label = NP3_TONE_LABELS[devKey] ?: spec.cn,
            value = recipe.np3Value(np3Key),
            resetValue = baseline.np3Value(np3Key),
            range = spec.min..spec.max,
            decimals = 0,
            stops = null,
            // 不门 busy：渲染中拖动安全（见 UniSliderRow 文档），busy 翻转会断触
            enabled = developEnabled && !sentinel,
            resetEnabled = developEnabled && !sentinel,
            onValue = { onNp3Change(recipe.withNp3Value(np3Key, it)) },
            onFinished = onFinished,
        )
    } else if (np3Key != null) {
        // 防御分支：np3 会话但配方缺失（现网不可达）——禁用展示，不写 devValues
        UniSliderRow(
            key = "np3:$np3Key", label = NP3_TONE_LABELS[devKey] ?: spec.cn,
            value = spec.def, resetValue = spec.def, range = spec.min..spec.max,
            decimals = 0, stops = null, enabled = false, onValue = {},
            onFinished = onFinished)
    } else {
        // M14c：追色会话曲线哨兵（机内同款——曲线接管影调五项；饱和度不受影响）
        val sentinel = curveOnDev && devKey in CURVE_SENTINEL_DEV_KEYS
        UniSliderRow(
            key = "dev:$devKey",
            label = spec.cn,
            value = if (sentinel) 0f else (devValues[devKey] ?: spec.def),
            resetValue = if (sentinel) 0f else spec.def,
            range = spec.min..spec.max,
            decimals = spec.decimals,
            stops = DEVELOP_GRADIENT_STOPS[devKey],
            enabled = developEnabled && !sentinel,
            resetEnabled = developEnabled && !sentinel,
            onValue = { onDevelopValue(devKey, it) },
            onFinished = onFinished,
        )
    }
}

/** np3 键（基础/混色器/分级通用）的渲染行：复位回基线。 */
@Composable
private fun Np3KeyRow(
    np3Key: String,
    spec: Np3SliderSpec,
    recipe: Np3Recipe,
    baseline: Np3Recipe,
    enabled: Boolean,
    resetEnabled: Boolean,
    onNp3Change: (Np3Recipe) -> Unit,
    onFinished: () -> Unit,
) {
    UniSliderRow(
        key = "np3:$np3Key",
        label = spec.cn,
        value = recipe.np3Value(np3Key),
        resetValue = baseline.np3Value(np3Key),
        range = spec.min..spec.max,
        decimals = spec.decimals,
        stops = null,
        enabled = enabled,
        resetEnabled = resetEnabled,
        onValue = { onNp3Change(recipe.withNp3Value(np3Key, quantizeToStep(it, spec))) },
        onFinished = onFinished,
    )
}

/**
 * 统一滑杆行（**紧凑单行**：标签｜滑杆｜数值——精修页与胶片感面板共用）。
 *
 * 布局（2026-10-11 三次修订）：标签**定宽 76dp + 文字居中**（各行对齐、不顶格，
 * 用户反馈 92dp 占位仍太大），剩余宽度全给滑杆；数值列 48dp 右对齐。
 * 双击复位挂三处（标签/滑杆/数值），语义不变：develop 路由回出厂默认、
 * 云创路由回基线、胶片感回该键默认。
 *
 * **[enabled] 语义 = 功能锁定（开关/哨兵），绝不掺 busy**（2026-10-12 用户报
 * "拖动停顿即断触"，与曲线画布 2026-10-11 同根因）：拖动停顿 >120ms →
 * Effect B 渲染开始 → busy 翻转 → M3 Slider 的 pointerInput(enabled) 重启
 * → 进行中的拖动被强制取消。渲染中拖动是安全的——协作式取消下过时渲染在
 * 段边界即死，新值照常驱动下一次防抖渲染；松手 onValueChangeFinished 照常
 * 入历史（离散操作不受 busy 门控，与双击复位同口径）。
 *
 * **锁定态的视觉口径**（2026-10-14 用户拍板统一，全面板生效）：标签+数值灰置、
 * 手柄灰置、不可拖动；**轨道保持原色**——色调/色相的渐变可视化与常规参数的
 * 琥珀轨道不随锁定变灰（appSliderColors disabled 分支 / GradientSlider 恒不
 * alpha——轨道是语义载体，锁定用灰手柄表达就够）。
 */
@Composable
internal fun UniSliderRow(
    key: Any,
    label: String,
    value: Float,
    resetValue: Float,
    range: ClosedFloatingPointRange<Float>,
    decimals: Int,
    stops: List<Pair<Float, Color>>?,
    enabled: Boolean,
    /** 双击复位可用性：**不含 busy**（2026-10-11 用户报"双击复位失效"回归）——
     *  双击滑杆第一下 tap 会触发渲染（busy 翻转），若复位也随 enabled 门控，
     *  挂点在双击窗口内被移除、第二下形不成双击。busy 是瞬时状态不是功能锁定，
     *  复位是离散操作，渲染中照样执行。 */
    resetEnabled: Boolean = enabled,
    onValue: (Float) -> Unit,
    /** 编辑历史检查点：拖动结束（onValueChangeFinished）与双击复位后回调。 */
    onFinished: (() -> Unit)? = null,
) {
    val changed = kotlin.math.abs(value - resetValue) > 1e-6f
    // 功能锁定（精修开关关/曲线哨兵）= 双击一并禁（与渲染门控对齐）；
    // busy 不参与（见 [resetEnabled] 注）
    val resetTap = if (resetEnabled) Modifier.pointerInput(key) {
        detectTapGestures(onDoubleTap = { onValue(resetValue); onFinished?.invoke() })
    } else Modifier
    // 无障碍（2026-10-21 P4）：TalkBack 聚焦滑杆时只会念"滑块 50%"——**读不出这是
    // 哪个参数**（17~55 个滑杆长得一样）。补 contentDescription=参数名 +
    // stateDescription=当前值，并把双击复位暴露成"恢复默认"无障碍动作
    // （双击手势对 TalkBack 用户不可达）。
    val a11y = Modifier.semantics {
        contentDescription = label
        stateDescription = "%.${decimals}f".format(value)
        if (resetEnabled) {
            customActions = listOf(
                CustomAccessibilityAction("恢复默认") {
                    onValue(resetValue); onFinished?.invoke(); true
                })
        }
    }
    // 改动色标（2026-10-21，用户拍板方案②）：把"已改动"的表达从"数值变琥珀"
    // 挪到**左侧 2dp 色条**——55 行滑杆逐行比对数字颜色太慢，左侧一条竖列
    // 扫下来就知道动过哪几个。数值回归中性色：琥珀数字 + 琥珀色条会互相稀释，
    // 反而更扫不出来。色条落在标签列的留白里，**不参与排版（零位移）**。
    val barAlpha by androidx.compose.animation.core.animateFloatAsState(
        if (changed) 1f else 0f,
        androidx.compose.animation.core.tween(Motion.FAST_MS), label = "chgBar")
    Box {
    Row(verticalAlignment = Alignment.CenterVertically,
        // 2026-10-12 UI 压扁（用户截图点单）：行距是滑杆区空间的大头——
        // vertical 2→0，M3 Slider 默认 48dp 行高压到 34dp（触摸区仍够用）
        modifier = Modifier.padding(vertical = 0.dp)) {
        // 大字号适配（2026-10-21 P4）：标签列与数值列**随 fontScale 一起变宽**，
        // 差额由滑杆吸收。固定 76dp 在 1.3x 下装不下 5 字标签（"中间调锐化"
        // 实测 1.3x ≈ 91dp），会被省略号吃掉。上限 1.6 防止滑杆被挤没。
        val fs = androidx.compose.ui.platform.LocalDensity.current.fontScale
            .coerceIn(1f, 1.6f)
        val labelWidth = (76f * fs).dp
        val valueWidth = (48f * fs).dp
        Text(label,
             style = MaterialTheme.typography.bodyMedium,
             textAlign = TextAlign.Center,
             color = if (enabled) MaterialTheme.colorScheme.onSurface
                     else MaterialTheme.colorScheme.onSurfaceVariant,
             modifier = Modifier.width(labelWidth)
                 .then(resetTap))
        if (stops != null) {
            GradientSlider(
                stops = stops,
                value = value,
                onValueChange = onValue,
                onValueChangeFinished = onFinished,
                valueRange = range,
                enabled = enabled,
                modifier = Modifier.weight(1f)
                    .padding(horizontal = 4.dp)
                    .height(34.dp)
                    .then(a11y)
                    .then(resetTap),
            )
        } else {
            Slider(
                value = value,
                onValueChange = onValue,
                onValueChangeFinished = onFinished,
                valueRange = range,
                enabled = enabled,
                colors = appSliderColors(enabled),
                thumb = { sliderThumb(it, enabled) },
                track = { appSliderTrack(it, enabled) },
                modifier = Modifier.weight(1f)
                    .padding(horizontal = 4.dp)
                    .height(34.dp)
                    .then(a11y)
                    .then(resetTap),
            )
        }
        Text("%.${decimals}f".format(value),
             style = MaterialTheme.typography.bodyMedium,
             textAlign = TextAlign.End,
             // 数值一律中性（改动由左侧色条表达，见上）
             color = MaterialTheme.colorScheme.onSurfaceVariant,
             modifier = Modifier.width(valueWidth)
                 .then(resetTap))
    }
    if (barAlpha > 0f) {
        Box(Modifier.align(Alignment.CenterStart)
            .width(2.dp).height(16.dp)
            .background(MaterialTheme.colorScheme.primary.copy(alpha = barAlpha),
                        CtShape.indicator))
    }
    }
}

// ---- 风格分组（混色器 / 分级；M14c 双路由：np3 = recipe / 追色 = devValues） ----

/**
 * 页内折叠分节（2026-10-12 UI 评审建议①：「色相分离」页混色器+分级竖排
 * ~12 行，小屏滚动负担大——两节各自可折叠，节标题带"已调整"圆点）。
 * 标题行点击切换展开；动画用 AnimatedVisibility（展开高度渐变）。
 */
@Composable
private fun CollapsibleSection(
    title: String,
    active: Boolean,
    defaultExpanded: Boolean,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    var expanded by remember { mutableStateOf(defaultExpanded) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .clickable { expanded = !expanded }
                .padding(vertical = 6.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (active) {
                Spacer(Modifier.width(6.dp))
                Box(Modifier.size(6.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape))
            }
            // 展开箭头**紧跟标题**（2026-10-12 用户反馈：箭头推到行尾隔太远，
            // 用户不知道有下拉）——LR/像素蛋糕的折叠头 chevron 同位
            Spacer(Modifier.width(6.dp))
            Icon(Icons.Filled.ArrowDropDown,
                 contentDescription = if (expanded) "收起$title" else "展开$title",
                 modifier = Modifier.size(26.dp).rotate(if (expanded) 0f else -90f),
                 tint = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.weight(1f))
        }
        androidx.compose.animation.AnimatedVisibility(visible = expanded) {
            Column(content = content)
        }
    }
}

@Composable
private fun BlenderGroup(
    bridge: StyleBridge, busy: Boolean, onFinished: () -> Unit,
) {
    // 组级"已调整"圆点（任一族任一属性偏离基线）
    val groupActive = BLENDER_FAMILIES.any { fam ->
        NP3_BLENDER_ATTRS.any { s ->
            val k = "blender.$fam.${s.key}"
            kotlin.math.abs(bridge.read(k) - bridge.resetOf(k)) > 1e-6f
        }
    }
    CollapsibleSection(title = "混色器", active = groupActive,
                       defaultExpanded = true) {
        var selFamily by remember { mutableStateOf(BLENDER_FAMILIES.first()) }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            BLENDER_FAMILIES.forEach { fam ->
                val nonDefault = NP3_BLENDER_ATTRS.any { s ->
                    val k = "blender.$fam.${s.key}"
                    kotlin.math.abs(bridge.read(k) - bridge.resetOf(k)) > 1e-6f
                }
                // 2026-10-21 无障碍：命中区从 32dp 色块提到**整列**（列宽已 ≈47dp，
                // 高 32+圆点+留白 ≈44dp）——视觉一点没变，白捡一倍触控面积。
                // 顺带补 contentDescription：TalkBack 否则只念"未标记的按钮"。
                Column(horizontalAlignment = Alignment.CenterHorizontally,
                       modifier = Modifier.weight(1f)
                           .clip(MaterialTheme.shapes.small)
                           .clickable(enabled = bridge.gate) { selFamily = fam }
                           .semantics {
                               contentDescription = BLENDER_FAMILY_LABELS[fam] + "色"
                           }
                           .padding(vertical = 2.dp)) {
                    Box(
                        // 32dp（2026-10-12 UI 评审：28dp < Material 48dp 最低触目标，
                        // 相邻族误触——加大一档；族名标签已在色块下方兜底辨识）
                        Modifier.size(32.dp)
                            .clip(CircleShape)
                            .background(BLENDER_FAMILY_COLORS[fam]!!)
                            .border(
                                if (selFamily == fam) 2.5.dp else 0.dp,
                                MaterialTheme.colorScheme.onSurface,
                                CircleShape),
                    ) {}
                    // 族有调整 → 色块下小圆点（与页签圆点同语义）
                    Box(Modifier.padding(top = 2.dp).size(4.dp).background(
                        if (nonDefault) MaterialTheme.colorScheme.primary
                        else Color.Transparent, CircleShape))
                }
            }
        }
        Text(BLENDER_FAMILY_LABELS[selFamily] + "色",
             style = MaterialTheme.typography.labelLarge,
             color = MaterialTheme.colorScheme.onSurfaceVariant,
             modifier = Modifier.padding(top = 2.dp))
        NP3_BLENDER_ATTRS.forEach { attr ->
            val key = "blender.$selFamily.${attr.key}"
            StyleSliderRow(key, attr, bridge, enabled = bridge.gate,
                           onFinished = onFinished,
                           stops = if (attr.key == "hue") blenderHueStops(selFamily) else null)
        }
        // 各节自带重置（2026-10-12 用户点单：重置本组原来挂在分级节里、
        // 重置的是混色器+分级全部——混色器改动也得点开分级下拉才能重置）
        ResetGroupButton(busy, enabled = bridge.gate, onFinished = onFinished) {
            bridge.writeAll(BLENDER_KEYS.associateWith(bridge.resetOf))
        }
    }
}

@Composable
private fun GradingGroup(
    bridge: StyleBridge, busy: Boolean, onFinished: () -> Unit,
) {
    val groupActive = GRADING_KEYS.any { k ->
        kotlin.math.abs(bridge.read(k) - bridge.resetOf(k)) > 1e-6f
    }
    CollapsibleSection(title = "色彩分级", active = groupActive,
                       defaultExpanded = false) {
        var selZone by remember { mutableStateOf("midTone") }
        SingleChoiceSegmentedButtonRow(
            Modifier.fillMaxWidth().padding(top = 4.dp),
        ) {
            GRADING_ZONES.forEachIndexed { i, (zone, label) ->
                SegmentedButton(
                    selected = selZone == zone,
                    onClick = { selZone = zone },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = i, count = GRADING_ZONES.size),
                ) { Text(label) }
            }
        }
        NP3_GRADING_ATTRS.forEach { attr ->
            val key = "grading.$selZone.${attr.key}"
            StyleSliderRow(key, attr, bridge, enabled = bridge.gate,
                           onFinished = onFinished,
                           stops = if (attr.key == "hue") hueRingStops() else null)
        }
        NP3_GRADING_EXTRA.forEach { spec ->
            StyleSliderRow("grading.${spec.key}", spec, bridge,
                           enabled = bridge.gate, onFinished = onFinished)
        }
        ResetGroupButton(busy, enabled = bridge.gate, onFinished = onFinished) {
            // 只重置分级（混色器有自己的重置——同上）
            bridge.writeAll(GRADING_KEYS.associateWith(bridge.resetOf))
        }
    }
}

/**
 * 风格键统一滑杆行（M14c）：[Np3KeyRow] 的会话无关版——值/复位经 [bridge] 读写，
 * 写入按规格步进量化（0.25 类参数云创口径；追色整数域 step=1 量化为取整，观感一致）。
 * [stops] = 轨道颜色可视化（色相类滑块：全色环 / 族色相段——用户点单）。
 */
@Composable
private fun StyleSliderRow(
    key: String,
    spec: Np3SliderSpec,
    bridge: StyleBridge,
    enabled: Boolean,
    onFinished: () -> Unit,
    stops: List<Pair<Float, Color>>? = null,
) {
    UniSliderRow(
        key = key,
        label = spec.cn,
        value = bridge.read(key),
        resetValue = bridge.resetOf(key),
        range = spec.min..spec.max,
        decimals = spec.decimals,
        stops = stops,
        enabled = enabled,
        resetEnabled = enabled,
        onValue = { bridge.write(key, quantizeToStep(it, spec)) },
        onFinished = onFinished,
    )
}

/** 混色器族 hue 滑块的可视化：族色相为中心的 ±60° 色相段渐变（与 ±100 域对应
 *  ——族色 = 未调，两端 = 色相偏移方向）。hue 取模 [0,360)——Compose 的
 *  Color.hsl 要求 0..360 不收负数（红族 base=0° 时 i=-2 → -60° 直接抛
 *  IllegalArgumentException，2026-10-12 真机实测；环形语义取模后视觉不变：
 *  红 -60° ≡ 300°）。 */
internal fun blenderHueStops(family: String): List<Pair<Float, Color>> {
    val base = BLENDER_FAMILY_HSL_HUE[family] ?: 0f
    return (-2..2).map { i ->
        val t = (i + 2) / 4f
        t to Color.hsl((base + i * 30f + 360f) % 360f, 0.72f, 0.58f)
    }
}

/** 族 → HSL 色相（可视化近似；渲染中心是 LAB 角度，见 StyleOps.BLENDER_HUES）。 */
private val BLENDER_FAMILY_HSL_HUE = mapOf(
    "red" to 0f, "orange" to 28f, "yellow" to 52f, "green" to 120f,
    "cyan" to 185f, "blue" to 218f, "purple" to 282f, "magenta" to 322f)

// ---- 曲线编辑器 v2（控制点编辑；插值与语义见 Np3CurveEdit 文件头） ----

/**
 * 提交点集 → 配方（含机内哨兵联动）：曲线存在时对比/高光/阴影/白/黑五项
 * 归零（NP3 文件语义——有曲线时五项读 0，机内同款不可调；Np3RendererTest
 * 与解析器曲线哨兵互证）。移除曲线时五项恢复基线值。
 */
private fun recipeWithCurve(r: Np3Recipe, pts: List<Np3ToneCurvePoint>): Np3Recipe {
    val clean = Np3CurveEdit.sanitize(pts)
    return r.copy(
        toneCurve = Np3ToneCurve(Np3CurveEdit.buildRaw(clean), clean),
        contrast = 0, highlights = 0, shadows = 0, whiteLevel = 0, blackLevel = 0)
}

private fun recipeWithBaselineCurve(r: Np3Recipe, baseline: Np3Recipe): Np3Recipe =
    r.copy(toneCurve = baseline.toneCurve, contrast = baseline.contrast,
           highlights = baseline.highlights, shadows = baseline.shadows,
           whiteLevel = baseline.whiteLevel, blackLevel = baseline.blackLevel)

/** 头部「重置参数」= 其余参数回基线，**曲线保留现状**（2026-10-11 用户定稿：
 *  曲线的重置入口只在曲线弹窗的「重置曲线」）。曲线启用中时五项哨兵保持 0
 *  （不拉回基线非零值——与组重置同一条红线）。 */
internal fun recipeResetParamsKeepCurve(current: Np3Recipe?, baseline: Np3Recipe): Np3Recipe {
    val cur = current ?: return baseline
    return if (cur.toneCurve != null)
        baseline.copy(toneCurve = cur.toneCurve,
                     contrast = 0, highlights = 0, shadows = 0,
                     whiteLevel = 0, blackLevel = 0)
    else baseline
}

/** 曲线编辑面板（2026-10-21 用户要求改版）：
 *  此前是贴底 ModalBottomSheet——它盖住了调整板块，而且**自带一份"撤销/前进"**，
 *  和面板顶部那两个弯曲箭头重复（用户截图指出）。现在改为**铺在面板里**
 *  （替换模块区）：标题 + 画布 + 重置曲线；撤销/前进只保留顶部那一份
 *  （全局历史栈，本来同源）。照片仍在面板上方完整可见，比半透明弹层更好对图。
 *  M14c 双路由不变：np3 会话 points = recipe.toneCurve；追色会话 = devCurve。 */
@Composable
private fun CurvePanel(
    points: List<Np3ToneCurvePoint>?,
    busy: Boolean,
    controlsLocked: Boolean,
    canReset: Boolean,
    maxHeight: Dp,
    onPoints: (List<Np3ToneCurvePoint>?) -> Unit,
    onFinished: () -> Unit,
    onDismiss: () -> Unit,
) {
    // 画布尺寸（2026-10-22 三修）：**填满宽度、高度吃满剩余空间**（约 1.5:1）。
    // 曾试过纯正方形，用户在真机上指出"左右留了大片空位没用"——半屏面板里
    // 正方形边长只能到 ~254，两侧白扔 120dp；而 1.9:1 又太扁。
    // 现在：宽 = 面板可用宽（~380），高 = 剩余高度（~254），两头都不浪费。
    Box(Modifier.fillMaxWidth().heightIn(max = maxHeight)) {
        // 高度账：标题 40 + 画布 + 按钮行 32 + 底部留白 8。
        // **按钮行放回画布下方**（2026-10-22 用户要求）：一是画布贴近屏幕底部时，
        // 拖点会误触系统"上滑回桌面"；二是"重置曲线"和右上角"收起"挤在一行容易点错。
        val canvasHeight = (maxHeight - 80.dp).coerceIn(150.dp, 340.dp)
        Column(Modifier.fillMaxWidth().padding(bottom = CtSpace.xs)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("曲线", style = MaterialTheme.typography.titleMedium,
                     modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Filled.Close, contentDescription = "收起曲线")
                }
            }
            CurveEditor(points, busy, onPoints, onFinished, controlsLocked, canvasHeight = canvasHeight)
            // 只留"重置曲线"——撤销/前进在面板顶部，重复放会让人以为是两套
            Row(Modifier.fillMaxWidth().height(32.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically) {
                Text("重置曲线",
                     style = MaterialTheme.typography.labelLarge,
                     color = if (canReset && !busy) MaterialTheme.colorScheme.primary
                             else MaterialTheme.colorScheme.onSurfaceVariant,
                     modifier = Modifier
                         .clip(MaterialTheme.shapes.small)
                         .clickable(enabled = canReset && !busy) {
                             onPoints(null); onFinished()
                         }
                         .padding(horizontal = 12.dp, vertical = 4.dp))
            }
        }
    }
}


/** 曲线编辑器（M14c 参数化：点集进出，双路由共用）：拖点改形、空白处单击加点、
 *  双击控制点删点（回该点加入前的曲线形状）、重置走弹层按钮（onPoints(null)）。 */
@Composable
private fun CurveEditor(
    points: List<Np3ToneCurvePoint>?,
    busy: Boolean,
    onPoints: (List<Np3ToneCurvePoint>?) -> Unit,
    onFinished: () -> Unit,
    controlsLocked: Boolean,
    canvasHeight: Dp = 200.dp,
) {
    val lineColor = MaterialTheme.colorScheme.primary
    val gridColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f)
    val diagColor = Color.Gray.copy(alpha = 0.35f)
    val ringColor = MaterialTheme.colorScheme.surface
    // raw 权威渲染：点集变化时重建（PCHIP 20 点级，重组开销可忽略）
    val curve = remember(points) {
        points?.let { Np3ToneCurve(Np3CurveEdit.buildRaw(Np3CurveEdit.sanitize(it)),
                                   Np3CurveEdit.sanitize(it)) }
    }

    // 拖动手势状态（-1 = 未拖；pos 为指针累计位置，detectDragGestures 只给增量）。
    // 手势回调里读点集/busy 必须走 rememberUpdatedState——pointerInput 以 live
    // 为唯一 key：**绝不能以 enabled/busy 为 key**（2026-10-11 用户
    // 实测"拖动停顿即脱手"根因：拖动停顿 >120ms → Effect B 渲染开始 → busy
    // 翻转 → pointerInput 重启 → 拖动被强制取消。busy 只用来拒绝"新"手势，
    // 进行中的拖动一路护送到松手）。
    var dragIdx by remember { mutableStateOf(-1) }
    var pos by remember { mutableStateOf(Offset.Zero) }
    val livePts by rememberUpdatedState(curve?.points ?: emptyList())
    val liveBusy by rememberUpdatedState(busy)
    // 拖动中坐标读数（2026-10-12 UI 评审建议⑩）：画布右上角小字 "x→y"
    val dragPoint = if (dragIdx >= 0) livePts.getOrNull(dragIdx) else null

    Column {
        Box(Modifier.fillMaxWidth().height(canvasHeight)
                // 从画布上开始的水平拖动**不让系统当成"返回/切换"手势**——
                // 首尾控制点正好压在屏幕左右边缘，拖它们会被系统抢走（真机实测）。
                .systemGestureExclusion()
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            // ---- 绘制层 ----
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                // 1/4 网格
                for (k in 1..3) {
                    drawLine(gridColor, Offset(w * k / 4f, 0f), Offset(w * k / 4f, h),
                             strokeWidth = 1.dp.toPx())
                    drawLine(gridColor, Offset(0f, h * k / 4f), Offset(w, h * k / 4f),
                             strokeWidth = 1.dp.toPx())
                }
                // 对角参考线
                drawLine(diagColor, Offset(0f, h), Offset(w, 0f),
                         strokeWidth = 1.dp.toPx())
                // 曲线（raw 权威渲染；无曲线 = 只有对角线）
                if (curve != null && curve.raw.size >= 257) {
                    val path = Path()
                    for (i in 0..256) {
                        val o = Offset(i / 256f * w,
                                       (1f - curve.raw[i].coerceIn(0, 32767) / 32767f) * h)
                        if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
                    }
                    drawPath(path, lineColor, style = Stroke(width = 2.dp.toPx()))
                }
                // 控制点（外圈 surface 描边保证对比度；拖动中放大）
                curve?.points?.forEachIndexed { i, p ->
                    val c = Offset(p.x / 255f * w, (1f - p.y / 255f) * h)
                    val r = (if (i == dragIdx) 8.dp else 5.dp).toPx()
                    drawCircle(ringColor, radius = r + 2.dp.toPx(), center = c)
                    drawCircle(lineColor, radius = r, center = c)
                }
            }
            // 拖动中坐标读数（评审建议⑩）：专业用户读数锚点，零布局改动
            dragPoint?.let { p ->
                Text("${p.x}→${p.y}",
                     style = MaterialTheme.typography.labelSmall,
                     color = MaterialTheme.colorScheme.onSurface,
                     modifier = Modifier.align(Alignment.TopEnd)
                         .padding(6.dp)
                         .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                                     MaterialTheme.shapes.small)
                         .padding(horizontal = 6.dp, vertical = 2.dp))
            }
            // ---- 手势层（透明 Box；绘制与手势分离，各取各的 size） ----
            Box(Modifier.fillMaxSize().pointerInput(controlsLocked) {
                val hitR = 28.dp.toPx()
                detectTapGestures(
                    onDoubleTap = { off ->
                        if (liveBusy) return@detectTapGestures   // 忙碌拒绝新手势
                        // 双击控制点 = 删点并恢复该点加入前的曲线形状（raw 按
                        // 剩余点重建即天然语义）；双击空白 = 无操作（重置走
                        // 弹层按钮，避免误触全清）
                        val i = hitTest(off, livePts,
                                        size.width.toFloat(), size.height.toFloat(),
                                        hitR)
                        if (i >= 0 && livePts.size > 2) {
                            val list = livePts.toMutableList()
                            list.removeAt(i)
                            onPoints(list)
                            onFinished()
                        }
                    },
                    onTap = { off ->
                        if (liveBusy) return@detectTapGestures   // 忙碌拒绝新手势
                        // 空白处加点（≤20）；距已有点 <8 值域单位视为命中点，忽略
                        val v = Np3ToneCurvePoint(
                            (off.x / size.width * 255f).roundToInt().coerceIn(0, 255),
                            ((1f - off.y / size.height) * 255f).roundToInt()
                                .coerceIn(0, 255))
                        val near = livePts.any {
                            kotlin.math.hypot((it.x - v.x).toDouble(),
                                              (it.y - v.y).toDouble()) < 8
                        }
                        if (!near && livePts.size < Np3CurveEdit.MAX_POINTS) {
                            // 无曲线/单点曲线：首点连同对角锚点一起建（立即有形）
                            val newPts = if (livePts.size < 2)
                                listOf(Np3ToneCurvePoint(0, 0), v,
                                       Np3ToneCurvePoint(255, 255))
                            else livePts + v
                            onPoints(newPts)
                            onFinished()
                        }
                    })
            }.pointerInput(controlsLocked) {
                val hitR = 28.dp.toPx()
                detectDragGestures(
                    onDragStart = { off ->
                        if (liveBusy) return@detectDragGestures   // 忙碌拒新拖动
                        pos = off
                        dragIdx = hitTest(off, livePts,
                                          size.width.toFloat(), size.height.toFloat(),
                                          hitR)
                    },
                    onDrag = { change, amt ->
                        change.consume()
                        val i = dragIdx
                        if (i < 0) return@detectDragGestures
                        pos += amt
                        val list = livePts.toMutableList()
                        // x 约束：内点夹在邻点之间（min 间隔 1）；y 全域 clamp
                        //（拖出边界即 clamp 到 0/255——删点走双击，拖拽只改形）
                        val xMin = if (i == 0) 0 else list[i - 1].x + 1
                        val xMax = if (i == list.size - 1) 255 else list[i + 1].x - 1
                        val rawX = (pos.x / size.width * 255f).roundToInt()
                            .coerceIn(0, 255)
                        val nx = if (xMin <= xMax) rawX.coerceIn(xMin, xMax) else list[i].x
                        val ny = ((1f - pos.y / size.height) * 255f).roundToInt()
                            .coerceIn(0, 255)
                        list[i] = Np3ToneCurvePoint(nx, ny)
                        onPoints(list)
                    },
                    onDragEnd = {
                        if (dragIdx >= 0) onFinished()
                        dragIdx = -1
                    },
                    onDragCancel = {
                        if (dragIdx >= 0) onFinished()
                        dragIdx = -1
                    })
            })
            // 手势提示改成**画布内浮字**（2026-10-22）：原来占画布下方一整行，
            // 半屏面板里这一行就是 40dp 的画布高度。浮字压暗、贴底，不挡曲线。
            Text("单击添加控制点 · 双击控制点还原",
                 style = MaterialTheme.typography.bodySmall,
                 color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                 modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 3.dp))
        }
    }
}

/** 画布坐标 → 最近控制点下标（rPx 内），未命中返回 -1。 */
private fun hitTest(off: Offset, pts: List<Np3ToneCurvePoint>,
                    w: Float, h: Float, rPx: Float): Int {
    var best = -1
    var bestD = Double.MAX_VALUE
    pts.forEachIndexed { i, p ->
        val dx = off.x - p.x / 255f * w
        val dy = off.y - (1f - p.y / 255f) * h
        val d = kotlin.math.hypot(dx.toDouble(), dy.toDouble())
        if (d < rPx && d < bestD) { best = i; bestD = d }
    }
    return best
}

@Composable
internal fun PortraitControls(
    showFaces: Boolean, faceStatus: String?, onShowFaces: (Boolean) -> Unit,
    skinEnabled: Boolean, skinStatus: String?, onSkinEnabled: (Boolean) -> Unit, enabled: Boolean,
) {
    SettingRow(
        title = "显示人脸框与关键点",
        subtitle = faceStatus,
        checked = showFaces,
        onCheckedChange = onShowFaces,
        enabled = enabled,
    )
    SettingRow(
        title = "显示人像蒙版",
        subtitle = "绿色面部 · 蓝色身体 · 红色五官保护",
        checked = skinEnabled,
        onCheckedChange = onSkinEnabled,
        enabled = enabled,
    )
    Text(skinStatus ?: "仅预览，无需开启精修，保存时不带标记",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 6.dp))
}
