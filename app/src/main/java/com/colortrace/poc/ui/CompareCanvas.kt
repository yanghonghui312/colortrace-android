package com.colortrace.poc.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.colortrace.engine.DetectedFace
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * 前后对比画布（桌面 _CompareView 的 Compose 版，img-comparison-slider 范式）：
 * 可拖竖线分割（左原图右追色后）、圆钮手柄带 ‹ › 暗示、双击切换
 * 只看原图 → 只看结果 → 回到分割。拖到任意位置都跟手（不必捏着手柄）。
 *
 * 动效（docs/ui-redesign-research-2026-09-28.md）：
 * - 拖动 1:1 跟手（snap() 不插值——交互跟手优先，与桌面一致）；
 * - 新结果到位时 250ms 淡入（M3 medium duration）；
 * - 双击的模式切换用弹簧（M3 Expressive 的 spring 手感）。
 */
@Composable
fun CompareCanvas(
    before: ImageBitmap?,
    after: ImageBitmap?,
    modifier: Modifier = Modifier,
    overlay: ImageBitmap? = null,
    skinOverlay: ImageBitmap? = null,
    faces: List<DetectedFace> = emptyList(),
    onTap: (() -> Unit)? = null,
) {
    var mode by remember { mutableIntStateOf(0) }   // 0=分割 1=只看原图 2=只看结果
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    // 结果淡入（250ms）：**只在换图/换会话时播一次**。
    // 2026-10-21 修：原实现 key 在 `after` 上，而拖动滑杆期间每 200ms 就产出一张
    // 新 Bitmap（实时预览），于是每帧都 snapTo(0) 再淡入——画布持续"呼吸"闪烁。
    // 现在拆成两个 Effect：换 before（= 换照片）清 0，after 到位时若还没满才淡入；
    // 参数更新时 alpha 已是 1，直接跳过动画（首帧仍会淡入，开屏观感不变）。
    val afterAlpha = remember { Animatable(1f) }
    // 上一张 before 的身份：换图才清零（单 Effect 串行，避免两个 Effect 抢同一
    // 个 Animatable 的竞态——分别 key 在 before/after 上时执行顺序不确定）
    var lastBefore by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(before, after) {
        if (before !== lastBefore) {
            lastBefore = before
            afterAlpha.snapTo(0f)
        }
        if (after != null && afterAlpha.value < 1f) {
            afterAlpha.animateTo(1f, tween(Motion.CONTENT_MS + 50))
        }
    }
    // 绘制分割位置：**拖动直写 dragFrac**——此前经 animateFloatAsState(snap) 中转，
    // 每次拖动都要"写状态 → 重组 → 动画值 → 再重组"多一帧，真机上就是不跟手。
    // 双击的模式切换/切回用弹簧（modeAnim.value 本身是状态，逐帧驱动重组）；
    // 切回分割（2→0）时从当前位置弹回用户拖动位，完成后无缝交还给 dragFrac。
    // 初始位置 = 1/3（用户拍板：左原图 1/3 · 右成片 2/3，视觉重心给修改图）
    var dragFrac by remember { mutableFloatStateOf(1f / 3f) }
    val modeAnim = remember { Animatable(1f / 3f) }
    var returnAnim by remember { mutableStateOf(false) }
    LaunchedEffect(mode) {
        when (mode) {
            1 -> { modeAnim.snapTo(dragFrac); modeAnim.animateTo(1f, spring(dampingRatio = 0.9f)) }
            2 -> { modeAnim.snapTo(dragFrac); modeAnim.animateTo(0f, spring(dampingRatio = 0.9f)) }
            else -> {
                returnAnim = true
                modeAnim.animateTo(dragFrac, spring(dampingRatio = 0.9f))
                returnAnim = false
            }
        }
    }
    // 状态在绘制/语义阶段读取，拖动不再逐像素重组整个组件。
    fun drawnFraction() = if (mode == 0 && !returnAnim) dragFrac else modeAnim.value

    val dividerColor = Color.White.copy(alpha = 0.85f)
    val knobFill = MaterialTheme.colorScheme.surface
    val knobBorder = MaterialTheme.colorScheme.primary

    Canvas(
        modifier = modifier
            // 无障碍（2026-10-21 P4）：画布是纯 Canvas，TalkBack 原本只能说
            // "前后对比画布"，读不出**当前是哪种对比模式、分割线在哪**；
            // 拖分割线/双击切换这两个核心手势对 TalkBack 用户也不可达——
            // 折成两个自定义动作。
            .semantics {
                contentDescription = "前后对比画布"
                stateDescription = when (mode) {
                    1 -> "只看原图"
                    2 -> "只看结果"
                    else -> "左右分割，分割线在 ${(drawnFraction() * 100).roundToInt()}%"
                }
                customActions = listOf(
                    CustomAccessibilityAction("切换对比模式") {
                        mode = (mode + 1) % 3; true
                    },
                    CustomAccessibilityAction("分割线回到默认位置") {
                        mode = 0; dragFrac = 1f / 3f; true
                    },
                )
            }
            .onSizeChanged { canvasSize = it }
            .pointerInput(before?.width, before?.height) {
                detectDragGestures { change, _ ->
                    change.consume()
                    val image = before
                    if (image != null && canvasSize.width > 0 && canvasSize.height > 0) {
                        mode = 0                       // 一拖就回到分割模式
                        returnAnim = false             // 弹回动画作废，直接跟手
                        val scale = minOf(canvasSize.width.toFloat() / image.width,
                            canvasSize.height.toFloat() / image.height)
                        val imageWidth = image.width * scale
                        val left = (canvasSize.width - imageWidth) / 2f
                        dragFrac = ((change.position.x - left) / imageWidth)
                            .coerceIn(0.02f, 0.98f)
                    }
                }
            }
            .pointerInput(Unit) {
                // 单触 = 沉浸开关（收起/弹出下方控制页，Lightroom mobile 同款手势）；
                // 双触 = 三种对比模式循环。同时注册时 onTap 会等双触超时（~300ms）
                // 才触发——这是 Compose 的固有语义，换来的是一次手势同时支持两者。
                detectTapGestures(
                    onTap = { onTap?.invoke() },
                    onDoubleTap = { mode = (mode + 1) % 3 },
                )
            },
    ) {
        if (before == null) return@Canvas
        val s = minOf(size.width / before.width, size.height / before.height)
        val dw = before.width * s
        val dh = before.height * s
        val ox = (size.width - dw) / 2f
        val oy = (size.height - dh) / 2f
        val dstOff = IntOffset(ox.roundToInt(), oy.roundToInt())
        val dstSize = IntSize(dw.roundToInt(), dh.roundToInt())

        // before 全画；after 裁到分割线右侧（带淡入 alpha）
        drawImage(before, dstOffset = dstOff, dstSize = dstSize)
        // 防御：尺寸不匹配（旧结果残留）时不画——宁可只看原图，也不张冠李戴
        val afterOk = after != null && after.width == before.width &&
                after.height == before.height
        if (afterOk) {
            val cutoff = drawnFraction().coerceIn(0f, 1f)
            if (cutoff < 1f && afterAlpha.value > 0f) {
                val x = ox + dw * cutoff
                // 轴对齐裁剪用 clipRect（2026-10-12 微优化：clipPath 每帧分配
                // Path 对象——拖动 60~120fps 重绘期间纯 churn；语义等价）
                clipRect(left = x, top = oy, right = ox + dw, bottom = oy + dh) {
                    drawImage(after!!, dstOffset = dstOff, dstSize = dstSize,
                              alpha = afterAlpha.value)
                    // 保护区域叠加（透明绿，alpha 已逐像素编码在叠加位图里）：
                    // 只影响显示，保存路径用的是未叠加的 after
                    if (overlay != null && overlay.width == before.width &&
                            overlay.height == before.height) {
                        drawImage(overlay, dstOffset = dstOff, dstSize = dstSize)
                    }
                }
            }
        }

        if (skinOverlay != null) drawImage(skinOverlay, dstOffset = dstOff, dstSize = dstSize,
            filterQuality = androidx.compose.ui.graphics.FilterQuality.Low)
        if (faces.isNotEmpty()) drawFaces(faces, dstOff, dstSize)

        // 分割线 + 圆钮手柄
        if (mode == 0) {
            val x = ox + dw * drawnFraction()
            val cy = oy + dh / 2f
            drawLine(dividerColor, Offset(x, oy), Offset(x, oy + dh), 2f)
            val r = 14.dp.toPx()
            drawCircle(knobFill, r, Offset(x, cy))
            drawCircle(knobBorder, r, Offset(x, cy), style = Stroke(2.5f))
            // ‹ › 暗示可拖
            fun arrow(dir: Float) {
                val tip = Offset(x + dir * r * 0.55f, cy)
                drawLine(dividerColor,
                         Offset(tip.x - dir * 4.dp.toPx(), cy - 4.dp.toPx()), tip, 2f)
                drawLine(dividerColor,
                         Offset(tip.x - dir * 4.dp.toPx(), cy + 4.dp.toPx()), tip, 2f)
            }
            arrow(-1f)
            arrow(1f)
        }
    }
}

/** 与 drawImage 共用取整后的目标矩形，左右对比两侧均显示。 */
internal fun DrawScope.drawFaces(faces: List<DetectedFace>, origin: IntOffset, extent: IntSize) {
    val x = origin.x.toFloat()
    val y = origin.y.toFloat()
    val w = extent.width.toFloat()
    val h = extent.height.toFloat()
    val amber = Color(0xFFFFD54F)
    val outline = Color(0xB0000000)
    clipRect(x, y, x + w, y + h) {
        for (face in faces) {
            val corner = Offset(x + w * face.left, y + h * face.top)
            val box = Size(w * (face.right - face.left), h * (face.bottom - face.top))
            drawRect(outline, corner, box, style = Stroke(2.dp.toPx()))
            drawRect(amber, corner, box, style = Stroke(1.dp.toPx()))
            val radius = (box.width * 0.035f).coerceIn(1.dp.toPx(), 2.5.dp.toPx())
            for (p in face.points) {
                val center = Offset(x + w * p.x, y + h * p.y)
                drawCircle(outline, radius + 0.8.dp.toPx(), center)
                drawCircle(amber, radius, center)
            }
        }
    }
}
