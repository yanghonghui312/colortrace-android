@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.colortrace.poc.ui

import android.graphics.Bitmap
import com.colortrace.engine.FilmLayer
import com.colortrace.engine.GrainLevels
import com.colortrace.engine.np3.Np3Recipe
import com.colortrace.engine.np3.Np3ToneCurvePoint
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.colortrace.poc.ExportSize
import com.colortrace.poc.ProtectMode
import com.colortrace.poc.methodDescOf
import com.colortrace.poc.methodLabelOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 编辑屏：对比画布 + 强度/保护控件 + 照片条 + 保存/分享 + 手动精调面板。
 * 状态都在 MainActivity（v1 无 ViewModel——进程被杀重建会丢会话，可接受）。
 *
 * 精调（P2.11 改版）：入口从角落 TextButton 升级为高亮图标按钮（显眼、可切换
 * 开合）；面板从 ModalBottomSheet 改为**内嵌在控件区**——打开时替换下方控件堆，
 * 画布保持可见（精调必须人眼实时盯着图，抽屉拉长会挡画布——用户实测反馈）。
 */
@Composable
fun EditScreen(
    before: ImageBitmap?,
    after: ImageBitmap?,
    overlay: ImageBitmap?,
    skinOverlay: ImageBitmap?,
    skinEnabled: Boolean,
    skinStatus: String?,
    onSkinEnabled: (Boolean) -> Unit,
    faces: List<com.colortrace.engine.DetectedFace>,
    showFaces: Boolean,
    faceStatus: String?,
    onShowFaces: (Boolean) -> Unit,
    busy: Boolean,
    controlsLocked: Boolean = false,
    busyText: String,
    strength: Float,
    protect: ProtectMode,
    protectStrength: Float,
    method: String,
    /** 方法 pill 可选档（P2.16）：设备端会话固定 3 档；预设会话 = 条目携带的档。 */
    methodOptions: List<String>,
    canSwitchMethod: Boolean,
    regionSupported: Boolean,
    showMask: Boolean,
    regionNoSkin: Boolean,
    photos: List<ImageBitmap>,
    photoKeys: List<Any>,
    activeIndex: Int,
    status: UiMessage?,
    onDismissMessage: () -> Unit = {},
    canSave: Boolean,
    developEnabled: Boolean,
    devValues: Map<String, Float>,
    onDevelopToggle: (Boolean) -> Unit,
    onDevelopValue: (String, Float) -> Unit,
    filmValues: Map<String, Float>,
    onFilmChange: (Map<String, Float>) -> Unit,
    grainSize: ExportSize,
    onGrainSize: (ExportSize) -> Unit,
    onGrainProof: () -> Unit,
    /** 云创参数面板（M12e）：np3 会话下显示；改 recipe → Effect B 重渲（零新数学）。 */
    isNp3: Boolean,
    np3Recipe: Np3Recipe?,
    /** 基线 = 应用/导入时的配方（双击复位与「重置」的回退目标）。 */
    np3Baseline: Np3Recipe?,
    onNp3Change: (Np3Recipe) -> Unit,
    onNp3Reset: () -> Unit,
    /** 追色会话色调曲线（M14c develop 原生扩展；哨兵 = 曲线接管影调五项）。 */
    devCurve: List<Np3ToneCurvePoint>?,
    onDevCurve: (List<Np3ToneCurvePoint>?) -> Unit,
    /** 编辑历史（M12e+）：滑杆拖动结束/离散操作后回调（入栈一步）。 */
    onHistoryCheckpoint: () -> Unit,
    canUndo: Boolean,
    canRedo: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    /** 历史跳转面板（M14a）：labels 与栈索引一一对应，cursor 当前行。 */
    historyLabels: List<String>,
    historyCursor: Int,
    onJumpHistory: (Int) -> Unit,
    onBack: () -> Unit,
    onStrength: (Float) -> Unit,
    onMethod: (String) -> Unit,
    onProtect: (ProtectMode) -> Unit,
    onProtectStrength: (Float) -> Unit,
    onShowMask: (Boolean) -> Unit,
    onSelectPhoto: (Int) -> Unit,
    onRemovePhoto: (Int) -> Unit,
    onAddPhotos: () -> Unit,
    onSave: (ExportSize) -> Unit,
    onExportAll: (ExportSize) -> Unit,
    sourceIsReference: Boolean,
    sourceDetail: String,
    sourceLabel: String = if (sourceIsReference) "参考图" else "预设",
    sourceThumb: ImageBitmap?,
    onOpenSource: () -> Unit,
    /** 画布手势一次性提示（2026-09-30 文案规范 C-1）：首次进入编辑页显示一次。 */
    showCanvasHint: Boolean,
    onCanvasHintShown: () -> Unit,
) {
    // 底部面板翻页（P2.15 UI 起三页）：0=调整（强度/保护/照片栏）1=精修 2=胶片感
    var panelPage by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableIntStateOf(0)
    }
    // 沉浸：轻触画布收起/弹出下方控制页（Lightroom mobile「轻触隐藏界面」同款手势）
    var immersive by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(false)
    }
    // 曲线编辑态（2026-10-22）：状态提到这一层，因为曲线编辑时**连"调整/精修/
    // 胶片感"页签也要让位**（用户截图指出页签还露在外面），而页签在 EditScreen；
    // 面板本身（AdjustPanel）只负责画出曲线编辑器。
    var curveOpen by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(false)
    }
    // 画布手势提示（2026-09-30 文案规范 C-1）：画布上"拖分割线 / 双击切换 / 轻触沉浸"
    // 三个手势此前没有任何文字线索。首次进入编辑页显示一次、4 秒后淡出，之后不再出现。
    // 帮助面板（2026-09-30 用户要求）：方法/保护说明与操作教程都收在这里。
    var showHelp by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(false)
    }
    var canvasHintVisible by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(showCanvasHint)
    }
    LaunchedEffect(Unit) {
        // 2026-10-21 修：原来 onCanvasHintShown() 在 delay(4000) 之后才调用——
        // 用户 4 秒内离开编辑页，这次"已展示过"就没记上，下次进来又弹一遍。
        // 现在**进入即记账**，delay 只负责让它淡出（key 用 Unit，不会被
        // showCanvasHint 翻转打断）。
        if (!showCanvasHint) return@LaunchedEffect
        onCanvasHintShown()
        delay(4000)
        canvasHintVisible = false
    }
    if (showHelp) {
        HelpSheet(onDismiss = { showHelp = false })
    }
    // 历史跳转面板（M14a）：SourceRow 时钟图标入口，贴底弹层点行跳转
    var showHistory by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(false)
    }
    if (showHistory) {
        HistorySheet(
            labels = historyLabels,
            cursor = historyCursor,
            busy = busy,
            onJump = { onJumpHistory(it) },
            onDismiss = { showHistory = false },
        )
    }
    // edge-to-edge 避让：不加这层，顶栏（微调/返回）会被状态栏盖住、
    // 点不到（vivo 真机实测——tap 落进系统状态栏被消费；用户目检同样报"被挡"）
    Column(Modifier.fillMaxSize()
        .statusBarsPadding()
        .navigationBarsPadding()) {
        // 顶栏（P2.14 重排）：左=返回；**正中=切换算法**；右=参考来源 + 精调。
        // 用 Box 让方法 pill 真正居中（Left/Center/Right 三个槽位互不影响）。
        AppTopBar(
            leading = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack,
                         contentDescription = "返回",
                         tint = MaterialTheme.colorScheme.onSurface)
                }
                // 帮助入口（2026-09-30 用户要求）：放在返回键旁边，收纳方法/保护的
                // 详细说明与操作教程，主界面与下拉才能保持简约。
                IconButton(onClick = { showHelp = true }) {
                    Icon(Icons.Filled.Info,
                         contentDescription = "使用帮助",
                         tint = MaterialTheme.colorScheme.onSurface)
                }
            },
            center = {
            // 方法档（2026-09-30 合并：**3 档算法**）——「用不用分区」由保护模式决定
            // （设备端会话切到分区保护会按同张样片现场升档）。重建会话后迁移缓存自动失效。
            // 预设会话不可换（统计/分区 fit 需要样片像素，预设里只有缩略图）。
            val methodLabel = methodLabelOf(method)
            var showMethodPicker by androidx.compose.runtime.remember {
                androidx.compose.runtime.mutableStateOf(false)
            }
            Surface(
                shape = CircleShape,
                color = if (canSwitchMethod) MaterialTheme.colorScheme.surfaceContainerHigh
                        else MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.align(Alignment.Center)
                    .clip(CircleShape)
                    .clickable(enabled = canSwitchMethod && !busy) { showMethodPicker = true },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                    AnimatedContent(
                        targetState = methodLabel,
                        transitionSpec = {
                            fadeIn(tween(Motion.FAST_MS, easing = Motion.Emphasized)) togetherWith
                                    fadeOut(tween(Motion.FAST_MS))
                        },
                        label = "methodLabel",
                    ) { label ->
                        Text(label, style = MaterialTheme.typography.labelLarge,
                             maxLines = 1,
                             color = if (canSwitchMethod) MaterialTheme.colorScheme.primary
                                     else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Filled.ArrowDropDown, contentDescription = "切换追色方法",
                         modifier = Modifier.size(16.dp),
                         tint = if (canSwitchMethod) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (showMethodPicker) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { showMethodPicker = false },
                    title = { Text("切换追色方法") },
                    text = {
                        Column {
                            methodOptions.forEach { id ->
                                TextButton(
                                    onClick = { showMethodPicker = false; onMethod(id) },
                                    enabled = id != method,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    // 档名 + 一句简介（2026-09-30 用户要求：让用户看懂各档区别）
                                    Column(Modifier.fillMaxWidth()) {
                                        Text(methodLabelOf(id),
                                             style = MaterialTheme.typography.bodyLarge,
                                             color = if (id == method)
                                                 MaterialTheme.colorScheme.primary
                                             else MaterialTheme.colorScheme.onSurface)
                                        Text(methodDescOf(id),
                                             style = MaterialTheme.typography.bodySmall,
                                             color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    },
                    confirmButton = {},
                    dismissButton = {
                        TextButton(onClick = { showMethodPicker = false }) { Text("取消") }
                    },
                )
            }

            },
            trailing = {
                // 保存（P2.15 UI 用户指定）：原精调入口的位置换成**主操作「保存」**——
                // 与像素蛋糕「导出」在右上、LR「分享」在右上的范式一致；
                // 批量导出收进它的下拉（照片 >1 才出现），精调改为底部面板翻页
                var showSaveMenu by androidx.compose.runtime.remember {
                    androidx.compose.runtime.mutableStateOf(false)
                }
                // 保存按钮可用态颜色走动画（2026-10-22 P1）：灰↔琥珀此前是瞬间跳变，
                // 而它恰好是"能不能保存"的主要信号，跳变会让人以为点了没反应。
                val saveBg by androidx.compose.animation.animateColorAsState(
                    if (canSave) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surfaceContainerHighest,
                    tween(Motion.FAST_MS, easing = Motion.Emphasized), label = "saveBg")
                val saveFg by androidx.compose.animation.animateColorAsState(
                    if (canSave) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    tween(Motion.FAST_MS, easing = Motion.Emphasized), label = "saveFg")
                Box {
                    Button(
                        onClick = { showSaveMenu = true },
                        // 2026-10-21 UI 评审 P0-3：此前 enabled 只看 busy，canSave=false
                        // 时按钮仍是灰底**可点**——点开下拉全是灰项，走进死胡同。
                        // 现在真禁用；"为什么灰"由画布下方的状态行给一句话。
                        enabled = canSave && !busy,
                        modifier = Modifier.height(38.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = saveBg, contentColor = saveFg),
                        contentPadding = PaddingValues(start = 14.dp, end = 8.dp),
                    ) {
                        Text("保存", style = MaterialTheme.typography.labelLarge)
                        Icon(Icons.Filled.ArrowDropDown, contentDescription = "保存选项",
                             modifier = Modifier.size(16.dp))
                    }
                    DropdownMenu(expanded = showSaveMenu,
                                 onDismissRequest = { showSaveMenu = false }) {
                        // P2.21：尺寸分两档（原始 / 预压缩短边 1920），单张与批量各一项——
                        // 用户的心智模型就是"两种导出"，不做隐藏的尺寸开关（暗态会让人
                        // 导错档还不知道）。数字从 ExportSize 取，别在这里写死。
                        DropdownMenuItem(
                            text = { Text("保存到相册（${ExportSize.ORIGINAL.label}）") },
                            enabled = canSave && !busy,
                            onClick = { showSaveMenu = false; onSave(ExportSize.ORIGINAL) },
                        )
                        DropdownMenuItem(
                            text = { Text("保存到相册（${ExportSize.SOCIAL.label}）") },
                            enabled = canSave && !busy,
                            onClick = { showSaveMenu = false; onSave(ExportSize.SOCIAL) },
                        )
                        if (photos.size > 1) {
                            DropdownMenuItem(
                                text = {
                                    Text("批量导出全部（${photos.size} 张 · " +
                                            "${ExportSize.ORIGINAL.label}）")
                                },
                                enabled = !busy,
                                onClick = {
                                    showSaveMenu = false; onExportAll(ExportSize.ORIGINAL)
                                },
                            )
                            DropdownMenuItem(
                                text = {
                                    Text("批量导出全部（${photos.size} 张 · " +
                                            "${ExportSize.SOCIAL.label}）")
                                },
                                enabled = !busy,
                                onClick = {
                                    showSaveMenu = false; onExportAll(ExportSize.SOCIAL)
                                },
                            )
                        }
                    }
                }
            },
        )

        // 对比画布（含进行中的浮层）。
        // 沉浸（P2.15 UI 用户指定）：**轻触画布**收起下方控制页、再触弹出；
        // 收起时同时放大画布（去掉左右留白 + 圆角归零），与 Lightroom mobile
        // 「轻触照片隐藏命令与滑块 / 再轻触恢复」同款手势。
        val canvasPad by androidx.compose.animation.core.animateDpAsState(
            if (immersive) 0.dp else CtSpace.m,
            tween(Motion.CONTENT_MS, easing = Motion.Emphasized), label = "canvasPad")
        val canvasRadius by androidx.compose.animation.core.animateDpAsState(
            if (immersive) 0.dp else CtShape.canvasRadiusDp.dp,
            tween(Motion.CONTENT_MS, easing = Motion.Emphasized), label = "canvasRadius")
        var canvasSize by androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf(androidx.compose.ui.unit.IntSize.Zero)
        }
        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = canvasPad)
            .onSizeChanged { canvasSize = it }) {
            Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(canvasRadius),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxSize(),
            ) {
                // 画布空态（2026-10-21）：没有照片时此前是一块纯色 Surface——
                // 用户看不出"这里等着放照片"。空态给出下一步动作指向。
                // 空态 ↔ 画布（2026-10-22）：此前加第一张照片时整块画布直接换掉。
                // 现在 250ms 交叉淡入，空态的提示文字自然让位给照片。
                androidx.compose.animation.Crossfade(
                    targetState = before == null,
                    animationSpec = tween(Motion.CONTENT_MS, easing = Motion.Emphasized),
                    label = "canvasEmpty",
                ) { empty ->
                if (empty) {
                    EmptyState(
                        title = "还没有照片",
                        description = "点下方的＋加入照片",
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    // 换照片的"落位"过渡（2026-10-22 P2）：此前切照片是硬切——
                    // 点缩略图，画布内容瞬间换掉，没有任何"这张进来了"的交代。
                    // 这里用 alpha 0→1 + 0.94→1 的缩放（250ms Decelerate）做**落位**：
                    // 新图从略小、透明"长"到原位，比交叉淡入便宜（不用同时渲染两张），
                    // 也不会和调参时的实时重绘打架（只在 activeIndex 变化时触发）。
                    val land = androidx.compose.runtime.remember {
                        androidx.compose.animation.core.Animatable(1f)
                    }
                    androidx.compose.runtime.LaunchedEffect(activeIndex) {
                        land.snapTo(0f)
                        land.animateTo(1f, tween(Motion.CONTENT_MS,
                                                easing = Motion.Decelerate))
                    }
                    Box(Modifier.fillMaxSize().graphicsLayer {
                        alpha = land.value
                        val sc = 0.94f + 0.06f * land.value
                        scaleX = sc
                        scaleY = sc
                    }) {
                        CompareCanvas(before, after, Modifier.fillMaxSize(), overlay = overlay,
                                      skinOverlay = skinOverlay,
                                      faces = faces,
                                      onTap = { immersive = !immersive })
                    }
                }
                }
            }
            // 画布直方图（2026-10-01 用户点单）：**左上角**小态（通常是人脸之外
            // 的天空/背景区，比顶部居中更少挡主体）；点击滑到**画布中央**放大。
            // 沉浸时随面板一起收起；点它只切大小——clickable 会消费事件，不会
            // 触发画布的沉浸轻触。
            if (!immersive && after != null) {
                HistogramOverlay(after, canvasSize)
            }
            // 进行中浮层：淡入淡出 + 轻微缩放（不遮挡全局判断，指示器居中）
            // 用全限定调用：ColumnScope 的同名扩展在此上下文会遮蔽顶层函数
            androidx.compose.animation.AnimatedVisibility(
                busy,
                enter = fadeIn(tween(Motion.CONTENT_MS)) +
                        scaleIn(tween(Motion.CONTENT_MS), initialScale = 0.95f),
                exit = fadeOut(tween(Motion.FAST_MS)) +
                        scaleOut(tween(Motion.FAST_MS), targetScale = 0.95f),
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
            ) {
                Surface(shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        tonalElevation = 4.dp) {
                    Row(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        LinearProgressIndicator(
                            modifier = Modifier.width(72.dp).height(4.dp),
                            color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(10.dp))
                        Text(busyText, style = MaterialTheme.typography.bodySmall,
                             color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            // 画布手势一次性提示（C-1）：三个手势此前无任何文字线索；与 busy 浮层
            // 同处画布底部，故 busy 时不显示（避免两块牌子叠在一起）。
            androidx.compose.animation.AnimatedVisibility(
                visible = canvasHintVisible && !busy,
                enter = fadeIn(tween(Motion.CONTENT_MS)),
                exit = fadeOut(tween(Motion.CONTENT_MS)),
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp),
            ) {
                Surface(shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(
                            alpha = CtAlpha.hint),
                        tonalElevation = 4.dp) {
                    Text("拖动分割线对比 · 双击切换 · 轻触放大照片",
                         style = MaterialTheme.typography.bodySmall,
                         color = MaterialTheme.colorScheme.onSurfaceVariant,
                         modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }
            }
        }

        // 状态区（2026-10-21）：有反馈就按**级别**渲染——信息级是一行次要色文字，
        // 警告/错误是带色条的反馈条（此前"追色失败"和"已加入 3 张照片"同色同字号）。
        // 没有反馈时给保存按钮一句"为什么灰"，两种原因分开说。
        val fallback = when {
            canSave -> null
            photos.isEmpty() -> "未加入照片"
            !busy -> "正在追色…"
            else -> null
        }
        val message = status ?: fallback?.let { UiMessage(it) }
        // 出现/消失走 fade + 高度展开（2026-10-22 P1）：这一行在画布与面板之间，
        // 直接增删节点会让画布瞬间重排一次（"点一下保存，画面跳一下"）。
        androidx.compose.animation.AnimatedVisibility(
            visible = message != null && (!immersive || message.level == MessageLevel.Error || message.level == MessageLevel.Warning),
            enter = fadeIn(tween(Motion.EXIT_MS)) +
                    androidx.compose.animation.expandVertically(
                        tween(Motion.EXIT_MS), expandFrom = Alignment.Top),
            exit = fadeOut(tween(Motion.FAST_MS)) +
                    androidx.compose.animation.shrinkVertically(
                        tween(Motion.FAST_MS), shrinkTowards = Alignment.Top),
        ) {
            val m = message ?: return@AnimatedVisibility
            when (m.level) {
                MessageLevel.Info, MessageLevel.Success ->
                    InfoLine(m.text,
                             Modifier.padding(horizontal = CtSpace.l, vertical = CtSpace.xs + 2.dp))
                else -> MessageBar(
                    m,
                    Modifier.padding(horizontal = CtSpace.l, vertical = CtSpace.xs),
                    actionLabel = "知道了", onAction = onDismissMessage,
                )
            }
        }

        // ---- 底部控制面板（P2.15 UI 用户指定）----
        // · 圆角 + 半透明 + 顶部投影 = 悬浮"毛玻璃"观感（与 Lightroom mobile /
        //   像素蛋糕的浮层面板同构；真 backdrop blur 需 API 31+ RenderEffect 或
        //   自绘截屏模糊，成本/收益不划算——见 docs/ui-redesign-research §6）；
        // · 内容翻页：**调整**（强度/保护/照片栏）｜**精调**（原内嵌面板）；
        // · 沉浸（轻触画布）时整块滑出，画布 weight(1f) 随之变大。
        androidx.compose.animation.AnimatedVisibility(
            visible = !immersive,
            enter = androidx.compose.animation.expandVertically(
                tween(Motion.CONTENT_MS, easing = Motion.Emphasized),
                expandFrom = Alignment.Bottom) + fadeIn(tween(Motion.CONTENT_MS)),
            exit = androidx.compose.animation.shrinkVertically(
                tween(Motion.CONTENT_MS, easing = Motion.Emphasized),
                shrinkTowards = Alignment.Bottom) + fadeOut(tween(Motion.FAST_MS)),
        ) {
            Surface(
                shape = CtShape.panelTop,
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = CtAlpha.panel),
                tonalElevation = 6.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                // 面板限高（屏高 50%）：**画布保底半屏**（2026-10-11 用户拍板——
                // 画布太小没法对比原图）。上限不能去：真机实测不限高时面板内容
                // 会溢出屏底；精修页内容窗口随之动态计算（见 adjustContentMax）。
                // 2026-10-22 二修：曲线编辑时**不再放宽**（曾试 62% 换大画布），
                // 用户拍板照片画布至少保留 50%——看效果比看曲线更重要。
                val panelMax = (androidx.compose.ui.platform.LocalConfiguration.current
                    .screenHeightDp * 0.50f).dp
                // 精修页滑杆区窗口 = 面板限高 − 来源行/页签/卡片头/模块栏固定开销
                //（2026-10-12 UI 压扁后固定开销实测 ≈190dp，留余量）——卡片总高
                // 不超限高，"重置本组"不被裁出屏
                val adjustContentMax = panelMax - 190.dp
                Column(Modifier.heightIn(max = panelMax)) {
                    // 参考来源行（P2.14）：当前是参考图还是预设 + 细节，
                    // 点开在**原地**更换（存预设也在那个面板里）。
                    // 2026-10-11 用户拍板：来源按钮收窄靠左，右侧腾位给撤销/前进
                    SourceRow(
                        isReference = sourceIsReference,
                        detail = sourceDetail,
                        sourceLabel = sourceLabel,
                        thumb = sourceThumb,
                        busy = busy,
                        onClick = onOpenSource,
                        canUndo = canUndo,
                        canRedo = canRedo,
                        onUndo = onUndo,
                        onRedo = onRedo,
                        onOpenHistory = { showHistory = true },
                    )
                    // 页签（2026-10-21 收敛到 UnderlineTabs）：等分下划线，
                    // "改过"仍用圆点标记（精修开过开关 / 胶片层激活 / 云创已调整）
                    // 曲线编辑时页签整条让位（2026-10-22 用户截图指出：曲线画布
                    // 只压住了下面的内容，页签还露在外面，看起来像"画布被塞进页签里"）
                    androidx.compose.animation.AnimatedVisibility(
                        visible = !curveOpen,
                        enter = androidx.compose.animation.expandVertically(
                            tween(Motion.EXIT_MS)) + fadeIn(tween(Motion.EXIT_MS)),
                        exit = androidx.compose.animation.shrinkVertically(
                            tween(Motion.EXIT_MS)) + fadeOut(tween(Motion.FAST_MS)),
                    ) {
                        UnderlineTabs(
                            items = listOf("调整", "精修", "胶片感"),
                            selectedIndex = panelPage,
                            // 比面板（surfaceContainer #1E2023）深一档（surface
                            // #161719）：页签栏成为一条独立的横带，扫视时先定位到
                            // "我在哪一页"，再往下看参数。
                            containerColor = MaterialTheme.colorScheme.surface,
                            // 2026-10-22 二修：整条贯穿太丑 → 收成**内嵌矩形块**
                            // （左右各内缩 20dp，不顶屏幕）。圆角取 8dp（shapes.small）
                            // 而不是 12dp——34dp 的高度配 12dp 已经是"胶囊"了，
                            // 8dp 才读得出"矩形"。
                            modifier = Modifier
                                .padding(horizontal = 20.dp, vertical = 4.dp)
                                .clip(MaterialTheme.shapes.small),
                            onSelect = { panelPage = it },
                            activeDot = { i ->
                                when (i) {
                                    1 -> developEnabled || (isNp3 && np3Recipe != null &&
                                            np3Recipe != np3Baseline)
                                    2 -> com.colortrace.engine.FilmLayer.active(filmValues)
                                    else -> false
                                }
                            },
                        )
                    }
                    androidx.compose.animation.AnimatedContent(
                        targetState = panelPage,
                        // 2026-10-21：方向跟随页序（此前左右滑永远同向——从第 3 页
                        // 回第 1 页时动画仍然"往后翻"，与手指预期相反）
                        transitionSpec = {
                            // 2026-10-21 动效：容器级换页改成**进出不对称**——
                            // 出 200ms Accelerate（先把位置让出来）、进 320ms Decelerate
                            // （落位稳）。此前进出都用 250/120 的同一缓动，观感是
                            // "内容在框里闪一下"。
                            val forward = targetState > initialState
                            val enterT = androidx.compose.animation.slideInHorizontally(
                                tween(Motion.SWAP_MS, easing = Motion.Decelerate)) {
                                if (forward) it / 6 else -it / 6
                            } + fadeIn(tween(Motion.SWAP_MS, easing = Motion.Decelerate))
                            val exitT = androidx.compose.animation.slideOutHorizontally(
                                tween(Motion.EXIT_MS, easing = Motion.Accelerate)) {
                                if (forward) -it / 6 else it / 6
                            } + fadeOut(tween(Motion.EXIT_MS))
                            enterT togetherWith exitT
                        },
                        label = "panelPage",
                    ) { page ->
                        if (page == 1) {
                            // ---- 精修页（M12e+ 整合：develop + 云创统一面板，
                            //      键位按会话路由——见 AdjustPanel 文件头注）----
                            AdjustPanel(
                                portraitContent = {
                                    PortraitControls(showFaces, faceStatus, onShowFaces,
                                        skinEnabled, skinStatus, onSkinEnabled, before != null && !controlsLocked)
                                },
                                isNp3 = isNp3,
                                busy = busy,
                                controlsLocked = controlsLocked,
                                contentMaxHeight = adjustContentMax,
                                devValues = devValues,
                                developEnabled = developEnabled,
                                onDevelopToggle = onDevelopToggle,
                                onDevelopValue = onDevelopValue,
                                np3Recipe = np3Recipe,
                                np3Baseline = np3Baseline,
                                onNp3Change = onNp3Change,
                                onNp3Reset = onNp3Reset,
                                devCurve = devCurve,
                                onDevCurve = onDevCurve,
                                onFinished = onHistoryCheckpoint,
                                curveOpen = curveOpen,
                                onCurveOpenChange = { curveOpen = it },
                                onDismiss = { panelPage = 0 },
                            )
                        } else if (page == 2) {
                            // ---- 胶片感页（2026-10-02）：三组开关+滑杆，滚动列 ----
                            FilmPanel(
                                values = filmValues,
                                busy = busy,
                                controlsLocked = controlsLocked,
                                onChange = onFilmChange,
                                grainSize = grainSize,
                                onGrainSize = onGrainSize,
                                onProof = onGrainProof,
                                canProof = canSave,
                                onFinished = onHistoryCheckpoint,
                                onDismiss = { panelPage = 0 },
                            )
                        } else {
                            // 调整页可滚动：限高后内容可能超出（小屏/大字号），
                            // 滚动而不是裁切
                            Column(Modifier.verticalScroll(rememberScrollState())) {
            // 强度（云创会话语义 = 风格层强度：0 原图、1 全量——M12d 定稿）
            Row(
                // 行高与参数行统一：原来额外 2dp 竖向 padding 让这行比下面的
                // 「保护强度」高 4px（用户扫一眼就觉得没对齐）
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                    .heightIn(min = CtSize.controlRow),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (isNp3) "风格强度" else "追色强度",
                     style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = strength,
                    enabled = !controlsLocked,
                    onValueChange = onStrength,
                    onValueChangeFinished = onHistoryCheckpoint,
                    colors = appSliderColors(),
                    thumb = { sliderThumb(it) },
                    track = { appSliderTrack(it) },
                    modifier = Modifier.weight(1f).padding(horizontal = CtSpace.m)
                        .height(CtSize.sliderRow),
                )
                Text("${(strength * 100).toInt()}%",
                     style = MaterialTheme.typography.bodyMedium,
                     color = MaterialTheme.colorScheme.primary,
                     // 大字号（2026-10-21 P4）：定宽改下限——"100%" 在 1.3x 下会顶满
                     // 44dp，超出的宽度由滑杆的 weight 吸收
                     modifier = Modifier.widthIn(min = 44.dp),
                     textAlign = TextAlign.End)
            }

            // 肤色保护三档（P2.13：chroma 对全部方法可用；REGION 对统计类
            // 暂不支持——桌面语义是各区独立统计映射，待后续轮，按钮置灰）。
            // M12f：云创会话同块复用——保护 = NP3 风格按语义/肤色 mask 衰减，
            // 三档语义与追色对称（关闭 / 肤色锁定=隶属度 mask / 分区保护=wSkin）
            // 2026-10-22 用户要求"保护栏行高统一"：M3 分段按钮默认 40dp + 6dp 竖向
            // padding = 52dp，是这一屏里唯一比 34dp 高一截的控件。改成**等分胶囊页签**
            // （PillTabs fillEqually，34dp），顺带把"选中态"统一成全 App 那套琥珀底。
            PillTabs(
                items = ProtectMode.entries.map { it.label },
                selectedIndex = ProtectMode.entries.indexOf(protect),
                onSelect = { onProtect(ProtectMode.entries[it]) },
                fillEqually = true,
                itemEnabled = { i ->
                    !controlsLocked && (ProtectMode.entries[i] != ProtectMode.REGION || regionSupported)
                },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
            if (!regionSupported) {
                Text("未识别到分区数据，分区保护不可用",
                     style = MaterialTheme.typography.bodySmall,
                     color = MaterialTheme.colorScheme.onSurfaceVariant,
                     modifier = Modifier.fillMaxWidth()
                         .padding(horizontal = 16.dp, vertical = 1.dp))
            }

            // 分区保护没检测到人物（wSkin 峰值≈0）→ 给一键切换的提示（P2.11）
            // 2026-10-21：改用 MessageBar(Warning)——此前是"灰底 + 灰字"，与普通
            // 说明同色，看不出这是"当前设置没生效"。
            if (protect == ProtectMode.REGION && regionNoSkin) {
                MessageBar(
                    UiMessage("未检测到人物，分区保护无效", MessageLevel.Warning),
                    actionLabel = if (busy) null else "改用肤色锁定",
                    onAction = { onProtect(ProtectMode.CHROMA) },
                    modifier = Modifier.padding(horizontal = CtSpace.l),
                )
            }

            // 保护强度（桌面「保护强度 N%」滑块同语义）：拖它**只重跑出图**，不重算迁移
            val protectOn = protect != ProtectMode.OFF
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("保护强度", style = MaterialTheme.typography.bodyMedium,
                     color = if (protectOn) MaterialTheme.colorScheme.onSurface
                             else MaterialTheme.colorScheme.onSurfaceVariant)
                Slider(
                    value = protectStrength,
                    onValueChange = onProtectStrength,
                    onValueChangeFinished = onHistoryCheckpoint,
                    // 不门 busy（2026-10-12 断触修复）：渲染中拖动安全，busy 翻转
                    // 会让 M3 Slider 重启手势 = "拖动停顿即断触"
                    enabled = protectOn && !controlsLocked,
                    colors = appSliderColors(protectOn),
                    thumb = { sliderThumb(it, protectOn) },
                    track = { appSliderTrack(it, protectOn) },
                    modifier = Modifier.weight(1f).padding(horizontal = CtSpace.m)
                        .height(CtSize.sliderRow),
                )
                Text("${(protectStrength * 100).toInt()}%",
                     style = MaterialTheme.typography.bodyMedium,
                     color = if (protectOn) MaterialTheme.colorScheme.primary
                             else MaterialTheme.colorScheme.onSurfaceVariant,
                     // 大字号（2026-10-21 P4）：定宽改下限——"100%" 在 1.3x 下会顶满
                     // 44dp，超出的宽度由滑杆的 weight 吸收
                     modifier = Modifier.widthIn(min = 44.dp),
                     textAlign = TextAlign.End)
            }
            if (protectOn) {
                // 期望管理（P2.11 用户反馈"拖了没区别"）：保护只作用于皮肤、
                // 且可拉回的量 = 风格对肤色的改变量——风格温和时差异天然小。
                // M12f：云创会话的风格源是预设而非参考图，文案分开说
                Text(
                    if (isNp3) "保护强度越高，肤色越接近原片；反之则接近预设"
                    else "保护强度越高，肤色越接近原片；反之则接近参考图",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 1.dp),
                )
            }

            // 显示保护区域（桌面 chk_mask 同款：结果侧绿色半透明叠加）
            SettingRow(
                title = "显示保护区域",
                checked = showMask && protectOn,
                onCheckedChange = onShowMask,
                enabled = protectOn && !controlsLocked,
                modifier = Modifier.padding(horizontal = CtSpace.l),
            )

            // 照片条（缩略图 + 右上角删除 + 末尾添加按钮）
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // key 用照片 uri（不是下标）：删中间项时避免按位复用导致状态错位
                itemsIndexed(photos, key = { i, _ -> photoKeys.getOrElse(i) { i } }) { i, thumb ->
                    val selected = i == activeIndex
                    val borderWidth by animateDpAsState(
                        if (selected) 2.dp else 0.dp, label = "thumbBorder")
                    // 选中项轻微放大（2026-10-22 P2）：配合画布的"落位"——
                    // 手指点下去的那张先"抬起来"，画布再落位，两个动作连成一拍。
                    val lift by androidx.compose.animation.core.animateFloatAsState(
                        if (selected) 1.05f else 1f,
                        tween(Motion.FAST_MS, easing = Motion.Emphasized), label = "thumbLift")
                    // 尺寸走 token（这里原先是**写死的 64dp**，改 token 时没吃到）；
                    // animateItem 让"新增/删除一张"有 200ms 的位移与淡入淡出，
                    // 而不是整条瞬间重排
                    Box(Modifier.size(CtSize.thumb).animateItem().graphicsLayer {
                        scaleX = lift; scaleY = lift
                    }) {
                        Image(
                            thumb,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                // 先 clip 再 border：不加 clip 时图片按矩形绘制，
                                // 四角会顶出圆角边框（用户实测"尖角超出"）
                                .clip(MaterialTheme.shapes.small)
                                .border(borderWidth, MaterialTheme.colorScheme.primary,
                                        MaterialTheme.shapes.small)
                                .clickable { onSelectPhoto(i) },
                        )
                        // 删除（照片条右上角 ×，相册选择器惯例）
                        // 2026-10-22 **回退命中区**：昨天按无障碍规范把命中区扩到 40dp，
                        // 真机用下来是"一指头就删掉一张"——64dp 的缩略图上 40dp 等于
                        // 大半个片子都是删除热区。这里**防误触优先于够得着**：
                        // 恢复 20dp（与视觉一致），选中照片本来就有整张图的点击区。
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            modifier = Modifier.align(Alignment.TopEnd)
                                .padding(1.dp)
                                .size(20.dp)
                                .clickable(enabled = !busy) { onRemovePhoto(i) },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Filled.Close,
                                     contentDescription = "移除这张照片",
                                     tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                     modifier = Modifier.size(13.dp))
                            }
                        }
                    }
                }
                item {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.size(CtSize.thumb).clickable { onAddPhotos() },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.AddCircle,
                                 contentDescription = "加入照片",
                                 tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 参考来源行（P2.14）：显示**当前来源**（参考图 / 预设 + 细节），点开原地更换。
 *
 * 为什么不在顶栏：顶栏要留给"切换算法居中"（用户指定），三件东西挤一行会让
 * 来源 pill 与方法 pill 贴在一起（真机截图实测，方法 caret 被挤没、也不居中）。
 * 放在画布下方既宽松又能放下"类型 + 细节"两行信息，精调面板打开时也够得着。
 */
@Composable
private fun SourceRow(
    isReference: Boolean,
    detail: String,
    sourceLabel: String,
    thumb: ImageBitmap?,
    busy: Boolean,
    onClick: () -> Unit,
    canUndo: Boolean,
    canRedo: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onOpenHistory: () -> Unit,
) {
    Row(Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically) {
        // 2026-10-12 修"云创历史时钟看不见/点不到"：来源名长（如
        // "NP3 · VitalityFilm_Pmango"）把 pill 顶到 190dp 上限，三个 48dp
        // 图标按钮被挤出屏幕右缘——时钟被裁一半 = "小 + 点不到"（追色会话
        // 文本短，从来没暴露）。结构性修法：pill 吃**剩余宽度**（weight,
        // 可收缩）+ 文本 ellipsis，图标组永远完整在屏内；weight spacer 移除。
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier
                .weight(1f, fill = false)
                .clip(MaterialTheme.shapes.small)
                .clickable(enabled = !busy) { onClick() },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically,
                // 2026-10-12 UI 压扁（用户截图点单）：vertical 8→4，行距挤占
                // 下方滑杆区；两行文字保留（类型+细节是信息主体）
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                Box(
                    Modifier.size(22.dp).clip(MaterialTheme.shapes.extraSmall)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    contentAlignment = Alignment.Center,
                ) {
                    if (thumb != null) {
                        // 2026-10-01 用户点单：预设会话也显示样片缩略（与预设库一致），
                        // 不再只有通用星形图标；参考图行为不变
                        Image(thumb, contentDescription = null,
                              modifier = Modifier.fillMaxSize(),
                              contentScale = ContentScale.Crop)
                    } else {
                        Icon(if (isReference) Icons.Filled.Refresh else Icons.Filled.Star,
                             contentDescription = null,
                             tint = MaterialTheme.colorScheme.primary,
                             modifier = Modifier.size(13.dp))
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    AnimatedContent(
                        targetState = sourceLabel,
                        transitionSpec = {
                            fadeIn(tween(Motion.FAST_MS, easing = Motion.Emphasized)) togetherWith
                                    fadeOut(tween(Motion.FAST_MS))
                        },
                        label = "sourceRowType",
                    ) { label ->
                        Text(label, style = MaterialTheme.typography.labelLarge,
                             color = MaterialTheme.colorScheme.onSurface,
                             maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(detail, style = MaterialTheme.typography.bodySmall,
                         color = MaterialTheme.colorScheme.onSurfaceVariant,
                         maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(Icons.Filled.ArrowDropDown,
                     contentDescription = "更换参考图或预设",
                     tint = MaterialTheme.colorScheme.onSurfaceVariant,
                     modifier = Modifier.size(16.dp))
            }
        }
        Spacer(Modifier.width(6.dp))
        // 撤销 / 前进（编辑历史 M12e+）：LR 同款弯钩箭头（手绘矢量，见 HistoryIcons）
        IconButton(onClick = onUndo, enabled = canUndo && !busy) {
            Icon(UndoArrow, contentDescription = "撤销上一步",
                 tint = if (canUndo) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                 modifier = Modifier.size(22.dp))
        }
        IconButton(onClick = onRedo, enabled = canRedo && !busy) {
            Icon(RedoArrow, contentDescription = "前进一步",
                 tint = if (canRedo) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                 modifier = Modifier.size(22.dp))
        }
        // 历史记录（M14a）：PixCake 式跳转面板入口（LR mobile 时钟同位）。
        // 2026-10-12 用户反馈"云创路线的历史记录那么小，不仔细看看不到"：
        // 云创刚恢复无编辑步骤时 undo/redo disabled（0.38 透明度）把时钟也
        // 带得几乎隐形——**时钟是纯查看入口，恒亮恒可点**（面板内点行才需要
        // !busy），且加大到 24dp；两路线观感从此一致。
        IconButton(onClick = onOpenHistory) {
            Icon(HistoryClock, contentDescription = "历史记录",
                 tint = MaterialTheme.colorScheme.onSurface,
                 modifier = Modifier.size(24.dp))
        }
    }
}

/**
 * 画布直方图（2026-10-01 用户点单，三轮定稿）：叠在画布上的 RGB 直方图，半透明
 * 不挡照片。**小态在画布左上角、更小**（100×46dp——顶部居中会挡主体，左上角
 * 通常是天空/背景）；点击**滑到画布上方居中**放大（208×100dp——首版验证过的
 * 位置与尺寸，LR mobile 的「点击切换大小」交互）。位置与尺寸用同一 motion token
 * 联动过渡。clickable 消费点按，不会触发画布的沉浸轻触。RGB 三通道
 * BlendMode.Lighten 叠加（重叠区取通道最大值的经典观感）；64 bin、从当前出图
 * 缩到 ≤256px 采样，Default 调度器上算——按 Bitmap 实例驱动（拖滑杆只在停手
 * 重渲染后才有新 Bitmap，天然防抖）。
 */
@Composable
private fun HistogramOverlay(after: ImageBitmap?, canvasSizePx: androidx.compose.ui.unit.IntSize,
                             modifier: Modifier = Modifier) {
    var expanded by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(false)
    }
    var hist by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf<Array<IntArray>?>(null)
    }
    LaunchedEffect(after) {
        // runCatching：旧 Bitmap 可能恰在切图时被回收，别让统计崩了界面
        hist = withContext(Dispatchers.Default) {
            after?.let { ab -> runCatching { rgbHistogram(ab.asAndroidBitmap()) }.getOrNull() }
        }
    }
    val density = LocalDensity.current
    // 圆角以 token 为准（在组合期换算成 px；`RoundedCornerShape.topStart` 是
    // CornerSize，不是 Dp，所以取 Dp 常量）
    val chipRadiusPx = with(density) { CtShape.chipRadius.toPx() }
    val canvasW = with(density) { canvasSizePx.width.toDp() }
    // **单进度动画**：位置/尺寸全部由同一个 progress 派生（目标 x 用最终宽度
    // 208dp 计算，不再追着动画中的 w 跑）——修掉二版的"末端往右挪一下"与
    // 追帧式卡顿感；一条曲线驱动，位置与尺寸天然同步。
    val progress by androidx.compose.animation.core.animateFloatAsState(
        if (expanded) 1f else 0f,
        tween(Motion.CONTENT_MS, easing = Motion.Emphasized), label = "histP")
    val w = androidx.compose.ui.unit.lerp(100.dp, 208.dp, progress)
    val h = androidx.compose.ui.unit.lerp(46.dp, 100.dp, progress)
    // 2026-10-12 UI 评审建议⑧：收起态离画布角再远一点（12→16dp / y 10→12dp），
    // 降低与沉浸轻触手势的相邻误触
    val x = androidx.compose.ui.unit.lerp(
        16.dp, ((canvasW - 208.dp) / 2).coerceAtLeast(16.dp), progress)
    val y = 12.dp
    Surface(
        shape = CtShape.chip,
        color = Color.Transparent,
        border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.22f)),
        modifier = modifier.offset(x = x, y = y).width(w).height(h)
            .clip(CtShape.chip)
            .clickable { expanded = !expanded },
    ) {
        // Offscreen 合成：Lighten 只在层内生效（不被照片干扰）；半透明底也画在
        // 层内，照片透过 Surface 露出——"带透明度、不完全遮挡"的诉求
        Canvas(Modifier.fillMaxSize()
            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)) {
            drawRoundRect(color = Color.Black.copy(alpha = 0.35f),
                          cornerRadius = CornerRadius(chipRadiusPx))
            val hh = hist ?: return@Canvas
            val bins = hh[0].size
            var maxV = 0
            for (c in 0 until 3) for (b in 0 until bins) {
                if (hh[c][b] > maxV) maxV = hh[c][b]
            }
            if (maxV <= 0) return@Canvas
            val stepW = size.width / bins
            val pad = 2.dp.toPx()
            val plotH = size.height - 2 * pad
            val colors = listOf(Color(0xFFFF4D4D), Color(0xFF4DFF88), Color(0xFF4DA6FF))
            for (c in 0 until 3) {
                val path = Path()
                path.moveTo(0f, size.height)
                for (b in 0 until bins) {
                    path.lineTo(b * stepW,
                                size.height - pad - (hh[c][b].toFloat() / maxV) * plotH)
                }
                path.lineTo(size.width, size.height)
                path.close()
                // 三通道在低光区必然重叠，实心填充会被 Lighten 顶成一片白（首版
                // 实测挡照片）；2026-10-01 四轮微调：颜色整体再调淡（0.20/0.60），
                // 通透优先——曲线只做辅助读数
                drawPath(path, colors[c].copy(alpha = 0.20f),
                         blendMode = BlendMode.Lighten)
                drawPath(path, colors[c].copy(alpha = 0.60f),
                         style = Stroke(width = 1.2.dp.toPx()),
                         blendMode = BlendMode.Lighten)
            }
        }
    }
}

/** RGB 直方图（3×[bins] bin，Int 精确分桶）：缩到 ≤256px 采样统计（非主线程调用）。 */
private fun rgbHistogram(bmp: Bitmap, bins: Int = 64): Array<IntArray> {
    val scale = 256f / maxOf(bmp.width, bmp.height)
    val sample = if (scale < 1f)
        Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1),
                                  (bmp.height * scale).toInt().coerceAtLeast(1), true)
    else bmp
    val hist = Array(3) { IntArray(bins) }
    val px = IntArray(sample.width * sample.height)
    sample.getPixels(px, 0, sample.width, 0, 0, sample.width, sample.height)
    for (v in px) {
        hist[0][(v shr 16 and 0xFF) * bins / 256]++
        hist[1][(v shr 8 and 0xFF) * bins / 256]++
        hist[2][(v and 0xFF) * bins / 256]++
    }
    if (sample !== bmp) sample.recycle()
    return hist
}

/**
 * 胶片感面板（2026-10-02）：柔光 / 光晕 / 颗粒三组，各带**启用开关**（关 =
 * 该效果完全不参与出图、滑杆值保留）——与桌面 GUI「5 · 胶片质感」同构。
 * 无总开关：三开关就是门控。滑杆双击复位（UniSliderRow 内置同款交互）。
 * 底部「全部重置」回默认（默认值 = 桌面用户标定档，开关默认关）。
 */
@Composable
private fun FilmPanel(values: Map<String, Float>, busy: Boolean,
                      controlsLocked: Boolean,
                      onChange: (Map<String, Float>) -> Unit,
                      grainSize: ExportSize,
                      onGrainSize: (ExportSize) -> Unit,
                      onProof: () -> Unit,
                      canProof: Boolean,
                      onFinished: () -> Unit,
                      onDismiss: () -> Unit) {
    var advanced by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("胶片感", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                Text(
                    if (com.colortrace.engine.FilmLayer.active(values)) "叠加中"
                    else "未启用",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (com.colortrace.engine.FilmLayer.active(values))
                        MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close,
                         contentDescription = "收起胶片感",
                         tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Column(
                Modifier.fillMaxWidth().heightIn(max = 300.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                com.colortrace.engine.FilmLayer.GROUPS.forEach { (title, keys) ->
                    val onKey = keys.first()
                    val on = (values[onKey]
                        ?: com.colortrace.engine.FilmLayer.DEFAULTS[onKey]!!) >= 0.5f
                    // 组开关（2026-10-21 收敛到 SettingRow）：去掉原先并排的
                    // "已开启/已关闭"文字——开关本身就是状态
                    SettingRow(
                        title = title,
                        checked = on,
                        enabled = !busy,
                        onCheckedChange = {
                            onChange(mapOf(onKey to if (it) 1f else 0f)); onFinished()
                        },
                        modifier = Modifier,
                    )
                    if (onKey == "grain_on") {
                        if (!on) return@forEach
                        GrainControls(values, !controlsLocked, advanced, { advanced = !advanced },
                            grainSize, onGrainSize, !busy && canProof, onProof) {
                            onChange(it)
                            onFinished()
                        }
                        if (!advanced) return@forEach
                    }
                    keys.drop(1).forEach { key ->
                        val spec = com.colortrace.engine.FilmLayer.SPEC_BY_KEY[key]!!
                        val v = values[key] ?: spec.def
                        // 与精修页同一套紧凑单行（标签居中定宽｜滑杆｜数值）——跨面板对齐
                        UniSliderRow(
                            key = "film:$key",
                            label = spec.cn,
                            value = v,
                            resetValue = spec.def,
                            range = spec.min..spec.max,
                            decimals = spec.decimals,
                            stops = FILM_GRADIENT_STOPS[key],
                            // 不门 busy（2026-10-12 断触修复，UniSliderRow 同口径）
                            enabled = on && !controlsLocked,
                            resetEnabled = on && !controlsLocked,
                            onValue = {
                                onChange(if (onKey == "grain_on")
                                    mapOf(key to it, GrainLevels.LEVEL to -GrainLevels.last(values).toFloat())
                                else mapOf(key to it))
                            },
                            onFinished = onFinished,
                        )
                    }
                }
                TextButton(
                    onClick = {
                        advanced = false
                        onChange(FilmLayer.DEFAULTS)
                        onFinished()
                    },
                    enabled = !busy,
                ) { Text("全部重置") }
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

// ---- LR 式可视化色块滑杆（2026-10-03 用户点单，对齐桌面 widgets.GradientSlider）----
//
// 轨道画成"数值 → 颜色"的渐变条，拖动时直接读出"往什么颜色偏"。键 → 渐变
// stops 与桌面 `_DEV_GRADIENTS` / `_FILM_GRADIENTS` 一一对应（色温蓝→黄 /
// 色调绿→品红 / 色相与分离色调 0~360° 色环 / 光晕白→红橙）。
//
// 颜色在桌面降饱和（S×0.5、V×0.86、α165）的基础上**再淡一档**（S×0.35、
// V×0.92）——用户反馈"颜色再淡一点"；暗色主题上低饱和 + 高明度读作"淡"，
// 与桌面浅色主题的 α 混合等效。中性灰（两端中点）保持灰不偏色。
//
// 实现：渐变画在下层 Box（轨道 4dp 高、2dp 圆角，与桌面 groove 同几何），
// M3 Slider 叠在上层、轨道/刻度全透明——拖动、点按定位、双击复位、无障碍
// 全部继承 M3，只换轨道配色；渐变两端内缩 thumb 半径，与手柄行程对齐。

/** 胶片感面板：光晕色调 白 → 红橙（halation，与桌面 _FILM_GRADIENTS 同款）。 */
private val FILM_GRADIENT_STOPS: Map<String, List<Pair<Float, Color>>> = mapOf(
    "bloom_tint" to listOf(0.0f to rgb(255, 255, 255), 1.0f to rgb(255, 96, 30)),
)

/** 0~255 整数 RGB → 不透明的 Compose Color（渐变 stops 书写用）。 */
internal fun rgb(r: Int, g: Int, b: Int): Color =
    Color(0xFF000000.toInt() or (r shl 16) or (g shl 8) or b)

/**
 * 普通/渐变滑杆共用的主题色（2026-10-03 曾"淡一档"；**2026-10-11 用户拍板回改**：
 * 饱和度完全恢复（S×1.0），亮度/不透明度只稍稍保留一档淡（V×0.98）——
 * 保留极轻的柔化不改色相；渐变滑杆的手柄用它，与普通滑杆完全同色。
 *
 * 2026-10-21：数值从运行时 HSV 改成 `Brand.primarySoft` 常量（逐位同值）。
 * 原实现每次重组都做一次 RGB→HSV→RGB 往返，且"同一语义两个来源"——
 * 调品牌色时会漏改这一处。
 */
private fun mutedPrimary(): Color = Brand.primarySoft

/**
 * 全部滑杆统一用这份 colors（10-03 用户反馈"滑块粗细统一 + 普通滑块淡一点"）：
 * 手柄与 active 轨道 = [mutedPrimary]，inactive/disabled 保持 M3 默认（本就低调）。
 * 注意**只换颜色不换几何**——M3 默认轨道 16dp 高是全局唯一口径，渐变滑杆的
 * 渐变条也画 16dp，粗细天然一致（桌面 GradientSlider 同款纪律）。
 *
 * **[enabled] = false（板块锁定）只灰手柄、不灰轨道**（2026-10-14 用户拍板统一：
 * "轨道保持原色——色调色相可视化、常规参数琥珀"）：disabled 轨道色与激活态
 * 同色（M3 Track 在 disabled 时取 disabledActiveTrackColor，这里显式设为
 * mutedPrimary 即保持琥珀；inactive 段照抄默认，观感与开启时完全一致）。
 * 锁定的表达 = 手柄灰置 + 不可拖动（UniSliderRow 口径）。
 */
@Composable
internal fun appSliderColors(enabled: Boolean = true) =
    if (enabled) SliderDefaults.colors(
        thumbColor = mutedPrimary(),
        activeTrackColor = mutedPrimary(),
    )
    else SliderDefaults.colors(
        // 锁定态（2026-10-14 统一口径修订）：手柄转灰（M3 disabled 惯例，
        // 自定义 sliderThumb 同色）；**轨道保持原色**——active 段琥珀不变
        thumbColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        activeTrackColor = mutedPrimary(),
        disabledActiveTrackColor = mutedPrimary(),
        disabledInactiveTrackColor = SliderDefaults.colors().inactiveTrackColor,
    )

/** 渐变色块（2026-10-11 用户拍板回改）：饱和度完全恢复（S×1.0）、亮度稍稍
 *  保留一档淡（V×0.96，原 0.92）；无色相的中性灰保持灰。 */
private fun mutedStop(c: Color): Color {
    if (c.red == c.green && c.green == c.blue) return c
    val hsv = FloatArray(3)
    android.graphics.Color.RGBToHSV(
        (c.red * 255f).toInt(), (c.green * 255f).toInt(), (c.blue * 255f).toInt(), hsv)
    hsv[1] *= 1.0f
    hsv[2] *= 0.96f
    return Color(android.graphics.Color.HSVToColor(hsv))
}

/**
 * 滑杆手柄（2026-10-11 四轮定稿）：竖线造型、**高度 20dp（比 16dp 轨道高出
 * 一点，用户校准）**、宽 4dp 胶囊圆角、mutedPrimary 与轨道 active 同色。
 */
@Composable
internal fun sliderThumb(state: androidx.compose.material3.SliderState,
                         enabled: Boolean = true) {
    Box(
        Modifier
            .size(width = 4.dp, height = 20.dp)
            .background(
                // 禁用态转灰（与轨道同口径）——此前硬编码 mutedPrimary，
                // 板块关闭时手柄仍是琥珀色（2026-10-11 用户点单）
                if (enabled) mutedPrimary()
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                RoundedCornerShape(2.dp))
    )
}

/** 滑杆轨道：手柄处断口收窄（M3 默认 4dp 黑缝夹 4dp 竖线——用户反馈黑底太宽）。 */
@Composable
internal fun appSliderTrack(state: androidx.compose.material3.SliderState,
                            enabled: Boolean = true) {
    androidx.compose.material3.SliderDefaults.Track(
        sliderState = state,
        thumbTrackGapSize = 1.dp,
        colors = appSliderColors(enabled),
    )
}

/**
 * 渐变轨道滑杆：外观 = 渐变条 + M3 手柄，交互与 [Slider] 完全一致
 * （双击复位由调用方 [UniSliderRow] 承担）。
 * **几何与普通滑杆完全一致**（10-03 用户反馈"滑块粗细统一"——桌面 GradientSlider
 * 同款纪律"只换颜色不换尺寸"）：渐变条与 M3 默认轨道同高 16dp、2dp 圆角；
 * 左右内缩 10dp（手柄半径）与手柄行程对齐；手柄用 [mutedPrimary] 与普通滑杆同色。
 * 轨道恒原色（2026-10-14 统一口径：锁定 = 手柄灰置 + 不可拖，渐变可视化保留）。
 */
@Composable
internal fun GradientSlider(
    stops: List<Pair<Float, Color>>,
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: (() -> Unit)? = null,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val brush = androidx.compose.runtime.remember(stops) {
        Brush.horizontalGradient(*stops.map { (p, c) -> p to mutedStop(c) }.toTypedArray())
    }
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        // 与 M3 默认轨道**同长**（10-03 用户反馈"长度没一致"）：M3 的轨道通到
        // 滑杆全宽、但绘制区左右各内缩 TrackInsideCornerSize(2dp)——量图证实
        // 普通轨道两端各比容器边界短 ~2dp，故渐变条补同样的 2dp 内缩
        Box(
            Modifier
                .padding(horizontal = 2.dp)
                .fillMaxWidth()
                .height(16.dp)
                // 端部全圆（pill）= M3 默认轨道的端部圆角（TrackHeight/2）
                .background(brush, RoundedCornerShape(percent = 50))
            // 轨道恒原色（2026-10-14 用户拍板：锁定 = 手柄灰 + 不可拖，渐变
            // 可视化语义优先——色调/色相轨道不随锁定变灰）
        )
        Slider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = valueRange,
            enabled = enabled,
            thumb = { sliderThumb(it, enabled) },
            colors = SliderDefaults.colors(
                activeTrackColor = Color.Transparent,
                inactiveTrackColor = Color.Transparent,
                activeTickColor = Color.Transparent,
                inactiveTickColor = Color.Transparent,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
