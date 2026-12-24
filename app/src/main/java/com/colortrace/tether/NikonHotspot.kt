package com.colortrace.tether

import android.content.Context
import com.colortrace.DebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.PortUnreachableException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only a user-supplied LAN peer. Never resolve names or scan the tethering subnet. */
internal fun isCameraAddress(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    val ip = parts.map { part ->
        val n = part.toIntOrNull() ?: return false
        if (n !in 0..255 || n.toString() != part) return false
        n
    }
    return ip[0] == 10 || ip[0] == 172 && ip[1] in 16..31 ||
        ip[0] == 192 && ip[1] == 168
}

internal enum class HotspotAction { DISCOVER, PAIR, CONNECT }

internal suspend fun checkHotspot(
    context: Context, host: String, action: HotspotAction, enterCode: suspend () -> String,
    paired: suspend () -> Unit = {},
    afterPair: Boolean = false,
    connected: (Boolean) -> Unit = {},
    downloading: (String) -> Unit = {},
    publish: suspend (Context, File) -> Boolean = { _, _ -> false },
    recovering: () -> Unit = {},
    progress: (String) -> Unit,
): String {
    if (!isCameraAddress(host)) return "请输入相机获得的局域网 IPv4 地址"
    return withContext(Dispatchers.IO) {
            try {
                val addr = InetAddress.getByName(host)
                if (NetworkInterface.getByInetAddress(addr) != null)
                    return@withContext "这是手机自身的地址，请填写相机 IP"
                if (PtpIpBridge.localInterfacesForHost(host).isEmpty())
                    return@withContext "未找到同网段接口，请确认相机已加入本机热点并核对 IP"
                val query = {
                    try {
                        NikonDiscovery.query(InetSocketAddress(addr, 5353))
                    } catch (_: PortUnreachableException) { null }
                }
                val peer = InetSocketAddress(addr, 15740)
                val guid = PtpIpBridge.loadGuid(context)
                if (action != HotspotAction.CONNECT) {
                    var confirmed = false
                    val result = withTimeoutOrNull(120_000L) {
                        discoverBeforeHandshake(action == HotspotAction.PAIR, progress, query) {
                            NikonHotspot(guid).use { probe ->
                                val msg = async { probe.inspect(peer, enterCode, progress = progress) }.await()
                                confirmed = probe.confirmationAccepted
                                msg
                            }
                        }
                    } ?: "等待超时，请核对机身结果。若已配对请点「连接已配对相机」"
                    if (!confirmed) return@withContext result
                    withContext(Dispatchers.Main) { paired() }
                    return@withContext "已确认配对，请按机身 OK"
                }
                reconnectWhenReady(afterPair, progress, query, recovering) {
                    NikonHotspot(guid, context.applicationContext, downloading, publish).use { probe ->
                        val result = async {
                            probe.inspect(peer, monitor = connected, requestJob = {}, progress = progress)
                        }.await()
                        result.takeUnless { probe.linkLost }
                    }
                }
            } catch (_: IOException) {
                "查询相机服务失败，请核对热点与相机 IP"
            } catch (_: SecurityException) {
                "系统拒绝网络访问，请检查应用联网权限"
            }
    }
}

internal suspend fun reconnectWhenReady(
    afterPair: Boolean, progress: (String) -> Unit, query: suspend () -> NikonDiscovery.Status?,
    recovering: () -> Unit = {},
    // Only an established session losing transport returns null. A refusal is terminal.
    connect: suspend () -> String?,
): String {
    var retry = false
    while (true) {
        val pairing = afterPair && !retry
        val attempts = if (pairing) 30 else 20
        for (i in 1..attempts) {
            currentCoroutineContext().ensureActive()
            progress(when {
                retry -> "正在恢复连接，等待相机上线（$i/$attempts）"
                pairing -> "请按机身 OK，等待无线恢复"
                else -> "请启用机身 Wi-Fi，等待 Z30 上传服务（$i/$attempts）"
            })
            val status = query()
            currentCoroutineContext().ensureActive()
            if (status != null) {
                if (status.port != null && status.port != 15740) return status.describe()
                if (status.apps == "WT3T") break
                if (!pairing) return status.describe()
            }
            if (i == attempts) return "未发现上传服务。请启用已保存的配置，核对 IP 后重新连接"
            delay(1000)
        }
        connect()?.let { return it }
        currentCoroutineContext().ensureActive()
        if (retry) return "相机再次断开，请核对热点与机身配置后重新连接"
        retry = true
        recovering()
        delay(1000)
    }
}

/** Z30 can leave the pairing wizard on any unsolicited TCP init. Only UDP until PAIR. */
internal suspend fun discoverBeforeHandshake(
    pair: Boolean, progress: (String) -> Unit,
    query: suspend () -> NikonDiscovery.Status?, handshake: suspend () -> String,
): String {
    val tries = if (pair) 30 else 2
    repeat(tries) { index ->
        progress(if (pair) "等待配对公告（${index + 1}/$tries）" else "查询相机服务")
        val status = query()
        currentCoroutineContext().ensureActive()
        if (status != null) {
            if (!pair || (status.port != null && status.port != 15740)) return status.describe()
            if (status.canPair) return handshake()
            if (index == tries - 1) return status.describe()
            progress("相机在线（${status.apps}），等待 PAIR")
        }
        if (index + 1 < tries) delay(if (pair) 1000 else 250)
    }
    return "未收到 Z30 的服务公告，请核对相机当前 IP 和热点连接。未发起握手"
}

/**
 * PC upload mode has its own transaction sequence (see nikon_infra_probe.py).
 * Diagnostic mode never pairs. Pairing is a separate, user-initiated experiment.
 * Only receive camera-assigned jobs. Never enumerate the card.
 */
internal class NikonHotspot(
    private val guid: ByteArray,
    private val context: Context? = null,
    private val downloading: (String) -> Unit = {},
    private val publish: suspend (Context, File) -> Boolean = { _, _ -> false },
) : AutoCloseable {
    var linkLost = false
        private set
    var confirmationAccepted = false
        private set
    private val cmd = Socket()
    private val event = Socket()

    override fun close() {
        runCatching { event.close() }
        runCatching { cmd.close() }
    }

    private fun receive(input: InputStream) =
        PtpIp.readFrame(input, LIMIT + 12) ?: throw EOFException()

    suspend fun inspect(
        peer: InetSocketAddress, enterCode: (suspend () -> String)? = null,
        monitor: ((Boolean) -> Unit)? = null,
        requestJob: (suspend () -> Unit)? = null,
        progress: (String) -> Unit,
    ): String {
        var stage = "连接相机"
        var sessionOpen = false
        fun step(s: String) { stage = s; progress(s) }
        try {
            step("连接相机")
            cmd.soTimeout = 4500
            cmd.connect(peer, 4000)
            val input = cmd.getInputStream().buffered()
            step("命令握手")
            PtpIp.writeFrame(cmd.getOutputStream(), PtpIp.PKT_INIT_CMD_REQ,
                guid + PtpIp.nullTermUtf16("colortrace") + PtpIp.u32(0x10000))
            val ack = receive(input)
            if (ack.type == PtpIp.PKT_INIT_FAIL && ack.payload.size == 4) {
                val reason = PtpIp.readU32(ack.payload, 0)
                DebugLog.i("hotspot| initFail=$reason mode=" + if (enterCode == null) "reconnect" else "pair")
                return if (enterCode == null)
                    "已找到 Z30，机身拒绝当前连接（InitFail $reason）。请确认机身配置，保留原配对记录"
                else "相机拒绝握手（InitFail $reason）。未请求验证码，已停止重试"
            }
            require(ack.type == PtpIp.PKT_INIT_CMD_ACK && ack.payload.size >= 26)
            if (enterCode != null || monitor != null) {
                val name = PtpIp.decodeNullTermUtf16(ack.payload, 20)?.first.orEmpty()
                if (!Regex("""(?i)(?<![a-z0-9])Z[ _-]*30(?![a-z0-9])""").containsMatchIn(name))
                    return "握手名称未识别为 Z30，已停止连接"
            }
            step("事件握手")
            event.soTimeout = 4500
            event.connect(peer, 4000)
            PtpIp.writeFrame(event.getOutputStream(), PtpIp.PKT_INIT_EVENT_REQ, ack.payload.copyOf(4))
            val reply = receive(event.getInputStream())
            require(reply.type == PtpIp.PKT_INIT_EVENT_ACK && reply.payload.isEmpty())
            step("打开会话")
            operation(input, PtpIp.OP_OPEN_SESSION, 0)
            if (enterCode != null) {
                // Must be the first operation after OpenSession. Never log PIN or packet data.
                step("请求配对码")
                val raw = operation(input, PAIR_CODE, 1)
                if (raw == null || raw.size !in 8..12 || PtpIp.readU32(raw, 0) != raw.size - 4 ||
                    raw.drop(4).any { it.toInt() !in 0..9 }) {
                    return "未收到可识别的配对码，可能不支持此流程"
                }
                step("等待输入相机验证码")
                if (whileKeepingAlive(enterCode) != raw.drop(4).joinToString(""))
                    return "验证码不一致，未提交配对确认"
                step("提交配对确认")
                operation(input, PAIR_CONFIRM, 2)
                confirmationAccepted = true
                step("请在相机上确认配对")
                whileKeepingAlive { waitForCamera() }
                return "收到相机状态变化事件。请核对机身配对结果，网络恢复后重新检测连接"
            }
            step("读取机型")
            val data = operation(input, PtpIp.OP_GET_DEVICE_INFO, 1)
            val info = data?.let { PtpIp.parseDeviceInfo(it) }
            if (monitor != null) {
                if (info?.advancedTransfer != true) return "相机没有声明上传服务，请检查机身配置"
                DebugLog.i("hotspot| session open, deviceInfoBytes=${data.size}, 已声明 9010")
                step("Z30 已连接 · 已声明 9010")
                sessionOpen = true
                monitor(true)
                try {
                    whileKeepingAlive {
                        if (requestJob == null) watchUploadEvents(progress)
                        coroutineScope {
                            val reader = launch(Dispatchers.IO) {
                                try { watchUploadEvents {} } finally { close() }
                            }
                            try {
                                requestJob()
                                currentCoroutineContext().ensureActive()
                                receiveQueue(input, ::step)
                            } finally {
                                reader.cancel()
                                close()
                            }
                        }
                    }
                    return "自动收图已停止，请检查机身上传队列和相册"
                } finally { monitor(false) }
            }
            step("关闭会话")
            operation(input, PtpIp.OP_CLOSE_SESSION, 2)
            val model = info?.model?.trim()?.takeIf { it.isNotEmpty() }?.take(48)
                ?: return "会话已建立，但未读到机型。配对和传图尚未验证"
            return "已读取 $model 的设备信息，会话已关闭。配对和传图尚未验证"
        } catch (e: QueueStopped) {
            return e.reason
        } catch (e: PtpException) {
            DebugLog.i("hotspot| $stage PTP=0x${e.code.toString(16)}")
            return "$stage 被拒绝（0x%04X），请检查配对和相机状态".format(e.code)
        } catch (_: SocketTimeoutException) {
            linkLost = sessionOpen
            return "$stage 超时，请核对相机 IP 和配对页面"
        } catch (e: IOException) {
            linkLost = sessionOpen && (e is EOFException || e is SocketException)
            DebugLog.i("hotspot| $stage disconnected")
            return "$stage 失败，请检查相机 IP、热点和「连接到计算机」状态"
        } catch (_: IllegalArgumentException) {
            return "$stage 返回了无效的 PTP/IP 数据，已停止检测"
        }
    }

    private class QueueStopped(val reason: String) : Exception(reason)

    private suspend fun receiveQueue(input: InputStream, step: (String) -> Unit) {
        var tid = 2
        var completed = 0
        var previous: Z30Job? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val waiting = if (completed == 0) "自动收图中，等待机身上传 JPEG"
                else "已核验 $completed 张，等待下一张 JPEG"
            step(waiting)
            // A single outstanding call acknowledges the last job and waits for the next.
            // The event-channel watchdog or service cancellation closes a blocked command socket.
            cmd.soTimeout = 0
            var params = intArrayOf()
            val job = operation(input, ADVANCED_TRANSFER, tid++, PtpIp.u32(PtpIp.RESP_OK),
                sent = {
                    if (completed > 0) DebugLog.i("hotspot| ack sent count=$completed")
                }) { params = it }
            cmd.soTimeout = 30_000
            val assigned = job?.takeIf { params.isEmpty() }?.let(::parseZ30Job)
            if (assigned == null || assigned == previous || context == null) {
                DebugLog.i("hotspot| stopped jobBytes=${job?.size} params=${params.size} repeated=${assigned != null && assigned == previous}")
                val reason = "已核验 $completed 张，任务不支持或重复。请检查 JPEG 队列并重新连接"
                step(reason)
                throw QueueStopped(reason)
            }
            val handle = assigned.handle
            step("正在核对第 ${completed + 1} 张照片")
            val raw = operation(input, PtpIp.OP_GET_OBJECT_INFO, tid++, PtpIp.u32(handle))
            val photo = raw?.let { PtpIp.parseObjectInfo(it) }
            require(photo != null && photo.size == assigned.size && photo.name.equals(assigned.filename, true))
            downloading(photo.name)
            step("正在接收第 ${completed + 1} 张 JPEG")
            val saved = receiveHotspotJpeg(context.cacheDir, photo, { offset, count ->
                var reported: Int? = null
                val part = operation(input, 0x101B, tid++,
                    PtpIp.u32(handle) + PtpIp.u32(offset) + PtpIp.u32(count)) {
                    require(it.size <= 1)
                    reported = it.firstOrNull()
                }
                require(part != null && (reported == null || reported == part.size))
                part
            }) { file ->
                step("正在保存并核验第 ${completed + 1} 张")
                publish(context, file)
            }
            DebugLog.i("hotspot| jpeg verified=$saved bytes=${photo.size}")
            if (!saved) {
                throw QueueStopped("相册写入或核验失败，未发送本张回执。请检查空间和权限后重连")
            }
            previous = assigned
            completed++
        }
    }

    private fun watchUploadEvents(progress: (String) -> Unit): Nothing {
        event.soTimeout = 30_000
        val input = event.getInputStream().buffered()
        var count = 0
        while (true) {
            val frame = receive(input)
            when (frame.type) {
                PtpIp.PKT_PROBE_REQ -> sendEvent(PtpIp.PKT_PROBE_RESP)
                PtpIp.PKT_EVENT -> {
                    require(frame.payload.size >= 6)
                    val code = PtpIp.readU16(frame.payload, 0)
                    DebugLog.i("hotspot| event=0x%04X bytes=%d".format(code, frame.payload.size))
                    progress("Z30 已连接 · 事件 ${++count}（0x%04X）".format(code))
                }
            }
        }
    }

    private fun sendEvent(type: Int) = synchronized(event) {
        PtpIp.writeFrame(event.getOutputStream(), type)
    }

    private suspend fun <T> whileKeepingAlive(block: suspend () -> T): T = coroutineScope {
        val heartbeat = launch(Dispatchers.IO) {
            while (true) {
                delay(PtpIp.PROBE_INTERVAL_MS)
                sendEvent(PtpIp.PKT_PROBE_REQ)
            }
        }
        try { block() } finally { heartbeat.cancel() }
    }

    private fun waitForCamera() {
        event.soTimeout = 60_000
        val events = event.getInputStream().buffered()
        while (true) {
            val frame = receive(events)
            when (frame.type) {
                PtpIp.PKT_PROBE_REQ -> sendEvent(PtpIp.PKT_PROBE_RESP)
                PtpIp.PKT_EVENT -> {
                    require(frame.payload.size >= 6)
                    if (PtpIp.readU16(frame.payload, 0) == 0x4008) return
                }
            }
        }
    }

    private fun operation(input: InputStream, op: Int, tid: Int, args: ByteArray = byteArrayOf(),
                          sent: () -> Unit = {},
                          responseParams: (IntArray) -> Unit = {}): ByteArray? {
        val info = op == PtpIp.OP_GET_DEVICE_INFO || op == PAIR_CODE || op == ADVANCED_TRANSFER ||
            op == PtpIp.OP_GET_OBJECT_INFO || op == 0x101B
        val params = when (op) {
            PtpIp.OP_OPEN_SESSION -> PtpIp.u32(1)
            PAIR_CONFIRM -> PtpIp.u32(PtpIp.RESP_OK)
            else -> args
        }
        PtpIp.writeFrame(cmd.getOutputStream(), PtpIp.PKT_OP_REQUEST,
            PtpIp.u32(if (info) 2 else 1) + PtpIp.u16(op) + PtpIp.u32(tid) + params)
        sent()
        // Allocate once per bounded chunk. Avoid copying the accumulated JPEG bytes again.
        var data: ByteArray? = null
        var received = 0
        var ended = false
        while (true) {
            val frame = receive(input)
            val b = frame.payload
            if (frame.type == PtpIp.PKT_OP_RESPONSE) {
                require(b.size >= 6 && PtpIp.readU32(b, 2) == tid)
                require(b.size <= 26 && (b.size - 6) % 4 == 0)
                responseParams(IntArray((b.size - 6) / 4) { PtpIp.readU32(b, 6 + it * 4) })
                val code = PtpIp.readU16(b, 0)
                if (code != PtpIp.RESP_OK) throw PtpException(code, "PTP")
                require(data == null || ended)
                return data
            }
            require(info && !ended && b.size >= 4 && PtpIp.readU32(b, 0) == tid)
            when (frame.type) {
                PtpIp.PKT_START_DATA -> {
                    require(data == null && b.size == 12)
                    val size = PtpIp.readU64(b, 4)
                    require(size in 0L..LIMIT.toLong())
                    data = ByteArray(size.toInt())
                }
                PtpIp.PKT_DATA, PtpIp.PKT_END_DATA -> {
                    require(data != null && b.size - 4 <= data.size - received)
                    b.copyInto(data, received, 4)
                    received += b.size - 4
                    ended = frame.type == PtpIp.PKT_END_DATA
                    if (ended) require(received == data.size)
                }
                else -> throw IllegalArgumentException()
            }
        }
    }

    private companion object {
        const val ADVANCED_TRANSFER = 0x9010
        const val LIMIT = 256 * 1024
        const val PAIR_CODE = 0x952B
        const val PAIR_CONFIRM = 0x935A
    }
}
