package com.colortrace.tether

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.colortrace.DebugLog
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.util.UUID

/**
 * 联机 socket 的**网络绑定决策**（[PtpIpBridge.resolveNetwork] 的返回）。
 *
 * @param network 要绑定的 [Network]；`null` = **不绑定**（走系统主路由表）。
 * @param mode 命中的网络形态（日志/文案用）。
 */
data class NetBinding(val network: Network?, val mode: Mode) {
    enum class Mode {
        /** 相机热点直连 / 同一路由：目标落在某个 TRANSPORT_WIFI 网络的子网里。 */
        WIFI,

        /** 手机作热点（反向联机）：目标落在本机 tethering 接口（ap0 等）的子网里，
         *  该接口不对 App 暴露 Network，只能不绑定直连。 */
        LOCAL,

        /** 目标不在任何本机接口的子网里——手机与相机不同网。 */
        NONE,
    }
}

/**
 * WiFi 联机桥（M13a）：[MtpBridge] 的第二实现，按 USB 端 [AndroidMtpBridge] 同样的
 * 口径喂给 [TetherSession]——枚举组合链 / 扩展名甄别 / GetObject 流式落盘 / 事件通道
 * 阻塞读（含 8s probe 保活）。
 *
 * 异常契约（监听循环靠它区分"连接已死"与"组合不被支持"）：
 *  - [PtpException] = 降级信号（枚举链换下一档、photoInfo 当"非照片"）；
 *  - [IOException] = 连接级死亡，一律上抛 → 落 Failed 收尾。吞掉它会导致断线后
 *    每 2s 一次 Broken pipe 刷屏、UI 永远显示已连接（2026-10-14 真机实证）。
 *
 * TetherSession / TetherService / TetherScreen 全量复用。
 */
class PtpIpBridge(
    network: Network?,
    host: String,
    port: Int,
    guid: ByteArray,
    probeIntervalMs: Long = PtpIp.PROBE_INTERVAL_MS,
) : MtpBridge {

    private val conn = PtpIpConn(network, host, port, guid, probeIntervalMs)

    override val displayName: String

    /**
     * 识别出的机型（多机型 A 层）。握手名先定方言，DeviceInfo 的 Model 再校正
     * 一次——都在 OpenSession 之后、枚举之前完成，所以第一次 GetObjectInfo 就
     * 已经用上正确偏移。
     */
    override var profile: CameraProfile = CameraProfiles.UNKNOWN
        private set

    /**
     * 轮询日志去重：2s 一轮的 `存储=[…]` / `枚举命中 …` 每轮都打，3 分钟 90KB，
     * 半天就把 512KB 日志轮转掉、现场全丢。只在签名变化时打。
     */
    private var lastStorageSig: String? = null
    private var lastEnumSig: String? = null

    init {
        try {
            conn.connect()
            // ★ 握手名 → 机型 → 方言。必须在任何数据类操作之前落定：方言决定
            // DataPhase 与 ObjectInfo 文件名偏移，用错就是"全部 OK-空"或"文件名空"。
            profile = CameraProfiles.resolve(conn.cameraName, null)
            conn.dialect = profile.dialect
            DebugLog.i("ptpip| 机型识别（握手名）${conn.cameraName} → ${profile.id} " +
                    "(${profile.confidence.label})")
            // 操作顺序对齐 IkunBridge（Z30 实证）：**OpenSession 必须是握手后第一个
            // 操作**——会话前的操作（GetDeviceInfo）相机回 OK-空，且疑似污染会话
            // 状态（2026-10-13 真机"存储=[] 刷屏"的疑因之一）。
            try {
                conn.openSession()
            } catch (e: PtpException) {
                // 诊断一次"跳过会话直接枚举"是否可用（有的通道隐式带会话）
                val probe = runCatching { conn.getStorageIds() }
                DebugLog.e("ptpip| OpenSession 被拒 ${e.message}；无会话枚举探针 " +
                        "GetStorageIDs → " + (probe.getOrNull()?.toList()?.toString()
                        ?: "失败 ${probe.exceptionOrNull()?.message}"))
                runCatching { conn.close() }
                throw e
            }
            // GetDeviceInfo 移到会话后（仅取显示名；连接级异常照常上抛）
            val di = try { conn.getDeviceInfo() } catch (e: PtpException) {
                DebugLog.i("ptpip| GetDeviceInfo 被拒 ${e.message}（不影响连接）")
                null
            }
            // DeviceInfo 的 Model 比握手名规范（"Z 8" vs "Z_8_<serial>"），再校一次；
            // 型号变了才换方言（同品牌内方言一致，换的是文案与能力声明）
            val refined = CameraProfiles.resolve(conn.cameraName, di?.model, di?.manufacturer)
            if (refined.id != profile.id) {
                DebugLog.i("ptpip| 机型校正 ${profile.id} → ${refined.id}（DeviceInfo）")
                profile = refined
                conn.dialect = refined.dialect
            }
            // 显示名：机型表全名（"尼康 Z30"）优先——DeviceInfo 的厂商+型号串
            //（"NIKON CORPORATION Z 30"）对用户太长；未知机型才退回原始串/握手名。
            val diName = di?.let {
                listOfNotNull(it.manufacturer.takeIf { m -> m.isNotBlank() },
                              it.model.takeIf { m -> m.isNotBlank() })
                    .joinToString(" ").ifBlank { null }
            }
            displayName = profile.takeUnless { it.isFallback }?.fullName
                ?: diName
                ?: conn.cameraName
            DebugLog.i("ptpip| 桥就绪 $displayName 机型=${profile.id} " +
                    "通道=${profile.channels.joinToString { it.label }} (${host}:$port)")
        } catch (e: Exception) {
            // OpenSession / DeviceInfo 失败同样必须释放双通道。
            runCatching { conn.close() }
            throw e
        }
    }

    override fun listPhotoHandles(): IntArray {
        // 枚举组合链：PtpException（组合不被支持）降级下一档；IOException
        // （连接死亡）上抛——见类 KDoc 异常契约。
        //
        // ★ **单存储 vs 多存储（2026-10-20 官方文档复核后的修正）**：
        //  Z8/Z9/Z6III/Z7II/D780 这类**双卡槽**机身会返回多个 storage id。旧实现
        //  "第一个非空就返回"，一旦相机不认 0xFFFFFFFF 聚合、或聚合只覆盖主卡，
        //  第二张卡的照片就永远传不进来（静默漏片，最难查）。现在：
        //  - 单存储 → 保持原来的聚合优先快路径（Z30 行为不变）；
        //  - 多存储 → **逐存储枚举取并集**（句柄全局唯一，LinkedHashSet 去重），
        //    最后才用 0xFFFFFFFF 兜底。
        val sids = try { conn.getStorageIds() } catch (e: PtpException) {
            DebugLog.i("ptpip| GetStorageIDs 被拒 ${e.message}（降级直枚举）")
            IntArray(0)
        }
        // 只有存储列表变化才打（每 2s 都打会把日志轮转掉，见字段注释）
        val storageSig = sids.joinToString(",")
        if (storageSig != lastStorageSig) {
            lastStorageSig = storageSig
            DebugLog.i("ptpip| 存储=${sids.toList()}")
        }
        val aggregate = intArrayOf(0xFFFFFFFF.toInt(), PtpIp.FORMAT_JPEG, 0)
        if (sids.size <= 1) {
            val attempts = mutableListOf(
                aggregate,
                intArrayOf(0xFFFFFFFF.toInt(), 0, 0),
            )
            for (sid in sids) {
                attempts.add(intArrayOf(sid, PtpIp.FORMAT_JPEG, 0))
                attempts.add(intArrayOf(sid, 0, 0))
            }
            for (a in attempts) {
                val hs = enumerate(a) ?: continue
                if (hs.isEmpty()) continue
                logEnumHit(a, hs.size)
                return hs
            }
            return IntArray(0)
        }
        // 多卡槽：JPEG 过滤逐存储 → 全格式逐存储 → 聚合兜底
        val union = LinkedHashSet<Int>()
        val plans = mutableListOf<IntArray>()
        for (sid in sids) plans.add(intArrayOf(sid, PtpIp.FORMAT_JPEG, 0))
        for (sid in sids) plans.add(intArrayOf(sid, 0, 0))
        plans.add(aggregate)
        for (a in plans) {
            val hs = enumerate(a) ?: continue
            if (hs.isEmpty()) continue
            if (union.addAll(hs.toList())) logEnumHit(a, hs.size)
        }
        return union.toIntArray()
    }

    /** 一次 GetObjectHandles；被拒返回 null（降级下一档），连接级异常照常上抛。 */
    private fun enumerate(a: IntArray): IntArray? =
        try {
            conn.getObjectHandles(a[0], a[1], a[2])
        } catch (e: PtpException) {
            DebugLog.i("ptpip| 枚举(${a.hex()}) 被拒: ${e.message}")
            null
        }

    /** 命中组合与句柄数都没变 → 只是又轮询了一轮，不重复记账。 */
    private fun logEnumHit(a: IntArray, n: Int) {
        val sig = "${a.hex()}→$n"
        if (sig != lastEnumSig) {
            lastEnumSig = sig
            DebugLog.i("ptpip| 枚举命中 ${a.hex()} → $n 句柄")
        }
    }

    override fun photoInfo(handle: Int): MtpPhoto? {
        try {
            val info = conn.getObjectInfo(handle) ?: return null
            if (!isPhoto(info.name)) return null
            return MtpPhoto(handle, info.name, info.size)
        } catch (e: PtpException) {
            DebugLog.i("ptpip| ObjectInfo 拒绝 handle=$handle: ${e.message}")
            return null
        }
    }

    override fun download(photo: MtpPhoto, dest: File): Boolean =
        try {
            conn.getObjectToFile(photo.handle, dest) > 0
        } catch (e: PtpException) {
            DebugLog.e("ptpip| 下载被拒 ${photo.name}", e)
            false
        }

    override fun nextEvent(): Int? = conn.readEvent()

    override fun close() {
        runCatching { conn.close() }
    }

    private fun IntArray.hex(): String =
        joinToString(",") { "0x%08x".format(it) }

    companion object {
        /** 扩展名过滤（与 [AndroidMtpBridge.PHOTO_EXT] 同口径：跨厂商鲁棒键）。 */
        fun isPhoto(name: String): Boolean = AndroidMtpBridge.isPhoto(name)

        /**
         * 联机 socket 的网络绑定决策（相机热点 / 手机热点 / 同一路由 三形态统一入口）。
         *
         * 判据是**目标 IP 落在哪个本机接口的子网里**，不是"有没有 WiFi 网络"：
         * 手机作热点时 `allNetworks` 里所有网络都 wifi=false（ap0 不对 App 暴露
         * Network），按 WiFi 判会误报"未检测到 WiFi"（2026-10-14 真机实证）。
         *
         *  - 命中接口属于某个 TRANSPORT_WIFI 网络 → 绑定该 Network。★ 必须绑：
         *    相机热点无互联网时系统默认网络仍是移动数据，不绑会把 192.168.1.1
         *    路由出网（IkunBridge 实测坑）；
         *  - 命中接口但没有对应 Network（手机热点）→ 返回 null 不绑定，走主路由表；
         *  - 都不命中 → [NetBinding.Mode.NONE]（调用方报指引文案）。
         *
         * 旧实现取"第一个 WiFi 网络"不看子网，双频并发机型会绑错网络。
         * `allNetworks` 在 API 31 标 deprecated，但替代 API 只能注册回调逐个等，
         * 无法立刻枚举——保留并抑制告警。
         */
        @Suppress("DEPRECATION")
        fun resolveNetwork(ctx: Context, host: String): NetBinding {
            val ifaces = localInterfacesForHost(host)
            DebugLog.i("ptpip| 目标 $host 命中本机接口=$ifaces")
            val fallback = if (ifaces.isEmpty()) NetBinding.Mode.NONE
                           else NetBinding.Mode.LOCAL
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
                    ?: return NetBinding(null, fallback)
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                val iface = cm.getLinkProperties(n)?.interfaceName
                DebugLog.i("ptpip| 网络 $n iface=$iface wifi=$wifi")
                if (wifi && iface != null && iface in ifaces) {
                    return NetBinding(n, NetBinding.Mode.WIFI)
                }
            }
            return NetBinding(null, fallback)
        }

        /**
         * 目标 IP 落在哪些**本机接口**的子网里（手机热点 = ap0 / softap0，
         * 相机热点直连 = wlan0）。只用公开的 [NetworkInterface] 枚举——
         * ⚠️ Android 10+ 已禁止 App 读 `/proc/net/arp`，调研里的"ARP 表探测"
         * 自动发现路线在应用层不可用（发现方案要另找，见 M13b-2）。
         */
        fun localInterfacesForHost(host: String): Set<String> {
            val target = runCatching { InetAddress.getByName(host) }.getOrNull()
                ?.takeIf { it is Inet4Address }?.address ?: return emptySet()
            val out = linkedSetOf<String>()
            try {
                val all = NetworkInterface.getNetworkInterfaces() ?: return emptySet()
                while (all.hasMoreElements()) {
                    val iface = all.nextElement()
                    for (ia in iface.interfaceAddresses) {
                        if (ia.address !is Inet4Address) continue
                        if (sameSubnet(target, ia.address.address,
                                       ia.networkPrefixLength.toInt())) {
                            out += iface.name
                            break
                        }
                    }
                }
            } catch (e: SocketException) {
                DebugLog.e("ptpip| 接口枚举失败", e)
            }
            return out
        }

        /** IPv4 同子网判定（纯函数，插桩可测）。 */
        fun sameSubnet(a: ByteArray, b: ByteArray, prefixLen: Int): Boolean {
            if (a.size != 4 || b.size != 4 || prefixLen !in 0..32) return false
            val mask = if (prefixLen == 0) 0 else (-1 shl (32 - prefixLen))
            return (ipv4ToInt(a) and mask) == (ipv4ToInt(b) and mask)
        }

        private fun ipv4ToInt(b: ByteArray): Int =
            ((b[0].toInt() and 0xff) shl 24) or ((b[1].toInt() and 0xff) shl 16) or
            ((b[2].toInt() and 0xff) shl 8) or (b[3].toInt() and 0xff)

        /**
         * 发起端 GUID：按安装持久化（同设备同 GUID 的礼貌口径；Z30 免配对
         * 不校验，但保留给未来走「连接到电脑」配对语义的机型）。
         */
        fun loadGuid(ctx: Context): ByteArray {
            val sp = ctx.getSharedPreferences("tether", Context.MODE_PRIVATE)
            val existing = sp.getString(KEY_GUID, null)
            if (existing != null && existing.matches(Regex("[0-9a-fA-F]{32}"))) {
                return hexToBytes(existing)
            }
            val fresh = UUID.randomUUID().toString().replace("-", "")
            sp.edit().putString(KEY_GUID, fresh).apply()
            return hexToBytes(fresh)
        }

        private fun hexToBytes(hex: String): ByteArray =
            hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        private const val KEY_GUID = "ptp_initiator_guid"
    }
}
