package com.colortrace.poc

import com.colortrace.engine.DetectedFace
import com.colortrace.engine.FineMasks
import com.colortrace.engine.PreviewSegmentation
import com.colortrace.engine.SkinSmoothing

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.colortrace.DebugLog
import com.colortrace.poc.ui.ColortraceTheme
import com.colortrace.poc.ui.EditScreen
import com.colortrace.poc.ui.HelpSheet
import com.colortrace.poc.ui.MessageLevel
import com.colortrace.poc.ui.Motion
import com.colortrace.poc.ui.PresetLibrarySheet
import com.colortrace.poc.ui.recipeResetParamsKeepCurve
import com.colortrace.poc.ui.SourceSheet
import com.colortrace.poc.ui.UiMessage
import com.colortrace.poc.ui.WelcomeScreen
import com.colortrace.tether.TetherBus
import com.colortrace.tether.TetherScreen
import com.colortrace.tether.TetherService
import com.colortrace.tether.TetherStore
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    /** USB_DEVICE_ATTACHED 启动（用户在系统"打开方式"选择器里选了 colortrace）：
     *  权限已由选择器预授予 → 直开联机页并启动服务。compose 态挂在 Activity 上，
     *  由 AppRoot 消费后复位（singleTop 复用实例时经 onNewIntent 进来）。 */
    private val usbAttach = androidx.compose.runtime.mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.colortrace.tether.AutoExport.queue(this).recover()
        enableEdgeToEdge()
        handleUsbIntent(intent)
        setContent {
            // 仅深色（2026-10-21 用户拍板）：调色工作区纪律（与桌面 GUI 同一条）
            ColortraceTheme {
                Surface(Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background) {
                    AppRoot(openTetherFromUsb = usbAttach.value,
                            onUsbAttachConsumed = { usbAttach.value = false })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)
    }

    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            DebugLog.i("tether| USB_DEVICE_ATTACHED 启动（选择器预授权）")
            usbAttach.value = true
            TetherService.start(this)
        }
    }
}

/** 屏幕级过渡：forward 用强调缓动右滑进，back 反向（M3 shared-axis 手感）。
 *  在 AnimatedContent.transitionSpec 里调用（targetState 即 forward 与否）。 */
private fun pageTransition(forward: Boolean) = if (forward) {
    (fadeIn(tween(Motion.PAGE_MS, easing = Motion.Emphasized)) +
            slideInHorizontally(tween(Motion.PAGE_MS, easing = Motion.Emphasized)) { it / 8 }
            ) togetherWith
            (fadeOut(tween(Motion.CONTENT_MS)) +
                    slideOutHorizontally(tween(Motion.CONTENT_MS)) { -it / 12 })
} else {
    (fadeIn(tween(Motion.PAGE_MS, easing = Motion.Emphasized)) +
            slideInHorizontally(tween(Motion.PAGE_MS, easing = Motion.Emphasized)) { -it / 8 }
            ) togetherWith
            (fadeOut(tween(Motion.CONTENT_MS)) +
                    slideOutHorizontally(tween(Motion.CONTENT_MS)) { it / 12 })
}

/** 照片条一项：uri 与缩略图**绑成一项**——两个独立列表在解码失败时会错位。 */
private data class PhotoItem(val uri: Uri, val thumb: Bitmap)

// 方法 id → 中文标签统一走 Labels.kt 的 methodLabelOf（2026-09-30 文案规范）：
// 此前这里与 EditScreen、PresetLibrarySheet 各存一份，已出现"pill 与选择器文案不一致"。
// 预设 kind ↔ 方法 id 的映射（methodIdOfKind）同样在 Labels.kt——会话恢复也要用。

/** 载入/切换会话时的保护档收敛：分区档强制 REGION（预设本色，及其恒走分区语义）；
 *  云创会话三档皆可用（M12f：mask 在 NP3 阶段后按像素融合，与追色档位语义对称）；
 *  不支持 REGION 的档（plain 统计）从 REGION 回落到 OFF（不静默降级）。 */
internal fun adoptProtect(s: Session, current: ProtectMode): ProtectMode = when {
    s.isRegion -> ProtectMode.REGION
    s.methodKind == "np3" -> current
    current == ProtectMode.REGION && s.methodId != "encoder" -> ProtectMode.OFF
    else -> current
}

/** 会话**当前**是否带分区数据/天然支持分区（encoder 路线 0、云创会话 M12f、
 *  或已是分区档）。设备端 fit 的 plain 统计档不在此列——但可在切到「分区保护」
 *  时按样片**现场升档**（见 applyProtectMode），所以 UI 另按
 *  `sessionSampleUri != null` 放行。 */
private fun supportsRegion(s: Session?): Boolean =
    s == null || s.isRegion || s.methodId == "encoder" || s.methodKind in setOf("np3", "identity")

/** 库条目的默认应用档：encoder 优先（现役主路径），否则取第一档。 */
private fun defaultMethodOf(methods: List<String>): String =
    if ("encoder" in methods) "encoder" else methods.first()

/** 文件选择器返回的显示名（去扩展名）。拿不到返回 null。 */
private fun displayNameOf(uri: Uri, ctx: android.content.Context): String? =
    runCatching {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) c.getString(i) else null
        }
    }.getOrNull()?.substringBeforeLast('.')

@Composable
private fun AppRoot(openTetherFromUsb: Boolean, onUsbAttachConsumed: () -> Unit) {
    val context = LocalContext.current
    // 引擎进程级单例（P2.18）：与 BatchExportService 共享同一份模型与单车道调度器
    val repo = EngineBox.repository(context)
    val engineDispatcher = EngineBox.engineDispatcher
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    var showEdit by remember { mutableStateOf(false) }
    // 联机拍摄页（M11）：与编辑页平级的第三屏（欢迎屏入口进入）
    var showTether by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var foreground by remember { mutableStateOf(lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) }
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, _ ->
            foreground = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val previewVisible = showEdit && foreground
    // 联机页右上角的帮助入口（2026-10-21 用户点单）：帮助面板挂在 AppRoot 上，
    // 由联机页的回调拉起——不依赖编辑页是否开着
    var showTetherHelp by remember { mutableStateOf(false) }
    // 相机插入时用户在系统选择器里选了 colortrace → 直开联机页（权限已预授予）
    LaunchedEffect(openTetherFromUsb) {
        if (openTetherFromUsb) {
            showEdit = false
            showTether = true
            onUsbAttachConsumed()
        }
    }
    val operations = remember { UiOperations() }
    val batchState by BatchBus.state.collectAsState()
    // 反馈通道（2026-10-21 P2 收口）：消息带级别。信息级仍是一行次要色文字，
    // 警告/错误升级为带色条的反馈条（ui/Message.kt 的 MessageBar）。
    var status by remember { mutableStateOf<UiMessage?>(null) }
    /** 记一条反馈。[level] 决定它要不要被"看见"（Warning/Error 换成卡片）。 */
    fun say(text: String, level: MessageLevel = MessageLevel.Info) {
        if (level in listOf(MessageLevel.Info, MessageLevel.Success) &&
            status?.level in listOf(MessageLevel.Error, MessageLevel.Warning)) return
        status = UiMessage(text, level)
    }
    val galleryFailureId by TetherBus.gallerySaveFailure.collectAsState()
    val actionStatus = status?.takeIf { it.level == MessageLevel.Error || it.level == MessageLevel.Warning }
    val showingGalleryFailure = actionStatus == null && galleryFailureId != null
    val visibleStatus = actionStatus ?: if (showingGalleryFailure)
        UiMessage(TetherBus.GALLERY_FAILURE_MESSAGE, MessageLevel.Warning) else status
    fun dismissMessage() {
        if (showingGalleryFailure) {
            // 不确认显示之后才到达的新失败；其他错误确认后再展示待确认的相册提示。
            TetherBus.gallerySaveFailure.compareAndSet(galleryFailureId, null)
        } else status = null
    }
    val exportText = if (batchState?.running == true) batchState!!.text else operations.text
    // 画布手势提示只在本次 Activity 生命周期内显示一次（文案规范 C-1）
    var canvasHintShown by remember { mutableStateOf(false) }
    val busy = operations.busy || batchState?.running == true

    // 样片 / 会话（来源二选一记下来，断点续传靠它在新进程里重建引擎）
    var session by remember { mutableStateOf<Session?>(null) }
    var sessionSampleUri by remember { mutableStateOf<String?>(null) }
    var sessionPresetJson by remember { mutableStateOf<String?>(null) }
    // 设备端 fit 的样片缩略图 PNG（P2.14 存库用；载入预设的会话从 style_thumb 反解）
    var sampleThumbPng by remember { mutableStateOf<ByteArray?>(null) }
    // 预设会话来自哪个库条目（P2.20 会话快照用：恢复时按 id 把**全部方法档**一起带回来）。
    // 参考图会话为 null——来源二选一，与 sessionSampleUri / sessionPresetJson 同源
    var sessionPresetId by remember { mutableStateOf<String?>(null) }
    // 预设会话的样片缩略（2026-10-01 用户点单：来源卡与预设库一样显示缩略图，
    // 不再只有通用星形图标）。按库条目 id 现取（应用时/会话恢复时）；参考图会话为 null
    var presetThumbBmp by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }

    // 预设库（P2.14）：条目列表 + 缩略图 + 命名对话框
    var showLibrary by remember { mutableStateOf(false) }
    var libraryEntries by remember { mutableStateOf(listOf<PresetStore.Entry>()) }
    val libraryRevision = remember { java.util.concurrent.atomic.AtomicLong() }
    var namingPreset by remember { mutableStateOf(false) }
    var presetNameInput by remember { mutableStateOf("") }
    // 参考来源面板（P2.14）：编辑页内原地更换参考图/预设，不退回主界面
    var showSourceSheet by remember { mutableStateOf(false) }
    // 当前会话的来源名（从预设库/文件导入时记下，供来源面板显示）
    var sessionSourceName by remember { mutableStateOf<String?>(null) }

    // 照片：**单一列表**（uri 与缩略图绑成一项）——曾经用两个独立列表，
// 缩略图解码失败时长度不一致会导致索引错位（删错/选错图）
    var photos by remember { mutableStateOf(listOf<PhotoItem>()) }
    var activeIndex by remember { mutableIntStateOf(-1) }
    var activeBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var beforeImg by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var afterImg by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var overlayImg by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }

    // 参数（保护默认关：不一定每张照片都有人——有人时用户自己开）
    var strength by remember { androidx.compose.runtime.mutableFloatStateOf(EditorDefaults.strength("encoder")) }
    var protect by remember { mutableStateOf(ProtectMode.OFF) }
    var protectStrength by remember { androidx.compose.runtime.mutableFloatStateOf(EditorDefaults.PROTECT_STRENGTH) }
    var showMask by remember { mutableStateOf(false) }       // 显示保护区域（叠加层）
    var showFaces by remember { mutableStateOf(false) }
    var skinEnabled by remember { mutableStateOf(false) }
    val previewSegmentation = remember(activeBitmap) { PreviewSegmentation() }
    var skinMasks by remember(activeBitmap) { mutableStateOf<FineMasks?>(null) }
    var skinError by remember(activeBitmap) { mutableStateOf(false) }
    var faces by remember(activeBitmap) { mutableStateOf<List<DetectedFace>?>(null) }
    var faceError by remember(activeBitmap) { mutableStateOf(false) }
    var developEnabled by remember { mutableStateOf(false) }
    var devValues by remember { mutableStateOf(com.colortrace.engine.DevelopSpec.DEFAULTS) }
    val smoothEnabled = developEnabled && SkinSmoothing.amount(devValues) > 0f
    val needsMasks = skinEnabled || smoothEnabled
    LaunchedEffect(previewVisible, activeBitmap, needsMasks || showFaces, needsMasks) {
        val image = activeBitmap ?: return@LaunchedEffect
        if (!previewVisible || (!needsMasks && !showFaces)) return@LaunchedEffect
        if (faces == null) {
            faceError = false
            val detected = withContext(engineDispatcher) { repo.tryDetectFaces(image) }
            if (image !== activeBitmap) return@LaunchedEffect
            faces = detected
            faceError = detected == null
            // 定位重试成功后，旧的纯语义蒙版不能阻止重新计算五官。
            if (!detected.isNullOrEmpty()) skinMasks = null
        }
        if (!needsMasks || skinMasks != null) return@LaunchedEffect
        skinError = false
        try {
            val boxes = faces.orEmpty()
            val masks = withContext(engineDispatcher) {
                repo.portraitMasks(image, boxes, preview = previewSegmentation)
            }
            if (image === activeBitmap) skinMasks = masks
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            DebugLog.e("人像蒙版生成失败", e)
            if (image === activeBitmap) skinError = true
        }
    }
    var skinOverlay by remember(skinMasks, skinEnabled) {
        mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    }
    LaunchedEffect(skinMasks, skinEnabled) {
        val masks = skinMasks ?: return@LaunchedEffect
        if (skinEnabled) {
            skinOverlay = withContext(Dispatchers.Default) { masks.overlay().asImageBitmap() }
        }
    }
    // 方法档（P2.13）：选样片设备端 fit 用——encoder / reinhard / ot
    var fitMethod by remember { mutableStateOf("encoder") }
    // REGION 档未检测到人物（wSkin 峰值≈0）→ 提示改用肤色锁定（P2.11）
    var regionNoSkin by remember { mutableStateOf(false) }
    // 手动微调（P2.6）：enabled 开关 + 参数表（全键，缺省取 DevelopSpec.DEFAULTS）
    fun devActive() = developEnabled &&
            !com.colortrace.engine.DevelopSpec.isIdentity(devValues)
    // 胶片感（2026-10-02）：全 11 键参数表（三个 *_on 开关在内）；不进预设
    // （用户拍板：预设只互通追色），会话快照与批量续传携带。
    var filmValues by remember { mutableStateOf(com.colortrace.engine.FilmLayer.DEFAULTS) }
    // 云创来源与追色来源互斥；应用云创建立恒等会话。配方参数只影响 render，
    // 不改变源图/分割缓存；强度、配方与基线由快照和批量任务携带。
    var np3Recipe by remember { mutableStateOf<com.colortrace.engine.np3.Np3Recipe?>(null) }
    // 云创基线（M12e）：应用/导入时的配方原值——参数面板双击复位与「重置」的
    // 回退目标、以及「已调整」状态的比较基准。与 np3Recipe 同生命周期。
    var np3RecipeBase by remember { mutableStateOf<com.colortrace.engine.np3.Np3Recipe?>(null) }
    // 追色会话色调曲线（M14c develop 原生扩展）：控制点集，null = 未启用。
    // 哨兵 = 曲线接管影调五项（渲染层强制清零，TiledPipeline.renderResult/processToJpeg）。
    var devCurve by remember {
        mutableStateOf<List<com.colortrace.engine.np3.Np3ToneCurvePoint>?>(null)
    }

    // ---- 编辑历史（撤销/前进，M12e+）：memento 状态栈，LR/像素蛋糕同范式 ----
    // 入栈 = 调整参数（滑杆**拖动结束**一步 / 开关与复位等离散操作即时一步）；
    // 照片增删/选片不入栈；换来源/预设 = 重建历史（新编辑上下文，v1 口径）。
    // 日志只做审计输出（diff 摘要），**不是**回退数据源。
    var editHistory by remember { mutableStateOf<EditHistory?>(null) }
    var histView by remember { mutableStateOf(EditHistoryView(false, false, 0)) }

    /** 当前会话来源快照（M14b）：np3Json 用**基线配方**（应用时快照）而非当前
     *  调整态——source 只标识"哪条会话"，参数变化属于 devValues/np3Recipe。 */
    fun snapshotSource(): EditSource {
        val s = session
        return EditSource(
            sampleUri = sessionSampleUri,
            presetJson = sessionPresetJson,
            np3Json = np3RecipeBase?.let {
                com.colortrace.engine.np3.Np3Codec.toJson(it).toString()
            },
            method = if (sessionSampleUri != null) fitMethod else null,
            region = s?.isRegion ?: false,
            presetId = sessionPresetId,
            sourceName = sessionSourceName,
            variants = s?.bundleVariants ?: emptyMap(),
            identity = s?.identityOnly == true,
        )
    }

    fun snapshotEditState(): EditState? {
        if (session == null) return null
        return EditState(strength, protect, protectStrength, developEnabled,
                         devValues, filmValues, np3Recipe, snapshotSource(), devCurve)
    }

    /** 来源差异摘要（历史基线行/状态栏用）。
     *  （声明在 resetEditHistory 之前——Kotlin 局部函数先声明后使用。） */
    fun describeSource(s: EditSource): String = when {
        s.identity -> "原图精修"
        s.np3Json != null -> "云创"
        s.presetJson != null -> "追色预设"
        s.sampleUri != null -> "样片（${s.method}）"
        else -> "无"
    }

    /** 会话建立/切换：以当前参数为基线重建历史（旧栈丢弃）。
     *  基线行按来源命名（"云创"/"追色预设"/"样片…"）——"原图"对非样片会话歧义。 */
    fun resetEditHistory() {
        val st = snapshotEditState()
        if (st == null) {
            editHistory = null
            histView = EditHistoryView(false, false, 0)
            return
        }
        editHistory = EditHistory(st, baseLabel = "初始（${describeSource(st.source)}）")
        histView = editHistory!!.view
        DebugLog.i("历史| 重建（新编辑上下文，基线已入栈）")
    }

    /**
     * 提交一步（滑杆 onValueChangeFinished / 离散操作完成后调用）。
     * [op] 为操作名（"重置本组"/"应用预设 X"等，历史面板与日志展示）；
     * 滑杆类留 null，由 diff 摘要自说明。
     */
    fun pushHistory(op: String? = null) {
        val st = snapshotEditState() ?: return
        val h = editHistory ?: return
        val desc = h.push(st, op) ?: return   // 无变化不压栈
        histView = h.view
        DebugLog.i("历史| push #${histView.cursor + 1} ${histView.labels.lastOrNull() ?: desc}")
    }

    /** 主线程一次发布完整来源；准备过程不改变旧会话。 */
    fun installSource(p: PreparedSource, resetStrength: Boolean = false, extra: () -> Unit = {}) {
        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
            session = p.session
            sessionSampleUri = p.source.sampleUri
            sessionPresetJson = p.source.presetJson
            sessionPresetId = p.source.presetId
            sessionSourceName = p.source.sourceName
            sampleThumbPng = p.sampleThumb
            presetThumbBmp = p.presetThumb?.asImageBitmap()
            np3Recipe = p.np3
            np3RecipeBase = p.np3
            protect = adoptProtect(p.session, protect)
            if (p.session.methodId in listOf("encoder", "reinhard", "ot")) fitMethod = p.session.methodId
            if (resetStrength) strength = EditorDefaults.strength(p.session.methodId)
            extra()
        }
        DebugLog.i("来源更新 method=${p.session.methodId} variants=${p.session.bundleVariants.size} identity=${p.session.identityOnly}")
    }

    fun beginSource(text: String): Long? {
        if (operations.changingSource) {
            say("正在切换来源，请稍后再试", MessageLevel.Warning)
            return null
        }
        status = null
        return operations.begin(UiOperations.Kind.Source, text)
    }

    fun restoreParameters(st: EditState) {
        strength = st.strength
        protect = if (st.protect == ProtectMode.REGION && !supportsRegion(session)) ProtectMode.OFF else st.protect
        protectStrength = st.protectStrength
        developEnabled = st.developEnabled
        devValues = st.devValues
        filmValues = st.filmValues
        np3Recipe = st.np3Recipe
        devCurve = st.devCurve
        if (protect == ProtectMode.OFF) showMask = false
    }

    /** 先准备目标来源，成功才移动 cursor。失败仍停在原步骤。 */
    fun jumpToHistory(index: Int) {
        val h = editHistory ?: return
        val target = h.stateAt(index) ?: return
        if (h.cursorPos() == index || operations.changingSource) return
        if (target.source == snapshotSource()) {
            androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                restoreParameters(target)
                h.moveTo(index)
                histView = h.view
            }
        } else {
            val token = beginSource("正在恢复历史来源…") ?: return
            scope.launch {
                try {
                    val prepared = EditorSourceLoader.restore(repo, context, target.source)
                    installSource(prepared) {
                        restoreParameters(target)
                        h.moveTo(index)
                        histView = h.view
                    }
                    say("已恢复历史状态")
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    DebugLog.e("历史| 来源重建失败", e)
                    say("恢复历史来源失败，原来的编辑已保留", MessageLevel.Error)
                } finally {
                    operations.finish(token)
                }
            }
        }
    }

    fun undoEdit() { editHistory?.let { jumpToHistory(it.cursorPos() - 1) } }
    fun redoEdit() { editHistory?.let { jumpToHistory(it.cursorPos() + 1) } }

    // ---- 预设库（P2.14） ----

    /** 列表只读索引；缩略图由可见条目按需、有界缓存加载。 */
    fun refreshLibrary() {
        val revision = libraryRevision.incrementAndGet()
        val token = operations.begin(UiOperations.Kind.Library, "正在读取预设库…")
        scope.launch {
            try {
                val entries = withContext(Dispatchers.IO) { PresetStore.list(context) }
                if (libraryRevision.get() == revision) libraryEntries = entries
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                DebugLog.e("读取预设库失败", e)
                say("预设库读取失败，请重试", MessageLevel.Error)
            } finally {
                operations.finish(token)
            }
        }
    }

    fun applyLibraryEntry(e: PresetStore.Entry) {
        val token = beginSource("正在应用预设…") ?: return
        scope.launch {
            try {
                val prepared = EditorSourceLoader.library(repo, context, e)
                val recipe = prepared.np3
                val removing = recipe != null && session?.methodKind == "np3" &&
                    (sessionPresetId == e.id || (sessionPresetId == null && np3RecipeBase == recipe))
                if (removing) {
                    val plain = withContext(engineDispatcher) { repo.identitySession() }
                    installSource(PreparedSource(plain, EditSource(identity = true)))
                    say("已移除云创预设，仍可精修和保存")
                    pushHistory("移除云创预设")
                } else {
                    installSource(prepared, resetStrength = true) {
                        if (recipe != null) {
                            devValues = devValues + listOf("contrast", "highlights", "shadows",
                                "whites", "blacks", "saturation").associateWith {
                                com.colortrace.engine.DevelopSpec.BY_KEY[it]!!.def
                            }
                            devCurve = null
                        } else prepared.develop?.let { dev ->
                            developEnabled = dev.enabled
                            devValues = dev.values
                            devCurve = dev.curve
                        }
                    }
                    if (editHistory != null) pushHistory("应用预设「${e.name}」") else resetEditHistory()
                    say("已应用预设：${e.name}" + if (prepared.develop != null) "（含自定义参数）" else "")
                }
                showLibrary = false
                showSourceSheet = false
                showEdit = true
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (ex: Exception) {
                DebugLog.e("预设库应用失败", ex)
                say("预设应用失败，原来的编辑已保留", MessageLevel.Error)
            } finally {
                operations.finish(token)
            }
        }
    }

    fun deleteLibraryEntry(e: PresetStore.Entry) {
        val token = operations.begin(UiOperations.Kind.Library, "正在删除预设…")
        status = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { PresetStore.delete(context, e.id) }
                say("已删除预设：${e.name}")
                refreshLibrary()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (ex: Exception) {
                DebugLog.e("删除预设失败", ex)
                say("删除预设失败，请重试", MessageLevel.Error)
            } finally {
                operations.finish(token)
            }
        }
    }

    /** 存库命名对话框的默认名：方法档 + 时间（同名条目会覆盖更新）；
     *  云创会话默认用配方名——同名覆盖即「回写」原条目（M12d）。 */
    fun openSavePreset() {
        val s = session ?: return
        val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())
        val recipe = if (s.methodKind == "np3") np3Recipe else null
        presetNameInput = recipe?.name?.takeIf { it.isNotBlank() }
            ?: "${methodLabelOf(s.methodId)} $stamp"
        namingPreset = true
    }

    /**
     * 存库（P2.16 一次 fit 全算法存一档）：参考图会话**一次 fit 全部 3 档**写入
     * `methods` map——encoder plain + reinhard/ot 的 region 变体（⊇ plain，见
     * `EngineRepository.fitAllSamplePresets`）；分割只跑一次。应用时默认 encoder、
     * 编辑页方法 pill 可换档（无样片像素也成立）。
     * 云创会话（M12d 存库回写）：存**配方本身**（库内口径 = 裸配方，与 .np3 导入
     * 入库一致）；默认名 = 配方名 ⇒ 同名覆盖更新原条目。预设会话没有样片像素
     * （入口本就只对参考图/云创会话出现）——此分支为兜底语义。
     */
    fun commitSavePreset(name: String) {
        val s = session ?: return
        val sampleUri = sessionSampleUri
        val recipe = if (s.methodKind == "np3") np3Recipe else null
        // 风格层随档入库（2026-10-13）：追色参考图会话存档带顶层 `dev` 节 =
        // **存档时的精修状态**（enabled 开关 + 55 键参数表全量 + 追色曲线点集），
        // 应用条目时一并恢复。全量存表（非稀疏）——未来默认值变化仍能复现存档
        // 时的观感。云创配方自带风格、胶片感不进预设（既有拍板），都不进此节。
        val devNode = if (sampleUri != null) org.json.JSONObject()
            .put("developEnabled", developEnabled)
            .put("devValues", org.json.JSONObject().apply {
                for ((k, v) in devValues) put(k, v.toDouble())
            })
            .put("devCurvePts", devCurve?.let { c ->
                org.json.JSONArray(c.map { org.json.JSONArray(listOf(it.x, it.y)) })
            } ?: org.json.JSONObject.NULL)
        else null
        val thumbAtSave = sampleThumbPng
        val token = operations.begin(UiOperations.Kind.Library, "正在存入预设库…")
        status = null
        scope.launch {
            try {
                val methods: Map<String, JSONObject> = when {
                    recipe != null && sampleUri == null -> mapOf(
                        "np3" to com.colortrace.engine.np3.Np3Codec.toJson(recipe))
                    sampleUri != null -> {
                        val bmp = withContext(Dispatchers.IO) {
                            repo.decodeCapped(Uri.parse(sampleUri), EngineRepository.PROC_MAX)
                        }
                        withContext(engineDispatcher) {
                            repo.fitAllSamplePresets(bmp)
                                .mapValues { (_, ss) -> JSONObject(ss.toPresetJson()) }
                        }
                    }
                    else -> mapOf(s.methodKind to JSONObject(s.toPresetJson()))
                }
                val thumb = thumbAtSave ?: withContext(engineDispatcher) { repo.sampleThumbPng(s) }
                val entry = withContext(Dispatchers.IO) {
                    PresetStore.save(context, name, methods, thumb, devNode)
                }
                say(if (recipe != null && sampleUri == null)
                    "已存入预设库：$name（云创预设）"
                    else "已存入预设库：$name（${methods.size} 档 + 自定义参数）")
                DebugLog.i("预设库存档 id=${entry.id} name=$name kinds=${methods.keys} " +
                        "thumb=${thumb?.size ?: 0}B dev=${devNode != null} " +
                        "devKeys=${devNode?.optJSONObject("devValues")?.length() ?: 0} " +
                        "curvePts=${devNode?.optJSONArray("devCurvePts")?.length() ?: 0}")
                refreshLibrary()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (ex: Exception) {
                DebugLog.e("存入预设库失败", ex)
                say("存入预设库失败，请重试", MessageLevel.Error)
            } finally {
                operations.finish(token)
            }
        }
    }

    // ---- 选择器 ----
    val pickSample = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            val token = beginSource("正在解析参考图…")
            if (token != null) {
                val method = fitMethod
                val region = protect == ProtectMode.REGION
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            runCatching { context.contentResolver.takePersistableUriPermission(
                                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                                .onFailure { DebugLog.e("样片读取权限未能持久化", it) }
                        }
                        val prepared = EditorSourceLoader.sample(repo, uri.toString(), method, region)
                        installSource(prepared, resetStrength = true)
                        showSourceSheet = false
                        showEdit = true
                        say("参考图解析完成（${methodLabelOf(prepared.session.methodId)}）——加入照片开始追色")
                        resetEditHistory()
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        DebugLog.e("样片解析失败", e)
                        say("参考图解析失败，原来的编辑已保留，请换一张试试", MessageLevel.Error)
                    } finally {
                        operations.finish(token)
                    }
                }
            }
        }
    }

    val pickPreset = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            val token = operations.begin(UiOperations.Kind.Library, "正在导入预设…")
            status = null
            scope.launch {
                try {
                    val displayName = withContext(Dispatchers.IO) { displayNameOf(uri, context) } ?: "导入预设"
                    // 分流按**文件内容嗅探**（不依赖文件名——SAF 选择器给的显示名
                    // 可能无后缀）：NCP\0 = NP3 二进制；PK.. = ZIP（提示先解压）；
                    // 其余按文本（预设 JSON）
                    val text = withContext(Dispatchers.IO) {
                        val bytes = context.contentResolver.openInputStream(uri)
                            ?.use { it.readPresetBytes() }
                            ?: throw IllegalArgumentException("无法打开预设文件")
                        val isNp3 = bytes.size >= 4 &&
                                bytes[0] == 'N'.code.toByte() &&
                                bytes[1] == 'C'.code.toByte() &&
                                bytes[2] == 'P'.code.toByte() && bytes[3] == 0.toByte()
                        val isZip = bytes.size >= 2 &&
                                bytes[0] == 'P'.code.toByte() &&
                                bytes[1] == 'K'.code.toByte()
                        when {
                            isNp3 -> {
                                val recipe = com.colortrace.engine.np3.Np3Codec.parse(bytes)
                                org.json.JSONObject()
                                    .put("kind", "np3")
                                    .put("recipe",
                                         com.colortrace.engine.np3.Np3Codec.toJson(recipe))
                                    .toString()
                            }
                            isZip -> throw IllegalArgumentException(
                                "ZIP 压缩包须解压出里面的 .np3 文件再导入")
                            else -> String(bytes, Charsets.UTF_8)
                        }
                    }
                    // 统一解析（P2.17）：bundle（预设库导出文件）与单档预设 JSON 都吃。
                    // 校验在 parseImportableBundle 里做——本机不支持的档跳过并回报，
                    // 全部不可用才报错（不静默降级、不静默丢弃）
                    val imported = withContext(engineDispatcher) {
                        repo.parseImportableBundle(text, displayName
                            ?: "导入预设")
                    }
                    withContext(Dispatchers.IO) {
                        PresetStore.saveImported(context, imported)
                    }
                    say("已导入预设库：${imported.name}（${imported.methods.size} 档" +
                            (if (imported.skippedKinds.isEmpty()) ""
                             else "，跳过不支持的档：" +
                                     imported.skippedKinds.joinToString("、") { methodLabelOf(it) }) +
                            "）",
                        if (imported.skippedKinds.isEmpty()) MessageLevel.Info
                        else MessageLevel.Warning)
                    DebugLog.i("预设导入入库 $uri → ${imported.name} " +
                            "kinds=${imported.methods.keys} skipped=${imported.skippedKinds}")
                    // （2026-10-01 修）**导入只入库，不动当前会话**——此前这里写
                    // `sessionSourceName = imported.name`，会把正在编辑的预设会话的
                    // 来源名改成刚导入的那个文件名（来源面板与快照都跟着错标）。
                    refreshLibrary()
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    DebugLog.e("预设导入失败 $uri", e)
                    say(if (e is IllegalArgumentException && e.message != null)
                        "预设导入失败：${e.message}"
                    else "预设导入失败，文件可能已损坏", MessageLevel.Error)
                } finally {
                    operations.finish(token)
                }
            }
        }
    }
    // ---- 预设导出（P2.17）：库条目 → SAF CreateDocument 存 bundle JSON。
    //     文件 = PresetStore.load 的原样 bundle（全部档 + 样片缩略图），桌面端
    //     将来读 methods 子项即可复用同一份格式。 ----
    var pendingExportEntry by remember { mutableStateOf<PresetStore.Entry?>(null) }
    val exportPreset = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val e = pendingExportEntry
        pendingExportEntry = null
        if (uri != null && e != null) {
            val token = operations.begin(UiOperations.Kind.Library, "正在导出预设…")
            status = null
            scope.launch {
                try {
                    val bundleText = withContext(Dispatchers.IO) {
                        PresetStore.load(context, e.id)?.toString()
                            ?: throw IllegalArgumentException("条目 bundle 已不存在")
                    }
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)!!.use { os ->
                            os.write(bundleText.toByteArray(Charsets.UTF_8))
                            os.flush()
                        }
                    }
                    say("已导出预设：${e.name}")
                    DebugLog.i("预设导出 id=${e.id} name=${e.name} kinds=${e.methods} → $uri")
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    DebugLog.e("预设导出失败 ${e.id}", ex)
                    say("预设导出失败，请重试", MessageLevel.Error)
                } finally {
                    operations.finish(token)
                }
            }
        }
    }
    fun exportLibraryEntry(e: PresetStore.Entry) {
        // SAF 建议文件名：条目名不一定合法（/ \ : 等）——清洗后再拼扩展名
        val safe = e.name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "预设" }
        pendingExportEntry = e
        exportPreset.launch("$safe.colortrace.json")
    }
    val pickPhotos = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 30)
    ) { uris ->
        if (uris.isNotEmpty()) {
            val token = operations.begin(UiOperations.Kind.Decode, "正在加入照片…")
            status = null
            scope.launch {
                try {
                    // 去重：照片条的 key 用 uri，重复 uri 会让 LazyRow 抛
                    // "Key was already used" 崩溃（实测）；同一张图加两次也无意义
                    val existing = photos.map { it.uri }.toSet()
                    val fresh = uris.distinct().filter { it !in existing }
                    // 每张都持久化读权限：崩溃后重启，续传还要按 uri 重读原图
                    for (u in fresh) runCatching {
                        context.contentResolver.takePersistableUriPermission(
                            u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }.onFailure { DebugLog.e("照片 uri 权限持久化失败 $u", it) }
                    // uri 与缩略图绑成一项；解码失败的整项跳过（不留孤儿索引）
                    // 有界并发 3 路：单张缩略图目标只有 256px，串行导入 10 张要 1.5s 以上，
                    // 3 路把时间压到 0.6s 左右；限并发是防 decodeCapped 的中间图叠加
                    // （45MP 原图采样后仍有 ~1.4MP），无上限会随选片数量线性吃内存。
                    val gate = Semaphore(3)
                    val items = withContext(Dispatchers.IO) {
                        coroutineScope {
                            fresh.map { u ->
                                async {
                                    gate.withPermit {
                                        runCatching {
                                            PhotoItem(u, repo.decodeCapped(
                                                u, EngineRepository.THUMB_MAX))
                                        }.onFailure {
                                            DebugLog.e("缩略图解码失败 $u（该项已跳过）", it)
                                        }.getOrNull()
                                    }
                                }
                            }.awaitAll().filterNotNull()   // awaitAll 保序，照片条顺序不变
                        }
                    }
                    val latestUris = photos.mapTo(HashSet()) { it.uri }
                    val added = items.filter { it.uri !in latestUris }
                    val failed = fresh.size - items.size
                    if (added.isNotEmpty()) {
                        photos = photos + added
                        if (activeIndex < 0) activeIndex = 0
                    }
                    say(photoImportMessage(added.size, failed, uris.size - fresh.size + items.size - added.size),
                        if (failed == 0) MessageLevel.Info else if (added.isEmpty()) MessageLevel.Error else MessageLevel.Warning)
                    DebugLog.i("加入照片 请求=${uris.size} 去重后=${fresh.size} " +
                            "成功=${items.size}")
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    DebugLog.e("加入照片失败", e)
                    say("加入照片失败，请重试", MessageLevel.Error)
                } finally {
                    operations.finish(token)
                }
            }
        }
    }

    // ---- 联机拍摄（M11）：相机新片自动入列 ----
    // TetherService 后台下载完成 → FileProvider uri → 去重后 append 进照片列表；
    // 「拍完自动打开」开关开着就直接激活（Effect A/B 按当前会话出图 = 自动套用）。
    // 收图服务独立保存联机记录，冷启动无需重放旧的下载事件。
    val tetherState by TetherBus.state.collectAsState()
    val tetherAutoOpen by TetherBus.autoOpen.collectAsState()
    // 机型（多机型 A 层）：联机页的菜单路径/默认 IP/断线文案按它分派
    val tetherProfile by TetherBus.profile.collectAsState()
    // 联机断线提示（2026-10-14 用户点单）：照片自动进编辑页后用户多半不在联机
    // 页，状态迁走（Wi-Fi 断开/相机关闭/服务收尾）必须给 statusMsg 才看得见。
    // "会话中" = Connected **或 Downloading**（2026-10-14 修：下载中也是联机中——
    // 此前只认 Connected，连拍串行排队时每张开传的 Downloading 都被误报断开）。
    // 只在 会话中 → 非会话 的迁移提示；重连/首次进入不发。
    var lastTetherInSession by remember { mutableStateOf(false) }
    LaunchedEffect(tetherState) {
        val inSession = tetherState is TetherBus.State.Connected ||
                tetherState is TetherBus.State.Downloading ||
                (tetherState as? TetherBus.State.Connecting)?.recovering == true
        if (lastTetherInSession && !inSession) {
            // 断线提示给一步动作（措辞用户定稿，2026-10-20）
            say(if (tetherState is TetherBus.State.Failed)
                    "若连接断开，请重新打开相机 Wi-Fi" else "联机已断开",
                MessageLevel.Warning)
        }
        lastTetherInSession = inSession
    }
    LaunchedEffect(Unit) {
        com.colortrace.tether.AutoExport.results.collect { result ->
            when {
                !result.saved -> say("自动出片失败，请从原片手动导出", MessageLevel.Error)
                result.warning != null -> say("成品已保存，" + result.warning, MessageLevel.Warning)
                else -> say("已用「" + result.name + "」自动保存成品", MessageLevel.Success)
            }
        }
    }
    // 当前 URI 不变就复用预览；退到欢迎页或后台时暂停 UI 计算。
    var decodedUri by remember { mutableStateOf<Uri?>(null) }
    var originalPixels by remember { mutableStateOf(0 to 0) }
    var grainSize by remember { mutableStateOf(ExportSize.ORIGINAL) }
    LaunchedEffect(previewVisible, photos.getOrNull(activeIndex)?.uri) {
        if (!previewVisible) return@LaunchedEffect
        val item = photos.getOrNull(activeIndex) ?: return@LaunchedEffect
        if (decodedUri == item.uri && activeBitmap != null) return@LaunchedEffect
        val token = operations.begin(UiOperations.Kind.Decode, "正在读取照片…")
        activeBitmap = null
        beforeImg = null
        afterImg = null
        overlayImg = null
        try {
            val (bitmap, dimensions) = withContext(Dispatchers.IO) {
                var bounds = 0 to 0
                val decoded = repo.decodeCapped(item.uri, EngineRepository.PREVIEW_MAX) { w, h -> bounds = w to h }
                decoded to bounds
            }
            originalPixels = dimensions
            activeBitmap = bitmap
            beforeImg = bitmap.asImageBitmap()
            decodedUri = item.uri
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            DebugLog.e("照片打开失败", e)
            say((e as? ImageDecodeException)?.userMessage ?: "无法打开这张照片", MessageLevel.Error)
        } finally {
            operations.finish(token)
        }
    }

    var migration by remember { mutableStateOf<TiledPipeline.Migration?>(null) }
    var migrationKey by remember { mutableStateOf<Triple<Session, Bitmap, ProtectMode>?>(null) }
    val previewActive = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    val wantedMigration = remember { java.util.concurrent.atomic.AtomicReference<Triple<Session, Bitmap, ProtectMode>?>(null) }
    val wantedKey = if (previewVisible && session != null && activeBitmap != null)
        Triple(session!!, activeBitmap!!, protect) else null
    androidx.compose.runtime.SideEffect { wantedMigration.set(wantedKey) }

    LaunchedEffect(wantedKey) {
        val key = wantedKey ?: return@LaunchedEffect
        if (migrationKey == key && migration != null) return@LaunchedEffect
        delay(200)
        val token = operations.begin(UiOperations.Kind.Migration, "正在追色…")
        try {
            // Mat 分配仍一次完成；排队时已过时的请求跳过，完成后只发布当前代。
            withContext(engineDispatcher + NonCancellable) {
                if (!previewActive.get() || wantedMigration.get() != key)
                    throw kotlinx.coroutines.CancellationException("迁移请求已过时")
                val pipeline = TiledPipeline(key.first.model, repo.selfieNet)
                val built = pipeline.migrate(key.second, key.third, previewSegmentation)
                val noSkin = (built.tiled != null || built.skinMask != null) && pipeline.regionSkinPeak(built) < 0.1f
                withContext(Dispatchers.Main.immediate) {
                    if (previewActive.get() && wantedMigration.get() == key) {
                        val old = migration
                        migration = built
                        migrationKey = key
                        regionNoSkin = noSkin
                        EngineBox.releaseMigration(old)
                    } else EngineBox.releaseMigration(built)
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (wantedMigration.get() == key) {
                regionNoSkin = false
                DebugLog.e("迁移失败", e)
                say("追色失败，请重试", MessageLevel.Error)
            }
        } finally {
            operations.finish(token)
        }
    }

    fun currentAdjustments() = EditorAdjustments(strength, protect, protectStrength,
        developEnabled, devValues, filmValues, np3Recipe, devCurve)
    val adjustments = remember(strength, protect, protectStrength, developEnabled, devValues,
        filmValues, np3Recipe, devCurve) { currentAdjustments() }
    val renderRequests = remember { kotlinx.coroutines.flow.MutableStateFlow<PreviewRenderRequest?>(null) }
    var renderedRequest by remember { mutableStateOf<PreviewRenderRequest?>(null) }
    val grainTarget = if (originalPixels.first > 0)
        grainSize.dimensions(originalPixels.first, originalPixels.second) else originalPixels
    val smoothMasks = skinMasks?.takeIf { smoothEnabled && !faces.isNullOrEmpty() }
    LaunchedEffect(wantedKey, migration, migrationKey, adjustments, grainTarget, smoothMasks) {
        val key = wantedKey
        val m = migration
        renderRequests.value = if (key != null && migrationKey == key && m != null)
            PreviewRenderRequest(key.first, key.second, m, adjustments, grainTarget, smoothMasks) else null
    }
    LaunchedEffect(Unit) {
        var lastRenderAt = 0L
        renderRequests.collectLatest { request ->
            if (request == null) return@collectLatest
            val wait = 200L - (android.os.SystemClock.elapsedRealtime() - lastRenderAt)
            if (wait > 0) delay(wait)
            lastRenderAt = android.os.SystemClock.elapsedRealtime()
            val token = operations.begin(UiOperations.Kind.Render, "正在生成预览…")
            try {
                val params = request.adjustments
                val result = withContext(engineDispatcher) {
                    val renderScope = this
                    if (!previewActive.get() || migration !== request.migration ||
                        wantedMigration.get() != Triple(request.session, request.bitmap, params.mode))
                        throw kotlinx.coroutines.CancellationException("出图请求已过时")
                    TiledPipeline(request.session.model, repo.selfieNet) { mat, film ->
                        com.colortrace.engine.FilmLayer.applyPreview(mat, film,
                            maxOf(mat.cols(), request.grainTarget.first), maxOf(mat.rows(), request.grainTarget.second))
                    }.renderResult(
                        request.migration, params.strength, params.develop, params.protectStrength,
                        params.film, np3 = params.np3, np3Strength = params.strength,
                        devCurve = params.activeCurve,
                        smoothing = request.masks?.let { SkinSmoothing(it, SkinSmoothing.amount(params.develop)) },
                        isCancelled = { !renderScope.isActive })
                }
                if (showEdit && foreground && request.session === session && request.bitmap === activeBitmap &&
                    migration === request.migration && params == currentAdjustments() &&
                    request == renderRequests.value) {
                    afterImg = result.bitmap.asImageBitmap()
                    renderedRequest = request
                    if (!result.filmApplied) say("胶片效果应用失败，详见运行日志", MessageLevel.Warning)
                } else result.bitmap.recycle()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                DebugLog.e("出图失败", e)
                say("追色失败，请重试", MessageLevel.Error)
            } finally {
                operations.finish(token)
            }
        }
    }

    LaunchedEffect(previewVisible, wantedKey, showMask, migration, migrationKey, protectStrength, protect) {
        val m = migration
        val key = migrationKey
        if (!previewVisible || !showMask || m == null || key == null || key != wantedKey || protect == ProtectMode.OFF) {
            overlayImg = null
            return@LaunchedEffect
        }
        val amount = protectStrength
        try {
            val mask = withContext(engineDispatcher + NonCancellable) {
                if (wantedMigration.get() != key || migration !== m)
                    throw kotlinx.coroutines.CancellationException("保护区域请求已过时")
                TiledPipeline(key.first.model, repo.selfieNet).protectionMask(m, amount)
            }
            val image = withContext(Dispatchers.Default) { protectionOverlayBitmap(mask, m.w, m.h) }
            if (showMask && migration === m && protectStrength == amount && wantedMigration.get() == key)
                overlayImg = image.asImageBitmap()
            else image.recycle()
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            overlayImg = null
            DebugLog.e("保护区域显示失败", e)
            say("保护区域暂时无法显示，照片效果不受影响", MessageLevel.Warning)
        }
    }

    fun switchPresetVariant(newMethod: String, json: String) {
        val source = snapshotSource().copy(presetJson = json)
        val token = beginSource("正在切换到 ${methodLabelOf(newMethod)}…") ?: return
        scope.launch {
            try {
                val prepared = EditorSourceLoader.restore(repo, context, source)
                installSource(prepared, resetStrength = true)
                pushHistory("切换到${methodLabelOf(newMethod)}")
                say("已切换到 ${methodLabelOf(newMethod)}，正在重新追色")
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                DebugLog.e("切换预设档失败", e)
                say("切换方法失败，原来的编辑已保留", MessageLevel.Error)
            } finally {
                operations.finish(token)
            }
        }
    }

    fun switchMethod(newMethod: String) {
        if (newMethod == session?.methodId) return
        val uri = sessionSampleUri
        if (uri == null) {
            session?.bundleVariants?.get(newMethod)?.let { switchPresetVariant(newMethod, it) }
            return
        }
        val region = protect == ProtectMode.REGION
        val token = beginSource("正在切换到 ${methodLabelOf(newMethod)}…") ?: return
        scope.launch {
            try {
                val prepared = EditorSourceLoader.sample(repo, uri, newMethod, region)
                installSource(prepared, resetStrength = true)
                pushHistory("切换到${methodLabelOf(newMethod)}")
                say("已切换到 ${methodLabelOf(newMethod)}，正在重新追色")
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                DebugLog.e("切换方法失败", e)
                say("切换方法失败，原来的编辑已保留", MessageLevel.Error)
            } finally {
                operations.finish(token)
            }
        }
    }

    fun applyProtectMode(mode: ProtectMode) {
        if (operations.changingSource || mode == protect) return
        val s = session ?: return
        val sampleUri = sessionSampleUri
        if (mode == ProtectMode.REGION && !supportsRegion(s) && sampleUri == null) {
            say("当前预设不含分区数据，无法启用分区保护", MessageLevel.Warning)
            return
        }
        if (mode != ProtectMode.REGION || supportsRegion(s) || sampleUri == null) {
            protect = mode
            if (mode == ProtectMode.OFF) showMask = false
            pushHistory()
            return
        }
        val token = beginSource("正在建立分区…") ?: return
        scope.launch {
            try {
                val prepared = EditorSourceLoader.sample(repo, sampleUri, s.methodId, true)
                installSource(prepared) { protect = mode }
                pushHistory("启用分区保护")
                say("已启用分区保护")
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                DebugLog.e("分区升档失败", e)
                say("分区保护启用失败，原设置已保留", MessageLevel.Error)
            } finally {
                operations.finish(token)
            }
        }
    }

    // ---- 删除照片（照片条 × 按钮） ----
    fun removePhoto(index: Int) {
        if (index !in photos.indices) return
        val removingActive = index == activeIndex
        val next = photos.toMutableList().also { it.removeAt(index) }
        photos = next
        when {
            next.isEmpty() -> {
                activeIndex = -1
                activeBitmap = null
                beforeImg = null
                afterImg = null
                overlayImg = null
                EngineBox.releaseMigration(migration)
                migration = null
                migrationKey = null
            }
            removingActive -> {
                // 删的是当前项 → 落到相邻项（索引与画布状态由上面那个 Effect 重建）
                activeIndex = index.coerceAtMost(next.size - 1)
                activeBitmap = null
                beforeImg = null
                afterImg = null
                overlayImg = null
                EngineBox.releaseMigration(migration)
                migration = null
                migrationKey = null
            }
            index < activeIndex -> activeIndex -= 1     // 前面的项被删，索引前移
        }
        say("已移除 1 张，还剩 ${next.size} 张")
        DebugLog.i("移除照片 index=$index 剩=${next.size} activeIndex=$activeIndex")
    }

    // 离开组合（Activity 销毁）时释放迁移缓存的原生内存
    DisposableEffect(Unit) {
        onDispose {
            previewActive.set(false)
            wantedMigration.set(null)
            EngineBox.releaseMigration(migration)
            migration = null
            migrationKey = null
        }
    }

    // ---- 保存（分辨率：原始尺寸 或 预压缩短边 1920；原图解码 → 分块处理 → 相册） ----
    // 分享入口已按用户反馈取消（2026-09-29）：只保留"保存到相册"
    // P2.21：多一档"预压缩"（[ExportSize.SOCIAL]）——缩放在**解码**这一步做，
    // 与批量导出同一入口 [EngineRepository.decodeForExport]（见 BatchCore 里的等价性说明）
    var grainProof by remember { mutableStateOf<TiledPipeline.JpegExport?>(null) }
    if (showEdit) grainProof?.let { proof ->
        com.colortrace.poc.ui.GrainProofDialog(proof) { grainProof = null }
    }
    LaunchedEffect(showEdit) { if (!showEdit) grainProof = null }
    fun saveResult(size: ExportSize, inspect: Boolean = false) {
        val item = photos.getOrNull(activeIndex) ?: return
        val s = session ?: return
        if (operations.has(UiOperations.Kind.Save) || operations.changingSource || BatchBus.state.value?.running == true) return
        val request = SaveRequest.capture(s, item.uri, size, currentAdjustments())
        val captureBase = item.uri.takeIf { it.authority == "com.colortrace.poc.fileprovider" }
            ?.lastPathSegment?.takeIf { it.endsWith("_原片.jpg") }?.removeSuffix("_原片.jpg")
        val captureStyle = sessionSourceName?.removePrefix("NP3 · ")?.takeIf { sessionPresetId != null }
            ?: if (request.adjustments.np3 != null) request.adjustments.np3.name else "精修"
        val capturedMasks = smoothMasks?.takeIf { decodedUri == request.uri }
        val token = operations.begin(UiOperations.Kind.Save, "正在读取照片…")
        status = null
        scope.launch {
            try {
                val p = request.adjustments
                val (ex, notice) = renderPhoto(repo, request, capturedMasks) { d, n ->
                    scope.launch(Dispatchers.Main.immediate) {
                        operations.progress(token, (if (inspect) "正在生成局部预览 " else "正在导出 ") +
                            "${if (n > 0) d * 100 / n else 0}%")
                    }
                }
                if (inspect) {
                    if (!ex.filmApplied) say("颗粒预览生成失败", MessageLevel.Warning)
                    else if (showEdit && request.uri == photos.getOrNull(activeIndex)?.uri &&
                        request.session === session && p == currentAdjustments() && size == grainSize)
                        grainProof = ex
                    return@launch
                }
                val saved = withContext(Dispatchers.IO) {
                    val title = captureBase?.let {
                        com.colortrace.tether.CaptureNames.availableOutput(context, it, captureStyle)
                    } ?: "colortrace_${System.currentTimeMillis()}"
                    repo.saveJpegBytes(ex.bytes, title)
                } ?: throw IllegalStateException("无法创建输出文件")
                var message = if (saved.second) "已保存到相册（${ex.w}×${ex.h}）"
                    else "已保存到应用目录（${ex.w}×${ex.h}）"
                if (!ex.filmApplied) message += "；胶片效果应用失败，详见运行日志"
                notice?.let { message += "；$it" }
                say(message, if (ex.filmApplied && notice == null) MessageLevel.Info else MessageLevel.Warning)
                DebugLog.i("保存完成 ${ex.w}x${ex.h} 导出=${request.size.label} mode=${p.mode} " +
                    "protect=${p.protectStrength} s=${p.strength} dev=${p.develop != null} 相册=${saved.second}")
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                DebugLog.e("保存失败", e)
                say(if (inspect) "局部预览生成失败，请重试" else "保存失败，请重试或检查存储空间", MessageLevel.Error)
            } finally {
                operations.finish(token)
            }
        }
    }

    // ---- 批量导出：P2.18 起执行权在 BatchExportService（前台服务）——
    // 切后台照常跑、通知栏进度；这里只写快照 + 启动服务 + 订阅进度。 ----

    // API 33+ 需要 POST_NOTIFICATIONS 运行时授权才能显示进度通知；
    // 拒绝也不拦截——服务照跑，进度回 App 内看（BatchBus）。
    // （声明在 exportAll 之前——Kotlin 局部声明必须先声明后使用。）
    fun launchPreparedBatch() {
        try {
            BatchExportService.start(context)
        } catch (e: Exception) {
            DebugLog.e("启动批量服务失败", e)
            BatchBus.startFailed("批量导出启动失败，请重试")
        }
    }
    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            DebugLog.i("通知权限被拒——批量照跑，进度仅在 App 内显示")
            // 文案规范：拒绝后要给用户一句说明，否则"切后台看不到进度"没有任何解释
            say("未开启通知权限：通知栏无进度提示",
                MessageLevel.Warning)
        }
        launchPreparedBatch()
    }

    fun startBatchService() {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchPreparedBatch()
        }
    }

    /** 批量导出确认卡（2026-10-12 UI 评审建议③，防呆）：点批量先弹来源/参数
     *  摘要再开跑——真机实测踩过"以为在云创会话批量，实际会话已被应用预设
     *  切到追色"，批量如实按当时状态出图，用户事后才发现。数据全部现取。 */
    var pendingBatchSize by remember { mutableStateOf<ExportSize?>(null) }

    /** 用户点「批量导出全部」：把**当前参数 + 会话来源 + 导出尺寸**快照落盘，交给前台
     *  服务跑（服务按快照自举重建会话——等价性已被强杀 E2E 的 MD5 复现证明）。 */
    fun exportAll(size: ExportSize) {
        val s = session
        if (s == null || photos.isEmpty() || operations.changingSource) return
        // 已有批量在后台跑时禁止再发：快照文件是单槽，覆盖会毁掉在跑批量的续传标记
        if (BatchBus.state.value?.running == true) {
            say("已有批量导出正在进行", MessageLevel.Warning)
            return
        }
        val params = currentAdjustments().frozen()
        val job = BatchResumeStore.BatchJob(
            sampleUri = sessionSampleUri,
            presetJson = sessionPresetJson,
            mode = params.mode.name,
            strength = params.strength,
            protectStrength = params.protectStrength,
            developEnabled = params.developEnabled,
            devValues = params.devValues,
            uris = photos.map { it.uri.toString() },
            method = if (sessionPresetJson == null) fitMethod else "encoder",
            done = emptySet(),
            shortSide = size.shortSide,
            filmValues = params.filmValues,
            identity = s.identityOnly,
            np3Json = params.np3?.let {
                com.colortrace.engine.np3.Np3Codec.toJson(it).toString() },
            devCurvePts = params.activeCurve?.map { listOf(it.x, it.y) })
        if (!BatchBus.reserve(job)) return
        status = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { BatchResumeStore.save(context, job) }
                startBatchService()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                BatchBus.startFailed("批量导出尚未开始，下次可继续")
                throw ce
            } catch (e: Exception) {
                DebugLog.e("准备批量任务失败", e)
                BatchBus.startFailed("批量导出启动失败，请重试或检查存储空间")
            }
        }
    }

    // ---- 断点续传：启动时查状态文件，有未完成的批量就询问（P2.10） ----
    var resumeJob by remember { mutableStateOf<BatchResumeStore.BatchJob?>(null) }
    LaunchedEffect(Unit) {
        val job = withContext(Dispatchers.IO) { BatchResumeStore.load(context) }
        resumeJob = job?.takeIf { it.pending.isNotEmpty() && BatchBus.state.value?.running != true }
    }

    // 批量独立持有运行状态；预览/解码的完成不会覆盖它。
    LaunchedEffect(Unit) {
        BatchBus.state.collect { st ->
            if (st == null) return@collect
            if (st.running) resumeJob = null
            else say(st.text, if (st.hasFailures) MessageLevel.Warning else MessageLevel.Info)
        }
    }

    fun resumeBatch(job: BatchResumeStore.BatchJob) {
        if (!BatchBus.reserve(job)) {
            say("已有批量导出正在进行", MessageLevel.Warning)
            return
        }
        resumeJob = null
        scope.launch {
            try {
                val current = withContext(Dispatchers.IO) { BatchResumeStore.load(context) }
                check(current?.jobId == job.jobId) { "续传任务已变化" }
                startBatchService()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                BatchBus.startFailed("批量导出尚未开始，下次可继续")
                throw ce
            } catch (e: Exception) {
                DebugLog.e("启动续传失败", e)
                BatchBus.startFailed("续传启动失败，请重试")
            }
        }
    }

    fun discardBatch(job: BatchResumeStore.BatchJob) {
        scope.launch {
            try {
                val discarded = withContext(Dispatchers.IO) { BatchResumeStore.discardInactive(context, job.jobId) }
                resumeJob = null
                if (!discarded && BatchBus.state.value?.running == true)
                    say("批量仍在进行，已保留续传记录", MessageLevel.Warning)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                DebugLog.e("放弃续传失败", e)
                say("暂时无法更新续传记录，请重试", MessageLevel.Error)
            }
        }
    }



    // ---- 会话快照（P2.20）：覆盖安装 / 被杀 / 系统回收后「继续上次编辑」 ----
    // 写：来源 + 照片条 + 全部参数，防抖落盘（见下方 Effect）。
    // 读：**不在启动路径上重建**——refit 与首次选图同价（1~2s），压在冷启动里
    //     等于每次打开都白付一次；改为欢迎屏一张卡片，用户点一下才重建。
    var tetherId by remember { mutableStateOf<String?>(null) }
    var received by remember { mutableStateOf(0L) }
    var otherSnapshot by remember { mutableStateOf<SessionSnapshotStore.Snapshot?>(null) }
    var resumeSnapshot by remember { mutableStateOf<SessionSnapshotStore.Snapshot?>(null) }
    LaunchedEffect(showEdit, showTether, tetherId) {
        if (!showEdit && !showTether) {
            val inMemory = session != null
            val current = tetherId
            val (latest, other) = withContext(Dispatchers.IO) {
                val last = SessionSnapshotStore.latest(context)
                val tether = if (inMemory) current != null else last?.tetherId != null
                last to SessionSnapshotStore.load(context, !tether)
            }
            resumeSnapshot = latest
            otherSnapshot = other
        }
    }

    /** 库条目的全部档（methodId → 预设 JSON），与 [applyLibraryEntry] 同一构造——
     *  实现挪到 [SessionRestore.variantsOf]（会话恢复与库应用共用一份）。 */
    suspend fun variantsOfEntry(id: String?): Map<String, String> =
        SessionRestore.variantsOf(context, id)

    suspend fun restoreSnapshot(snap: SessionSnapshotStore.Snapshot, open: Boolean): SessionRestore.Result {
        val r = SessionRestore.rebuild(repo, context, snap, Dispatchers.IO, engineDispatcher)
        val thumb = withContext(Dispatchers.IO) { r.presetId?.let { PresetStore.thumbBitmap(context, it) } }
        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
            session = r.session
            sessionSampleUri = r.sampleUri
            sessionPresetJson = r.presetJson
            sessionPresetId = r.presetId
            sessionSourceName = r.presetName
            sampleThumbPng = r.sampleThumbPng
            presetThumbBmp = thumb?.asImageBitmap()
            protect = runCatching { ProtectMode.valueOf(snap.protect) }.getOrDefault(ProtectMode.OFF)
            if (protect == ProtectMode.REGION && !supportsRegion(r.session)) protect = ProtectMode.OFF
            strength = snap.strength
            protectStrength = snap.protectStrength
            developEnabled = snap.developEnabled
            devValues = com.colortrace.engine.DevelopSpec.clamp(snap.devValues)
            filmValues = com.colortrace.engine.FilmLayer.normalize(snap.filmValues)
            np3Recipe = r.np3Recipe
            np3RecipeBase = r.np3Base ?: r.np3Recipe
            devCurve = r.devCurve
            if (r.session.methodId in listOf("encoder", "reinhard", "ot")) fitMethod = r.session.methodId
            photos = r.photos.map { PhotoItem(it.first, it.second) }
            activeIndex = r.activeIndex
            tetherId = snap.tetherId
            received = snap.received
            if (open) showEdit = true
            resetEditHistory()
        }
        return r
    }

    /** 用户点「继续上次编辑」：会话还在内存（只是退回欢迎屏）就直接回编辑页；
     *  否则按快照自举——参考图重解码 + refit，或预设重载（变体档随条目带回）。
     *  重建主体在 [SessionRestore.rebuild]（可被插桩测试直接驱动）。 */
    fun resumeLastSession(other: Boolean = false) {
        if (!other && session != null) { showEdit = true; return }
        val snap = (if (other) otherSnapshot else resumeSnapshot) ?: return
        val token = beginSource("正在恢复上次编辑…") ?: return
        scope.launch {
            try {
                val r = restoreSnapshot(snap, true)
                say("已恢复上次编辑（${r.photos.size} 张照片" +
                    (if (r.skippedPhotos > 0) "，另跳过 ${r.skippedPhotos} 张不可读原图" else "") + "）",
                    if (r.skippedPhotos > 0) MessageLevel.Warning else MessageLevel.Info)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                DebugLog.e("恢复上次会话失败（保留快照供重试）", e)
                say("上次的编辑暂时无法恢复，请重试或重新选择参考图", MessageLevel.Error)
            } finally {
                operations.finish(token)
            }
        }
    }

    LaunchedEffect(Unit) {
        TetherBus.downloads.collect { df ->
            val file = df.file
            val uri = runCatching {
                FileProvider.getUriForFile(
                    context, "com.colortrace.poc.fileprovider", file)
            }.getOrElse {
                DebugLog.e("tether| FileProvider uri 构建失败 ${file.name}", it)
                say("收到的联机照片无法加入，请在联机页重试", MessageLevel.Error)
                return@collect
            }
            val snap = df.snapshot
            if (snap != null && snap.tetherId == tetherId && snap.received <= received) return@collect
            val token = operations.begin(UiOperations.Kind.Decode, "正在加入联机照片…")
            try {
                if (session == null && snap != null) {
                    // 首张直接建立原图精修会话；若 Activity 曾退出，同批次旧图也一并恢复。
                    restoreSnapshot(snap, false)
                } else {
                    if (photos.none { it.uri == uri }) {
                        val thumb = withContext(Dispatchers.IO) {
                            repo.decodeCapped(uri, EngineRepository.THUMB_MAX)
                        }
                        photos = photos + PhotoItem(uri, thumb)
                    }
                    if (session == null) {
                        val plain = withContext(engineDispatcher) { repo.identitySession() }
                        installSource(PreparedSource(plain, EditSource(identity = true)))
                        resetEditHistory()
                    }
                    tetherId = snap?.tetherId ?: tetherId
                    received = snap?.received ?: received
                }
                // 连拍排队提示（2026-10-14 二修文案）：传输是串行的（5~8s/张），
                // 只报"收到 X"会让用户以为传完了——余量一起给
                say("联机收到 ${file.name}" +
                        if (df.pending > 0) "（还有 ${df.pending} 张待传）" else "")
                DebugLog.i("tether| 照片入列 ${file.name}（共 ${photos.size} 张）")
                if (df.autoOpen || !showEdit || activeIndex !in photos.indices)
                    activeIndex = photos.indexOfFirst { it.uri == uri }.takeIf { it >= 0 } ?: activeIndex
                if (snap == null) say("联机编辑记录暂时无法保存", MessageLevel.Warning)
                if (df.autoOpen) {
                    showTether = false
                    showEdit = true
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                DebugLog.e("tether| 缩略图解码失败 ${file.name}（该项已跳过）", e)
                say("收到的联机照片无法读取，未加入编辑列表", MessageLevel.Error)
            } finally {
                operations.finish(token)
            }
        }
    }

    /** 快照落盘 Effect：来源/照片/参数任一变化 → 防抖 0.6s 后原子写。
     *  只在**有会话**时写（没有会话就没有可恢复的现场，别留空壳让欢迎屏多问一句）；
     *  防抖的意义与 Effect A/B 同款：拖强度/精修滑杆期间不写盘，停手才写。
     *  uri 列表 remember(photos)——AppRoot 每次重组都会跑到这里，别每帧重建列表。 */
    val snapshotPhotoUris = remember(photos) { photos.map { it.uri.toString() } }
    val snapshotVersion = remember { java.util.concurrent.atomic.AtomicLong() }
    DisposableEffect(snapshotVersion) {
        onDispose { snapshotVersion.incrementAndGet() }
    }
    LaunchedEffect(session, tetherId, received, sessionSampleUri, sessionPresetJson, sessionPresetId,
                   sessionSourceName, fitMethod, snapshotPhotoUris, activeIndex,
                   strength, protect, protectStrength, developEnabled, devValues,
                   filmValues, np3Recipe, np3RecipeBase, devCurve) {
        val version = snapshotVersion.incrementAndGet()
        val s = session ?: return@LaunchedEffect
        delay(600)
        val snap = SessionSnapshotStore.Snapshot(
            sampleUri = sessionSampleUri,
            presetId = sessionPresetId,
            presetName = sessionSourceName,
            presetJson = sessionPresetJson,
            method = s.methodId,
            identity = s.identityOnly,
            tetherId = tetherId, received = received,
            photoUris = snapshotPhotoUris,
            activeIndex = activeIndex,
            strength = strength,
            protect = protect.name,
            protectStrength = protectStrength,
            developEnabled = developEnabled,
            devValues = devValues,
            filmValues = filmValues,
            // 云创会话（M12g）：来源三选一的第三条——配方/基线原样落盘，
            // 进程死亡恢复不丢风格与已调参数（互斥：追色会话两字段为 null）
            np3Json = np3Recipe?.let {
                com.colortrace.engine.np3.Np3Codec.toJson(it).toString() },
            np3BaseJson = np3RecipeBase?.let {
                com.colortrace.engine.np3.Np3Codec.toJson(it).toString() },
            // M14c：追色曲线控制点（云创会话恒 null——曲线走 recipe）
            devCurvePts = if (s.methodKind == "np3") null
                          else devCurve?.map { listOf(it.x, it.y) },
        )
        try {
            val saved = withContext(Dispatchers.IO) {
                SessionSnapshotStore.saveIfCurrent(context, snap) { snapshotVersion.get() == version }
            }
            if (!saved) return@LaunchedEffect
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            DebugLog.e("保存编辑记录失败", e)
            say("编辑记录暂时无法保存，请检查存储空间", MessageLevel.Warning)
            return@LaunchedEffect
        }
        // 会话回收：快照是"在用清单"的唯一权威——写盘后顺手清掉不再被引用的
        // 私有原图（相册里已有副本的才删，见 TetherStore.reconcileSession）
        withContext(Dispatchers.IO) {
            if (snapshotVersion.get() == version)
                runCatching { TetherStore.reconcileSession(context, snap.photoUris) }
        }
        DebugLog.i("会话快照已更新 method=${snap.method} 照片=${snap.photoUris.size} " +
                "protect=${snap.protect} np3=${snap.np3Json != null}")
    }

    // 编辑页的"当前方法/是否支持分区保护"以**会话**为准（P2.14：从预设库或文件
    // 载入的会话，其方法档可能与欢迎屏上的选择不同——按 fitMethod 显示会错标）
    val sessionMethodId = session?.methodId ?: fitMethod
    // 云创会话（M12e）：参数面板/风格强度/隐藏保护块共用这一个判定
    val sessionIsNp3 = session?.methodKind == "np3"
    val np3Adjusted = np3Recipe != null && np3Recipe != np3RecipeBase
    // 方法 pill（P2.16）：设备端 fit 会话可换（refit）；预设会话条目带多档也可换
    //（从条目取档载入）；单档预设条目保持置灰。下拉只列**可用**档。
    val canSwitchMethod = sessionSampleUri != null || (session?.bundleVariants?.size ?: 0) > 1
    val methodOptions: List<String> =
        session?.bundleVariants?.keys?.toList()
            ?.takeIf { it.isNotEmpty() && sessionSampleUri == null }
        ?: listOf("encoder", "reinhard", "ot")
    // 设备端 fit 会话（有样片像素）即使当前是 plain 统计档也可「分区保护」——切过去会
    // 按同张样片现场升档（applyProtectMode）；预设会话则只有本身就带分区数据才放行
    val sessionSupportsRegion = supportsRegion(session) || sessionSampleUri != null
    val sourceIsReference = sessionSampleUri != null
    // 来源面板的细节行：参考图 → 方法档；预设 → 条目名（导入/应用时记下）
    val sourceDetail = if (sourceIsReference)
        "${methodLabelOf(sessionMethodId)} · 参考图已解析"
    else if (session?.identityOnly == true) "仅精修与胶片效果"
    else (sessionSourceName ?: "桌面预设")
    val sourceLabel = if (sourceIsReference) "参考图" else if (session?.identityOnly == true) "原图" else "预设"
    // 来源缩略（来源面板显示用）：参考图 = 样片缩略；预设 = 库条目 sampleThumb
    // （2026-10-01 用户点单，与预设库列表同图）
    val sourceThumbImg: ImageBitmap? = remember(sampleThumbPng, presetThumbBmp) {
        sampleThumbPng?.let { b ->
            android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap()
        } ?: presetThumbBmp
    }
    // 欢迎屏「继续上次编辑」卡片（P2.20）：会话还在内存时按**当前**状态显示
    // （点一下直接回编辑页，不重建）；只剩快照时按快照内容显示，让用户知道
    // 自己要恢复的是什么（方法档 · 保护档 · 照片数）。null = 无可恢复的现场。
    val resumeDetail: String? = when {
        session != null && tetherId != null -> "联机拍摄 · ${photos.size} 张照片"
        session == null && resumeSnapshot?.tetherId != null -> "联机拍摄 · ${resumeSnapshot!!.photoUris.size} 张照片"
        session != null ->
            "${methodLabelOf(sessionMethodId)} · ${protect.label} · ${photos.size} 张照片"
        resumeSnapshot != null -> {
            val snap = resumeSnapshot!!
            "${methodLabelOf(snap.method)} · ${protectModeLabelOf(snap.protect)} · " +
                    "${snap.photoUris.size} 张照片"
        }
        else -> null
    }

    // 照片条入参（2026-10-21 性能）：`map { asImageBitmap() }` / `map { uri }` 写在
    // 组合里会**每次重组都跑一遍**——而拖动滑杆期间 AppRoot 每帧都重组，等于每帧
    // 新建 N 个位图包装与一个 keys 列表。按列表身份 memo 一次即可。
    val photoThumbs: List<ImageBitmap> =
        remember(photos) { photos.map { it.thumb.asImageBitmap() } }
    val photoUriKeys: List<Uri> = remember(photos) { photos.map { it.uri } }

    // 系统返回键（2026-10-21 UI 评审 P0-1）：此前全项目**没有接管**——编辑页 /
    // 联机页按返回键会直接 finish() 退出 App，而不是回到欢迎屏。
    // 弹层（ModalBottomSheet / AlertDialog / DropdownMenu）自带返回处理，且注册
    // 时间晚于这里（组合顺序在后）⇒ 优先级更高，不需要在这里重复判断。
    BackHandler(enabled = showEdit || showTether) {
        when {
            showEdit -> showEdit = false      // 编辑 → 欢迎屏（会话仍在内存，可继续）
            showTether -> showTether = false
        }
    }

    // 三屏：0 欢迎 / 1 联机拍摄 / 2 编辑（M11 加入联机屏）
    AnimatedContent(
        targetState = if (showEdit) 2 else if (showTether) 1 else 0,
        transitionSpec = { pageTransition(targetState > initialState) },
        label = "screens",
    ) { screen -> when (screen) {
        2 -> EditScreen(
                before = beforeImg,
                after = afterImg,
                overlay = if (showMask) overlayImg else null,
                skinOverlay = skinOverlay,
                skinEnabled = skinEnabled,
                skinStatus = when {
                    !needsMasks -> null
                    smoothEnabled && (skinError || faceError) -> "定位失败，磨皮未生效"
                    smoothEnabled && skinMasks == null -> "正在分析皮肤…"
                    smoothEnabled && smoothMasks == null -> "未检测到人脸，磨皮未生效"
                    smoothEnabled && smoothMasks?.notice != null -> smoothMasks.notice
                    !skinEnabled -> null
                    skinError -> "蒙版不可用，请关闭后重试"
                    skinOverlay == null -> "正在生成人像蒙版…"
                    faceError -> "人脸定位不可用，当前仅显示语义分割"
                    faces.isNullOrEmpty() -> "未检测到人脸，仅显示语义分割"
                    skinMasks?.notice != null -> skinMasks?.notice
                    else -> null
                },
                onSkinEnabled = {
                    skinEnabled = it
                    if (it) showMask = false
                },
                faces = if (showFaces) faces.orEmpty() else emptyList(),
                showFaces = showFaces,
                faceStatus = when {
                    !showFaces -> null
                    faceError -> "定位失败，可关闭后重试"
                    faces == null -> "正在定位…"
                    faces.isNullOrEmpty() -> "未检测到人脸"
                    else -> "检测到 ${faces?.size} 张人脸 · 仅预览"
                },
                onShowFaces = { showFaces = it },
                busy = busy,
                controlsLocked = operations.changingSource,
                strength = strength,
                protect = protect,
                protectStrength = protectStrength,
                method = sessionMethodId,
                methodOptions = methodOptions,
                canSwitchMethod = canSwitchMethod,
                regionSupported = sessionSupportsRegion,
                showMask = showMask,
                regionNoSkin = regionNoSkin,
                photos = photoThumbs,
                photoKeys = photoUriKeys,
                activeIndex = activeIndex,
                status = visibleStatus,
                onDismissMessage = { dismissMessage() },
                busyText = exportText.ifEmpty { "正在追色…" },
                developEnabled = developEnabled,
                devValues = devValues,
                onDevelopToggle = { if (!operations.changingSource) developEnabled = it },
                onDevelopValue = { key, v ->
                    // 拖滑杆即视为要用精调：总开关没开就自动打开
                    //（旧设计开关关着滑杆只改值不生效——用户拖了没反应会困惑）
                    if (!operations.changingSource) {
                        devValues = devValues + (key to v)
                        if (!developEnabled) developEnabled = true
                    }
                },
                filmValues = filmValues,
                onFilmChange = { patch -> if (!operations.changingSource) filmValues = filmValues + patch },
                grainSize = grainSize,
                onGrainSize = { grainSize = it },
                onGrainProof = { saveResult(grainSize, inspect = true) },
                isNp3 = sessionIsNp3,
                np3Recipe = np3Recipe,
                np3Baseline = np3RecipeBase,
                onNp3Change = { if (!operations.changingSource && session?.methodKind == "np3") np3Recipe = it },
                onNp3Reset = {
                    // 2026-10-11 用户定稿：「重置参数」**保留曲线**（曲线的重置
                    // 入口在曲线弹窗的「重置曲线」），其余参数回预设原生
                    np3RecipeBase?.let {
                        np3Recipe = recipeResetParamsKeepCurve(np3Recipe, it)
                    }
                },
                devCurve = devCurve,
                onDevCurve = { pts ->
                    // 2026-10-12 修：这里**不能** pushHistory——曲线拖动 onDrag
                    // 每帧回调 onPoints，此前每帧入栈一步（真机日志连续 12 步
                    // "追色曲线 调整"）。历史步骤由拖动结束的 onFinished =
                    // onHistoryCheckpoint 统一入栈；单击加点/双击删点/重置等
                    // 离散操作同样带 onFinished，覆盖无遗漏。
                    if (!operations.changingSource) devCurve = pts
                },
                onHistoryCheckpoint = { pushHistory() },
                canUndo = histView.canUndo,
                canRedo = histView.canRedo,
                onUndo = { undoEdit() },
                onRedo = { redoEdit() },
                historyLabels = histView.labels,
                historyCursor = histView.cursor,
                onJumpHistory = { jumpToHistory(it) },
                canSave = afterImg != null && renderedRequest?.let {
                    it.session === session && it.bitmap === activeBitmap && it.adjustments == adjustments &&
                        migrationKey == wantedKey && it.grainTarget == grainTarget
                } == true,
                // 退出编辑 = 一次明确的"会话结束"信号：顺手清一遍 App 内缓存副本
                // （仍保留当前会话引用的照片，恢复功能不受影响）
                onBack = {
                    showEdit = false
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                TetherStore.reconcileSession(
                                    context, snapshotPhotoUris, minIntervalMs = 0L)
                            }
                        }
                    }
                },
                onStrength = { strength = it },
                onMethod = { newMethod -> switchMethod(newMethod) },
                onProtect = { applyProtectMode(it) },
                onProtectStrength = { protectStrength = it },
                onShowMask = {
                    showMask = it
                    if (it) skinEnabled = false
                },
                onSelectPhoto = { activeIndex = it },
                onRemovePhoto = { removePhoto(it) },
                onAddPhotos = {
                    pickPhotos.launch(PickVisualMediaRequest(
                        ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onSave = { size -> saveResult(size) },
                onExportAll = { size -> pendingBatchSize = size },
                sourceIsReference = sourceIsReference,
                sourceDetail = sourceDetail,
                sourceLabel = sourceLabel,
                sourceThumb = sourceThumbImg,
                onOpenSource = { showSourceSheet = true },
                showCanvasHint = !canvasHintShown,
                onCanvasHintShown = { canvasHintShown = true },
            )
        1 -> TetherScreen(
            state = tetherState,
            autoOpen = tetherAutoOpen,
            onAutoOpen = { TetherBus.autoOpen.value = it },
            onConnect = { TetherService.start(context) },
            onConnectWifi = { host, port -> TetherService.startWifi(context, host, port) },
            onDisconnect = { TetherService.stop(context) },
            onBack = { showTether = false },
            onOpenHelp = { showTetherHelp = true },
            profile = tetherProfile,
            message = visibleStatus?.takeIf { it.level == MessageLevel.Error || it.level == MessageLevel.Warning },
            onDismissMessage = { dismissMessage() },
        )
        else -> WelcomeScreen(
                busy = busy,
                busyText = exportText.ifEmpty { "正在解析参考图…" },
                message = visibleStatus,
                onDismissMessage = { dismissMessage() },
                resumeDetail = resumeDetail,
                // 会话还在内存时不提供「放弃」——那会把现场变成够不着的孤儿状态
                canDiscardResume = session == null,
                onResume = { resumeLastSession() },
                otherLabel = otherSnapshot?.let {
                    if (it.tetherId == null) "继续之前的手动编辑" else "继续联机编辑"
                },
                onResumeOther = { resumeLastSession(other = true) },
                onDiscardResume = {
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            SessionSnapshotStore.clear(context, resumeSnapshot?.tetherId != null)
                            TetherStore.reconcileSession(context, emptyList())
                        }
                        resumeSnapshot = otherSnapshot
                        otherSnapshot = null
                        DebugLog.i("用户放弃了上次会话快照")
                    }
                },
                onPickSample = {
                    pickSample.launch(PickVisualMediaRequest(
                        ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onOpenLibrary = {
                    refreshLibrary()
                    showLibrary = true
                },
                onOpenTether = { showTether = true },
            )
        }
    }

    // 联机页的帮助（同一套面板：联机拍摄 / 机型兼容两页正是这时候要翻的）
    if (showTetherHelp) {
        HelpSheet(onDismiss = { showTetherHelp = false })
    }

    // ---- 批量导出确认卡（UI 评审建议③）：来源/保护/强度/尺寸一眼核对，防
    //      "会话来源与预期不符就开跑"（真机 10-12 实测踩过：应用预设切了会话，
    //      批量如实按当时状态出图，用户事后才发现） ----
    pendingBatchSize?.let { size ->
        val s = session
        val sourceLabel = when {
            s == null -> "（无会话）"
            s.identityOnly -> "原图精修"
            sessionIsNp3 -> "云创 · ${sessionSourceName ?: "预设"}"
            sourceIsReference -> "追色 · ${methodLabelOf(sessionMethodId)}（参考图）"
            else -> "追色 · ${sessionSourceName ?: "桌面预设"}"
        }
        AlertDialog(
            onDismissRequest = { pendingBatchSize = null },
            title = { Text("批量导出确认") },
            text = {
                Text("将按当前会话与参数导出 ${photos.size} 张：\n" +
                        "来源：$sourceLabel\n" +
                        "保护：${protect.label} ${(protectStrength * 100).toInt()}%　" +
                        "强度：${(strength * 100).toInt()}%\n" +
                        "尺寸：${size.label}",
                     style = MaterialTheme.typography.bodyMedium)
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingBatchSize = null
                    exportAll(size)
                }, enabled = s != null && !operations.changingSource && batchState?.running != true) { Text("开始导出") }
            },
            dismissButton = {
                TextButton(onClick = { pendingBatchSize = null }) { Text("取消") }
            })
    }

    // ---- 断点续传询问：上次批量没跑完（崩溃/被杀/有失败），问要不要接着导 ----
    resumeJob?.let { job ->
        AlertDialog(
            onDismissRequest = { resumeJob = null },
            title = { Text("继续未完成的批量导出？") },
            text = {
                Text("上次批量导出没有完成：已完成 ${job.done.size}/${job.uris.size}，" +
                        "还剩 ${job.pending.size} 张。" +
                        "将按上次的设置（保护：${protectModeLabelOf(job.mode)} · " +
                        "强度 ${(job.strength * 100).toInt()}% · " +
                        "${ExportSize.labelOfShortSide(job.shortSide)}）继续导出，" +
                        "已完成的不会重复。")
            },
            confirmButton = {
                TextButton(onClick = { resumeBatch(job) }) { Text("继续导出") }
            },
            dismissButton = {
                TextButton(onClick = {
                    discardBatch(job)
                }) { Text("不再继续") }
            })
    }

    // ---- 预设库面板（P2.14） ----
    if (showLibrary) {
        PresetLibrarySheet(
            entries = libraryEntries,
            busy = operations.busy || batchState?.running == true,
            busyText = exportText,
            message = visibleStatus,
            onDismissMessage = { dismissMessage() },
            onApply = { applyLibraryEntry(it) },
            onDelete = { deleteLibraryEntry(it) },
            onExport = { exportLibraryEntry(it) },
            onImport = { pickPreset.launch("*/*") },
            onDismiss = { showLibrary = false },
        )
    }

    // ---- 参考来源面板（P2.14）：编辑页内原地换参考图/预设 ----
    // 云创会话（M12d）：存库入口对云创开放，文案换成「配方」口径
    if (showSourceSheet) {
        SourceSheet(
            isReference = sourceIsReference,
            detail = sourceDetail,
            sourceLabel = sourceLabel,
            sampleThumb = sourceThumbImg,
            canSavePreset = sessionSampleUri != null || sessionIsNp3,
            savePresetTitle =
                if (sessionIsNp3) "将当前配方存入预设" else "将当前参考图存入预设",
            savePresetSubtitle =
                if (sessionIsNp3) "保存的是云创配方本身，与照片、精修无关"
                else "保存参考图的色彩映射",
            onSwitchSample = {
                showSourceSheet = false
                pickSample.launch(PickVisualMediaRequest(
                    ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
            onSwitchPreset = {
                showSourceSheet = false
                refreshLibrary()
                showLibrary = true
            },
            onSavePreset = {
                showSourceSheet = false
                openSavePreset()
            },
            onDismiss = { showSourceSheet = false },
        )
    }

    // ---- 存入预设库：命名 ----
    if (namingPreset) {
        AlertDialog(
            onDismissRequest = { namingPreset = false },
            title = { Text(if (sessionIsNp3) "将当前配方存入预设"
                           else "将当前参考图存入预设") },
            text = {
                OutlinedTextField(
                    value = presetNameInput,
                    onValueChange = { presetNameInput = it },
                    singleLine = true,
                    label = { Text("预设名称（同名会覆盖）") },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        namingPreset = false
                        val name = presetNameInput.trim()
                        if (name.isNotEmpty()) commitSavePreset(name)
                    },
                    enabled = presetNameInput.isNotBlank(),
                ) { Text("存入") }
            },
            dismissButton = {
                TextButton(onClick = { namingPreset = false }) { Text("取消") }
            })
    }
}
