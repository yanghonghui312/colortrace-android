package com.colortrace.poc.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * 撤销/前进弯钩箭头（LR 同款造型，Material Symbols undo/redo 填充版，24dp）。
 *
 * 为什么手绘而不是引 material-icons-extended：项目只依赖 icons-core（Undo/Redo
 * 在 extended 里），为一个图标拉 ~30MB AAR 不值——release 不开 minify 时未用
 * 图标会整包打进 APK。矢量路径从 Material Icons "undo"/"redo" 逐段转写。
 */
val UndoArrow: ImageVector = ImageVector.Builder(
    name = "UndoArrow",
    defaultWidth = 24.dp, defaultHeight = 24.dp,
    viewportWidth = 24f, viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black), pathFillType = PathFillType.NonZero) {
        moveTo(12.5f, 8f)
        curveToRelative(-2.65f, 0f, -5.05f, 0.99f, -6.9f, 2.6f)
        lineTo(2f, 7f)
        verticalLineToRelative(9f)
        horizontalLineToRelative(9f)
        lineToRelative(-3.62f, -3.62f)
        curveToRelative(1.39f, -1.16f, 3.16f, -1.88f, 5.12f, -1.88f)
        curveToRelative(3.54f, 0f, 6.55f, 2.31f, 7.6f, 5.5f)
        lineToRelative(2.37f, -0.78f)
        curveTo(21.08f, 11.03f, 17.15f, 8f, 12.5f, 8f)
        close()
    }
}.build()

val RedoArrow: ImageVector = ImageVector.Builder(
    name = "RedoArrow",
    defaultWidth = 24.dp, defaultHeight = 24.dp,
    viewportWidth = 24f, viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black), pathFillType = PathFillType.NonZero) {
        moveTo(18.4f, 10.6f)
        curveTo(16.55f, 8.99f, 14.15f, 8f, 11.5f, 8f)
        curveToRelative(-4.65f, 0f, -8.58f, 3.03f, -9.96f, 7.22f)
        lineTo(3.9f, 16f)
        curveToRelative(1.05f, -3.19f, 4.06f, -5.5f, 7.6f, -5.5f)
        curveToRelative(1.95f, 0f, 3.73f, 0.72f, 5.12f, 1.88f)
        lineTo(13f, 16f)
        horizontalLineToRelative(9f)
        verticalLineTo(7f)
        lineToRelative(-3.6f, 3.6f)
        close()
    }
}.build()

/** 历史时钟（LR mobile 同款入口图标，Material Symbols "history" 填充版，24dp）。
 *  同 UndoArrow 的理由：不引 icons-extended（M14a 历史跳转面板入口）。 */
val HistoryClock: ImageVector = ImageVector.Builder(
    name = "HistoryClock",
    defaultWidth = 24.dp, defaultHeight = 24.dp,
    viewportWidth = 24f, viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black), pathFillType = PathFillType.NonZero) {
        // 外圈开口圆环 + 逆时针回箭头（Material "history" 标准路径逐段转写）
        moveTo(13f, 3f)
        curveToRelative(-4.97f, 0f, -9f, 4.03f, -9f, 9f)
        horizontalLineTo(1f)
        lineToRelative(3.89f, 3.89f)
        lineToRelative(0.07f, 0.14f)
        lineTo(9f, 12f)
        horizontalLineTo(6f)
        curveToRelative(0f, -3.87f, 3.13f, -7f, 7f, -7f)
        reflectiveCurveToRelative(7f, 3.13f, 7f, 7f)
        reflectiveCurveToRelative(-3.13f, 7f, -7f, 7f)
        curveToRelative(-1.93f, 0f, -3.68f, -0.79f, -4.94f, -2.06f)
        lineToRelative(-1.42f, 1.42f)
        curveTo(8.27f, 19.99f, 10.51f, 21f, 13f, 21f)
        curveToRelative(4.97f, 0f, 9f, -4.03f, 9f, -9f)
        reflectiveCurveToRelative(-4.03f, -9f, -9f, -9f)
        close()
        // 指针（12 点起、指向 2 点方向）
        moveTo(12f, 8f)
        verticalLineToRelative(5f)
        lineToRelative(4.28f, 2.54f)
        lineToRelative(0.72f, -1.21f)
        lineToRelative(-3.5f, -2.08f)
        verticalLineTo(8f)
        horizontalLineTo(12f)
        close()
    }
}.build()
