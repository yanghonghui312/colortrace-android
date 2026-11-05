package com.colortrace.tether

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.mtp.MtpDevice
import com.colortrace.DebugLog
import java.io.File
import java.io.IOException

/**
 * 联机拍摄核心（M11a）：不写一行 PTP——框架自带的 `android.mtp.MtpDevice` 本身就是
 * PTP host。本文件两件事：
 *  1. [MtpBridge]：把 MtpDevice 包成可测替身（签名不出现 android.mtp 类型），真身
 *     [AndroidMtpBridge] 负责 USB 设备识别与下载落盘；
 *  2. [TetherSession]：纯逻辑差分下载会话——首轮只记忆存量（卡里可能上千张），之后
 *     只下没见过的；差分与去重按**文件名**（句柄跨重连会变，DSC_xxxx 稳定）。
 *
 * 线程归 [TetherService]；[TetherSession] 自身无线程、无 Android 依赖（除 File），
 * 插桩里喂 Fake bridge + 临时目录即可覆盖状态机。
 */

/** 卡内一张照片。 */
data class MtpPhoto(val handle: Int, val name: String, val size: Long)

/** MtpDevice 的可测替身。 */
interface MtpBridge : AutoCloseable {
    /** 相机显示名（厂商 + 型号）。 */
    val displayName: String

    /**
     * 识别出的机型（多机型适配）。默认回退档 = 未知机型；真身实现负责按
     * DeviceInfo / 握手名解析（[CameraProfiles.resolve]），UI 与方言都从这里取。
     */
    val profile: CameraProfile get() = CameraProfiles.UNKNOWN

    /**
     * 当前卡内照片句柄快照（**句柄级，一次 GetObjectHandles**）。
     * 首选 JPEG 格式码过滤（服务端过滤，快且只回照片）；空结果回退全量句柄
     * （parent=0 → 0xFFFFFFFF，Z30 实测根枚举只认后者）。兜底列表可能含
     * 视频/RAW 句柄，由 [photoInfo] 按扩展名甄别。
     */
    fun listPhotoHandles(): IntArray

    /** 单句柄详情；非照片（按扩展名）返回 null。只对"新句柄"调用——这正是
     *  增量枚举的提速点：首轮 prime 零 info 调用，新片只有个位数次调用。 */
    fun photoInfo(handle: Int): MtpPhoto?

    /** 下载一张照片到 dest；成功返回 true（框架内部分块传输）。 */
    fun download(photo: MtpPhoto, dest: File): Boolean

    /**
     * 阻塞等下一个 PTP 事件；有对象事件返回其句柄，通道不可用/已关闭返回
     * null（调用方自然退出事件线程）。事件只做"立刻再轮询一轮"的加速器——
     * 正确性完全不依赖它。
     */
    fun nextEvent(): Int?
}

/** 真身：包住 [MtpDevice]（相机 USB 模式须为 PTP）。 */
class AndroidMtpBridge(device: UsbDevice, usbManager: UsbManager) : MtpBridge {

    private val mtp = MtpDevice(device)
    private val connection = usbManager.openDevice(device)

    override val displayName: String

    /**
     * USB 通道的机型识别：DeviceInfo 的厂商/型号直接查表（USB 没有 PTP/IP 方言
     * 问题，[profile] 只用于 UI 文案与能力展示；未知机型走保守档）。
     */
    override val profile: CameraProfile

    /** 句柄枚举签名（只在变化时打日志，避免 2s 轮询刷屏）。 */
    private var lastEnumSig = ""

    init {
        if (connection == null) throw IOException("无法打开 USB 连接（被其他应用占用？）")
        // open=false 常见原因：①相机在 MTP/大容量档而非 PTP 档；
        // ②系统"MTP 主机"正占用接口（通知栏会显示"正在访问相机的文件"）
        if (!mtp.open(connection)) {
            connection.close()
            throw IOException(
                "PTP 会话打开失败：相机可能被系统\"文件\"应用占用——" +
                "拔掉重插并在弹出的选择器里选 colortrace 再试")
        }
        // USB 端没有方言差异，机型只用于文案/能力展示；识别不到不报错
        val info = runCatching { mtp.deviceInfo }.getOrNull()
        profile = CameraProfiles.resolve(null, info?.model, info?.manufacturer)
        // 显示名：机型表全名（"尼康 Z30"）优先，与 Wi-Fi 通道口径一致；
        // 未知机型才退回 MTP 的厂商+型号串
        val mtpName = listOfNotNull(info?.manufacturer, info?.model)
            .filter { it.isNotBlank() }.joinToString(" ")
        displayName = profile.takeUnless { it.isFallback }?.fullName
            ?.takeIf { it.isNotBlank() }
            ?: mtpName.ifBlank { "相机" }
        DebugLog.i("tether| 已连接 $displayName（机型=${profile.id} " +
                "${profile.confidence.label}）")
    }

    override fun listPhotoHandles(): IntArray {
        val sids = mtp.storageIds ?: return IntArray(0)
        val out = ArrayList<Int>()
        var viaFilter = false
        for (sid in sids) {
            // 首选：JPEG 格式码服务端过滤（1 次调用直达照片句柄）
            var hs = mtp.getObjectHandles(sid, FORMAT_JPEG, 0)
            if (hs == null || hs.isEmpty()) {
                hs = mtp.getObjectHandles(sid, FORMAT_JPEG, 0xFFFFFFFF.toInt())
            }
            if (hs != null && hs.isNotEmpty()) {
                viaFilter = true
                out.addAll(hs.toList())
                continue
            }
            // 兜底（HEIF-only 卡等）：全对象句柄，photoInfo 甄别
            var all = mtp.getObjectHandles(sid, 0, 0)
            if (all == null || all.isEmpty()) {
                all = mtp.getObjectHandles(sid, 0, 0xFFFFFFFF.toInt())
            }
            if (all != null) out.addAll(all.toList())
        }
        val sig = "storage=${sids.size} jpegFilter=$viaFilter handles=${out.size}"
        if (sig != lastEnumSig) {
            lastEnumSig = sig
            DebugLog.i("tether| 句柄枚举 $sig")
        }
        return out.toIntArray()
    }

    override fun photoInfo(handle: Int): MtpPhoto? {
        val info = mtp.getObjectInfo(handle) ?: return null
        if (!isPhoto(info.name)) return null
        return MtpPhoto(handle, info.name, info.compressedSize.toLong())
    }

    override fun download(photo: MtpPhoto, dest: File): Boolean =
        runCatching { mtp.importFile(photo.handle, dest.absolutePath) }
            .onFailure { DebugLog.e("tether| importFile 失败 ${photo.name}", it) }
            .getOrDefault(false)

    override fun nextEvent(): Int? {
        return try {
            var result: Int? = null
            while (result == null) {
                val ev = mtp.readEvent(null) ?: break   // 通道关闭 → 转纯轮询
                // 只有对象事件才取 objectHandle（非对象事件取它会抛
                // "Cannot obtain objectHandle"，实测 Z30 持续发 DevicePropChanged
                // 等）。事件仅用于踢轮询（排队余量以重新枚举为准，见 TetherSession
                // 三修）——数值语义不作依赖；0x4008（RequestObjectTransfer）虽带
                // 句柄但 MtpEvent 取它照样抛（Z30 实测），必须排除。
                val h = if (ev.eventCode in OBJECT_EVENTS) ev.objectHandle else 0
                if (h != 0) result = h
            }
            result
        } catch (e: Exception) {
            DebugLog.i("tether| 事件通道关闭（转纯轮询）：${e.message}")
            null
        }
    }

    override fun close() {
        runCatching { mtp.close() }
        runCatching { connection?.close() }
    }

    companion object {
        /** JPEG 的 PTP 格式码 = 0x3801（EXIF/JPEG）。⚠️ 旧值 0x3808 是 PICT——
         *  Z30 USB 实测该过滤恒回空、一直靠全量兜底链在工作（见本文件双档
         *  策略与 dev-log「M13a POC 落地」节）；2026-10-13 与 WiFi 端一起修正，
         *  过滤若命中则首轮枚举更快，回空仍走兜底，行为兼容。 */
        private const val FORMAT_JPEG = 0x3801
        private val PHOTO_EXT = setOf("jpg", "jpeg", "heif", "hif")
        /** 携带 objectHandle 参数的 PTP 事件码（ObjectAdded 0x4002/Removed
         *  0x4003/InfoChanged 0x4006）——事件**仅用于踢轮询**（排队余量以重新
         *  枚举为准，见 TetherSession 三修），数值语义不作依赖。注意 0x4008
         *  （RequestObjectTransfer）虽带句柄参数，但框架 MtpEvent 取它照样抛
         *  "Cannot obtain objectHandle"（Z30 实测）——必须排除，否则事件线程
         *  会被炸掉退化为纯轮询。 */
        private val OBJECT_EVENTS = setOf(0x4001, 0x4002, 0x4006)

        /** 扩展名过滤是跨厂商的鲁棒键（HEIF 的 PTP 格式码各固件不一，不硬编码）。 */
        fun isPhoto(name: String): Boolean {
            val dot = name.lastIndexOf('.')
            if (dot < 0) return false
            return name.substring(dot + 1).lowercase() in PHOTO_EXT
        }

        /** 找相机：优先 Still Image 接口类（PTP）设备；否则恰好唯一 USB 设备也认
         *  （用户是特意插线进来的）。零台或多头无标识 → null（UI 走指引态）。 */
        fun findCamera(usbManager: UsbManager): UsbDevice? {
            val all = usbManager.deviceList.values.toList()
            for (d in all) {
                val classes = (0 until d.interfaceCount)
                    .joinToString("/") { d.getInterface(it).interfaceClass.toString() }
                DebugLog.i("tether| USB 候选 ${d.deviceName} " +
                        "vid=${d.vendorId} pid=${d.productId} 接口类=[$classes] " +
                        "product=${d.productName}")
            }
            val still = all.filter { d ->
                (0 until d.interfaceCount).any {
                    d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE
                }
            }
            if (still.isNotEmpty()) return still.first()
            return if (all.size == 1) all[0] else null
        }
    }
}

/**
 * 差分下载会话（可测核心）。[syncOnce] 一轮 = 句柄快照 → 差分 → 新句柄取详情
 * → 下载：
 *  - **句柄级增量**（Z30 实测教训：全量走树 2533 对象要 27s，逐个 getObjectInfo
 *    的 USB 往返不可接受；句柄快照 1 次调用，首轮 prime 零 info 调用）；
 *  - 初次 syncOnce 只记忆存量（不下历史照片）；重连 = 新会话重新 prime；
 *  - 落盘 `dir/<相机原名>`，重名（磁盘已有）跳过下载直接回报；
 *  - 失败自动重试（句柄移出已知集），连败 3 次放弃该文件。
 */
class TetherSession(
    private val bridge: MtpBridge,
    private val dir: File,
    private val listener: Listener = object : Listener {},
) {
    interface Listener {
        fun onCardCount(count: Int) {}
        fun onDownloadStart(name: String) {}

        /** 一张落地。[pending] = 本会话"已入卡未下载"余量（连拍排队提示用，0 = 清空）。 */
        fun onDownloaded(file: File, pending: Int) {}
        fun onDownloadFailed(name: String, e: Exception) {}
    }

    private val knownHandles = HashSet<Int>()
    private val seenNames = HashSet<String>()
    private val failures = HashMap<String, Int>()
    private var primed = false

    /**
     * prime 时的句柄数，算"待传余量"用：卡内 − prime − 已下载。
     * 事件计数口径 2026-10-14 已退役（尼康事件 param1 不是可信 handle），改成每张
     * 下载完重新枚举——权威（真句柄真数量），代价 ~300ms/张，下载间隙串行可接受。
     */
    private var primeCardCount = 0

    /** 已成功下载张数（会话内累计）。 */
    var downloaded: Int = 0
        private set

    /** 卡内照片句柄数（最近一轮）。 */
    var cardCount: Int = 0
        private set

    /** 枚举 + 差分 + 下载一轮；返回本轮新落地的文件。 */
    fun syncOnce(): List<File> {
        val handles = bridge.listPhotoHandles()
        if (handles.size != cardCount) {
            // 句柄数变化（含首轮 prime）才打日志——2s 轮询不刷屏
            DebugLog.i("tether| 卡内句柄 ${cardCount} → ${handles.size}")
        }
        cardCount = handles.size
        listener.onCardCount(cardCount)
        if (!primed) {
            // prime：存量句柄全部标记已知，不下载（卡里可能上千张）
            primed = true
            knownHandles.addAll(handles.toList())
            primeCardCount = handles.size
            return emptyList()
        }
        val out = ArrayList<File>()
        for (h in handles) {
            if (!knownHandles.add(h)) continue   // 旧句柄
            val p = bridge.photoInfo(h) ?: continue   // 非照片（兜底句柄列表）
            if (p.name in seenNames) continue   // 同名去重（跨轮询双通道并发）
            listener.onDownloadStart(p.name)
            val dest = File(dir, p.name)
            try {
                if (!dest.exists()) {
                    if (!bridge.download(p, dest) || dest.length() == 0L) {
                        throw IOException("下载未产出数据")   // 通道无关措辞（USB importFile / WiFi getObject 共用）
                    }
                }
                downloaded++
                failures.remove(p.name)
                seenNames.add(p.name)
                // 连拍排队余量（2026-10-14 三修·终版）：下载完成后**重新枚举**
                // 刷新 cardCount 再回调——下载期间新拍的照片入卡会立刻计入，
                // 余量 = 本会话新增 − 已下载（事件计数口径已退役，见字段注释）
                cardCount = runCatching { bridge.listPhotoHandles().size }
                    .onFailure { DebugLog.i("tether| 排队余量枚举失败（沿用旧值）: ${it.message}") }
                    .getOrDefault(cardCount)
                val pending = (cardCount - primeCardCount - downloaded).coerceAtLeast(0)
                listener.onDownloaded(dest, pending)
                out += dest
                DebugLog.i("tether| 已下载 ${p.name}（${dest.length()}B）")
            } catch (e: Exception) {
                dest.delete()
                knownHandles.remove(h)   // 失败句柄移出已知集 → 下轮重试
                val n = (failures[p.name] ?: 0) + 1
                if (n >= MAX_RETRY) seenNames.add(p.name) else failures[p.name] = n
                listener.onDownloadFailed(p.name, e)
                DebugLog.e("tether| 下载失败 ${p.name}（第 $n 次）", e)
            }
        }
        return out
    }

    private companion object {
        const val MAX_RETRY = 3
    }
}
