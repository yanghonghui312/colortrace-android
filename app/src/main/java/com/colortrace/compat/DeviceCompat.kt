package com.colortrace.compat

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.RequiresApi
import java.util.Locale

/**
 * 跨机型/跨 ROM 兼容层。只做三件事，不碰协议、不碰引擎：
 *  1. 认品牌（[Oem]）——各厂 OTG 开关 / 后台策略 / WLAN 助理路径不同，给一句"去哪点"；
 *  2. 挑前台服务类型（[foregroundTypeFor]）——联机是与外接设备的长连接，不是数据同步；
 *  3. 采集设备事实（[facts]）——出问题时用户截一张图就能说清现场。
 *
 * ⚠️ 刻意不做：不按品牌降级功能、不写"某品牌不支持"。品牌只影响文案，
 * 能力判定一律走真实探测（USB host 特性、权限状态、网络绑定结果）。
 */
enum class Oem(val label: String) {
    VIVO("vivo / iQOO"),
    OPPO("OPPO / 一加 / realme"),
    XIAOMI("小米 / Redmi"),
    HONOR("荣耀"),
    HUAWEI("华为"),
    SAMSUNG("三星"),
    MEIZU("魅族"),
    OTHER("其他品牌");

    /**
     * 插 OTG 线前是否**通常**要先开系统开关。
     * 依据各厂官方支持文档（vivo/OPPO 明确"默认关闭"；华为/荣耀多数默认开但仍留开关）。
     * 只用于决定"要不要多给一句指引"，不做能力判断。
     */
    val otgSwitchMatters: Boolean
        get() = this == VIVO || this == OPPO || this == XIAOMI ||
                this == HONOR || this == HUAWEI || this == MEIZU
}

/**
 * 设备事实快照（诊断用）。只读系统公开属性，**不采集任何可识别个人的信息**
 * （没有 IMEI / 序列号 / 账号 / 手机号 / 已连 Wi-Fi 列表，也不申请对应权限）。
 *
 * @param label 品牌+型号（"vivo V2324A"），厂商名与型号重复时只留一份
 * @param android "Android 16（API 36）"
 * @param abi 首选 ABI（"arm64-v8a"）；32 位机没有本包的原生库
 * @param usbHost 是否声明 android.hardware.usb.host（false ⇒ USB 联机不可用）
 * @param ramGb 物理内存（四舍五入到 GB）——只进日志，不上界面（用户嫌摊得太细）
 * @param heapMb Java 堆上限（MB）——同上，只进日志
 * @param notifGranted 通知权限（Android 13+ 拒绝后，前台服务通知不显示）
 * @param batteryUnrestricted 是否已加入电池优化白名单（国产 ROM 更看自家开关）
 */
data class DeviceFacts(
    val label: String,
    val android: String,
    val abi: String,
    val oem: Oem,
    val usbHost: Boolean,
    val ramGb: Int,
    val heapMb: Int,
    val notifGranted: Boolean,
    val batteryUnrestricted: Boolean,
) {
    /**
     * 界面/日志共用的一行摘要。
     * **刻意不含品牌标签、内存、堆**：品牌名和明细对用户没意义，界面上一行能念完就够；
     * 明细只进日志（排 OOM 时要看堆，界面上摆着反而像在报配置单）。
     */
    fun summary(): String = buildString {
        append(label).append(" · ").append(android).append(" · ").append(abi)
        append(" · ").append(if (usbHost) "USB Host 可用" else "无 USB Host")
    }

    /** 只进日志的明细（堆/内存），排 OOM 与性能问题时用。 */
    fun diagnostics(): String = "内存 ${ramGb}GB / 堆 ${heapMb}MB"
}

object DeviceCompat {

    /**
     * 品牌识别。**纯函数**（入参是两个字符串而不是直接读 Build），便于插桩覆盖面。
     *
     * 实测口径：iQOO 报 `vivo`、Redmi/POCO 报 `Xiaomi`、realme/一加 报各自名字、
     * 老荣耀（MagicOS 之前）报 `HUAWEI`——所以匹配要按"包含"而不是相等。
     * 顺序有讲究：HONOR 必须在 HUAWEI 之前判，别让老荣耀掉进华为分支。
     */
    fun oemOf(manufacturer: String?, brand: String?): Oem {
        val s = ((manufacturer.orEmpty()) + " " + (brand.orEmpty())).uppercase(Locale.ROOT)
        return when {
            s.contains("VIVO") || s.contains("IQOO") -> Oem.VIVO
            s.contains("OPPO") || s.contains("ONEPLUS") ||
                    s.contains("REALME") -> Oem.OPPO
            s.contains("XIAOMI") || s.contains("REDMI") ||
                    s.contains("POCO") -> Oem.XIAOMI
            s.contains("HONOR") -> Oem.HONOR
            s.contains("HUAWEI") -> Oem.HUAWEI
            s.contains("SAMSUNG") -> Oem.SAMSUNG
            s.contains("MEIZU") -> Oem.MEIZU
            else -> Oem.OTHER
        }
    }

    /** 当前机器品牌（UI 里到处要用，给个不带参数的便捷入口）。 */
    fun localOem(): Oem = oemOf(Build.MANUFACTURER, Build.BRAND)

    /**
     * USB 连不上时"先看哪里"的一句话。
     *
     * **文案不带品牌名**（2026-10-21 用户指出）：每台手机只会看到自己那条路径，
     * 前面再挂一句"vivo/iQOO：…"只会让别的机型看着像没适配。品牌只在代码里用来
     * 选分支，不上界面。
     */
    fun otgHint(oem: Oem): String = when (oem) {
        Oem.VIVO ->
            "设置 → 其他网络与连接 → OTG。这个开关闲置几分钟会自动关，插线前看一眼"
        Oem.OPPO ->
            "设置 → 其他设置 → OTG 连接（ColorOS 15 起在「辅助功能与便利工具」）。" +
                    "插着线时开关是灰的，先拔线再开"
        Oem.XIAOMI ->
            "设置 → 连接与共享 → OTG 连接（部分版本在「其他设置」）"
        Oem.HONOR, Oem.HUAWEI ->
            "设置 → 更多连接 → OTG 连接（多数机型默认已开）"
        Oem.MEIZU -> "在设置顶部搜「OTG」，把开关打开"
        Oem.SAMSUNG, Oem.OTHER ->
            "在设置顶部搜「OTG」，有开关就打开。换根 OTG 转接线试试，普通充电线不行"
    }

    /**
     * 相机热点没有互联网时，系统容易把网络切回移动数据，表现是连上几十秒就断。
     * socket 已绑在 Wi-Fi 网络上（见 PtpIpBridge.resolveNetwork），但锁屏断 WLAN、
     * 智能切换这两项在系统设置里，只能引导用户去关。
     */
    fun wifiKeepHint(oem: Oem): String = when (oem) {
        Oem.XIAOMI ->
            "WLAN → WLAN 助理，关掉「自动切换移动数据」；" +
                    "再把「休眠时保持 WLAN 连接」设为始终"
        Oem.VIVO ->
            "WLAN → WLAN 助理，关掉「数据补充」和「智能选网」，锁屏也保持 WLAN 连接"
        Oem.OPPO -> "WLAN → 网络助理，关掉「智能网络切换」"
        Oem.HONOR, Oem.HUAWEI -> "WLAN → WLAN+，关掉「智能网络切换」"
        Oem.SAMSUNG -> "WLAN → 高级，关掉「智能网络切换」"
        Oem.MEIZU, Oem.OTHER ->
            "WLAN 设置里把「智能网络切换」「WLAN 助理」这类开关关掉"
    }

    /**
     * 前台服务类型。联机是与外接相机的长连接，对应 `connectedDevice`；原来的
     * `dataSync` 从 Android 15 起对 targetSdk 35+ 限 6 小时/24 小时（超时抛
     * RemoteServiceException），全天拍摄必踩，而 connectedDevice 没有上限。
     *
     * Android 14 起该类型有运行时前置条件（三选一）：清单声明 CHANGE_WIFI_STATE /
     * CHANGE_NETWORK_STATE / NFC 等、持蓝牙运行时权限、或调过 requestPermission。
     * 本应用已声明 CHANGE_WIFI_STATE，USB 通道另外还会 requestPermission，两条路都稳。
     * API 28 及以下没有这个类型值，传 0。
     */
    fun foregroundTypeFor(sdk: Int): Int =
        if (sdk >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        else 0

    /** 采集设备事实。任何一项读不到都不抛——诊断信息缺一项也比整个帮助页崩了好。 */
    fun facts(ctx: Context): DeviceFacts {
        val mfr = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        val label = if (mfr.isEmpty()) model
        else if (model.startsWith(mfr, ignoreCase = true)) model
        else "$mfr $model"

        val am = ctx.getSystemService(ActivityManager::class.java)
        val ramGb = runCatching {
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            ((mi.totalMem / (1024.0 * 1024 * 1024)) + 0.5).toInt()
        }.getOrDefault(0)
        val heapMb = runCatching {
            (Runtime.getRuntime().maxMemory() / (1024 * 1024)).toInt()
        }.getOrDefault(0)

        val notifGranted = if (Build.VERSION.SDK_INT >= 33) {
            ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS") ==
                    PackageManager.PERMISSION_GRANTED
        } else true

        val batteryUnrestricted = runCatching {
            ctx.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(ctx.packageName) == true
        }.getOrDefault(false)

        return DeviceFacts(
            label = label,
            android = "Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）",
            abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "未知",
            oem = oemOf(mfr, Build.BRAND),
            usbHost = ctx.packageManager.hasSystemFeature(
                PackageManager.FEATURE_USB_HOST),
            ramGb = ramGb,
            heapMb = heapMb,
            notifGranted = notifGranted,
            batteryUnrestricted = batteryUnrestricted,
        )
    }

    /** 打开本应用的系统详情页（后台限制、权限都在这一页里）。 */
    fun openAppSettings(ctx: Context) {
        runCatching {
            ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { android.util.Log.w("compat", "无法打开应用详情页", it) }
    }

    /**
     * 打开系统的"电池优化"列表（不是直接申请白名单：那条要给清单加
     * REQUEST_IGNORE_BATTERY_OPTIMIZATIONS，且国产 ROM 根本不用这套，
     * 真正管用的是各自的自启动/后台策略，文案里已经分品牌写了）。
     */
    @RequiresApi(Build.VERSION_CODES.M)
    fun openBatteryOptimizationList(ctx: Context) {
        runCatching {
            ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { openAppSettings(ctx) }
    }

    /**
     * 这个系统能不能装本应用——**只用于文案解释，不参与任何功能开关**。
     *
     * 事实：HarmonyOS 5（NEXT）不再包含 AOSP，只能装 .hap，APK 根本装不上；
     * HarmonyOS 4.x 及以前的华为/荣耀仍是安卓底座，正常装。
     * 判定不出来的（隐藏 API 不可反射），所以帮助页只写"华为机型要看系统版本"，
     * 不在代码里假装能识别。
     */

    /** 联机页 USB 页签的指引（第 ④ 步是 OTG 提示，只在该品牌有这个开关时出现）。 */
    fun usbSteps(oem: Oem): List<String> = buildList {
        add("① 相机 USB 模式选择照片传输（PTP/MTP）；若有「MTP/PTP」选项请选择它，不选 USB 视频或 iPhone 模式")
        add("② OTG 线连接手机——弹出「打开方式」时选 colortrace（若被系统「文件」占用，先拔掉重插）")
        add("③ 授权后在相机上拍一张，确认新照片传入；若连接时相机无法拍摄，该机型暂不支持此联机方式")
        if (oem.otgSwitchMatters) add("④ 插上没反应：${otgHint(oem)}")
    }

    /** 兼容性自检项（帮助页逐条打勾/打叉，用户一眼能看出哪项没配好）。 */
    data class Check(val name: String, val ok: Boolean, val hint: String)

    fun checks(ctx: Context): List<Check> {
        val f = facts(ctx)
        return listOf(
            Check("USB Host（OTG）", f.usbHost,
                if (f.usbHost) "硬件支持" else "这台机器的系统没声明 USB Host，USB 联机用不了"),
            Check("通知权限", f.notifGranted,
                if (f.notifGranted) "已授权"
                else "未授权：联机照跑，但通知栏看不到进度"),
            Check("后台不受限制", f.batteryUnrestricted,
                if (f.batteryUnrestricted) "已加入电池优化白名单"
                // 2026-10-21 用户删掉了「连不上相机时」整块，这里只留一句通用去处，
                // 不再引用已不存在的小节名
                else "未加入：长时间联机可能被系统清掉，可在系统设置里允许后台运行"),
        )
    }
}
