package com.colortrace.tether

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.colortrace.compat.DeviceCompat
import com.colortrace.poc.ui.AppTopBar
import com.colortrace.poc.ui.AppTopBarTitle
import com.colortrace.poc.ui.CtSpace
import com.colortrace.poc.ui.Motion
import com.colortrace.poc.ui.PillTabs
import com.colortrace.poc.ui.SettingRow

/**
 * 联机拍摄页（M11b / M13a 扩展 WiFi 通道 / 多机型 A 层）：向导态（插线/连热点
 * 指引 → 系统授权 → 已连接）+ 「拍完自动打开新照片」开关。视觉保持克制（M3
 * 原件、无插画），与欢迎屏同一克制口径。
 *
 * @param profile 识别出的机型（[TetherBus.profile]）。**菜单路径、默认 IP、
 *   断线提示全部从它取**——未知机型回退到尼康通用口径，文案与改造前逐字一致。
 */
@Composable
fun TetherScreen(
    state: TetherBus.State,
    autoOpen: Boolean,
    onAutoOpen: (Boolean) -> Unit,
    onConnect: () -> Unit,
    onConnectWifi: (String, Int) -> Unit,
    onDisconnect: () -> Unit,
    onBack: () -> Unit,
    // 2026-10-21 用户点单：联机页自带帮助入口（以前只能退出到编辑页才能翻帮助）
    onOpenHelp: () -> Unit = {},
    profile: CameraProfile = CameraProfiles.UNKNOWN_NIKON,
    message: com.colortrace.poc.ui.UiMessage? = null,
    onDismissMessage: () -> Unit = {},
) {
    // Android 10 以下把原图存相册要写外部存储的权限（29 起走 MediaStore，不需要）。
    // 进联机页时顺手要一次；拒了也不拦——联机本身不依赖它，只是相册里没副本。
    val ctx = LocalContext.current
    val storePerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            storePerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    // WiFi 表单状态（默认 IP 按机型给；尼康相机热点固定 192.168.1.1，端口 15740）
    var wifiHost by remember { mutableStateOf(profile.apHost) }
    var wifiPort by remember { mutableStateOf(profile.apPort.toString()) }
    val wifiPortValid = wifiPort.toIntOrNull() in 1..65535
    val wifiFormValid = wifiHost.isNotBlank() && wifiPortValid
    // 机型文案（未知机型 = 尼康通用路径，与改造前一句不差）
    val wifiSteps = profile.wifiSteps()

    Column(
        modifier = Modifier.fillMaxSize()
            .statusBarsPadding()
            // 2026-10-21 修：enableEdgeToEdge 下窗口不随键盘 resize，Wi-Fi 表单
            // 获得焦点时"连接相机"按钮会被键盘盖住（用户只能盲猜位置）。补 IME 避让。
            .imePadding()
            .padding(horizontal = 16.dp),
    ) {
        // 顶栏（2026-10-21 收敛到 AppTopBar）：与编辑页同一高度/图标间距
        AppTopBar(
            leading = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
                AppTopBarTitle("联机拍摄")
            },
            trailing = {
                // 联机遇到问题时能就地翻帮助（USB 授权、OTG、热点断线都在里面）
                IconButton(onClick = onOpenHelp) {
                    Icon(Icons.Filled.Info, contentDescription = "帮助")
                }
            },
        )

        Column(
            modifier = Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(24.dp))
            message?.let { com.colortrace.poc.ui.MessageBar(it, actionLabel = "知道了", onAction = onDismissMessage) }
            AutoExportControls()
            // 连接状态切换（2026-10-22）：此前 Idle/Connecting/Connected 之间是整块
            // 直切——点"连接"瞬间，指引卡和表单消失、转圈出现，中间没有任何交代。
            // 现在 300/200ms 淡入淡出，状态变化读起来是"过去了"。
            androidx.compose.animation.AnimatedContent(
                targetState = state,
                contentKey = { it.javaClass },
                transitionSpec = {
                    androidx.compose.animation.fadeIn(
                        tween(Motion.SWAP_MS, easing = Motion.Decelerate)) togetherWith
                            androidx.compose.animation.fadeOut(
                                tween(Motion.EXIT_MS, easing = Motion.Accelerate))
                },
                label = "tetherState",
            ) { st ->
            // ⚠ AnimatedContent 内容槽是叠放的：分支里 Spacer/Text/Button 是多个
            // 兄弟节点，必须包 Column，否则全叠在一起（与精修页同一个坑）。
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            when (st) {
                TetherBus.State.Idle, TetherBus.State.NoDevice ->
                    // 两个入口改成页签（2026-10-20 用户点单"做成翻页，折叠难看"）：
                    // 每页只放自己那条路的指引 + 表单 + 按钮，首屏不再滚动。
                    ConnectTabs(
                        wifiHost = wifiHost, wifiPort = wifiPort,
                        wifiPortValid = wifiPortValid,
                        onHost = { wifiHost = it }, onPort = { wifiPort = it },
                        onConnectUsb = onConnect,
                        onConnectWifi = {
                            if (wifiFormValid) onConnectWifi(wifiHost.trim(),
                                                             wifiPort.toInt())
                        },
                        wifiEnabled = wifiFormValid,
                        wifiSteps = wifiSteps,
                    )

                is TetherBus.State.Connecting -> {
                    Spacer(Modifier.height(40.dp))
                    CircularProgressIndicator(modifier = Modifier.size(28.dp),
                                            strokeWidth = 3.dp)
                    Spacer(Modifier.height(16.dp))
                    Text("正在连接 ${st.deviceName}…",
                         style = MaterialTheme.typography.bodyLarge,
                         textAlign = TextAlign.Center)
                    Spacer(Modifier.height(8.dp))
                    Text(st.hint ?: "请在相机上开启${profile.menuPathInline}，并让手机连入相机热点",
                         style = MaterialTheme.typography.bodyMedium,
                         color = MaterialTheme.colorScheme.onSurfaceVariant,
                         textAlign = TextAlign.Center)
                    Spacer(Modifier.height(24.dp))
                    OutlinedButton(onClick = onDisconnect,
                                   modifier = Modifier.fillMaxWidth().height(52.dp)) {
                        Text("取消")
                    }
                }

                is TetherBus.State.NeedPermission -> {
                    Spacer(Modifier.height(40.dp))
                    CircularProgressIndicator(modifier = Modifier.size(28.dp),
                                            strokeWidth = 3.dp)
                    Spacer(Modifier.height(16.dp))
                    Text("已发现 ${st.deviceName}，\n请在系统弹窗中允许访问。",
                         style = MaterialTheme.typography.bodyLarge,
                         textAlign = TextAlign.Center)
                    Spacer(Modifier.height(24.dp))
                    OutlinedButton(onClick = onConnect,
                                   modifier = Modifier.fillMaxWidth().height(52.dp)) {
                        Text("重新发起授权")
                    }
                }

                is TetherBus.State.Connected ->
                    ConnectedBody(st.deviceName, st.cardCount, st.downloaded,
                                  downloading = null, autoOpen, onAutoOpen, onDisconnect,
                                  profile = profile)

                is TetherBus.State.Downloading ->
                    ConnectedBody(st.deviceName, st.cardCount, st.downloaded,
                                  downloading = st.name, autoOpen, onAutoOpen,
                                  onDisconnect, profile = profile)

                is TetherBus.State.Failed -> {
                    Text("连接失败",
                         style = MaterialTheme.typography.titleMedium,
                         color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(8.dp))
                    Text(st.message,
                         style = MaterialTheme.typography.bodyMedium,
                         color = MaterialTheme.colorScheme.onSurfaceVariant,
                         textAlign = TextAlign.Center)
                    Spacer(Modifier.height(20.dp))
                    ConnectTabs(
                        wifiHost = wifiHost, wifiPort = wifiPort,
                        wifiPortValid = wifiPortValid,
                        onHost = { wifiHost = it }, onPort = { wifiPort = it },
                        onConnectUsb = onConnect,
                        onConnectWifi = {
                            if (wifiFormValid) onConnectWifi(wifiHost.trim(),
                                                             wifiPort.toInt())
                        },
                        wifiEnabled = wifiFormValid,
                        wifiSteps = wifiSteps,
                        usbAction = "重试（USB）",
                        wifiAction = "重试（Wi-Fi）",
                        retryPhoneHost = st.phoneHost,
                    )
                }
            }
            }
            }
        }
    }
}

/**
 * USB 联机的三步指引（Idle 与 Failed 两处复用）。
 *
 * 2026-10-20 跨机型适配：指引从本文件搬进 [DeviceCompat.usbSteps]——第四步是
 * **分品牌**的 OTG 提示（vivo/OPPO/小米/华为/荣耀/魅族的开关路径各不相同，
 * 而且 vivo 闲置约 5 分钟会自动关、OPPO 插着线时开关是灰的）。前三步文案逐字未动。
 */

/**
 * Wi-Fi 直连（相机热点）指引**不再写在本文件**——菜单路径与默认 IP 都是机型
 * 差异项，统一由 [CameraProfile.wifiSteps] 生成（未知机型回退尼康通用口径，
 * 文案与旧版 `WIFI_STEPS` 逐字一致）。
 *
 * ⚠️ 事实边界（2026-10-20 用户纠正过一处夸大表述）：尼康没有开放"第三方直接
 * 开启相机 Wi-Fi"的接口；SnapBridge 走的是 **BLE 配对后让相机自己开**，本项目
 * **尚未实现 BLE 激活**。所以断线后只能请用户回相机上重开——这不是"App 永远
 * 做不到"，而是"当前没做 BLE 那条路"。
 * ⇒ 文案不解释机制、不教调待机时长，只给一步动作。
 */

/** 单页指引卡（完整展示步骤，不折叠）。 */
@Composable
private fun GuideCard(steps: List<String>) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            steps.forEach { step ->
                Text(step,
                     style = MaterialTheme.typography.bodyLarge,
                     modifier = Modifier.padding(vertical = 8.dp))
            }
        }
    }
}

/**
 * 联机入口的三个页签。
 * 手机热点单独检测原厂上传通道，不能复用相机热点的整卡枚举。
 * Idle 与 Failed 复用同一组件，只是按钮文案换成"重试"。
 */
@Composable
private fun ConnectTabs(
    wifiHost: String,
    wifiPort: String,
    wifiPortValid: Boolean,
    onHost: (String) -> Unit,
    onPort: (String) -> Unit,
    onConnectUsb: () -> Unit,
    onConnectWifi: () -> Unit,
    wifiEnabled: Boolean,
    wifiSteps: List<String>,
    usbAction: String = "连接相机（USB 线缆）",
    wifiAction: String = "连接相机（Wi-Fi）",
    retryPhoneHost: String? = null,
) {
    var tab by rememberSaveable { androidx.compose.runtime.mutableIntStateOf(if (retryPhoneHost == null) 0 else 2) }
    val hotspotPrefs = LocalContext.current.getSharedPreferences("tether", android.content.Context.MODE_PRIVATE)
    var phoneHost by rememberSaveable { mutableStateOf(retryPhoneHost ?: hotspotPrefs.getString("last_hotspot_ip", "").orEmpty()) }
    // 品牌只在装机时确定，记住即可（跨 ROM 的 OTG / WLAN 指引按它分派）
    val oem = remember { DeviceCompat.localOem() }
    // 2026-10-21 收敛：M3 TabRow（48dp 高 + 全宽指示条）→ 统一胶囊页签
    PillTabs(
        items = listOf("USB 线缆", "相机热点", "手机热点"),
        selectedIndex = tab,
        onSelect = { tab = it },
        fillEqually = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(CtSpace.l))
    // 方式切换（2026-10-21 动效）：此前是 `if (tab == 0)` 直切——零动画，整块内容瞬变。
    // 现在走容器级换页：进 320ms Decelerate 位移 1/8、出 200ms Accelerate，
    // 方向跟随页序（USB→Wi-Fi 往左推，回来往右推）。
    AnimatedContent(
        targetState = tab,
        transitionSpec = {
            val forward = targetState > initialState
            (fadeIn(tween(Motion.SWAP_MS, easing = Motion.Decelerate)) +
                    slideInHorizontally(tween(Motion.SWAP_MS, easing = Motion.Decelerate)) {
                        if (forward) it / 8 else -it / 8
                    }) togetherWith
                    (fadeOut(tween(Motion.EXIT_MS)) +
                            slideOutHorizontally(tween(Motion.EXIT_MS, easing = Motion.Accelerate)) {
                                if (forward) -it / 8 else it / 8
                            })
        },
        label = "tetherTab",
    ) { t ->
        // 每个分支包一层 Column：AnimatedContent 的内容槽是叠放的，直接放多个
        // 兄弟节点会互相覆盖（Spacer/Button 会叠在一起）
        Column(Modifier.fillMaxWidth()) {
            if (t == 0) {
                GuideCard(DeviceCompat.usbSteps(oem))
                Spacer(Modifier.height(12.dp))
                Button(onClick = onConnectUsb,
                       modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Text(usbAction, style = MaterialTheme.typography.titleMedium)
                }
            } else if (t == 2) {
                if (tab == 2) PhoneHotspotForm(phoneHost) { phoneHost = it }
            } else {
                GuideCard(wifiSteps)
                Spacer(Modifier.height(12.dp))
                WifiForm(wifiHost, wifiPort, wifiPortValid, onHost = onHost, onPort = onPort)
                // 相机热点没有互联网：国产 ROM 默认会把网络"优化"回移动数据 / 锁屏断 WLAN，
                // 表现为"连上几十秒自己断"。socket 已绑定在 Wi-Fi 网络上，但物理层被掐只能
                // 靠系统设置，所以这里给一句分品牌的去处（不解释机制）。
                Spacer(Modifier.height(8.dp))
                Text(DeviceCompat.wifiKeepHint(oem),
                     style = MaterialTheme.typography.bodySmall,
                     color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                Button(onClick = onConnectWifi,
                       enabled = wifiEnabled,
                       modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Text(wifiAction, style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}

@Composable
private fun PhoneHotspotForm(host: String, onHost: (String) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf("") }
    var stage by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<CompletableDeferred<String>?>(null) }
    var pin by remember { mutableStateOf("") }
    var choices by remember { mutableStateOf(emptyList<String>()) }
    fun start(action: HotspotAction?) {
        if (job != null) return
        choices = emptyList()
        result = ""
        stage = "检查本机网络"
        job = scope.launch {
            val enter: suspend () -> String = {
                withContext(Dispatchers.Main) {
                    val answer = CompletableDeferred<String>()
                    pending = answer
                    try { answer.await() } finally { pending = null; pin = "" }
                }
            }
            try {
                val stale = action == HotspotAction.CONNECT && withContext(Dispatchers.IO) {
                    PtpIpBridge.localInterfacesForHost(host).isEmpty()
                }
                if (action == null || stale) {
                    stage = "正在查找热点内的 Z30"
                    val found = NikonDiscovery.find(host.takeIf(::isCameraAddress)
                        ?: context.getSharedPreferences("tether", android.content.Context.MODE_PRIVATE)
                            .getString("last_hotspot_ip", "").orEmpty())
                    result = when (found.size) {
                        0 -> "未发现 Z30。请唤醒相机，确认已加入热点，或手动填写当前 IP"
                        1 -> {
                            onHost(found.single())
                            "已填入相机地址 ${found.single()}，请核对后连接"
                        }
                        else -> {
                            choices = found
                            "发现多台 Z30，请选择相机地址"
                        }
                    }
                    return@launch
                }
                if (action == HotspotAction.CONNECT) {
                    TetherService.startPhoneHotspot(context, host)
                } else {
                    result = checkHotspot(context, host, action, enter,
                        paired = { TetherService.startPhoneHotspot(context, host, afterPair = true) }
                    ) { stage = it }
                }
            } finally { job = null }
        }
    }
    val valid = isCameraAddress(host)
    GuideCard(listOf(
        "在系统设置中开启手机个人热点",
        "Z30 在「连接到计算机」启用已配对配置，加入手机热点",
        "首次使用才需创建配置，获得 IP 后按 OK，停在配对等待页",
    ))
    Spacer(Modifier.height(12.dp))
    OutlinedTextField(
        value = host,
        onValueChange = { onHost(it.trim()); result = ""; choices = emptyList() },
        trailingIcon = {
            androidx.compose.material3.TextButton(enabled = job == null, onClick = { start(null) }) {
                Text("查找相机")
            }
        },
        singleLine = true, enabled = job == null,
        label = { Text("相机 IPv4 地址") },
        isError = host.isNotEmpty() && !valid,
        supportingText = { Text(if (host.isNotEmpty() && !valid) "请输入完整的局域网 IPv4 地址"
            else "重开热点后地址可能改变，可点「查找相机」") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
    choices.forEach { ip ->
        OutlinedButton(onClick = { onHost(ip); choices = emptyList(); result = "" }) { Text(ip) }
    }
    Text("连接后可后台接收 JPEG。拍完即传请在相机「连接到计算机 → 选项 → 自动上传」选「开启」。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(12.dp))
    if (job == null) {
        Button(enabled = valid, modifier = Modifier.fillMaxWidth().height(52.dp),
            onClick = { start(HotspotAction.CONNECT) }) { Text("连接已配对相机") }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = valid, modifier = Modifier.weight(1f).height(52.dp),
                onClick = { start(HotspotAction.DISCOVER) }) { Text("检测连接") }
            OutlinedButton(enabled = valid, modifier = Modifier.weight(1f).height(52.dp),
                onClick = { start(HotspotAction.PAIR) }) { Text("尝试配对") }
        }
    } else {
        pending?.let { answer ->
            OutlinedTextField(value = pin,
                onValueChange = { pin = it.filter { ch -> ch in '0'..'9' }.take(8) },
                label = { Text("输入相机屏幕上的验证码") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(enabled = pin.length >= 4, onClick = { answer.complete(pin) },
                modifier = Modifier.fillMaxWidth()) { Text("核对并确认配对") }
        }
        Text(stage, style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = {
            result = "已取消"
            job?.cancel()
        }, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("取消") }
    }
    if (result.isNotBlank()) {
        Spacer(Modifier.height(12.dp))
        Text(result, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun WifiForm(
    host: String,
    port: String,
    portValid: Boolean,
    onHost: (String) -> Unit,
    onPort: (String) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = host,
            onValueChange = onHost,
            singleLine = true,
            label = { Text("相机 IP") },
            modifier = Modifier.weight(2f),
        )
        OutlinedTextField(
            value = port,
            onValueChange = onPort,
            singleLine = true,
            label = { Text("端口") },
            isError = !portValid,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ConnectedBody(
    deviceName: String,
    cardCount: Int,
    downloaded: Int,
    downloading: String?,
    autoOpen: Boolean,
    onAutoOpen: (Boolean) -> Unit,
    onDisconnect: () -> Unit,
    profile: CameraProfile,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally,
           verticalArrangement = Arrangement.Center,
           modifier = Modifier.fillMaxWidth()) {
        if (downloading != null) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp),
                                    strokeWidth = 3.dp)
            Spacer(Modifier.height(12.dp))
            Text("正在接收 $downloading…",
                 style = MaterialTheme.typography.bodyLarge)
        } else {
            Text("已连接 $deviceName",
                 style = MaterialTheme.typography.titleMedium,
                 color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(8.dp))
            Text("相机拍摄后，请等待照片传入",
                 style = MaterialTheme.typography.bodyLarge,
                 textAlign = TextAlign.Center,
                 color = MaterialTheme.colorScheme.onSurfaceVariant)
            // 机型表里查不到时明说（用户拿新机身来试，至少知道"不是你的错，
            // 是这台还没进表"——比静默套用通用文案可诊断）
            if (profile.isFallback) {
                Spacer(Modifier.height(8.dp))
                Text(
                    if (profile.brand == Brand.NIKON) "未识别机型 · 已按尼康通用方式工作"
                    else "未识别机型 · 已按通用方式工作",
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(if (cardCount < 0) "后台收图中 · 本次已接收 $downloaded 张"
             else "卡内 $cardCount 张 · 本次已接收 $downloaded 张",
             style = MaterialTheme.typography.bodyMedium,
             color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (cardCount < 0 && DeviceCompat.localOem() == com.colortrace.compat.Oem.VIVO) {
            Spacer(Modifier.height(12.dp))
            Text("若回到桌面后收图中断，请在系统「电池 → 后台耗电管理」中允许本应用后台运行。联机期间耗电可能增加。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Spacer(Modifier.height(24.dp))
        // 开关行（2026-10-21 收敛到 SettingRow）：标题 + 说明 + 开关同一套间距
        SettingRow(
            title = "拍完自动打开新照片",
            subtitle = "关闭后留在当前页面，原片仍会加入照片栏",
            checked = autoOpen,
            onCheckedChange = onAutoOpen,
        )

        Spacer(Modifier.height(24.dp))
        OutlinedButton(onClick = onDisconnect,
                       modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text("断开连接")
        }
    }
}
