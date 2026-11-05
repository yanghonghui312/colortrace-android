package com.colortrace.poc.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 品牌化 M3 主题（android/nowinandroid + Jetsnack 的做法：不改组件语义，
 * 只换 color/shape token）。种子色 = 桌面端同一 amber（#E8A854）——两端品牌一致。
 *
 * **仅深色**（2026-10-21 用户拍板）：调色工作区纪律——中性深底不干扰色彩判断，
 * 与桌面 GUI 同一条。浅色分支此前只补了 8 个 role（其余落到 M3 默认紫调），
 * 属于死代码，已随本轮 token 化删除；将来要做浅色必须补齐全套 role 后再加。
 *
 * 动效令牌：Emphasized ≈ M3 emphasized cubic；弹簧用于跟手控件（滑块/手柄）。
 */
object Motion {
    val Emphasized = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f)
    /** M3 emphasized-**decelerate**：**进**场（快起、慢落）——落位稳。 */
    val Decelerate = androidx.compose.animation.core.CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    /** M3 emphasized-**accelerate**：**出**场（慢起、快走）——先把位置让出来。 */
    val Accelerate = androidx.compose.animation.core.CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    const val PAGE_MS = 450      // 整屏（欢迎 → 编辑）唯一场景
    /** 进 320 / 出 200：**不对称**是丝滑的关键——两屏才有"让位—落位"的关系。
     *  2026-10-21 前所有转场都只用 CONTENT_MS，进出同长，观感是"一起慢慢化开"。 */
    const val ENTER_MS = 320
    const val EXIT_MS = 200
    /** 容器级内容换页（底栏三页 / 精修模块 / 联机方式 / 预设库分类）。 */
    const val SWAP_MS = 300
    const val CONTENT_MS = 250   // M3 medium：卡片内容、画布淡入
    const val FAST_MS = 120      // M3 short：小控件、状态色
}

// ---- amber ramp（与桌面 gui/theme.py 同源） ----
private val Amber = Color(0xFFE8A854)
private val AmberDim = Color(0xFFC98F3F)
private val AmberContainerDark = Color(0xFF3F2D14)
private val OnAmber = Color(0xFF241708)

/**
 * 品牌色扩展（M3 ColorScheme 装不下的那两个）。
 *
 * [primarySoft] 原先是 `EditScreen.mutedPrimary()` 每次重组现算的 HSV（V×0.98）——
 * 同一语义两个来源，调品牌色必踩。这里固化成常量：**数值与旧实现逐位一致**
 * （R227/G165/B82），观感无变化，只是不再运行时算。
 */
object Brand {
    val primary = Amber
    val primarySoft = Color(0xFFE3A552)
    val primaryDim = AmberDim
    /** hero 渐变的深端（2026-10-21）。原深端是 primaryContainer（#3F2D14，近黑棕），
     *  配浅色副文案时实测只有 1.95:1。改成"更深的琥珀"并让文字落在纯琥珀一侧后，
     *  副文案实测 8.4:1；这个值只用于卡片右缘的过渡，不承担正文对比度。 */
    val primaryDeep = Color(0xFFB4803A)
}

/**
 * 间距标尺（4 的倍数）。2026-10-21 前全项目有 256 处 dp 字面量，
 * 同一个"16dp 页边距"在不同页面写法各异——这层只负责给常用档位名字。
 */
object CtSpace {
    val xxs = 2.dp
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
}

/**
 * 尺寸标尺。**注意 `sliderRow = 34.dp` 是 10-12「UI 压扁」反复量出来的密度，
 * 不要因为"无障碍最小 48dp"就去改它**——命中区问题用外包 Box 解决，不改行高。
 */
object CtSize {
    val touch = 48.dp          // 图标按钮命中区下限
    /** 控件行统一高度（2026-10-22 用户要求"各标签栏/页签栏/开关栏行距规范统一"）：
     *  滑杆行、曲线行、胶囊页签、下划线页签、开关行**全部 34dp**。
     *  此前是 34 / 34 / 36 / 40 四个值，一屏里能看到三种行距，像没对齐的表格。
     *  开关（M3 Switch 52×32）放在 34 行里上下各余 1dp，视觉上是"贴着行"的，
     *  不再额外留白——这是统一后要接受的密度。 */
    val controlRow = 34.dp
    val row = controlRow       // 设置行（旧名保留，语义已并入 controlRow）
    val sliderRow = 34.dp      // 滑杆行（密度基线，勿动）
    val saveButton = 38.dp
    val panelTab = 26.dp
    val topBar = 44.dp         // 顶栏高度（原先在 TopBar.kt 里写死）
    val iconS = 16.dp
    val iconM = 20.dp
    val iconL = 24.dp
    val thumb = 76.dp          // 照片条缩略图（2026-10-22 二次放大 64→70→76：开关行收窄后腾出空间）
    val sourceThumb = 22.dp    // 来源行缩略图
}

/**
 * 透明度标尺。此前同一种"浮层面板"用了 0.94 / 0.96 / 0.92 三个值，
 * 肉眼几乎看不出差别，但每次改动都要重新猜一遍。
 */
object CtAlpha {
    const val panel = 0.94f    // 底部控制面板
    const val sheet = 0.96f    // 贴底弹层（曲线/历史）
    const val hint = 0.92f     // 画布上的浮动提示
    const val disabled = 0.38f // 禁用内容（与 M3 一致）
}

/** 形状里被反复硬编码的那几个（其余走 `MaterialTheme.shapes`）。 */
object CtShape {
    /** 小卡片/缩略图/直方图圆角（8dp）。单独给 Dp 形态——`CornerBasedShape.topStart`
     *  的类型是 `CornerSize`，画布换算 px 时要用这个。 */
    val chipRadius = 8.dp
    val chip = RoundedCornerShape(chipRadius)
    val panelTop = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
    val indicator = RoundedCornerShape(1.dp)
    const val canvasRadiusDp = 16f   // 沉浸时动画到 0，故保留数值形态
}

private val DarkColors = darkColorScheme(
    primary = Amber,
    onPrimary = OnAmber,
    primaryContainer = AmberContainerDark,
    onPrimaryContainer = Color(0xFFFFDDB4),
    secondary = Color(0xFFD3C4A8),
    onSecondary = Color(0xFF382F1D),
    secondaryContainer = Color(0xFF4A4231),
    onSecondaryContainer = Color(0xFFEFE0C4),
    tertiary = Color(0xFFA8CFA0),
    error = Color(0xFFFFB4AB),
    background = Color(0xFF161719),
    onBackground = Color(0xFFE7E9EC),
    surface = Color(0xFF161719),
    onSurface = Color(0xFFE7E9EC),
    surfaceVariant = Color(0xFF26292D),
    onSurfaceVariant = Color(0xFF9BA2AB),
    outline = Color(0xFF3D434A),
    outlineVariant = Color(0xFF2C2F34),
    surfaceContainer = Color(0xFF1E2023),
    surfaceContainerHigh = Color(0xFF26292D),
    surfaceContainerHighest = Color(0xFF31353B),
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

private val AppTypography = Typography().let {
    it.copy(
        titleLarge = it.titleLarge.copy(fontWeight = FontWeight.SemiBold),
        headlineMedium = it.headlineMedium.copy(fontWeight = FontWeight.Bold,
                                                letterSpacing = 1.sp),
        // 中文字号修正（2026-10-21 用户拍板）：bodySmall 是全部"说明/副标题/状态"
        // 的载体（帮助页正文、空态说明、反馈条、SettingRow 副标题…）。
        // M3 的 12sp/16sp 是按拉丁字母定的——汉字在同一字号下**字面更小、
        // 笔画更密**，12sp 在 2.5K 屏上发虚，且 1.33 的行高对汉字太紧。
        // 改 13sp / 行高 20sp（≈1.54），只动这一档，其余字号不动。
        bodySmall = it.bodySmall.copy(fontSize = 13.sp, lineHeight = 20.sp),
    )
}

@Composable
fun ColortraceTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColors,
        shapes = AppShapes,
        typography = AppTypography,
        content = content,
    )
}
