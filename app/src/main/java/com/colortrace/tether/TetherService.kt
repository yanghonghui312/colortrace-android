package com.colortrace.tether

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import androidx.core.content.ContextCompat
import com.colortrace.DebugLog
import com.colortrace.compat.DeviceCompat
import com.colortrace.poc.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 联机拍摄前台服务（M11b，仿 [com.colortrace.poc.BatchExportService] 惯例）：
 * FGS 把进程提到前台级，切后台/锁屏后相机照常往手机推片；通知栏实时状态 +
 * 「断开」按钮。同进程不设 android:process，与 Activity 共享引擎单例。
 *
 * **双通道**（M13a 起）：USB（[AndroidMtpBridge]，找相机 → 系统授权 →
 * MtpDevice open）与 WiFi（[PtpIpBridge]，热点/同网直连相机 IP:15740）——
 * 两者都汇入 [TetherSession] 轮询差分下载（主路 2s 轮询 + readEvent 事件
 * 加速：事件线程只负责"踢一下轮询"，正确性不依赖事件）；断开 = 收尾落态。
 *
 * USB 授权 PendingIntent 必须 FLAG_MUTABLE——系统要往里塞 extra（extras），
 * targetSdk 31+ 不显式声明可变性会直接抛异常。
 */
class TetherService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val exports by lazy { AutoExport.queue(this) }

    private fun finishWhenIdle() {
        if (exports.busy) {
            try {
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIF_ID, buildNotification("相机已断开，正在完成自动出片"))
            } catch (_: SecurityException) {
                DebugLog.i("tether| 无通知权限，继续完成出片")
            }
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private val tetherId = java.util.UUID.randomUUID().toString()
    private val records = kotlinx.coroutines.sync.Mutex()

    private suspend fun publishPhoto(file: File, pending: Int, token: Long) {
        val open = TetherBus.autoOpen.value
        records.withLock {
            if (!isCurrent(token)) return
            val snapshot = try {
                withContext(Dispatchers.IO) {
                    val uri = androidx.core.content.FileProvider.getUriForFile(
                        this@TetherService, "com.colortrace.poc.fileprovider", file)
                    com.colortrace.poc.SessionSnapshotStore.received(this@TetherService, tetherId,
                        uri.toString(), open)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                DebugLog.e("联机编辑记录写入失败")
                null
            }
            if (isCurrent(token)) TetherBus.downloads.emit(TetherBus.Downloaded(file, pending, open, snapshot))
        }
    }

    private var bridge: MtpBridge? = null
    private var session: TetherSession? = null
    private val stopping = AtomicBoolean(false)

    /** 通道模式（M13a）：WiFi 直连模式下忽略 USB 广播（反之亦然）。 */
    private var wifiMode = false
    private var connectionJob: Job? = null
    @Volatile private var epoch = 0L
    private var usbDeviceName: String? = null

    private fun isCurrent(token: Long): Boolean = token == epoch && !stopping.get()

    /** 事件线程踢轮询的信号。 */
    private val tick = Channel<Unit>(Channel.CONFLATED)

    /**
     * USB 授权弹窗守卫（2026-10-20 跨机型适配）。
     *
     * `requestPermission` 的回包靠广播，但**部分 ROM 在锁屏/后台时不弹窗**，用户也
     * 可能错过——没有回包就永远停在"等待授权"转圈，看起来像 App 卡死。这里超过
     * [PERM_TIMEOUT_MS] 没结果就落 Failed，并给出分品牌的 OTG/重插指引（各厂 OTG
     * 开关路径不同，通用文案等于没说）。
     */
    private var permWatch: Job? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            DebugLog.i("tether| 收到广播 ${intent.action}")
            if (wifiMode) return   // WiFi 会话期间 USB 插拔不参与
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED ->
                    IntentCompat.getParcelableExtra(
                        intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                        ?.takeIf { usbDeviceName == null && UsbCameraSupport.supportsMtp(it) }
                        ?.let { scanUsb() }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device = IntentCompat.getParcelableExtra(
                        intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    if (UsbCameraSupport.matchesDevice(usbDeviceName, device?.deviceName)) {
                        DebugLog.i("tether| 当前相机已拔出")
                        shutdown(stopService = true)
                    }
                }
                ACTION_USB_PERMISSION -> {
                    val device = IntentCompat.getParcelableExtra(
                        intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    val token = intent.getLongExtra(EXTRA_EPOCH, -1L)
                    val usb = getSystemService(UsbManager::class.java)
                    // 旧弹窗、已拔出的设备、切换通道后的回包均不能开启新会话。
                    if (!isCurrent(token) ||
                        TetherBus.state.value !is TetherBus.State.NeedPermission ||
                        !UsbCameraSupport.matchesDevice(usbDeviceName, device?.deviceName) ||
                        device == null || usb.deviceList[device.deviceName] == null) return
                    permWatch?.cancel()
                    val granted = intent.getBooleanExtra(
                        UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    DebugLog.i("tether| USB 授权结果 granted=$granted device=${device?.deviceName}")
                    if (granted && usb.hasPermission(device)) {
                        connect(device, token)
                    } else {
                        TetherBus.state.value = TetherBus.State.Failed("未获相机访问授权")
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (!exports.busy) AutoExport.progress.value = AutoProgress()
        exports.onIdle = { if (stopping.get()) finishWhenIdle() }
        exports.recover()
        ensureChannel(this)
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter,
                                       ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            DebugLog.i("tether| 通知栏请求断开")
            shutdown(stopService = true)
            return START_NOT_STICKY
        }
        // 前台服务类型：connectedDevice（与外接相机的长连接）。
        // 原来用 dataSync——Android 15 起该类型对 targetSdk 35+ 有 6 小时/24 小时
        // 上限，一场全天拍摄必被系统掐断；connectedDevice 没有这个上限。
        // 见 DeviceCompat.foregroundTypeFor 的完整依据。
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification("准备中…"),
            DeviceCompat.foregroundTypeFor(Build.VERSION.SDK_INT))
        if (intent?.action == ACTION_PHONE_HOTSPOT) {
            connectPhoneHotspot(intent.getStringExtra(EXTRA_HOST).orEmpty(),
                intent.getBooleanExtra(EXTRA_AFTER_PAIR, false))
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_CONNECT_WIFI) {
            // M13a WiFi 通道：直连相机 15740（相机热点或同一路由），无 USB 参与
            val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
            val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
            if (host.isBlank()) {
                TetherBus.state.value = TetherBus.State.Failed("相机地址为空")
                return START_NOT_STICKY
            }
            wifiMode = true
            connectWifi(host, port)
            return START_NOT_STICKY
        }
        scanUsb()
        return START_NOT_STICKY
    }

    /** PC upload uses a camera-owned queue, but shares the foreground lifetime and editor bus. */
    private fun connectPhoneHotspot(host: String, afterPair: Boolean) {
        resetSession()
        wifiMode = true
        val token = epoch
        val label = "Nikon Z30 · 手机热点"
        val published = mutableSetOf<String>()
        var receiveStart: Long? = null
        var cameraName: String? = null
        fun notifyStatus(text: String) {
            if (!isCurrent(token)) return
            try {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
            } catch (_: SecurityException) {
                DebugLog.i("tether| 无通知权限，继续接收")
            }
        }
        fun listening() {
            TetherBus.state.value = TetherBus.State.Connected(label, -1, published.size)
            notifyStatus("手机热点 · 已接收 ${published.size} 张，等待拍摄")
        }
        TetherBus.state.value = TetherBus.State.Connecting(label, "正在查找 Z30 上传服务")
        connectionJob = scope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    runCatching { TetherStore.reclaim(this@TetherService, minAgeMs = DAY_MS) }
                }
                checkHotspot(this@TetherService, host, HotspotAction.CONNECT,
                    enterCode = { error("重连不申请验证码") }, afterPair = afterPair,
                    connected = { active ->
                        if (active) scope.launch ready@{
                            if (!isCurrent(token)) return@ready
                            getSharedPreferences("tether", MODE_PRIVATE).edit()
                                .putString("last_hotspot_ip", host).apply()
                            TetherBus.profile.value = CameraProfiles.Z30
                            listening()
                        }
                    },
                    recovering = {
                        scope.launch {
                            if (isCurrent(token)) {
                                TetherBus.state.value = TetherBus.State.Connecting(label, "连接中断，正在恢复", recovering = true)
                                notifyStatus("手机热点 · 正在恢复连接")
                            }
                        }
                    },
                    downloading = { name ->
                        receiveStart = SystemClock.elapsedRealtime()
                        cameraName = name
                        scope.launch {
                            if (isCurrent(token)) {
                                TetherBus.state.value = TetherBus.State.Downloading(label, name, -1, published.size)
                                notifyStatus("手机热点 · 正在接收第 ${published.size + 1} 张")
                            }
                        }
                    },
                    publish = { ctx, source ->
                        currentCoroutineContext().ensureActive()
                        var original: File? = null
                        val saved = publishHotspotJpeg(ctx, source, cameraName) { name ->
                            original = keepHotspotOriginal(TetherStore.dir(ctx), source, name)
                        }
                        withContext(Dispatchers.Main.immediate) {
                            if (!isCurrent(token)) throw CancellationException()
                            if (saved) {
                                val file = checkNotNull(original)
                                if (published.add(file.name)) {
                                    exports.receive(file, receiveStart, cameraName)
                                    if (!isCurrent(token)) throw CancellationException()
                                    publishPhoto(file, 0, token)
                                    DebugLog.i("tether| 手机热点入列 count=${published.size}")
                                }
                                listening()
                            } else TetherBus.gallerySaveFailure.value = SystemClock.elapsedRealtimeNanos()
                            saved
                        }
                    }) { hint ->
                    scope.launch {
                        val state = TetherBus.state.value
                        if (isCurrent(token) && state is TetherBus.State.Connecting)
                            TetherBus.state.value = state.copy(hint = hint)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DebugLog.e("tether| 手机热点接收失败", e)
                "手机热点接收中断，请检查相机连接和手机存储后重试"
            }
            if (isCurrent(token)) {
                shutdown(stopService = true)
                TetherBus.state.value = TetherBus.State.Failed(result, phoneHost = host)
            }
        }
    }

    private fun scanUsb() {
        resetSession()
        wifiMode = false
        val token = epoch
        connectionJob = scope.launch {
            try {
                if (!packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
                    throw IOException("这台设备的系统没有声明 USB Host，请使用 Wi-Fi 联机")
                }
                val usb = getSystemService(UsbManager::class.java)
                val device = withContext(Dispatchers.IO) { AndroidMtpBridge.findCamera(usb) }
                if (!isCurrent(token)) return@launch
                DebugLog.i("tether| 扫描完成：${usb.deviceList.size} 台 USB 设备，命中相机=${device?.deviceName ?: "无"}")
                if (device == null) TetherBus.state.value = TetherBus.State.NoDevice
                else tryConnect(device, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrent(token)) TetherBus.state.value = TetherBus.State.Failed(
                    e.message ?: "无法识别 USB 相机")
            }
        }
    }

    override fun onDestroy() {
        exports.onIdle = {}
        shutdown(stopService = false)
        scope.cancel()
        super.onDestroy()
    }

    /** 复位旧会话（连接失败重试/换通道时）：关旧桥、清 stopping，允许重新连接。
     *  （原"已有活动会话则忽略"会让 Failed 后的重试卡死——桥还挂着但循环已死。） */
    private fun resetSession() {
        epoch++
        connectionJob?.cancel()
        connectionJob = null
        permWatch?.cancel()
        runCatching { bridge?.close() }
        bridge = null
        session = null
        usbDeviceName = null
        stopping.set(false)
        TetherBus.profile.value = CameraProfiles.UNKNOWN
        TetherBus.state.value = TetherBus.State.Idle
    }

    /** 发起连接：有权限直连，没权限走系统授权弹窗（结果回到 usbReceiver）。 */
    private fun tryConnect(device: UsbDevice, token: Long) {
        if (!isCurrent(token) || !UsbCameraSupport.supportsMtp(device)) return
        usbDeviceName = device.deviceName
        val usb = getSystemService(UsbManager::class.java)
        if (usb.hasPermission(device)) {
            DebugLog.i("tether| 已有权限，直连 ${device.deviceName}")
            connect(device, token)
        } else {
            DebugLog.i("tether| 请求 USB 授权（系统弹窗）device=${device.deviceName}")
            TetherBus.state.value = TetherBus.State.NeedPermission(
                device.productName ?: "USB 相机")
            val pi = PendingIntent.getBroadcast(
                this, token.toInt(),
                Intent(ACTION_USB_PERMISSION).setPackage(packageName).putExtra(EXTRA_EPOCH, token),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
            usb.requestPermission(device, pi)
            permWatch?.cancel()
            permWatch = scope.launch {
                delay(PERM_TIMEOUT_MS)
                if (isCurrent(token) && TetherBus.state.value is TetherBus.State.NeedPermission) {
                    epoch++ // 超时后的迟到回包不能把失败页面改回已连接。
                    DebugLog.e("tether| USB 授权 ${PERM_TIMEOUT_MS}ms 无回包" +
                            "（ROM 未弹窗 / 用户错过 / OTG 未开）")
                    TetherBus.state.value = TetherBus.State.Failed(
                        "没等到系统授权窗口。" +
                                DeviceCompat.otgHint(DeviceCompat.localOem()) +
                                "；也可以拔线重插，或换一根 OTG 转接线后重试")
                }
            }
        }
    }

    private fun connect(device: UsbDevice, token: Long) {
        if (!isCurrent(token)) return
        connectionJob = scope.launch {
            var opened: MtpBridge? = null
            try {
                TetherBus.state.value = TetherBus.State.Connecting(
                    device.productName ?: "USB 相机", "请保持相机开机，并关闭其他相机传输应用")
                withContext(Dispatchers.IO) {
                    // 即使构造期间取消，finally 也持有新桥并释放它。
                    opened = AndroidMtpBridge(device, getSystemService(UsbManager::class.java))
                }
                if (isCurrent(token)) startSession(opened!!, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DebugLog.e("tether| 连接失败", e)
                if (isCurrent(token)) TetherBus.state.value = TetherBus.State.Failed(
                    e.message ?: "连接失败")
            } finally {
                runCatching { opened?.close() }
                if (bridge === opened) bridge = null
            }
        }
    }

    /**
     * 桥就绪后的公共收尾：记状态 → 建会话 → 起监听循环。USB 与 Wi-Fi 两条通道
     * 只在"怎么拿到桥"上不同，拿到之后完全一样（历史教训：这段曾经各写一份，
     * 改一处忘一处）。
     */
    private suspend fun startSession(b: MtpBridge, token: Long) {
        if (!isCurrent(token)) return
        bridge = b
        // 连上就顺手回收一次：只删"相册已有副本 + 满 24 小时"的私有原图。
        // 不下手的话每拍一轮就多上百 MB（用户 2026-10-21 反馈的存储问题）。
        withContext(Dispatchers.IO) {
            runCatching { TetherStore.reclaim(this@TetherService, minAgeMs = DAY_MS) }
                .onFailure { DebugLog.i("store| 自动回收跳过：${it.message}") }
        }
        if (!isCurrent(token)) return
        TetherBus.profile.value = b.profile
        val dir = File(filesDir, "tether").apply { mkdirs() }
        val s = TetherSession(b, dir, listener = SessionListener(b.displayName, token)) { name ->
            CaptureNames.next(this, name, AutoExport.recipe.value?.name)
        }
        session = s
        TetherBus.state.value = TetherBus.State.Connected(b.displayName, 0, 0)
        runWatchLoop(s, b, token)
    }

    /**
     * WiFi 直连（M13a）：WiFi 网络显式挑选（TRANSPORT_WIFI）→ PtpIpBridge
     * （握手 + 会话）→ 与 USB 完全相同的会话/监听链。断线语义：无 DETACHED
     * 广播，靠轮询循环异常兜底（见 [runWatchLoop]）。
     */
    private fun connectWifi(host: String, port: Int) {
        resetSession()
        val token = epoch
        connectionJob = scope.launch {
            var opened: PtpIpBridge? = null
            try {
                TetherBus.state.value = TetherBus.State.Connecting("WiFi · $host")
                // M13b-1：三形态网络判定（相机热点直连 / 手机热点反向联机 /
                // 同一路由）——手机作热点时没有可绑定的 WiFi Network，[NetBinding]
                // 允许 null（不绑定，走主路由表）。
                val binding = withContext(Dispatchers.IO) {
                    PtpIpBridge.resolveNetwork(this@TetherService, host)
                }
                if (binding.mode == NetBinding.Mode.NONE) throw IOException(
                    // ⚠️ 文案只提"连相机热点"（2026-10-20 方案定稿后）：反向联机
                    // 已关闭，再教用户"开手机热点让相机来连"只会白试一轮。
                    // 菜单路径取自机型表（未知机型 = 尼康通用口径），别在文案里
                    // 再写一份——两处写死必然漂移。
                    "手机与相机不在同一网络——请先在系统设置里连入相机热点" +
                    "（相机菜单${CameraProfiles.UNKNOWN_NIKON.menuPathText}，" +
                    "IP 用默认 ${CameraProfile.DEFAULT_NIKON_AP_HOST}）")
                DebugLog.i("tether| 网络形态=${binding.mode} 绑定=${binding.network}")
                // 正式入口仍为相机热点。网络绑定形态不能证明相机工作模式，
                // 也不能靠等待握手窗口代替 WTU 配对与传输任务协议。
                val guid = PtpIpBridge.loadGuid(this@TetherService)
                val deadline = SystemClock.elapsedRealtime() + HOTSPOT_FAIL_MS
                var attempt = 0
                var b: PtpIpBridge? = null
                while (b == null && isCurrent(token) &&
                       SystemClock.elapsedRealtime() < deadline) {
                    attempt++
                    try {
                        b = withContext(Dispatchers.IO) {
                            PtpIpBridge(binding.network, host, port, guid).also { opened = it }
                        }
                    } catch (e: PtpException) {
                        // InitFail：TCP 通但相机拒绝（未配对 / 不在配对等待态）
                        if (attempt == 1 || attempt % 10 == 0) DebugLog.i(
                            "tether| 连接重试 attempt=$attempt（${e.message}）")
                        TetherBus.state.value = TetherBus.State.Connecting(host)
                        delay(RETRY_INTERVAL_MS)
                    } catch (e: IOException) {
                        // TCP 不通：相机 Wi-Fi 未开 / 向导中断网重连中
                        TetherBus.state.value = TetherBus.State.Connecting(host)
                        delay(RETRY_INTERVAL_MS)
                    }
                }
                if (b == null) {
                    throw IOException(
                        "连不上相机——请确认相机已选" +
                        CameraProfiles.UNKNOWN_NIKON.menuPathText +
                        "并显示热点，且手机已连入该热点（IP 默认 " +
                        CameraProfile.DEFAULT_NIKON_AP_HOST + "）")
                }
                DebugLog.i("tether| 连接建立 attempt=$attempt（${binding.mode}）")
                if (isCurrent(token)) startSession(b, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: PtpException) {
                // 相机协议层拒绝（如 OpenSession 0x2005）：给用户菜单切换指引
                DebugLog.e("tether| WiFi 连接被相机拒绝 $host:$port", e)
                if (isCurrent(token)) TetherBus.state.value = TetherBus.State.Failed(
                    "相机拒绝了连接（${e.message}）。请结束相机当前连接，" +
                    "改用「连接到智能设备 → Wi-Fi 连接」的相机热点后重试")
            } catch (e: Exception) {
                DebugLog.e("tether| WiFi 连接失败 $host:$port", e)
                if (isCurrent(token)) TetherBus.state.value = TetherBus.State.Failed(
                    e.message ?: "连接失败，请检查相机 Wi-Fi 与热点连接")
            } finally {
                runCatching { opened?.close() }
                if (bridge === opened) bridge = null
            }
        }
    }

    /**
     * 监听主循环：2s 轮询差分；事件线程只做加速器（踢空无害，差分幂等）。
     * Wi-Fi 没有"拔线广播"，循环异常即落 Failed 收尾，不静默死亡。
     */
    private suspend fun runWatchLoop(s: TetherSession, b: MtpBridge, token: Long) {
        val eventThread = scope.launch(Dispatchers.IO) {
            while (isCurrent(token)) {
                if (b.nextEvent() == null) break   // 通道关闭 → 退纯轮询
                tick.trySend(Unit)
            }
        }
        try {
            while (isCurrent(token) && currentCoroutineContext().isActive) {
                withContext(Dispatchers.IO) { s.syncOnce() }
                withTimeoutOrNull(2000) { tick.receive() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCurrent(token)) {
                DebugLog.e("tether| 监听循环异常终止", e)
                // UI 只给一步动作，技术细节留在日志堆栈里（尼康未开放第三方开 Wi-Fi
                // 的接口，SnapBridge 走 BLE 配对，本项目尚未实现）
                TetherBus.state.value = TetherBus.State.Failed(
                    if (wifiMode) "连接已中断，请重新打开相机 Wi-Fi 后连接"
                    else e.message ?: "USB 连接已中断，请检查线缆和相机后重连")
            }
        } finally {
            eventThread.cancel()
        }
    }

    private inner class SessionListener(private val deviceName: String, private val token: Long) :
        TetherSession.Listener {
        override fun onCardCount(count: Int) { scope.launch { update(count, null) } }
        private var downloadStart: Long? = null
        override fun onDownloadStart(name: String) {
            downloadStart = SystemClock.elapsedRealtime()
            scope.launch { update(session?.cardCount ?: 0, name) }
        }
        override fun onDownloaded(file: File, pending: Int) {
            val started = downloadStart
            // IO 回调先回到生命周期所在的主线程，再检查代次和发布；避免
            // 检查与发布之间被取消/换通道插入，导致停止后旧图仍自动打开。
            scope.launch {
                if (!isCurrent(token)) return@launch
                val n = session?.downloaded ?: 0
                update(session?.cardCount ?: 0, null)
                val handled = exports.receive(file, started, file.name) {
                    GallerySaver.saveJpeg(this@TetherService, file) &&
                        GallerySaver.verifiedCopy(this@TetherService, file)
                }
                if (!isCurrent(token)) return@launch
                publishPhoto(file, pending, token)
                // 原图再往系统相册存一份（2026-10-21 用户点单）。放 IO 线程、失败不影响
                // 联机：存相册是附加动作，不能因为权限/空间问题打断下载循环。
                if (!handled) scope.launch(Dispatchers.IO) {
                    if (GallerySaver.saveJpeg(this@TetherService, file)) {
                        DebugLog.i("gallery| 已存相册 ${file.name}")
                    } else if (GallerySaver.isJpeg(file.name)) {
                        TetherBus.gallerySaveFailure.value = android.os.SystemClock.elapsedRealtimeNanos()
                    }
                }
                DebugLog.i("tether| 累计下载 $n 张" +
                        if (pending > 0) "（待传 $pending）" else "")
            }
        }

        private fun update(cardCount: Int, downloading: String?) {
            if (!isCurrent(token)) return
            val n = session?.downloaded ?: 0
            TetherBus.state.value = if (downloading != null) {
                TetherBus.State.Downloading(deviceName, downloading, cardCount, n)
            } else {
                TetherBus.State.Connected(deviceName, cardCount, n)
            }
        }
    }

    private fun shutdown(stopService: Boolean) {
        if (!stopping.compareAndSet(false, true)) {
            if (stopService) finishWhenIdle()
            return
        }
        epoch++
        connectionJob?.cancel()
        permWatch?.cancel()
        runCatching { bridge?.close() }
        bridge = null
        session = null
        usbDeviceName = null
        TetherBus.profile.value = CameraProfiles.UNKNOWN
        TetherBus.state.value = TetherBus.State.Idle
        AutoExport.recipe.value = null
        if (stopService) finishWhenIdle()
    }

    // ---- 通知 ----

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_colortrace)
            .setContentTitle("追色引擎 · 联机拍摄")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(true)
            .addAction(0, "断开", PendingIntent.getService(
                this, 0,
                Intent(this, TetherService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE))
            .build()

    companion object {
        private const val CHANNEL_ID = "tether"
        const val NOTIF_ID = 43
        private const val ACTION_CANCEL = "com.colortrace.poc.tether.CANCEL"
        private const val ACTION_USB_PERMISSION =
            "com.colortrace.poc.tether.USB_PERMISSION"
        private const val ACTION_CONNECT_WIFI = "com.colortrace.poc.tether.CONNECT_WIFI"
        private const val ACTION_PHONE_HOTSPOT = "com.colortrace.poc.tether.PHONE_HOTSPOT"
        private const val EXTRA_AFTER_PAIR = "after_pair"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"
        private const val EXTRA_EPOCH = "epoch"
        const val DEFAULT_PORT = 15740

        /** USB 授权回包等待上限。系统弹窗通常 1s 内出现，12s 足够；超过就是
         *  ROM 没弹/用户错过/OTG 没开——继续转圈只会让人以为卡死。 */
        private const val PERM_TIMEOUT_MS = 12_000L

        /** 自动回收私有原图的年龄门槛（刚拍的可能还在编辑，不碰）。 */
        private const val DAY_MS = 24 * 60 * 60 * 1000L

        /** 相机热点（WIFI）形态的快速失败上限：网络与 IP 都已就绪，连不上就是
         *  相机没开服务——12s 足够容忍相机慢启动，不给用户干等的观感。 */
        private const val HOTSPOT_FAIL_MS = 12_000L

        /** 配对窗口探测间隔（0.4s 实测可用，留余量）。 */
        private const val RETRY_INTERVAL_MS = 600L

        fun startPhoneHotspot(ctx: Context, host: String, afterPair: Boolean = false) {
            ensureChannel(ctx)
            try {
                ctx.startForegroundService(Intent(ctx, TetherService::class.java)
                    .setAction(ACTION_PHONE_HOTSPOT).putExtra(EXTRA_HOST, host)
                    .putExtra(EXTRA_AFTER_PAIR, afterPair))
            } catch (e: Exception) {
                TetherBus.state.value = TetherBus.State.Failed("手机热点服务启动失败：${e.message}")
            }
        }

        fun start(ctx: Context) {
            ensureChannel(ctx)
            try {
                ctx.startForegroundService(Intent(ctx, TetherService::class.java))
            } catch (e: Exception) {
                // 兜底：manifest 类名/FGS 限制类问题的显式暴露（不再无声崩 UI）
                DebugLog.e("tether| 服务启动失败", e)
                TetherBus.state.value = TetherBus.State.Failed("服务启动失败：${e.message}")
            }
        }

        /** WiFi 直连（M13a）：[host] 相机 IP（AP 模式固定 192.168.1.1），
         *  [port] 默认 15740。 */
        fun startWifi(ctx: Context, host: String, port: Int) {
            ensureChannel(ctx)
            try {
                ctx.startForegroundService(
                    Intent(ctx, TetherService::class.java)
                        .setAction(ACTION_CONNECT_WIFI)
                        .putExtra(EXTRA_HOST, host)
                        .putExtra(EXTRA_PORT, port))
            } catch (e: Exception) {
                DebugLog.e("tether| 服务启动失败（WiFi）", e)
                TetherBus.state.value = TetherBus.State.Failed("服务启动失败：${e.message}")
            }
        }

        /** 断开（与通知栏「断开」同款：走 CANCEL 消息让服务自行收尾）。 */
        fun stop(ctx: Context) {
            ctx.startService(
                Intent(ctx, TetherService::class.java).setAction(ACTION_CANCEL))
        }

        fun ensureChannel(ctx: Context) {
            val mgr = ctx.getSystemService(NotificationManager::class.java)
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "联机拍摄",
                                        NotificationManager.IMPORTANCE_LOW).apply {
                        description = "相机联机的连接状态与新片下载"
                    })
            }
        }
    }
}
