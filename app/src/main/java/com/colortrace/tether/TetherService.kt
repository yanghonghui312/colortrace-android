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
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.IBinder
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var bridge: MtpBridge? = null
    private var session: TetherSession? = null
    private val stopping = AtomicBoolean(false)

    /** 通道模式（M13a）：WiFi 直连模式下忽略 USB 广播（反之亦然）。 */
    private var wifiMode = false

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
                        ?.let { tryConnect(it) }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    DebugLog.i("tether| 相机已拔出")
                    shutdown(stopService = true)
                }
                ACTION_USB_PERMISSION -> {
                    permWatch?.cancel()   // 有回包就撤掉超时守卫
                    val device = IntentCompat.getParcelableExtra(
                        intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    val granted = intent.getBooleanExtra(
                        UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    DebugLog.i("tether| USB 授权结果 granted=$granted device=${device?.deviceName}")
                    if (granted) {
                        if (device != null) connect(device)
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
        wifiMode = false
        scope.launch {
            val usb = getSystemService(UsbManager::class.java)
            val device = withContext(Dispatchers.IO) { AndroidMtpBridge.findCamera(usb) }
            DebugLog.i("tether| 扫描完成：${usb.deviceList.size} 台 USB 设备，命中相机=${device?.deviceName ?: "无"}")
            if (device == null) {
                TetherBus.state.value = TetherBus.State.NoDevice
            } else {
                tryConnect(device)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        shutdown(stopService = false)
        scope.cancel()
        super.onDestroy()
    }

    /** 复位旧会话（连接失败重试/换通道时）：关旧桥、清 stopping，允许重新连接。
     *  （原"已有活动会话则忽略"会让 Failed 后的重试卡死——桥还挂着但循环已死。） */
    private fun resetSession() {
        permWatch?.cancel()
        runCatching { bridge?.close() }
        bridge = null
        session = null
        stopping.set(false)
        TetherBus.profile.value = CameraProfiles.UNKNOWN
        TetherBus.state.value = TetherBus.State.Idle
    }

    /** 发起连接：有权限直连，没权限走系统授权弹窗（结果回到 usbReceiver）。 */
    private fun tryConnect(device: UsbDevice) {
        val usb = getSystemService(UsbManager::class.java)
        if (usb.hasPermission(device)) {
            DebugLog.i("tether| 已有权限，直连 ${device.deviceName}")
            connect(device)
        } else {
            DebugLog.i("tether| 请求 USB 授权（系统弹窗）device=${device.deviceName}")
            TetherBus.state.value = TetherBus.State.NeedPermission(
                device.productName ?: "USB 相机")
            val pi = PendingIntent.getBroadcast(
                this, 0,
                Intent(ACTION_USB_PERMISSION).setPackage(packageName),
                PendingIntent.FLAG_MUTABLE)
            usb.requestPermission(device, pi)
            permWatch?.cancel()
            permWatch = scope.launch {
                delay(PERM_TIMEOUT_MS)
                if (TetherBus.state.value is TetherBus.State.NeedPermission) {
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

    private fun connect(device: UsbDevice) {
        resetSession()
        scope.launch {
            try {
                val b = withContext(Dispatchers.IO) {
                    AndroidMtpBridge(device, getSystemService(UsbManager::class.java))
                }
                startSession(b)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DebugLog.e("tether| 连接失败", e)
                TetherBus.state.value = TetherBus.State.Failed(
                    e.message ?: "连接失败")
            }
        }
    }

    /**
     * 桥就绪后的公共收尾：记状态 → 建会话 → 起监听循环。USB 与 Wi-Fi 两条通道
     * 只在"怎么拿到桥"上不同，拿到之后完全一样（历史教训：这段曾经各写一份，
     * 改一处忘一处）。
     */
    private suspend fun startSession(b: MtpBridge) {
        // 连上就顺手回收一次：只删"相册已有副本 + 满 24 小时"的私有原图。
        // 不下手的话每拍一轮就多上百 MB（用户 2026-10-21 反馈的存储问题）。
        withContext(Dispatchers.IO) {
            runCatching { TetherStore.reclaim(this@TetherService, minAgeMs = DAY_MS) }
                .onFailure { DebugLog.i("store| 自动回收跳过：${it.message}") }
        }
        bridge = b
        TetherBus.profile.value = b.profile
        val dir = File(filesDir, "tether").apply { mkdirs() }
        val s = TetherSession(b, dir, listener = SessionListener(b.displayName))
        session = s
        TetherBus.state.value = TetherBus.State.Connected(b.displayName, 0, 0)
        runWatchLoop(s)
    }

    /**
     * WiFi 直连（M13a）：WiFi 网络显式挑选（TRANSPORT_WIFI）→ PtpIpBridge
     * （握手 + 会话）→ 与 USB 完全相同的会话/监听链。断线语义：无 DETACHED
     * 广播，靠轮询循环异常兜底（见 [runWatchLoop]）。
     */
    private fun connectWifi(host: String, port: Int) {
        resetSession()
        scope.launch {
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
                // ★ 配对窗口（2026-10-15 密集探测实证）：Z30 的 infra 通道只在相机
                // 显示"正在与计算机配对"时开放 PTP/IP 握手（窗口 ~17s，任意 GUID 都
                // ACK）；窗口外 TCP 超时，手动开 Wi-Fi 的既有连接态一律 InitFail(1)。
                // ⇒ 连接语义 = 密集重试等窗口，不是一次性尝试。
                // 两种形态的等待：相机热点（网络已就绪，连不上 = 相机没开服务）
                // 用短超时快速失败；手机热点要等配对窗口，保留长等待。
                val isCameraAp = binding.mode == NetBinding.Mode.WIFI
                val waitMs = if (isCameraAp) HOTSPOT_FAIL_MS else PAIRING_WAIT_MS
                val guid = PtpIpBridge.loadGuid(this@TetherService)
                val deadline = System.currentTimeMillis() + waitMs
                var attempt = 0
                var b: PtpIpBridge? = null
                while (b == null && !stopping.get() &&
                       System.currentTimeMillis() < deadline) {
                    attempt++
                    try {
                        b = withContext(Dispatchers.IO) {
                            PtpIpBridge(binding.network, host, port, guid)
                        }
                    } catch (e: PtpException) {
                        // InitFail：TCP 通但相机拒绝（未配对 / 不在配对等待态）
                        if (attempt == 1 || attempt % 10 == 0) DebugLog.i(
                            "tether| 连接重试 attempt=$attempt（${e.message}）")
                        TetherBus.state.value = TetherBus.State.Connecting(
                            if (isCameraAp) "正在连接相机…"
                            else "等待相机配对窗口…请在相机上走到「正在与计算机配对」页并停住")
                        delay(RETRY_INTERVAL_MS)
                    } catch (e: IOException) {
                        // TCP 不通：相机 Wi-Fi 未开 / 向导中断网重连中
                        TetherBus.state.value = TetherBus.State.Connecting(
                            if (isCameraAp) "正在连接相机…"
                            else "相机 Wi-Fi 未就绪，等待配对窗口…")
                        delay(RETRY_INTERVAL_MS)
                    }
                }
                if (b == null) {
                    throw IOException(
                        if (isCameraAp)
                            "连不上相机——请确认相机已选" +
                            CameraProfiles.UNKNOWN_NIKON.menuPathText +
                            "并显示热点，且手机已连入该热点（IP 默认 " +
                            CameraProfile.DEFAULT_NIKON_AP_HOST + "）"
                        else
                            "等待相机配对窗口超时——请在相机上重走「连接到PC → 网络设定 → " +
                            "创建配置文件」，连上热点后停在显示「正在与计算机配对」的页面，" +
                            "再点一次连接")
                }
                DebugLog.i("tether| 连接建立 attempt=$attempt（${binding.mode}）")
                startSession(b)
            } catch (e: CancellationException) {
                throw e
            } catch (e: PtpException) {
                // 相机协议层拒绝（如 OpenSession 0x2005）：给用户菜单切换指引
                DebugLog.e("tether| WiFi 连接被相机拒绝 $host:$port", e)
                TetherBus.state.value = TetherBus.State.Failed(
                    "相机拒绝了连接（${e.message}）——请确认相机 Wi-Fi 服务来源，" +
                    "可改用菜单「连接到电脑」建立 Wi-Fi 连接后重试")
            } catch (e: Exception) {
                DebugLog.e("tether| WiFi 连接失败 $host:$port", e)
                TetherBus.state.value = TetherBus.State.Failed(
                    e.message ?: "连接失败，请检查相机 Wi-Fi 与热点连接")
            }
        }
    }

    /**
     * 监听主循环：2s 轮询差分；事件线程只做加速器（踢空无害，差分幂等）。
     * Wi-Fi 没有"拔线广播"，循环异常即落 Failed 收尾，不静默死亡。
     */
    private suspend fun runWatchLoop(s: TetherSession) {
        val eventThread = scope.launch(Dispatchers.IO) {
            val b = bridge
            while (b != null && !stopping.get()) {
                if (b.nextEvent() == null) break   // 通道关闭 → 退纯轮询
                tick.trySend(Unit)
            }
        }
        try {
            while (!stopping.get() && scope.isActive) {
                withContext(Dispatchers.IO) { s.syncOnce() }
                withTimeoutOrNull(2000) { tick.receive() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!stopping.get()) {
                DebugLog.e("tether| 监听循环异常终止", e)
                // UI 只给一步动作，技术细节留在日志堆栈里（尼康未开放第三方开 Wi-Fi
                // 的接口，SnapBridge 走 BLE 配对，本项目尚未实现）
                TetherBus.state.value = TetherBus.State.Failed(
                    "若连接断开，请重新打开相机 Wi-Fi")
            }
        } finally {
            eventThread.cancel()
        }
    }

    private inner class SessionListener(private val deviceName: String) :
        TetherSession.Listener {
        override fun onCardCount(count: Int) = update(count, null)
        override fun onDownloadStart(name: String) = update(
            session?.cardCount ?: 0, name)
        override fun onDownloaded(file: File, pending: Int) {
            val n = session?.downloaded ?: 0
            update(session?.cardCount ?: 0, null)
            TetherBus.downloads.tryEmit(TetherBus.Downloaded(file, pending))
            // 原图再往系统相册存一份（2026-10-21 用户点单）。放 IO 线程、失败不影响
            // 联机：存相册是附加动作，不能因为权限/空间问题打断下载循环。
            scope.launch(Dispatchers.IO) {
                if (GallerySaver.saveJpeg(this@TetherService, file)) {
                    DebugLog.i("gallery| 已存相册 ${file.name}")
                } else if (GallerySaver.isJpeg(file.name)) {
                    TetherBus.gallerySaveFailure.value = android.os.SystemClock.elapsedRealtimeNanos()
                }
            }
            DebugLog.i("tether| 累计下载 $n 张" +
                    if (pending > 0) "（待传 $pending）" else "")
        }

        private fun update(cardCount: Int, downloading: String?) {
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
            if (stopService) stopSelf()
            return
        }
        runCatching { bridge?.close() }
        bridge = null
        session = null
        TetherBus.profile.value = CameraProfiles.UNKNOWN
        TetherBus.state.value = TetherBus.State.Idle
        if (stopService) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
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
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"
        const val DEFAULT_PORT = 15740

        /** USB 授权回包等待上限。系统弹窗通常 1s 内出现，12s 足够；超过就是
         *  ROM 没弹/用户错过/OTG 没开——继续转圈只会让人以为卡死。 */
        private const val PERM_TIMEOUT_MS = 12_000L

        /** 自动回收私有原图的年龄门槛（刚拍的可能还在编辑，不碰）。 */
        private const val DAY_MS = 24 * 60 * 60 * 1000L

        /** ★ 配对窗口等待上限：相机配对向导的窗口实测 ~17s，但用户操作有
         *  快有慢，给 2.5 分钟（窗口外 TCP 超时 2s/次 + 0.6s 间隔 ≈ 3s/轮）。
         *  ⚠️ 仅用于手机热点（LOCAL）形态；相机热点（WIFI）走 [HOTSPOT_FAIL_MS]。 */
        private const val PAIRING_WAIT_MS = 150_000L

        /** 相机热点（WIFI）形态的快速失败上限：网络与 IP 都已就绪，连不上就是
         *  相机没开服务——12s 足够容忍相机慢启动，不给用户干等的观感。 */
        private const val HOTSPOT_FAIL_MS = 12_000L

        /** 配对窗口探测间隔（0.4s 实测可用，留余量）。 */
        private const val RETRY_INTERVAL_MS = 600L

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
