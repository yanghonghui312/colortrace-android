package com.colortrace.tether

import android.net.Network
import com.colortrace.DebugLog
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * PTP/IP 协议层（M13a，自研）。协议 = 公开标准 CIPA DC-005-2005（PTP over
 * TCP/IP），知识源 = libgphoto2 ptpip.c / malc0mn/ptp-ip (MIT) / AirNEF 三方
 * 互证 + IkunBridge 在 Z30 上的行为实证（无 LICENSE，零代码移植）。
 *
 * 关键事实（全部进实现，★ = 真机 wire dump / 行为实证）：
 *  - **帧格式**：TCP 流上 `[u32 length][u32 type][payload]`，多字节一律小端；
 *  - **双 socket**：命令通道（op+data，端口 15740）与事件通道是两条 TCP 连接
 *    ——先命令通道握手拿 connection number，再开第二条连接发
 *    InitEventRequest(connection number)，事件从事件通道异步推送；
 *  - **保活**：事件通道每 8s 发 ProbeRequest，否则相机 ~10s 主动断连
 *    （间隔可注入便于插桩）★；
 *  - **操作集 = 与 USB PTP 同一套标准操作码**（GetDeviceInfo/OpenSession/
 *    GetStorageIDs/GetObjectHandles/GetObjectInfo/GetObject…）；
 *  - ★ **OperationRequest payload = [u32 DataPhase][u16 opcode][u32 tid][params]**
 *    ——尼康 Z30 实证口径：要数据的操作必须发 **2**（发 1 = 相机回 OK-空）；
 *    发 1 之前的首跑 = OpenSession 0x2005 / GetDeviceInfo 20s 静默；
 *  - ★ **数据阶段**：START_DATA 报总长（[tid][totalLen u64]）→
 *    **END_DATA 携带全部数据**（[tid][data…]，无中间 DATA 帧）——客户端必须
 *    累计 END_DATA payload[4:]，只认 DATA 帧 = "全部 OK-空"（同上轮真机实证；
 *    标准形态的 DATA 帧也兼容累计）；
 *  - ★ **字符串三层方言**（别想当然统一）：①**握手层**（Init 名 / 相机名）
 *    = null 结尾 UTF-16LE **无 count 字节**；②**ObjectInfo 数据集** = ISO
 *    count-byte 风格，文件名 count 偏移**自适配 42/52**（ISO 标准段 42；尼康
 *    Z30 实测落 52，多 10 字节私有尾段）；③**DeviceInfo 数据集** = count-byte
 *    字符串，且 extid 后可能多一个 u16 扩展版本（Z30 实测 0x006E），见
 *    [parseDeviceInfo]。三处一律**解码后校验**（文件名要像文件名、文本要可打印），
 *    对不上就判失败走兜底——脏偏移绝不吐乱码。
 *  - ★ **操作顺序**：OpenSession 必须是握手后第一个操作——会话前的操作
 *    相机回 OK-空；
 *  - **事务号**：Init* 用 0，此后每个事务从 1 递增，请求/数据/响应同号。
 *
 * 线程模型：命令通道 = 单线程使用（TetherService 的 syncOnce 轮询串行），
 * `synchronized(cmdLock)` 兜并发；事件通道 = 事件线程独占（readEvent 阻塞读 +
 * 超时隙里发 probe，同线程自洽）；close() **不取任何锁**（volatile 标志 +
 * 关 socket 让阻塞读抛异常退出——持锁 close 会与 readEvent 死锁，真机实证：
 * 断开按钮 19s 无响应）。
 */
object PtpIp {

    // ---- 帧类型（DC-005 §4） ----
    const val PKT_INIT_CMD_REQ = 1
    const val PKT_INIT_CMD_ACK = 2
    const val PKT_INIT_EVENT_REQ = 3
    const val PKT_INIT_EVENT_ACK = 4
    const val PKT_INIT_FAIL = 5
    const val PKT_OP_REQUEST = 6
    const val PKT_OP_RESPONSE = 7
    const val PKT_EVENT = 8
    const val PKT_START_DATA = 9
    const val PKT_DATA = 10
    const val PKT_CANCEL = 11
    const val PKT_END_DATA = 12
    const val PKT_PROBE_REQ = 13
    const val PKT_PROBE_RESP = 14

    // ---- PTP 操作码（用到的子集；与 USB 端 android.mtp 同一套标准） ----
    const val OP_GET_DEVICE_INFO = 0x1001
    const val OP_OPEN_SESSION = 0x1002
    const val OP_CLOSE_SESSION = 0x1003
    const val OP_GET_STORAGE_IDS = 0x1004
    const val OP_GET_OBJECT_HANDLES = 0x1007
    const val OP_GET_OBJECT_INFO = 0x1008
    const val OP_GET_OBJECT = 0x1009

    // ---- PTP 响应码（错误信息用；未列出的按 hex 透出） ----
    const val RESP_OK = 0x2001

    // ---- PTP 事件码 ----
    const val EV_OBJECT_ADDED = 0x4002
    const val EV_OBJECT_REMOVED = 0x4003
    const val EV_OBJECT_INFO_CHANGED = 0x4007
    const val EV_REQUEST_OBJECT_TRANSFER = 0x4009

    // ---- PTP/IP 数据阶段标记（OperationRequest 专属 4 字节字段；malc0mn/
    //      ptp-ip DataPhase 枚举 + IkunBridge 双互证）。⚠️ 尼康 Z30 实证口径：
    //      **1 = 声明无数据阶段（相机回 OK-空）**，**2 = 有数据阶段**——
    //      GetDeviceInfo/GetStorageIDs/GetObjectHandles/GetObjectInfo/GetObject
    //      这类要拿数据的操作必须发 2；发 1 的现象 = 全部 OK-空（2026-10-13
    //      真机日志"存储=[] 刷屏"的根因）。 ----
    const val DATA_PHASE_NO_DATA = 0x00000001
    const val DATA_PHASE_HAS_DATA = 0x00000002
    @Suppress("unused")
    const val DATA_PHASE_UNKNOWN = 0x00000003      // ⚠️ Responder 可直接断连，禁用

    /** 携带 objectHandle 参数的事件（取 param1 的集合口径，同 AndroidMtpBridge）。 */
    val OBJECT_EVENTS = setOf(EV_OBJECT_ADDED, EV_OBJECT_REMOVED,
                              EV_OBJECT_INFO_CHANGED, EV_REQUEST_OBJECT_TRANSFER)

    /** JPEG 的 PTP 格式码 = **0x3801**（EXIF/JPEG）。⚠️ 0x3808 是 PICT——首版
     *  误写 0x3808，真机 GetObjectHandles 回 0x2008 InvalidParameter 的元凶之一
     *  （USB 端 AndroidMtpBridge 同款错误，靠全量兜底链掩盖未暴露）。 */
    const val FORMAT_JPEG = 0x3801

    /** 事件通道保活间隔（相机 ~10s 无包即断，8s 留 20% 裕量——IkunBridge 口径）。 */
    const val PROBE_INTERVAL_MS = 8000L

    /**
     * ObjectInfo 数据集里**文件名 count 字节**的默认候选偏移：ISO 标准固定段 = 42；
     * 尼康 Z30 实测 = 52（多 10 字节私有尾段）。机型差异走 [PtpDialect]
     * （[CameraProfile] 表里逐机型给），这里只留兼容默认值。
     */
    val DEFAULT_OBJECT_INFO_OFFSETS = listOf(42, 52)

    // ---- 帧收发（测试的假相机直接复用，锁同一套编码） ----

    class Frame(val type: Int, val payload: ByteArray)

    /** 读一帧；流正常结束返回 null（对端关闭）。length 域不合理按流损坏抛 IOException。 */
    fun readFrame(input: InputStream, maxBytes: Int = 64 * 1024 * 1024): Frame? {
        val len = runCatching { readU32(input) }.getOrElse { e ->
            if (e is EOFException) return null else throw e
        }
        if (len < 8 || len > maxBytes) {
            throw IOException("PTP/IP 帧长度不合理：$len")
        }
        val type = readU32(input)
        val payload = ByteArray((len - 8).coerceAtLeast(0))
        var off = 0
        while (off < payload.size) {
            val n = input.read(payload, off, payload.size - off)
            if (n < 0) throw IOException("PTP/IP 帧不完整（peer 中途关闭）")
            off += n
        }
        return Frame(type, payload)
    }

    fun writeFrame(output: OutputStream, type: Int, payload: ByteArray = ByteArray(0)) {
        val head = ByteArrayOutputStream(8 + payload.size)
        head.write(u32(8 + payload.size))
        head.write(u32(type))
        head.write(payload)
        output.write(head.toByteArray())
        output.flush()
    }

    // ---- 小端编解码（PTP/IP 全小端） ----

    fun u16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
    fun u32(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
                                  ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte())
    fun u64(v: Long) = ByteArray(8).also {
        for (i in 0 until 8) it[i] = ((v shr (8 * i)) and 0xFF).toByte()
    }

    fun readU16(b: ByteArray, off: Int): Int = (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8)
    fun readU32(b: ByteArray, off: Int): Int = (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)
    fun readU64(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }

    private fun readU32(input: InputStream): Int {
        val b = ByteArray(4)
        var off = 0
        while (off < 4) {
            val n = input.read(b, off, 4 - off)
            if (n < 0) throw EOFException()
            off += n
        }
        return readU32(b, 0)
    }

    /** PTP String 编码（ISO 15740：u8 字符数含终止 null + UTF-16LE）——
     *  **只用于 ObjectInfo 数据集**（ISO 语义）。 */
    fun ptpString(s: String): ByteArray {
        val chars = s.toByteArray(Charsets.UTF_16LE)
        val out = ByteArray(1 + chars.size + 2)
        out[0] = (s.length + 1).toByte()
        chars.copyInto(out, 1)
        out[out.size - 2] = 0
        out[out.size - 1] = 0
        return out
    }

    /**
     * PTP/IP **握手层字符串**编码：null 结尾 UTF-16LE、**无 count 字节**
     * （DC-005 白皮书方言；IkunBridge 字节级互证——InitCommandRequest 的
     * 友好名与 InitCommandAck 的相机名都是这个形态，ISO count-byte 会把
     * "Z30_xxx" 误读成 "Z"）。
     */
    fun nullTermUtf16(s: String): ByteArray {
        val chars = s.toByteArray(Charsets.UTF_16LE)
        return chars + byteArrayOf(0, 0)
    }

    /** [nullTermUtf16] 的解码：返回 (字符串, 消费字节数含终止 null)；上限 256 字符。 */
    fun decodeNullTermUtf16(b: ByteArray, off: Int): Pair<String, Int>? {
        if (off >= b.size) return null
        val sb = StringBuilder()
        var i = off
        while (i + 1 < b.size && sb.length < 256) {
            val ch = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
            if (ch == 0) {
                if (sb.isEmpty()) return "" to 2
                return sb.toString() to (i + 2 - off)
            }
            sb.append(ch.toChar())
            i += 2
        }
        return null
    }

    /**
     * PTP String 解码 + **ASCII 变体兜底**：ISO 15740 的 String 是「u8 字符数
     * （含 null）+ UTF-16LE」，但 ObjectInfo 的文件名在部分实现（含 MTP 系与
     * 尼康固件实测口径）上是裸 ASCII null 结尾——判据：UTF-16LE 编码的 ASCII
     * 文本所有奇数字节必为 0x00，不满足即按 ASCII 读。返回 (值, 消费字节数)。
     */
    fun decodeString(b: ByteArray, off: Int): Pair<String, Int>? {
        if (off >= b.size) return null
        val count = b[off].toInt() and 0xFF
        // UTF-16LE 签名校验：前几个字符的奇数位应为 0x00（Nikon 文件名/厂商名
        // 是 ASCII）；若不满足且首字节像 ASCII 长度 → 按 ASCII 解。
        var looksUtf16 = true
        if (count in 1..(b.size - off - 1) / 2) {
            for (i in 0 until minOf(count, 4)) {
                if (b[off + 1 + i * 2 + 1] != 0.toByte()) { looksUtf16 = false; break }
            }
        } else looksUtf16 = false
        if (looksUtf16) {
            val sb = StringBuilder(count)
            for (i in 0 until count - 1) {   // 最后一位是终止 null
                sb.append((((b[off + 1 + i * 2].toInt() and 0xFF)) or
                          ((b[off + 1 + i * 2 + 1].toInt() and 0xFF) shl 8)).toChar())
            }
            return sb.toString() to (1 + count * 2)
        }
        // ASCII 兜底：读到 0x00 为止（上限 256 防失控）
        var end = off
        while (end < b.size && end - off < 256 && b[end] != 0.toByte()) end++
        if (end >= b.size) return null
        return String(b, off, end - off, Charsets.US_ASCII) to (end - off + 1)
    }

    // ---- InitFail 原因码（DC-005）：payload = u32 ----
    /** 响应端明确拒绝当前发起端；仅凭此码不能唯一确定配对或通道限制原因。 */
    const val INIT_FAIL_REJECTED = 0x00000001
    /** 响应端忙——多半已有别的客户端占着会话。 */
    const val INIT_FAIL_BUSY = 0x00000002
    const val INIT_FAIL_UNSPECIFIED = 0x00000003

    /**
     * InitFail 的**用户可见**指引（UI 直接显示，必须给能行动的动作，不能报
     * 技术码了事）。
     *
     * 旧提示要求所有机型选择「照相机控制」，但 Z30 没有此选项。PC 模式的
     * 配对/任务通道尚未验收，不在正式入口教用户反复重建 profile。
     */
    fun initFailHint(reason: Int): String = when (reason) {
        INIT_FAIL_REJECTED ->
            "相机拒绝了当前主机。计算机网络配置可能尚未与本机配对，或已配对到其他主机。" +
            "请结束相机当前连接，改用「连接到智能设备 → Wi-Fi 连接」的相机热点后重试"
        INIT_FAIL_BUSY ->
            "相机正忙（可能已有其他设备连着）。请先在相机上关闭现有连接再重试"
        else ->
            // ⚠️ 必须整体加括号再 .format——Kotlin 里 `+` 的优先级**低于**方法
            // 调用，写成 `"前缀" + "后缀".format(x)` 只会格式化后半段，
            // `%08x` 会原样漏给用户（插桩 `initFailHintPointsAtPairing…`
            // 抓到的真实 bug）。
            ("相机拒绝连接（InitFail 0x%08x）。请结束相机当前连接，重新开启" +
             "「连接到智能设备 → Wi-Fi 连接」的相机热点后重试").format(reason)
    }

    /** A32 数组解码（u32 count + u32 each）——GetObjectStorageIDs/Handles 数据段。 */
    fun decodeA32(b: ByteArray): IntArray {
        if (b.size < 4) return IntArray(0)
        val n = readU32(b, 0)
        val out = IntArray(minOf(n, (b.size - 4) / 4))
        for (i in out.indices) out[i] = readU32(b, 4 + i * 4)
        return out
    }

    fun a32(v: IntArray): ByteArray {
        val out = ByteArrayOutputStream(4 + v.size * 4)
        out.write(u32(v.size))
        for (x in v) out.write(u32(x))
        return out.toByteArray()
    }

    /**
     * ObjectInfo 数据集解析（GetObjectInfo 0x1008）——只取本链路要用的三样：
     * 文件名 / 对象格式 / 压缩后大小。
     *
     * 文件名 count 字节偏移 = **机型方言**（[PtpDialect.objectInfoNameOffsets]）：
     * ISO 标准固定段 = 42 字节；尼康 Z30 实测通道 = 52（wire dump 实证：
     * `Z30_0639.JPG` 的 count=13 落在 52，42 处是尼康私有的 10 字节尾段）。
     * 按候选顺序逐个试，校验 = 解码结果须"长得像文件名"（可见 ASCII + 含点号），
     * 全部落空返 null 交给调用方兜底。
     */
    fun parseObjectInfo(
        b: ByteArray,
        nameOffsets: List<Int> = DEFAULT_OBJECT_INFO_OFFSETS,
    ): PtpObjectInfo? {
        if (b.size < 42) return null
        val format = readU16(b, 4)
        val size = readU32(b, 8).toLong() and 0xFFFFFFFFL
        for (off in nameOffsets) {
            if (off >= b.size) continue
            val (name, _) = decodeString(b, off) ?: continue
            if (looksLikeFilename(name)) return PtpObjectInfo(name, format, size)
        }
        return null
    }

    /** 文件名形状校验（可见 ASCII、含点号、长度合理）。 */
    private fun looksLikeFilename(name: String): Boolean =
        name.length in 3..64 && name.contains('.') &&
                name.all { it.code in 0x20..0x7E }

    /** 扫描候选偏移时认的扩展名（强校验：正文里偶然出现的"xxx.jpg"不接）。 */
    private val KNOWN_FILE_EXTS = setOf(
        "JPG", "JPEG", "JPE", "HEIF", "HIF", "MOV", "MP4", "NEF", "DNG", "TIF", "TIFF")

    /**
     * **未入表机型首连自愈**：按机型表候选偏移解不出文件名时，在 [from]..[to]
     * 里逐字节扫描，找第一处"像文件名且扩展名已知"的 count 字节位置。
     *
     * 用途不是猜——是**探测 + 留证**：命中后 [PtpIpConn] 会临时采用该偏移并把
     * 实测值写进日志，下一次就把这个机型补进 [CameraProfiles]（真机一验即定）。
     * 有强校验兜底，扫错导致"把正文当文件名"的概率很低；扫不到就照旧返回 null。
     *
     * @return (对象信息, 命中的偏移)；扫不到 null。
     */
    fun scanObjectInfoNameOffset(
        b: ByteArray,
        from: Int = 40,
        to: Int = 120,
    ): Pair<PtpObjectInfo, Int>? {
        if (b.size < 46) return null
        val format = readU16(b, 4)
        val size = readU32(b, 8).toLong() and 0xFFFFFFFFL
        val end = minOf(to, b.size - 3)
        for (off in from..end) {
            val (name, _) = decodeString(b, off) ?: continue
            if (!looksLikeFilename(name)) continue
            if (name.substringAfterLast('.', "").uppercase() !in KNOWN_FILE_EXTS) continue
            return PtpObjectInfo(name, format, size) to off
        }
        return null
    }

    /** 数据集字符串的合理长度上限（防脏数据把偏移推飞）。 */
    private const val MAX_DATASET_STRING = 256

    /** A16u 数组的合理元素上限（95 个操作码是尼康实测值，4096 足够宽容）。 */
    private const val MAX_A16_COUNT = 4096

    /**
     * DeviceInfo 数据集解析（0x1001）：取 VendorExtensionDesc / Manufacturer / Model
     * 供显示与机型识别。布局 = u16 标准版本 + u32 扩展 ID + [u16 扩展版本?] + 描述
     * 字符串 + u16 功能模式 + 5×A16u + 三个字符串。
     *
     * ★ 两种方言都要吃（Z30 wire dump 实证）：尼康/MTP 口径在 extid 后多一个 u16
     * 扩展版本（实测 0x006E = 1.10）、字符串是 ISO count-byte；ISO 口径没有那两字节、
     * 部分实现用 null 结尾无 count。旧实现只认后者，Z30 上必然失败（把 0x6E 当字符），
     * 导致 di=null、机型识别只能退到握手名。
     * 现按候选起点 6/8 逐个试，并用"可打印文本 + 后续数组长度自洽"双重校验：
     * 脏数据返回 null，不吐乱码。
     */
    fun parseDeviceInfo(b: ByteArray): PtpDeviceInfo? {
        if (b.size < 10) return null
        // 6 = ISO 口径（extid 后直接是字符串）；8 = 尼康/MTP 口径（多 u16 扩展版本）
        for (start in intArrayOf(6, 8)) {
            val info = parseDeviceInfoFrom(b, start) ?: continue
            if (info.manufacturer.isNotBlank() || info.model.isNotBlank()) return info
        }
        return null
    }

    /** 从 [start] 起按候选布局解析一份 DeviceInfo；失败返回 null（调用方换下一档）。 */
    private fun parseDeviceInfoFrom(b: ByteArray, start: Int): PtpDeviceInfo? {
        var o = start
        val desc = readDatasetString(b, o) ?: return null
        o = desc.second
        if (b.size < o + 2) return null
        o += 2                          // FunctionalMode
        var advancedTransfer = false
        repeat(5) {                     // Operations/Events/DeviceProps/Capture/ImageFormats
            if (b.size < o + 4) return null
            val cnt = readU32(b, o)
            o += 4
            if (cnt < 0 || cnt > MAX_A16_COUNT) return null
            if (b.size < o + cnt * 2) return null
            if (it == 0) advancedTransfer = (0 until cnt).any { i -> readU16(b, o + i * 2) == 0x9010 }
            o += cnt * 2
        }
        val mfr = readDatasetString(b, o) ?: return null
        val model = readDatasetString(b, mfr.second) ?: return null
        return PtpDeviceInfo(vendorExtDesc = desc.first,
                             manufacturer = mfr.first, model = model.first, advancedTransfer = advancedTransfer)
    }

    /**
     * 数据集字符串：先按 ISO **count-byte** 形态读（`u8 count` 含终止 null +
     * UTF-16LE）；不像就退回**null 结尾无 count**（握手层口径）。
     * 两条路都要求解码结果是可打印文本，否则判失败——脏偏移不会吐乱码。
     *
     * @return (字符串, 下一个字段的偏移)；失败 null。
     */
    private fun readDatasetString(b: ByteArray, off: Int): Pair<String, Int>? {
        if (off < 0 || off >= b.size) return null
        val count = b[off].toInt() and 0xFF
        if (count == 1) return "" to (off + 3)          // 只有终止 null = 空串
        if (count in 2..MAX_DATASET_STRING && off + 1 + count * 2 <= b.size) {
            val sb = StringBuilder(count)
            var ok = true
            for (i in 0 until count - 1) {
                val ch = readU16(b, off + 1 + i * 2)
                if (ch == 0) { ok = false; break }
                sb.append(ch.toChar())
            }
            if (ok && isPrintable(sb)) return sb.toString() to (off + 1 + count * 2)
        }
        val nt = decodeNullTermUtf16(b, off)
        // ⚠️ decodeNullTermUtf16 返回的是**消费字节数**，不是绝对偏移——
        // 直接返回会把"下一个字段"指到串中间（插桩抓到：ISO 口径整体解不出）
        if (nt != null && isPrintable(nt.first)) return nt.first to (off + nt.second)
        return null
    }

    /** 可打印校验：可见 ASCII 或中日韩文字（型号/厂商名可能是中文）。 */
    private fun isPrintable(s: CharSequence): Boolean =
        s.all { it.code in 0x20..0x7E || it.code in 0x4E00..0x9FFF }

}

/** ObjectInfo 里本链路关心的字段。 */
data class PtpObjectInfo(val name: String, val format: Int, val size: Long)

/** DeviceInfo 里本链路关心的字段。 */
data class PtpDeviceInfo(val vendorExtDesc: String, val manufacturer: String, val model: String,
                         val advancedTransfer: Boolean = false)

/** PTP 响应码非 OK / 协议异常。 */
class PtpException(val code: Int, message: String) : IOException(
    if (code == 0) message else "$message (0x${code.toString(16)})"
)

/**
 * 一条 PTP/IP 连接（命令 + 事件双 socket）。生命周期 = connect → 操作/事件 →
 * close；断线后整条废弃重建（与 USB 拔线同语义，TetherSession 重连 = 新会话）。
 *
 * @param network Android WiFi [android.net.Network]（socket 经其 socketFactory
 *   创建即自动绑定，防"智能网络切换"把 192.168.1.1 流量送移动数据——IkunBridge
 *   实测坑）；null = 默认网络（插桩环回测试用）。
 * @param guid 发起端 GUID（16B）；Z30「连接到智能设备」模式不校验（免配对
 *   实证），按"同一设备同一 GUID"的礼貌口径持久化在调用方。
 * @param dialect PTP/IP 方言（机型差异）。**握手后可按识别出的机型改写**
 *   （[dialect] 是 var）——必须在枚举/下载之前设好，之后不再变。
 */
class PtpIpConn(
    private val network: Network?,
    private val host: String,
    private val port: Int,
    private val guid: ByteArray,
    private val probeIntervalMs: Long = PtpIp.PROBE_INTERVAL_MS,
    dialect: PtpDialect = PtpDialect.NIKON,
) : AutoCloseable {

    /**
     * 当前方言。默认 = 尼康口径（[PtpDialect.NIKON]）；[PtpIpBridge] 在拿到
     * 握手名/DeviceInfo 后按 [CameraProfile] 改写。多机型 A 层里所有尼康机型
     * 都吃同一档，改写的意义在于**未来品牌**与**已验证机型回退**。
     */
    var dialect: PtpDialect = dialect

    /** 相机握手应答里的友好名（GetDeviceInfo 失败时的显示兜底）。 */
    var cameraName: String = "Wi-Fi 相机"
        private set

    private var cmdSocket: Socket? = null
    private var eventSocket: Socket? = null
    private var cmdIn: DataInputStream? = null
    private var cmdOut: OutputStream? = null
    private var eventIn: InputStream? = null
    private var eventOut: OutputStream? = null

    private val cmdLock = Object()
    private var tid = 0    // Init* 用 0；首个事务从 1 起
    private var oiDumped = false   // ObjectInfo 原始字节留痕只做一次/连接
    private var wireDumpBudget = 10   // 线上帧 dump 预算（POC 排障用，10 行后静默）
    private var eventLogBudget = 40   // 事件码留痕预算（排队计数排障用）
    @Volatile private var closed = false   // close 标志：**不取监视器**（见 close）

    /** 线上帧留痕：type + size + 前 48 字节 hex——POC 阶段定位"相机到底回了什么"。 */
    private fun wireLog(msg: String, payload: ByteArray?) {
        if (wireDumpBudget <= 0) return
        wireDumpBudget--
        val hex = payload?.take(48)?.joinToString("") { "%02x".format(it) } ?: ""
        DebugLog.i("ptpip| wire $msg hex=$hex")
    }

    /**
     * 握手：命令通道 InitCommandRequest → InitCommandAck（记 connection
     * number 与相机名）→ 事件通道 InitEventRequest → InitEventAck。
     */
    fun connect() {
        // ⚠️ 地址在 apply 外先算好——apply 块内 `port` 会解析成接收者 Socket 的
        // 合成属性 getPort()（未连接恒 0，Kotlin 从 getter 合成属性、内层接收者
        // 遮蔽外层 this）——首跑插桩 ECONNREFUSED port 0 的真根因（2026-10-13）。
        val addr = InetSocketAddress(host, port)
        val cs = socketOf(network)
        var es: Socket? = null
        try {
            cs.tcpNoDelay = true
            cs.soTimeout = CONNECT_TIMEOUT_MS * 4
            cs.connect(addr, CONNECT_TIMEOUT_MS)
            val cin = DataInputStream(cs.getInputStream().buffered())
            val cout = cs.getOutputStream()

            PtpIp.writeFrame(cout, PtpIp.PKT_INIT_CMD_REQ,
                guid + PtpIp.nullTermUtf16("colortrace") + PtpIp.u32(PROTOCOL_VERSION))
            val ack = PtpIp.readFrame(cin) ?: throw IOException("相机无握手应答")
            when (ack.type) {
                PtpIp.PKT_INIT_CMD_ACK -> {
                    if (ack.payload.size < 20) throw IOException("InitCommandAck 过短")
                    // payload = connection number u32 + GUID 16B + 友好名(无 count
                    // 字节 null 结尾 UTF-16LE) + 版本
                    cameraName = PtpIp.decodeNullTermUtf16(ack.payload, 20)?.first
                        ?: "Wi-Fi 相机"
                }
                PtpIp.PKT_INIT_FAIL -> {
                    // payload = u32 原因码（DC-005）。★ 真机实证（2026-10-15，
                    // Z30「连接到PC」连手机热点）：**未走完首次配对**时回
                    // reason=1（REJECTED_BY_INITIATOR）。⚠️ 此时 TCP 已连上、
                    // 相机 Wi-Fi 明明开着，旧文案却让"确认 Wi-Fi 服务已开启"
                    // ——纯误导，按原因码对症下药。
                    val reason = if (ack.payload.size >= 4)
                        PtpIp.readU32(ack.payload, 0) else 0
                    DebugLog.e("ptpip| 相机拒绝握手 InitFail reason=0x%08x".format(reason))
                    throw IOException(PtpIp.initFailHint(reason))
                }
                else -> throw IOException("握手应答类型异常：${ack.type}")
            }
            val connNum = PtpIp.readU32(ack.payload, 0)
            DebugLog.i("ptpip| 握手 OK conn=$connNum name=$cameraName (${host}:$port)")

            // 命令握手成功后再建立第二条 TCP。握手失败或事件 TCP 建立失败时
            // 也要释放命令 socket；原来的 connect 在 try 外会泄漏它。
            val event = socketOf(network).also { es = it }
            event.tcpNoDelay = true
            event.soTimeout = CONNECT_TIMEOUT_MS * 4
            event.connect(addr, CONNECT_TIMEOUT_MS)
            val ein = event.getInputStream().buffered()
            val eout = event.getOutputStream()
            PtpIp.writeFrame(eout, PtpIp.PKT_INIT_EVENT_REQ, PtpIp.u32(connNum))
            val eack = PtpIp.readFrame(ein) ?: throw IOException("事件通道握手无应答")
            if (eack.type != PtpIp.PKT_INIT_EVENT_ACK) {
                throw IOException("事件通道握手失败：type=${eack.type}")
            }
            event.soTimeout = minOf(EVENT_POLL_MS.toLong(), probeIntervalMs).toInt()

            cmdSocket = cs; cmdIn = cin; cmdOut = cout
            eventSocket = es; eventIn = ein; eventOut = eout
        } catch (e: Exception) {
            runCatching { cs.close() }
            runCatching { es?.close() }
            throw e
        }
    }

    /** OpenSession（session id = 1；与 USB 端 MtpDevice 打开会话同语义）。 */
    fun openSession() {
        transact(PtpIp.OP_OPEN_SESSION, 1)
        DebugLog.i("ptpip| 会话已打开")
    }

    /** GetStorageIDs → A32。 */
    fun getStorageIds(): IntArray =
        transact(PtpIp.OP_GET_STORAGE_IDS)?.let { PtpIp.decodeA32(it) } ?: IntArray(0)

    /** GetObjectHandles(storage, format, parent) → A32。 */
    fun getObjectHandles(storage: Int, format: Int, parent: Int): IntArray =
        transact(PtpIp.OP_GET_OBJECT_HANDLES, storage, format, parent)
            ?.let { PtpIp.decodeA32(it) } ?: IntArray(0)

    /** GetObjectInfo；解析失败返回 null（调用方按"非照片"忽略）。
     *  首个响应留 96B hex 痕迹——尼康 ObjectInfo 偏移实证的原始证据。 */
    fun getObjectInfo(handle: Int): PtpObjectInfo? {
        val data = transact(PtpIp.OP_GET_OBJECT_INFO, handle) ?: return null
        var info = PtpIp.parseObjectInfo(data, dialect.objectInfoNameOffsets)
        if (info == null) {
            // 未入表机型首连：扫描定位文件名偏移 → 临时采用 + 留证
            val hit = PtpIp.scanObjectInfoNameOffset(data)
            if (hit != null && hit.second !in dialect.objectInfoNameOffsets) {
                val old = dialect.objectInfoNameOffsets
                dialect = dialect.copy(objectInfoNameOffsets = listOf(hit.second) + old)
                DebugLog.i("ptpip| ObjectInfo 文件名偏移实测=${hit.second}" +
                        "（机型表候选 $old 未命中）——已临时采用，请回填 CameraProfiles")
                info = hit.first
            }
        }
        if (info == null || !oiDumped) {
            oiDumped = true
            DebugLog.i("ptpip| ObjectInfo handle=$handle → $info hex(96B)=" +
                    data.take(96).joinToString("") { "%02x".format(it) })
        }
        return info
    }

    /** GetDeviceInfo（显示名用；失败返回 null 由调用方兜底握手名）。 */
    fun getDeviceInfo(): PtpDeviceInfo? {
        val data = transact(PtpIp.OP_GET_DEVICE_INFO) ?: return null
        val di = PtpIp.parseDeviceInfo(data)
        if (di == null || (di.manufacturer.isBlank() && di.model.isBlank())) {
            DebugLog.i("ptpip| DeviceInfo 解析薄 di=$di hex(96B)=" +
                    data.take(96).joinToString("") { "%02x".format(it) })
        }
        return di
    }

    /**
     * GetObject → **流式落盘**（20MP 原图 ~10MB 级，不进 Java 堆缓冲）。
     * 返回写入字节数；响应码非 OK 抛 [PtpException]。
     */
    fun getObjectToFile(handle: Int, dest: File): Long = synchronized(cmdLock) {
        val cin = cmdIn ?: throw IOException("连接未打开")
        val cout = cmdOut ?: throw IOException("连接未打开")
        val t = newTid()
        // GetObject 的数据由相机发来 → DataPhase = 2（尼康实证：要数据必须声明
        // "有数据阶段"，发 1 = 相机回 OK-空）。取方言值，非尼康机型可覆盖。
        PtpIp.writeFrame(cout, PtpIp.PKT_OP_REQUEST,
            PtpIp.u32(dialect.dataPhase) + PtpIp.u16(PtpIp.OP_GET_OBJECT) +
            PtpIp.u32(t) + PtpIp.u32(handle))
        var total = -1L
        var written = 0L
        dest.outputStream().use { out ->
            while (true) {
                val f = PtpIp.readFrame(cin) ?: throw IOException("数据阶段连接中断")
                wireLog("dl(handle=$handle) type=${f.type}", f.payload)
                when (f.type) {
                    PtpIp.PKT_START_DATA -> {
                        checkTid(f, t, 0)
                        total = PtpIp.readU64(f.payload, 4)
                    }
                    PtpIp.PKT_DATA -> {
                        checkTid(f, t, 0)
                        out.write(f.payload, 4, f.payload.size - 4)
                        written += (f.payload.size - 4)
                    }
                    PtpIp.PKT_END_DATA -> {
                        checkTid(f, t, 0)
                        // ⚠️ END_DATA payload 可携带数据（尼康方言，同 transact）
                        if (f.payload.size > 4) {
                            out.write(f.payload, 4, f.payload.size - 4)
                            written += (f.payload.size - 4)
                        }
                        break
                    }
                    PtpIp.PKT_OP_RESPONSE -> throw PtpException(
                        PtpIp.readU16(f.payload, 0), "相机未发数据即响应")
                    else -> {}
                }
            }
            val resp = PtpIp.readFrame(cin) ?: throw IOException("响应阶段连接中断")
            if (resp.type != PtpIp.PKT_OP_RESPONSE) throw IOException(
                "响应类型异常：${resp.type}")
            checkTid(resp, t, 2)
            val code = PtpIp.readU16(resp.payload, 0)
            if (code != PtpIp.RESP_OK) throw PtpException(
                code, "GetObject 被拒绝 ${respParamsHex(resp.payload)}")
        }
        if (total >= 0 && written != total) {
            throw IOException("下载数据不完整：$written / $total")
        }
        written
    }

    /**
     * 发起一次操作并收完整响应（数据阶段缓冲——仅用于句柄/信息/小数据；
     * 大文件走 [getObjectToFile]）。返回数据段 payload（无数据阶段 = null）。
     *
     * 请求 payload = `[u32 DataPhase][u16 opcode][u32 tid][params]`——尼康 Z30
     * 实证口径：要数据的操作 DataPhase 必须发 2（发 1 = 相机回 OK-空）。
     */
    fun transact(opCode: Int, vararg params: Int): ByteArray? = synchronized(cmdLock) {
        val cin = cmdIn ?: throw IOException("连接未打开")
        val cout = cmdOut ?: throw IOException("连接未打开")
        val t = newTid()
        val req = ByteArrayOutputStream(10 + params.size * 4)
        // DataPhase 取机型方言（尼康 = 2）；⚠️ 改这里必须连 OpenSession 一起想，
        // 会话操作的 DataPhase 语义在尼康固件上同样被忽略/校验过（Z30 实证）。
        req.write(PtpIp.u32(dialect.dataPhase))
        req.write(PtpIp.u16(opCode))
        req.write(PtpIp.u32(t))
        for (p in params) req.write(PtpIp.u32(p))
        val payload = req.toByteArray()   // 只转一次：写帧与 wire 留痕共用
        PtpIp.writeFrame(cout, PtpIp.PKT_OP_REQUEST, payload)
        wireLog("req op=0x${opCode.toString(16)} tid=$t", payload)
        var data: ByteArrayOutputStream? = null
        var done = false
        while (!done) {
            val f = PtpIp.readFrame(cin) ?: throw IOException("连接中断（等待响应）")
            wireLog("resp(op=0x${opCode.toString(16)}) type=${f.type}", f.payload)
            when (f.type) {
                PtpIp.PKT_OP_RESPONSE -> {
                    checkTid(f, t, 2)
                    val code = PtpIp.readU16(f.payload, 0)
                    if (code != PtpIp.RESP_OK) throw PtpException(
                        code, "操作 0x${opCode.toString(16)} 被拒绝 " +
                              respParamsHex(f.payload))
                    done = true
                }
                    PtpIp.PKT_START_DATA -> { checkTid(f, t, 0); data = ByteArrayOutputStream() }
                    PtpIp.PKT_DATA -> {
                        checkTid(f, t, 0)
                        data!!.write(f.payload, 4, f.payload.size - 4)
                    }
                    PtpIp.PKT_END_DATA -> {
                        checkTid(f, t, 0)
                        // ⚠️ 尼康把数据放在 END_DATA payload 里（START_DATA 报总长
                        // → END_DATA 携带全部数据，无中间 DATA 帧）——真机 wire
                        // dump 实证（GetStorageIDs 的 8B 数据就在 END_DATA 里）。
                        if (data != null && f.payload.size > 4) {
                            data.write(f.payload, 4, f.payload.size - 4)
                        }
                    }
                else -> {}   // 命令通道上出现事件/探针应答（理论上不会）——忽略
            }
        }
        data?.toByteArray()
    }

    /**
     * 事件通道阻塞读（事件线程专用）：遇对象事件返回 objectHandle，其余事件
     * 吞掉继续；**超时隙里发 ProbeRequest 保活**（8s 间隔，相机 ~10s 无包即
     * 断）；通道关闭/断线返回 null（调用方退纯轮询，语义同 USB 端 readEvent）。
     *
     * ⚠️ **不取监视器**：readEvent 常驻阻塞，若持锁则 [close] 会死锁（真机
     * 实证：按断开 → close 等锁 19s 直到相机断线）——生命周期用 [closed]
     * volatile 标志 + "关 socket 让阻塞读抛异常"表达。
     */
    fun readEvent(): Int? {
        val ein = eventIn ?: return null
        val eout = eventOut ?: return null
        var lastProbe = System.nanoTime()
        try {
            while (!closed) {
                val f = try {
                    PtpIp.readFrame(ein) ?: return null
                } catch (e: SocketTimeoutException) {
                    if (closed) return null
                    val now = System.nanoTime()
                    if (now - lastProbe >= probeIntervalMs * 1_000_000) {
                        runCatching { PtpIp.writeFrame(eout, PtpIp.PKT_PROBE_REQ) }
                            .onFailure { return null }   // 保活写失败 = 通道已死
                        lastProbe = now
                    }
                    continue
                }
                when (f.type) {
                    PtpIp.PKT_EVENT -> {
                        if (f.payload.size >= 10) {
                            val code = PtpIp.readU16(f.payload, 0)
                            // 事件码留痕（预算 40 行）：尼康事件流排障用——
                            // 实证该通道事件 param1 非可信 handle（两组递增
                            // 序列、都 ≠ 真实句柄），故事件只用于踢轮询，
                            // 排队余量以重新枚举为准（TetherSession 三修）
                            if (code in PtpIp.OBJECT_EVENTS) {
                                if (eventLogBudget > 0) {
                                    eventLogBudget--
                                    DebugLog.i("ptpip| 事件 code=0x%04x val=0x%08x".format(
                                        code, PtpIp.readU32(f.payload, 6)))
                                }
                                return PtpIp.readU32(f.payload, 6)   // 非 0 即踢轮询
                            }
                        }
                    }
                    PtpIp.PKT_PROBE_RESP -> {}   // 保活应答，吞掉
                    else -> {}
                }
            }
            return null
        } catch (e: IOException) {
            return null   // close/断线（含 close 引发的 SocketException）
        }
    }

    override fun close() {
        closed = true
        // ⚠️ 不取监视器（见 readEvent 注释）：Socket.close() 线程安全，会让
        // 另一线程阻塞中的 read 立刻抛 SocketException 自然退出
        runCatching { eventSocket?.close() }
        runCatching { cmdSocket?.close() }
        eventSocket = null; eventIn = null; eventOut = null
        cmdSocket = null; cmdIn = null; cmdOut = null
    }

    // ---- 内部 ----

    private fun newTid(): Int = ++tid

    /** 响应帧的参数区（offset 6 起，u32 逐个）转 hex——拒绝原因诊断用。 */
    private fun respParamsHex(payload: ByteArray): String {
        if (payload.size <= 6) return "params=[]"
        val n = (payload.size - 6) / 4
        val ps = (0 until n).joinToString(",") {
            "0x${PtpIp.readU32(payload, 6 + it * 4).toString(16)}"
        }
        return "params=[$ps]"
    }

    /**
     * 事务号回显校验。**偏移分帧型**：OP_RESPONSE/EVENT 的 payload =
     * `[code u16][tid u32][params]`（tid 在 2），START_DATA/DATA/END_DATA 的
     * payload = `[tid u32][…]`（tid 在 0）。首跑插桩的"期望 1 实得 73733"
     * 就是这里读错偏移的误报（73733 = 0x12005 = 响应码 0x2005 拼 tid 低 16 位）。
     */
    private fun checkTid(f: PtpIp.Frame, expected: Int, tidOffset: Int) {
        if (f.payload.size >= tidOffset + 4) {
            val got = PtpIp.readU32(f.payload, tidOffset)
            if (got != expected) {
                DebugLog.e("ptpip| 事务号不匹配：期望 $expected 实得 $got")
            }
        }
    }

    private fun socketOf(network: Network?): Socket =
        network?.socketFactory?.createSocket() ?: Socket()

    companion object {
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val EVENT_POLL_MS = 1000
        private const val PROTOCOL_VERSION = 0x00010000   // 1.0.0.0
    }
}
