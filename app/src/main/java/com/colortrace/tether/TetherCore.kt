package com.colortrace.tether

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.mtp.MtpDevice
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import com.colortrace.DebugLog
import java.io.File
import java.io.IOException

/**
 * 联机拍摄核心（M11a）：不写一行 PTP——框架自带的 `android.mtp.MtpDevice` 本身就是
 * PTP host。本文件两件事：
 *  1. [MtpBridge]：把 MtpDevice 包成可测替身（签名不出现 android.mtp 类型），真身
 *     [AndroidMtpBridge] 负责 USB 设备识别与下载落盘；
 *  2. [TetherSession]：纯逻辑差分下载会话——首轮只记忆存量（卡里可能上千张），之后
 *     只下没见过的；同一会话按句柄去重，同名的新对象独立落盘。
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
     * 阻塞等下一个 PTP 事件；相关事件返回非空刷新信号（可能是句柄或占位值，
     * 不能拿来下载），通道不可用/已关闭返回 null。事件只做"立刻再轮询一轮"
     * 的加速器，正确性不依赖它。
     */
    fun nextEvent(): Int?
}

/** 真身：包住 [MtpDevice]（相机 USB 模式须为 PTP）。 */
class AndroidMtpBridge(device: UsbDevice, usbManager: UsbManager) : MtpBridge {

    private val mtp = MtpDevice(device)
    private val eventCancellation = CancellationSignal()

    override val displayName: String

    /**
     * USB 通道的机型识别：DeviceInfo 的厂商/型号直接查表（USB 没有 PTP/IP 方言
     * 问题，[profile] 只用于 UI 文案与能力展示；未知机型走保守档）。
     */
    override val profile: CameraProfile

    /** 句柄枚举签名（只在变化时打日志，避免 2s 轮询刷屏）。 */
    private var lastEnumSig = ""

    init {
        val connection = usbManager.openDevice(device)
        if (connection == null) throw IOException("无法打开 USB 连接（被其他应用占用？）")
        // MtpDevice 同时支持 PTP/MTP；MSC、UVC、厂商遥控模式是不同通道。
        // open 接管 connection 的所有权，失败时框架也会关闭它。
        if (!mtp.open(connection)) {
            throw IOException(
                "相机 PTP/MTP 会话打开失败，请确认相机处于照片传输模式；" +
                "若被系统「文件」或其他相机应用占用，先退出它，再拔线重插并选择追色引擎")
        }
        // USB 端没有方言差异，机型只用于文案/能力展示；识别不到不报错
        val info = try {
            mtp.deviceInfo ?: throw IOException("相机未返回设备信息，请检查 USB 模式或重新连接")
        } catch (e: Exception) {
            mtp.close()
            throw e
        }
        profile = CameraProfiles.resolve(null, info.model, info.manufacturer)
        // 显示名：机型表全名（"尼康 Z30"）优先，与 Wi-Fi 通道口径一致；
        // 未知机型才退回 MTP 的厂商+型号串
        val mtpName = listOfNotNull(info.manufacturer, info.model)
            .filter { it.isNotBlank() }.joinToString(" ")
        displayName = profile.takeUnless { it.isFallback }?.fullName
            ?.takeIf { it.isNotBlank() }
            ?: mtpName.ifBlank { "相机" }
        DebugLog.i("tether| 已连接 $displayName（机型=${profile.id} " +
                "${profile.confidence.label}）")
        DebugLog.i("tether| USB 能力 operations=" + info.operationsSupported.joinToString(",") {
            "0x%04x".format(it)
        })
    }

    override fun listPhotoHandles(): IntArray {
        val sids = mtp.storageIds
        val out = UsbCameraSupport.enumerate(sids) { sid, format, parent ->
            mtp.getObjectHandles(sid, format, parent)
        }
        val sig = "storage=${sids?.size} handles=${out.size}"
        if (sig != lastEnumSig) {
            lastEnumSig = sig
            DebugLog.i("tether| 句柄枚举 $sig")
        }
        return out
    }

    override fun photoInfo(handle: Int): MtpPhoto? {
        val info = mtp.getObjectInfo(handle)
            ?: throw IOException("相机暂未返回照片信息")
        if (!isPhoto(info.name)) return null
        return MtpPhoto(handle, info.name, info.compressedSize.toLong())
    }

    override fun download(photo: MtpPhoto, dest: File): Boolean =
        runCatching {
            // FD 重载明确支持应用私有目录；路径重载的 API 契约要求外部存储。
            ParcelFileDescriptor.open(dest,
                ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE).use { fd ->
                mtp.importFile(photo.handle, fd)
            }
        }
            .onFailure { DebugLog.e("tether| importFile 失败 ${photo.name}", it) }
            .getOrDefault(false)

    override fun nextEvent(): Int? {
        return try {
            var result: Int? = null
            while (result == null) {
                val ev = mtp.readEvent(eventCancellation)
                if (UsbCameraSupport.shouldRefresh(ev.eventCode)) result = 1
            }
            result
        } catch (e: Exception) {
            DebugLog.i("tether| 事件通道关闭（转纯轮询）：${e.message}")
            null
        }
    }

    override fun close() {
        // 先取消阻塞事件读取，再释放框架设备，避免关闭时与事件线程互等。
        eventCancellation.cancel()
        runCatching { mtp.close() }
    }

    companion object {
        private val PHOTO_EXT = setOf("jpg", "jpeg", "heif", "heic", "hif")

        /** 扩展名过滤是跨厂商的鲁棒键（HEIF 的 PTP 格式码各固件不一，不硬编码）。 */
        fun isPhoto(name: String): Boolean {
            val dot = name.lastIndexOf('.')
            if (dot < 0) return false
            return name.substring(dot + 1).lowercase() in PHOTO_EXT
        }

        /** 按框架支持的接口能力找相机；多台设备时由调用方提示保留本次相机。 */
        fun findCamera(usbManager: UsbManager): UsbDevice? {
            val all = usbManager.deviceList.values.toList()
            for (d in all) {
                val classes = (0 until d.interfaceCount)
                    .joinToString("/") {
                        val iface = d.getInterface(it)
                        "${iface.interfaceClass}:${iface.interfaceSubclass}:${iface.interfaceProtocol}" +
                                " ep=${iface.endpointCount}"
                    }
                DebugLog.i("tether| USB 候选 ${d.deviceName} " +
                        "vid=${d.vendorId} pid=${d.productId} 接口类=[$classes] " +
                        "product=${d.productName}")
            }
            val candidates = UsbCameraSupport.candidates(all)
            if (candidates.size > 1) throw IOException(
                "检测到多台 PTP/MTP 设备，请只保留本次使用的相机后重试")
            if (candidates.isEmpty() && all.isNotEmpty()) throw IOException(
                "已检测到 USB 设备，但没有可用的 PTP/MTP 相机接口。" +
                        "请检查相机 USB 模式；充电、USB 视频、大容量存储和厂商遥控模式不能直接用于通用传图")
            return candidates.singleOrNull()
        }
    }
}

/**
 * 差分下载会话（可测核心）。[syncOnce] 一轮 = 句柄快照 → 差分 → 新句柄取详情
 * → 下载：
 *  - **句柄级增量**（Z30 实测教训：全量走树 2533 对象要 27s，逐个 getObjectInfo
 *    的 USB 往返不可接受；句柄快照 1 次调用，首轮 prime 零 info 调用）；
 *  - 初次 syncOnce 只记忆存量（不下历史照片）；重连 = 新会话重新 prime；
 *  - 落盘优先保留原名，已有同名文件则分配新名字（双卡/换相机/编号重置不串图）；
 *  - 先写临时文件并校验完整大小，再发布；失败按句柄重试，连败 3 次放弃。
 */
class TetherSession(
    private val bridge: MtpBridge,
    private val dir: File,
    private val listener: Listener = object : Listener {},
    private val jpegName: (String) -> String = { it },
) {
    interface Listener {
        fun onCardCount(count: Int) {}
        fun onDownloadStart(name: String) {}

        /** 一张落地。[pending] = 本会话"已入卡未下载"余量（连拍排队提示用，0 = 清空）。 */
        fun onDownloaded(file: File, pending: Int) {}
        fun onDownloadFailed(name: String, e: Exception) {}
    }

    private val knownHandles = HashSet<Int>()
    private val failures = HashMap<Int, Int>()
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
            if (h in knownHandles) continue
            var name = "照片"
            var partial: File? = null
            try {
                val p = bridge.photoInfo(h)
                if (p == null) { knownHandles.add(h); continue }
                name = p.name
                if (name.isBlank() || name == "." || name == ".." ||
                    name.any { it == '/' || it == '\\' || it == '\u0000' }) {
                    throw IOException("相机返回了无效的照片文件名")
                }
                listener.onDownloadStart(name)
                val dest = destination(if (GallerySaver.isJpeg(name)) jpegName(name) else name)
                partial = File.createTempFile(".tether-", ".part", dir)
                if (!bridge.download(p, partial) || partial.length() == 0L) {
                    throw IOException("下载未产出数据")
                }
                if (p.size > 0 && partial.length() != p.size) {
                    throw IOException("照片传输不完整：${partial.length()} / ${p.size} 字节")
                }
                if (!partial.renameTo(dest)) throw IOException("无法保存相机照片")
                downloaded++
                failures.remove(h)
                knownHandles.add(h)
                // 连拍排队余量（2026-10-14 三修·终版）：下载完成后**重新枚举**
                // 刷新 cardCount 再回调——下载期间新拍的照片入卡会立刻计入，
                // 余量 = 本会话新增 − 已下载（事件计数口径已退役，见字段注释）
                cardCount = runCatching { bridge.listPhotoHandles().size }
                    .onFailure { DebugLog.i("tether| 排队余量枚举失败（沿用旧值）: ${it.message}") }
                    .getOrDefault(cardCount)
                val pending = (cardCount - primeCardCount - downloaded).coerceAtLeast(0)
                listener.onDownloaded(dest, pending)
                out += dest
                DebugLog.i("tether| 已下载 $name（${dest.length()}B）")
            } catch (e: Exception) {
                partial?.delete()
                val n = (failures[h] ?: 0) + 1
                if (n >= MAX_RETRY) { knownHandles.add(h); failures.remove(h) }
                else failures[h] = n
                listener.onDownloadFailed(name, e)
                DebugLog.e("tether| 下载失败 $name（第 $n 次）", e)
            }
        }
        return out
    }

    private fun destination(name: String): File {
        val original = File(dir, name)
        if (!original.exists()) return original
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var suffix = 2
        while (true) {
            val candidate = File(dir, "${base}_${suffix++}$ext")
            if (!candidate.exists()) return candidate
        }
    }

    private companion object {
        const val MAX_RETRY = 3
    }
}
