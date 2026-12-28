package com.colortrace.poc.ui

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.colortrace.DebugLog
import com.colortrace.compat.DeviceCompat
import com.colortrace.tether.TetherStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 使用帮助面板（2026-09-30 用户要求；2026-10-11 分页重排 + 内容更新）。
 *
 * **分页**（用户反馈"单页篇幅太长了"）：ScrollableTabRow + HorizontalPager，
 * 五页 = 快速上手 / 追色与保护 / 参数与曲线 / 联机拍摄 / 关于。
 *
 * **内容口径**：与 `Labels.kt` 档名、`ProtectMode.label` 一致；面板内的长说明
 * 一律搬到对应页（用户点单"不要什么都往里加"）；方法说明的技术性质按项目实测写。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HelpSheet(onDismiss: () -> Unit) {
    var showLog by remember { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        // 2026-10-11 用户点单：打开即全高——半展开拉全屏后，切页会弹回半屏
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        // 帮助正文 ↔ 引擎日志（2026-10-22）：此前是 if/else 直切，点"查看日志"
        // 整块内容瞬间换掉。Crossfade 250ms，读起来是"翻过去"而不是"刷新了"。
        androidx.compose.animation.Crossfade(
            targetState = showLog,
            animationSpec = tween(Motion.SWAP_MS, easing = Motion.Emphasized),
            label = "helpPage",
        ) { log ->
            if (log) {
                LogView(onBack = { showLog = false })
            } else {
                HelpContent(onOpenLog = { showLog = true }, onDismiss = onDismiss)
            }
        }
    }
}

private enum class HelpPage(val title: String) {
    START("快速上手"), COLOR("追色与保护"), ADJUST("参数与曲线"),
    TETHER("联机拍摄"),
    // 2026-10-21 用户点单：兼容信息从「关于」里摘出来单列一页，紧跟在联机拍摄后面
    // （它是联机遇到问题时要翻的，放在最末尾等于藏起来）
    COMPAT("机型兼容"),
    ABOUT("关于"),
}

@Composable
private fun HelpContent(onOpenLog: () -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState { HelpPage.entries.size }
    Column(
        Modifier
            .fillMaxWidth()
            // 恒全高（2026-10-11 用户反馈：各页内容不同导致切页上下跳，
            // 尤其联机拍摄/关于页——pager 固定吃剩余空间，各页等高）
            .fillMaxHeight()
            .navigationBarsPadding(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 20.dp),
        ) {
            Text("使用帮助", style = MaterialTheme.typography.titleLarge)
        }
        // 选页器（2026-10-21 收敛到 PillTabs）：wrap 自动换行放两排——全部可见，
        // 无横向滚动遮挡。selectedIndex 用 targetPage（非 currentPage）：
        // 拖动翻页过程中标签实时跟随，currentPage 只在页面落定后才更新。
        PillTabs(
            items = HelpPage.entries.map { it.title },
            selectedIndex = pagerState.targetPage,
            onSelect = { i -> scope.launch { pagerState.animateScrollToPage(i) } },
            wrap = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp),
        )
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { page ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp),
            ) {
                when (HelpPage.entries[page]) {
                    HelpPage.START -> StartPage()
                    HelpPage.COLOR -> ColorPage()
                    HelpPage.ADJUST -> AdjustPage()
                    HelpPage.TETHER -> TetherPage()
                    HelpPage.COMPAT -> CompatPage()
                    HelpPage.ABOUT -> AboutPage(onOpenLog = onOpenLog)
                }
                Spacer(Modifier.height(8.dp))
                if (page == HelpPage.entries.lastIndex) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onDismiss) { Text("知道了") }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

// ---- 第 1 页：快速上手 ----

@Composable
private fun StartPage() {
    Section("基本操作") {
        Step("1", "选择风格来源：「参考图」或「云创预设」。")
        Step("2", "加入需要调整的照片后自动追色")
        Step("3", "调节追色强度，并通过肤色锁定或分区保护控制肤色")
        Step("4", "轻触画布放大照片；拖动分割线对比原图；双击画布切换三种对比模式。")
        Step("5", "自定义调整：「精修」或「胶片感」")
        // 用户 2026-10-22：这三个在界面上本来就是图标，帮助页画图标比写一串文字好认
        Step("6", "回退操作或回推到任意一步。",
             icons = listOf(UndoArrow, RedoArrow, HistoryClock))
        Step("7", "「保存」单张照片/批量导出")
    }
    Section("小技巧") {
        Bullet("参考图和照片的光照越接近，追色效果越好——这比调任何参数都管用。")
        Bullet("可后台导出，通知栏进度需允许通知栏权限。")
        Bullet("应用云创预设后效果不满意，「风格强度」不要拉满。")
    }
}

// ---- 第 2 页：追色与保护 ----

@Composable
private fun ColorPage() {
    Section("追色方法") {
        Entry(
            "AI 追色 · 自训前馈网络（Encoder）",
            "一次前向出图、无需迭代；跨内容零样本——任意参考图都能追，" +
                    "适用面最广，默认档。",
        )
        Entry(
            "经典统计 · Reinhard 统计迁移",
            "把画面 LAB 均值/方差对齐到参考图；纯解析式、速度最快，" +
                    "适合只调整体色调。",
        )
        Entry(
            "影调保真 · 高斯最优传输（OT）",
            "按整体色彩分布搬色调（闭式解、无迭代参数）；保留原图明暗关系，" +
                    "最不容易过火。",
        )
    }
    Section("保护方式") {
        Entry(
            "关闭",
            "不做肤色保护，整幅画面一起追色。",
        )
        Entry(
            "肤色锁定",
            "只锁住肤色的色相与饱和度（颜色范围），亮度跟随全局追色",
        )
        Entry(
            "分区保护",
            "按人物语义分区（皮肤 / 头发 / 衣服 / 背景）分别迁移，皮肤保持原色；" +
                    "参考图里没有人物时会自动回退到全局映射。",
        )
        Entry(
            "保护强度",
            "保护强度越高，肤色越接近原片；反之则接近预设",
        )
    }
    Section("显示保护范围") {
        Bullet("打开「显示保护区域」可以显示实际生效的范围。")
    }
}

// ---- 第 3 页：参数与曲线 ----

@Composable
private fun AdjustPage() {
    Section("精修面板") {
        Entry(
            "精修开关",
            "总控基础影调（含曲线）/ 颜色 / 色相分离 / 细节——关闭后停用但滑杆位置保留。" +
                    "各参数：曝光调整体明暗、对比度拉开反差、高光与阴影只动亮部暗部、" +
                    "白色色阶与黑色色阶定白点黑点。",
        )
        Entry(
            "颜色页",
            "色温 / 色调 / 饱和度 / 自然饱和度 / 色相偏移。色温调冷暖、色调调洋红↔绿、" +
                    "饱和度调整体浓淡、自然饱和度优先动淡处、色相偏移整体转色相。",
        )
        Entry(
            "色相分离页",
            "8 个色相族，分别控制色相 / 饱和度 / 明度；阴影 / 中间调 / 亮部各自上色。" +
                    "混色器只改选中色相族的颜色，分级按明暗分区上色。",
        )
        Entry(
            "人像页",
            "人脸框与关键点、人像蒙版可分别开关。蒙版用绿色表示面部、蓝色表示身体、红色表示五官保护区。" +
                "这些标记仅用于预览，独立于精修开关，不会保存到照片。" +
                "开启精修后可单独打开纹理保留磨皮。磨皮避开五官，身体强度为面部的一半，最后再叠加胶片。",
        )
        Entry(
            "细节页",
            "快速锐化作用于边缘，中间调锐化作用于中频质感，清晰度增强整体立体感；" +
                    "负值为柔化。",
        )
        Entry(
            "复位",
            "双击滑杆、标签或数值即复位该参数；「重置本组」复位当前页全部滑杆。",
        )
    }
    Section("历史记录") {
        // 用户 2026-10-22：标题「回到任意一步」用图标代替（复用顶栏那三个手绘矢量）
        Entry(
            "",
            "回退操作或回推到任意一步。",
            icons = listOf(UndoArrow, RedoArrow, HistoryClock),
        )
    }
    Section("云创预设") {
        Entry(
            "应用与移除",
            "来源行（参考图 ▾）→ 云创预设 → 选一个；与追色互斥，切换会清掉另一边；" +
                    "应用预设这一步同样可撤销。",
        )
        Entry(
            "存回预设",
            "「将当前配方存入预设」= 用当前参数覆盖同名预设。",
        )
    }
    Section("胶片感") {
        Entry(
            "柔光",
            "只给亮部加一层柔光（发光），暗部保持深沉——画面发亮但不发灰，" +
                    "保留立体感；「范围」控制发光从高光渗到阴影的深度。",
        )
        Entry(
            "光晕",
            "把高光提取出来晕开再叠回去；「色调」从白色辉光滑到红橙色，" +
                    "得到老电影镜头的那种散射感。",
        )
        Entry(
            "颗粒",
            "胶片颗粒，只加在明度上（不会出彩噪）；「数量」管多少、" +
                    "「粗糙程度」管质感、「大小」管颗粒粗细。",
        )
        Entry(
            "启用方式",
            "三组各有独立开关，默认全关——打开即落在常用档位；" +
                    "叠加顺序：追色 → 精修 → 胶片感。",
        )
    }
}

// ---- 第 4 页：联机拍摄 ----

@Composable
private fun TetherPage() {
    Section("连接相机") {
        Entry(
            "支持哪些机型",
            "尼康 Z 系与 D 系单反，走同一套 PTP/IP 协议，菜单路径按机型内置。" +
                    "目前真机全链验证过的是 Z30，其余按尼康官方手册适配；" +
                    "双卡槽机型的照片会自动合并导入；识别不到的机身会提示" +
                    "「未识别机型」并按尼康通用路径工作。",
        )
        Entry(
            "USB 连接",
            "用支持数据传输的 OTG 线连接相机，选择 MTP / PTP 照片传输方式，" +
                    "然后切到「联机」页。目前实机验证的是尼康 Z30；其他机型按 USB 接口能力识别，" +
                    "若连接时无法拍摄，该机型暂不支持此联机方式。",
        )
        Entry(
            "Wi-Fi 连接（相机开热点）",
            "相机菜单「连接到智能设备 → Wi-Fi 连接」开热点（屏显 SSID 与密码），" +
                    "手机连入该热点后在联机页连接（IP 用默认 192.168.1.1 即可）——" +
                    "连接相机热点后手机无法上网；需要边联机边上网请改用 USB 线缆。",
        )
        Entry(
            "手机热点（Z30 实验功能）",
            "开启手机热点，在相机「连接到计算机」中新建配置并加入热点。填写相机获得的 IP。" +
                    "首次配对请选择「尝试配对」，按相机显示输入验证码并在机身确认。" +
                    "机身显示配对完成后按 OK，等待自动重连。已有配置请选「连接已配对相机」。" +
                    "热点地址改变可点「查找相机」。检测连接只查询无线服务。" +
                    "连接后自动接收 JPEG，切到调色页或后台也能继续。可手动勾选多张，或在机身开启「自动上传」。相册 Colortrace 核验成功后逐张回执。" +
                    "5 GHz 请在系统个人热点里选择频段，找不到热点时可切回 2.4 GHz。切换后重新查找相机。",
        )
        Entry(
            "联机时相机自己断线",
            "若连接断开，请重新打开相机 Wi-Fi（相机菜单「连接到智能设备 → " +
                    "Wi-Fi 连接」），再回联机页点一次连接。",
        )
    }
    Section("导入拍摄") {
        Entry(
            "拍一张导一张",
            "拍照后新照片会出现在联机列表，点选即可导入编辑——不用拔卡读卡器。",
        )
    }
}

// ---- 第 5 页：机型兼容（2026-10-21 从「关于」独立出来） ----

/**
 * 机型兼容页。
 *
 * 三条纪律（都是用户点单时提的）：
 *  1. **只显示这台手机自己的信息**——品牌由 `Build` 运行时判断，不是写死的；
 *  2. **不显示品牌标签**（"vivo / iQOO"这种）——每台机只看到自己那条路径，
 *     挂个品牌名反而像在念名单；品牌只用来选分支；
 *  3. 不采集任何可识别个人的信息（无 IMEI / 序列号 / 账号 / 已连 Wi-Fi 列表）。
 */
@Composable
private fun CompatPage() {
    val ctx = LocalContext.current
    val facts = remember { DeviceCompat.facts(ctx) }
    // 自检要读 PowerManager / PackageManager，记住一次即可，别每次重组都查
    var checks by remember { mutableStateOf(emptyList<DeviceCompat.Check>()) }
    var refresh by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    // ModalBottomSheet 提供的是 ContextThemeWrapper；生命周期从组合环境获取，
    // 不能把弹层的 Context 强转为 Activity（相邻页预加载也会触发这里）。
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) refresh++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(refresh) { checks = withContext(Dispatchers.IO) { DeviceCompat.checks(ctx) } }

    Section("系统信息") {
        Entry("本机", facts.summary())
        checks.forEach { c ->
            Entry((if (c.ok) "✓ " else "✗ ") + c.name, c.hint)
        }
    }

    Section("适用范围") {
        Entry("Android 版本兼容", "Android 8.0 及以上。")
        Entry("32 位版本不兼容", "本包只带 64 位原生库，32 位机型装不上。")
        Entry(
            "HarmonyOS",
            "4.x 及以前是安卓底座，能装。5（NEXT）起不支持安装 APK，换机前先确认。",
        )
    }

    Spacer(Modifier.height(4.dp))
    TextButton(onClick = { DeviceCompat.openAppSettings(ctx) }) {
        Text("打开应用设置")
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        TextButton(onClick = { DeviceCompat.openBatteryOptimizationList(ctx) }) {
            Text("电池优化列表")
        }
    }
}

// ---- 第 6 页：关于 ----

@Composable
private fun AboutPage(onOpenLog: () -> Unit) {
    Section("关于与诊断") {
        // 用户 2026-10-22：直接显示 App 版本号（原来把整行启动 banner 塞进来，
        // 又长又不像"版本"；设备信息留给下面一行和运行日志）
        val ctx = LocalContext.current
        val pkgVersion = remember {
            runCatching {
                "v" + ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
            }.getOrElse { "—" }
        }
        Entry("版本", pkgVersion)
        // 设备行去掉 "app vX(Y)" 段——上面「版本」已经报过，重复一遍反而显得啰嗦
        Entry(
            "设备",
            DebugLog.startBanner
                .replace(" / app [^/]+".toRegex(), "")
                .trim()
                .ifEmpty { "${Build.MODEL} / API ${Build.VERSION.SDK_INT}" },
        )
        Entry(
            "引擎 colortrace",
            "核心算法全部自行实现：AI 追色（Encoder）/ Reinhard 统计迁移 / " +
                    "高斯最优传输（OT）/ 语义分区迁移 / 云创预设（NP3）渲染。",
        )
        Entry(
            "随包模型",
            "YuNet 人脸定位（230KB）· Face Mesh 五官定位（1.24MB）· selfie_multiclass 语义分区（16.5MB）· " +
                    "自训零样本编码器（6.6MB）。",
        )
        Entry("许可", "Apache-2.0（见仓库根 LICENSE）")
        Entry("反馈与建议", "https://github.com/yanghonghui312/colortrace-android/issues")
        Spacer(Modifier.height(4.dp))
        TextButton(onClick = onOpenLog) { Text("查看运行日志") }
    }

    // 2026-10-21 用户反馈"应用数据越占越多、缓存却没多少可清"：占地方的是联机
    // 导入的原图（一张 8MB），不是日志。
    Section("存储") {
        val ctx = LocalContext.current
        var size by remember { mutableStateOf<TetherStore.Size?>(null) }
        var busy by remember { mutableStateOf(false) }
        var note by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        LaunchedEffect(Unit) {
            size = withContext(Dispatchers.IO) { TetherStore.size(ctx) }
        }
        Entry("联机导入", size?.let { "${it.count} 张 · ${it.mb} MB" } ?: "统计中…")
        Spacer(Modifier.height(4.dp))
        TextButton(
            onClick = {
                busy = true
                note = null
                scope.launch {
                    try {
                        val r = withContext(Dispatchers.IO) { TetherStore.archiveAndReclaim(ctx) }
                        size = withContext(Dispatchers.IO) { TetherStore.size(ctx) }
                        note = (if (r.freed > 0) "已清理 ${r.freed / (1024 * 1024)} MB" else "没有可清理的照片") +
                            if (r.failed > 0) "；${r.failed} 张未能处理，已保留原图" else ""
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        DebugLog.e("清理缓存图片失败", e)
                        note = "清理失败，请重试；未成功存入相册的原图已保留"
                    } finally { busy = false }
                }
            },
            enabled = !busy && (size?.count ?: 0) > 0,
        ) { Text(if (busy) "清理中…" else "清理缓存图片") }
        Text(
            "导入照片存入相册并清除App内的缓存副本。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "退出编辑后也会自动清理App内副本。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        note?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                 color = MaterialTheme.colorScheme.primary)
        }
    }
}

/**
 * 运行日志视图：只读展示 [DebugLog] 的尾部，一键复制。
 *
 * 为什么放进帮助里：这是**没有电脑时唯一能把现场带出来**的入口——日志含阶段耗时
 * （migrate / render / 保存）与带堆栈的报错，用户复制一段就能定位问题。
 */
@Composable
private fun LogView(onBack: () -> Unit) {
    var log by remember { mutableStateOf("正在读取日志…") }
    LaunchedEffect(Unit) { log = withContext(Dispatchers.IO) { DebugLog.readTail() } }
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            // 与帮助页同款恒全高（2026-10-11 用户反馈：从帮助切日志弹层缩回
            // 半屏）——日志区吃剩余空间，不再 heightIn 上限
            .fillMaxHeight()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("运行日志", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(log))
                copied = true
            }) { Text(if (copied) "已复制" else "复制") }
        }
        Text(
            "最近的运行记录（阶段耗时与报错堆栈）。反馈问题时把这里复制过去，比描述现象有用得多。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        // 初始滚到**最新**几行：排查问题时关心的是刚发生的事，而不是 128KB 的开头。
        val scroll = rememberScrollState()
        LaunchedEffect(scroll.maxValue) {
            if (scroll.maxValue > 0) scroll.scrollTo(scroll.maxValue)
        }
        Text(
            log,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(scroll),
        )
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onBack) { Text("返回帮助") }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** 一个分区：标题 + 下面的条目。 */
@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Spacer(Modifier.height(20.dp))
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
    Spacer(Modifier.height(6.dp))
    content()
}

/** 一条"名称 + 说明"。icons 非空时**用图标当标题**（2026-10-22 用户要求：
 *  "撤销/前进/历史"这些在界面上本来就是图标，帮助页画图标比写一串文字更好认）。 */
@Composable
private fun Entry(
    name: String,
    desc: String,
    icons: List<ImageVector> = emptyList(),
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        if (icons.isEmpty()) {
            Text(name, style = MaterialTheme.typography.bodyMedium)
        } else {
            Row(
                Modifier.padding(bottom = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                icons.forEach {
                    Icon(it, contentDescription = null,
                         tint = MaterialTheme.colorScheme.primary,
                         modifier = Modifier.size(18.dp))
                }
            }
        }
        Text(
            desc,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/** 编号步骤。icons 非空时在正文上方画一行小图标（代替"撤销/前进/历史"这类文字）。 */
@Composable
private fun Step(index: String, text: String, icons: List<ImageVector> = emptyList()) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(
            index,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.width(22.dp),
        )
        Column {
            if (icons.isNotEmpty()) {
                Row(
                    Modifier.padding(bottom = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    icons.forEach {
                        Icon(it, contentDescription = null,
                             tint = MaterialTheme.colorScheme.primary,
                             modifier = Modifier.size(18.dp))
                    }
                }
            }
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 小技巧条目。 */
@Composable
private fun Bullet(text: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            "·",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.width(14.dp),
        )
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
