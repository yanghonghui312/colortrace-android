package com.colortrace.tether

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * PTP/IP 协议环回测试（M13a）：进程内跑一个**讲同一套 DC-005 编码的假相机**
 * （双 TCP 通道 + 会话/枚举/下载/事件/探针全量应答），用真实 [PtpIpConn] 从
 * 127.0.0.1 连进去——把帧格式、握手时序、事务号、字符串编码、probe 保活全部
 * 锁在插桩里，真机只剩"尼康固件是否守标准"一个变量。
 *
 * 假相机与真实现共用 [PtpIp] 的帧收发/编解码函数（同一份代码 = 编码漂移在
 * 假相机侧就会炸）。
 */
@RunWith(AndroidJUnit4::class)
class PtpIpTest {

    // ---- 假相机 ----

    /**
     * 进程内假相机。握手顺序与真实客户端严格对齐：accept 命令通道 → 读
     * InitCommandRequest → 回 InitCommandAck →（客户端此刻才开第二连接）→
     * accept 事件通道（**必须设读超时**，探针/事件都在超时隙里轮转）→ 读
     * InitEventRequest → 回 InitEventAck。
     */
    private class FakePtpCamera(
        private val objects: Map<Int, FakeObject>,
        private val handleList: List<Int>,
        // 机型模拟（多机型 A 层）：握手名 / DeviceInfo 型号 / ObjectInfo 私有尾段
        private val cameraName: String = "Z30_12345678",
        private val model: String = "Z30",
        private val objectInfoTail: Int = 10,
        // 双卡槽模拟：storageId → 句柄列表（null = 单存储，沿用 handleList）
        private val storageHandles: Map<Int, List<Int>>? = null,
        // false = 不认 0xFFFFFFFF 聚合存储（模拟只按具体 storage 回句柄的机身）
        private val aggregateStorage: Boolean = true,
    ) {
        class FakeObject(val name: String, val size: Int, val payload: ByteArray,
                         val format: Int = 0x3808)

        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val probeCount = AtomicInteger(0)
        val pendingEvents = ConcurrentLinkedQueue<Int>()
        @Volatile private var closed = false
        private var cmdSocket: Socket? = null
        private var evtSocket: Socket? = null
        private val thread = Thread { run() }

        fun start() { thread.isDaemon = true; thread.start() }

        fun stop() {
            closed = true
            runCatching { server.close() }
            runCatching { cmdSocket?.close() }
            runCatching { evtSocket?.close() }
        }

        private fun run() {
            // 假相机线程的未捕获异常会炸掉整个插桩进程（失败原因被 accept 噪声
            // 掩盖）——吞掉记日志，让断言失败回到测试线程本身
            try {
                runBody()
            } catch (e: Throwable) {
                if (!closed) println("[fake-cam] 假相机线程异常（closed=$closed）: $e")
            }
        }

        private fun runBody() {
            val cmd = server.accept()
            cmdSocket = cmd
            val cmdIn = DataInputStream(cmd.getInputStream().buffered())
            val cmdOut = cmd.getOutputStream()

            // ---- 命令通道握手 ----
            val init = PtpIp.readFrame(cmdIn)!!
            assertEquals(PtpIp.PKT_INIT_CMD_REQ, init.type)
            // 相机名 = null 结尾 UTF-16LE（握手层方言，无 count 字节——尼康实证）
            PtpIp.writeFrame(cmdOut, PtpIp.PKT_INIT_CMD_ACK,
                PtpIp.u32(1) + ByteArray(16) +
                        PtpIp.nullTermUtf16(cameraName) + PtpIp.u32(0x00010000))

            // ---- 事件通道握手（客户端收到 ack 后才开这条连接） ----
            val evt = server.accept()
            evtSocket = evt
            evt.soTimeout = 50   // 超时隙：轮转探针计数与事件投递
            val evtIn = DataInputStream(evt.getInputStream().buffered())
            val evtOut = evt.getOutputStream()
            val eInit = PtpIp.readFrame(evtIn)!!
            assertEquals(PtpIp.PKT_INIT_EVENT_REQ, eInit.type)
            assertEquals(1, PtpIp.readU32(eInit.payload, 0))
            PtpIp.writeFrame(evtOut, PtpIp.PKT_INIT_EVENT_ACK)

            val cmdThread = Thread { serveCommands(cmdIn, cmdOut) }
            cmdThread.isDaemon = true
            cmdThread.start()
            serveEvents(evtIn, evtOut)
        }

        private fun serveCommands(cmdIn: DataInputStream, cmdOut: OutputStream) {
            while (!closed) {
                val f = try {
                    PtpIp.readFrame(cmdIn) ?: return
                } catch (e: IOException) { return }
                if (f.type != PtpIp.PKT_OP_REQUEST) continue
                // 请求 payload = [u32 DataPhase][u16 opcode][u32 tid][params...]
                // 方言模拟（Z30 实证）：DataPhase ≠ 2 时**回 OK-空**——客户端若
                // 用错方言，枚举/下载全是空的（真机"存储=[] 刷屏"同款症状）。
                val phase = PtpIp.readU32(f.payload, 0)
                val op = PtpIp.readU16(f.payload, 4)
                val tid = PtpIp.readU32(f.payload, 6)
                if (phase != PtpIp.DATA_PHASE_HAS_DATA) {
                    respond(cmdOut, tid)
                    continue
                }
                when (op) {
                    PtpIp.OP_OPEN_SESSION -> respond(cmdOut, tid)
                    PtpIp.OP_GET_DEVICE_INFO -> {
                        dataPhaseNikon(cmdOut, tid, deviceInfoBytes())
                        respond(cmdOut, tid)
                    }
                    PtpIp.OP_GET_STORAGE_IDS -> {
                        dataPhaseNikon(cmdOut, tid,
                            PtpIp.a32(storageHandles?.keys?.toIntArray()
                                ?: intArrayOf(0x00010001)))
                        respond(cmdOut, tid)
                    }
                    PtpIp.OP_GET_OBJECT_HANDLES -> {
                        // 请求 params = [storage, format, parent]
                        val storage = PtpIp.readU32(f.payload, 10)
                        dataPhaseNikon(cmdOut, tid,
                            PtpIp.a32(handlesFor(storage).toIntArray()))
                        respond(cmdOut, tid)
                    }
                    PtpIp.OP_GET_OBJECT_INFO -> {
                        val h = PtpIp.readU32(f.payload, 10)
                        val o = objects[h]
                        if (o == null) {
                            respond(cmdOut, tid, 0x2009)   // InvalidObjectHandle
                        } else {
                            dataPhaseNikon(cmdOut, tid, objectInfoBytes(o))
                            respond(cmdOut, tid)
                        }
                    }
                    PtpIp.OP_GET_OBJECT -> {
                        val h = PtpIp.readU32(f.payload, 10)
                        val o = objects[h]
                        if (o == null) { respond(cmdOut, tid, 0x2009); continue }
                        // 两种数据形态都锁：101 = 经典（START+DATA+END 空）、
                        // 102 = 尼康 wire dump 实证（START+END 携带数据）
                        if (h == 101) dataPhaseClassic(cmdOut, tid, o.payload)
                        else dataPhaseNikon(cmdOut, tid, o.payload)
                        respond(cmdOut, tid)
                    }
                }
            }
        }

        private fun serveEvents(evtIn: DataInputStream, evtOut: OutputStream) {
            while (!closed) {
                try {
                    val f = PtpIp.readFrame(evtIn) ?: return
                    if (f.type == PtpIp.PKT_PROBE_REQ) {
                        probeCount.incrementAndGet()
                        PtpIp.writeFrame(evtOut, PtpIp.PKT_PROBE_RESP)
                    }
                } catch (e: SocketTimeoutException) {
                    // 超时隙：投递挂起的事件（ObjectAdded，tid=0 + 句柄）
                    val h = pendingEvents.poll()
                    if (h != null) {
                        PtpIp.writeFrame(evtOut, PtpIp.PKT_EVENT,
                            PtpIp.u16(PtpIp.EV_OBJECT_ADDED) + PtpIp.u32(0) + PtpIp.u32(h))
                    }
                } catch (e: IOException) {
                    return
                }
            }
        }

        private fun respond(out: OutputStream, tid: Int, code: Int = PtpIp.RESP_OK) {
            PtpIp.writeFrame(out, PtpIp.PKT_OP_RESPONSE, PtpIp.u16(code) + PtpIp.u32(tid))
        }

        /** 某存储的句柄集合；0xFFFFFFFF 是否聚合由 [aggregateStorage] 模拟。 */
        private fun handlesFor(storage: Int): List<Int> {
            val map = storageHandles ?: return handleList
            if (storage == 0xFFFFFFFF.toInt()) {
                return if (aggregateStorage) map.values.flatten() else emptyList()
            }
            return map[storage] ?: emptyList()
        }

        /** 经典数据阶段（ISO 口径）：START_DATA(总长) → DATA → END_DATA(空)。 */
        private fun dataPhaseClassic(out: OutputStream, tid: Int, data: ByteArray) {
            val head = ByteArrayOutputStream()
            head.write(PtpIp.u32(tid))
            head.write(PtpIp.u64(data.size.toLong()))
            PtpIp.writeFrame(out, PtpIp.PKT_START_DATA, head.toByteArray())
            val d = ByteArrayOutputStream()
            d.write(PtpIp.u32(tid))
            d.write(data)
            PtpIp.writeFrame(out, PtpIp.PKT_DATA, d.toByteArray())
            PtpIp.writeFrame(out, PtpIp.PKT_END_DATA, PtpIp.u32(tid))
        }

        /**
         * **尼康数据阶段（wire dump 实证，2026-10-13 真机）**：START_DATA 报总长 →
         * **END_DATA 携带全部数据**（payload = tid + 数据，无中间 DATA 帧）——
         * 这是真机"存储=[] 刷屏"的根因：客户端此前只认 DATA 帧。
         */
        private fun dataPhaseNikon(out: OutputStream, tid: Int, data: ByteArray) {
            val head = ByteArrayOutputStream()
            head.write(PtpIp.u32(tid))
            head.write(PtpIp.u64(data.size.toLong()))
            PtpIp.writeFrame(out, PtpIp.PKT_START_DATA, head.toByteArray())
            val d = ByteArrayOutputStream()
            d.write(PtpIp.u32(tid))
            d.write(data)
            PtpIp.writeFrame(out, PtpIp.PKT_END_DATA, d.toByteArray())
        }

        /** DeviceInfo：u16 版本 + u32 扩展 ID + null 结尾字符串 + u16 模式 + 5×A16u + 字符串。 */
        private fun deviceInfoBytes(): ByteArray {
            val b = ByteArrayOutputStream()
            b.write(PtpIp.u16(0x0100))            // StandardVersion
            b.write(PtpIp.u32(0))                  // VendorExtensionID
            b.write(PtpIp.nullTermUtf16("none"))   // VendorExtensionDesc
            b.write(PtpIp.u16(0))                  // FunctionalMode
            for (arr in listOf(intArrayOf(0x1001, 0x1002, 0x1004, 0x1007, 0x1008, 0x1009),
                               intArrayOf(0x4002), intArrayOf(), intArrayOf(),
                               intArrayOf(0x3808))) {
                b.write(PtpIp.u32(arr.size))
                for (v in arr) b.write(PtpIp.u16(v))
            }
            b.write(PtpIp.nullTermUtf16("Nikon Corporation"))
            b.write(PtpIp.nullTermUtf16(model))
            b.write(PtpIp.nullTermUtf16("1.00"))
            b.write(PtpIp.nullTermUtf16("XYZ123"))
            return b.toByteArray()
        }

        /**
         * ObjectInfo（尼康 Z30 wire dump 实证布局）：固定段 = ISO 42 字节 +
         * **尼康私有尾段**（默认 10 字节）→ 文件名 count 字节落在 42+尾段。
         * 尾段长度即机型方言（[objectInfoTail]），0 = ISO 标准口径。
         */
        private fun objectInfoBytes(o: FakeObject): ByteArray {
            val b = ByteArrayOutputStream()
            b.write(PtpIp.u32(0x00010001))    // StorageID
            b.write(PtpIp.u16(o.format))      // ObjectFormat
            b.write(PtpIp.u16(0))             // Protection
            b.write(PtpIp.u32(o.size))        // CompressedSize
            b.write(PtpIp.u16(0x3801))        // ThumbFormat
            b.write(PtpIp.u32(0))             // ThumbSize
            b.write(PtpIp.u16(160)); b.write(PtpIp.u16(120))
            b.write(PtpIp.u16(4032)); b.write(PtpIp.u16(3024)); b.write(PtpIp.u16(24))
            b.write(PtpIp.u32(0))             // Parent
            b.write(PtpIp.u16(0)); b.write(PtpIp.u32(0))
            b.write(PtpIp.u32(0))             // Sequence（至此 42 字节 = ISO 标准段）
            b.write(ByteArray(objectInfoTail))   // 私有尾段（尼康 = 10）
            b.write(PtpIp.ptpString(o.name))  // 文件名 count 字节 @42+尾段
            b.write(PtpIp.ptpString(""))
            b.write(PtpIp.ptpString(""))
            return b.toByteArray()
        }
    }

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    // ---- 用例 ----

    @Test
    fun handshakeSessionEnumRoundTrip() {
        val photos = mapOf(
            101 to FakePtpCamera.FakeObject("DSC_0001.JPG", 1000, byteArrayOf(1, 2, 3, 4)),
            102 to FakePtpCamera.FakeObject("DSC_0002.JPG", 2000, byteArrayOf(5, 6, 7, 8)),
        )
        val cam = FakePtpCamera(photos, listOf(101, 102))
        cam.start()
        try {
            val conn = PtpIpConn(null, "127.0.0.1", cam.port,
                                 ByteArray(16) { it.toByte() })
            conn.connect()
            assertEquals("Z30_12345678", conn.cameraName)
            conn.openSession()

            // GetDeviceInfo 解析：厂商 + 型号
            val di = conn.getDeviceInfo()
            assertNotNull(di)
            assertEquals("Nikon Corporation", di!!.manufacturer)
            assertEquals("Z30", di.model)

            // 存储与句柄
            assertArrayEquals(intArrayOf(0x00010001), conn.getStorageIds())
            assertArrayEquals(intArrayOf(101, 102),
                              conn.getObjectHandles(0x00010001, PtpIp.FORMAT_JPEG, 0))

            // ObjectInfo：文件名/格式/大小（PTP String UTF-16LE 口径）
            val info = conn.getObjectInfo(101)
            assertNotNull(info)
            assertEquals("DSC_0001.JPG", info!!.name)
            assertEquals(0x3808, info.format)
            assertEquals(1000L, info.size)

            conn.close()
        } finally {
            cam.stop()
        }
    }

    @Test
    fun downloadStreamsExactBytes() {
        // 两种数据形态都要能下：101 = 经典（DATA 帧携带）、102 = 尼康
        //（END_DATA 携带）——真机 wire dump 实证尼康走后者
        val payload1 = ByteArray(7777) { (it * 31 % 251).toByte() }
        val payload2 = ByteArray(5555) { (it * 17 % 253).toByte() }
        val photos = mapOf(
            101 to FakePtpCamera.FakeObject("DSC_0001.JPG", payload1.size, payload1),
            102 to FakePtpCamera.FakeObject("DSC_0002.JPG", payload2.size, payload2))
        val cam = FakePtpCamera(photos, listOf(101, 102))
        cam.start()
        try {
            val conn = PtpIpConn(null, "127.0.0.1", cam.port,
                                 ByteArray(16) { it.toByte() })
            conn.connect()
            conn.openSession()
            for ((handle, payload) in listOf(101 to payload1, 102 to payload2)) {
                val dest = File(ctx.cacheDir, "ptpip_test_${handle}_${System.nanoTime()}.jpg")
                val n = conn.getObjectToFile(handle, dest)
                assertEquals("handle=$handle 字节数", payload.size.toLong(), n)
                assertArrayEquals("handle=$handle 内容", payload, dest.readBytes())
                dest.delete()
            }
            conn.close()
        } finally {
            cam.stop()
        }
    }

    @Test
    fun objectEventArrivesAndProbeKeepsAlive() {
        val photos = mapOf(
            101 to FakePtpCamera.FakeObject("DSC_0001.JPG", 4, byteArrayOf(9, 9, 9, 9)))
        val cam = FakePtpCamera(photos, listOf(101))
        cam.start()
        try {
            // probeIntervalMs=200：真机口径 8s 在测试里等不起，缩间隔锁逻辑
            val conn = PtpIpConn(null, "127.0.0.1", cam.port,
                                 ByteArray(16) { it.toByte() }, probeIntervalMs = 200)
            conn.connect()
            conn.openSession()

            // 700ms 后投递 ObjectAdded(103)——等待期事件通道应已发出 ≥2 个探针
            val result = AtomicReference<Int?>()
            val thread = Thread { result.set(conn.readEvent()) }
            thread.isDaemon = true
            thread.start()
            Thread.sleep(700)
            cam.pendingEvents.add(103)
            thread.join(5000)

            assertEquals(103, result.get())
            assertTrue("事件等待期应发出探针（实测 ${cam.probeCount.get()}）",
                       cam.probeCount.get() >= 2)
            conn.close()
        } finally {
            cam.stop()
        }
    }

    @Test
    fun stringCodecHandlesAsciiVariant() {
        // PTP String（UTF-16LE 含 count 字节）往返
        val enc = PtpIp.ptpString("DSC_0001.JPG")
        assertEquals(13, enc[0].toInt())
        val (v, consumed) = PtpIp.decodeString(enc, 0)!!
        assertEquals("DSC_0001.JPG", v)
        assertEquals(enc.size, consumed)

        // ASCII 变体（裸 null 结尾——Nikon ObjectInfo 的另一形态）也能解
        val ascii = "DSC_0001.JPG".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        val (v2, c2) = PtpIp.decodeString(ascii, 0)!!
        assertEquals("DSC_0001.JPG", v2)
        assertEquals(ascii.size, c2)

        // 空串
        val empty = PtpIp.ptpString("")
        assertEquals("" to empty.size, PtpIp.decodeString(empty, 0))
    }

    // ---- M13b-1：三形态网络判定（手机热点反向联机的判据） ----

    @Test
    fun sameSubnetRespectsPrefixLength() {
        val a = byteArrayOf(10, 124.toByte(), 129.toByte(), 71)
        val b = byteArrayOf(10, 124.toByte(), 129.toByte(), 141.toByte())
        val c = byteArrayOf(10, 124.toByte(), 130.toByte(), 141.toByte())
        // /24：末段不同 → 同网；第三段不同 → 不同网
        assertTrue(PtpIpBridge.sameSubnet(a, b, 24))
        assertFalse(PtpIpBridge.sameSubnet(a, c, 24))
        // /16：第三段不同也算同网；/8 全同网
        assertTrue(PtpIpBridge.sameSubnet(a, c, 16))
        assertTrue(PtpIpBridge.sameSubnet(a, c, 8))
        // /32：必须完全相同
        assertFalse(PtpIpBridge.sameSubnet(a, b, 32))
        assertTrue(PtpIpBridge.sameSubnet(a, a, 32))
        // 非法输入不炸
        assertFalse(PtpIpBridge.sameSubnet(a, byteArrayOf(1, 2, 3), 24))
        assertFalse(PtpIpBridge.sameSubnet(a, b, -1))
        assertFalse(PtpIpBridge.sameSubnet(a, b, 33))
    }

    @Test
    fun localInterfacesForHostMatchesOwnSubnet() {
        // 环回一定存在（/8），外部保留地址一定不在任何本机接口的子网里
        assertTrue("127.0.0.1 应命中本机接口",
                   PtpIpBridge.localInterfacesForHost("127.0.0.1").isNotEmpty())
        assertTrue("203.0.113.7（TEST-NET-3）不应命中任何本机接口",
                   PtpIpBridge.localInterfacesForHost("203.0.113.7").isEmpty())
        // 主机名形式不应炸（解析失败按未命中处理）
        PtpIpBridge.localInterfacesForHost("no.such.host.invalid")
    }

    @Test
    fun initFailHintPointsAtPairingNotAtWifiSwitch() {
        // ★ 真机实证（2026-10-15 Z30）：InitFail reason=1 的根因是**未配对**，
        // 此时 TCP 已连上、相机 Wi-Fi 明明开着——文案必须指向"配对/连接类型"，
        // 不能再说"请确认 Wi-Fi 服务已开启"（旧文案在此场景纯误导）。
        val rejected = PtpIp.initFailHint(PtpIp.INIT_FAIL_REJECTED)
        assertTrue(rejected.contains("照相机控制"))
        assertTrue(rejected.contains("配对"))
        assertFalse("未配对场景不该让用户去开 Wi-Fi", rejected.contains("Wi-Fi 服务已开启"))

        assertTrue(PtpIp.initFailHint(PtpIp.INIT_FAIL_BUSY).contains("其他设备"))
        assertTrue(PtpIp.initFailHint(0x0000007f).contains("0x0000007f"))
    }

    @Test
    fun resolveNetworkReportsNoneWhenHostOffNetwork() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        // 不在任何本机子网 → NONE（调用方据此报"手机与相机不同网"指引）
        assertEquals(NetBinding.Mode.NONE,
                     PtpIpBridge.resolveNetwork(ctx, "203.0.113.7").mode)
        // 命中本机接口但没有可绑定的 WiFi Network 时（手机热点形态）→ LOCAL，
        // network = null（不绑定，走主路由表）——真机上 127.0.0.1 走的就是这条
        val lo = PtpIpBridge.resolveNetwork(ctx, "127.0.0.1")
        assertEquals(NetBinding.Mode.LOCAL, lo.mode)
        assertEquals(null, lo.network)
    }

    // ---- 多机型 A 层：方言必须真的落到线上 ----

    /**
     * 机型方言（ObjectInfo 文件名偏移）生效链：假相机说 ISO 标准布局（42），
     * 客户端方言只给 42 → 解得出；改成只给 52 → 同一份数据解不出。
     * 这条锁的是"参数化真的接上了"，不是写了个没人读的字段。
     */
    @Test
    fun dialectOffsetsReachObjectInfoParsing() {
        val photos = mapOf(
            101 to FakePtpCamera.FakeObject("DSC_0001.JPG", 4, byteArrayOf(1, 2, 3, 4)))
        val cam = FakePtpCamera(photos, listOf(101), cameraName = "Z_8_00000001",
                                model = "Z8", objectInfoTail = 0)
        cam.start()
        try {
            val conn = PtpIpConn(null, "127.0.0.1", cam.port,
                                 ByteArray(16) { it.toByte() },
                                 dialect = PtpDialect(objectInfoNameOffsets = listOf(42)))
            conn.connect()
            conn.openSession()
            val info = conn.getObjectInfo(101)
            assertNotNull("ISO 布局 + 42 方言应解析成功", info)
            assertEquals("DSC_0001.JPG", info!!.name)
            assertEquals(4L, info.size)
            // 换方言（只认 52）→ 表内候选解不出，但**扫描自愈**：新机型首连不至于
            // "文件名空 → 全部当非照片"；自愈后实测偏移并入方言，日志留证待回填
            conn.dialect = PtpDialect(objectInfoNameOffsets = listOf(52))
            val healed = conn.getObjectInfo(101)
            assertNotNull("表内偏移解不出时应由扫描自愈", healed)
            assertEquals("DSC_0001.JPG", healed!!.name)
            assertTrue("自愈后应把实测偏移并入方言",
                       42 in conn.dialect.objectInfoNameOffsets)
            conn.close()
        } finally {
            cam.stop()
        }
    }

    /**
     * DataPhase 方言（Z30 实证）：客户端发 1 → 相机"回 OK-空"，枚举结果全空。
     * 这条把真机"存储=[] 刷屏"的根因钉在插桩里——以后谁把方言默认值改成 1，
     * 这里立刻红。
     */
    /**
     * DataPhase 方言（Z30 实证）：客户端发 1 → 相机"回 OK-空"，枚举结果全空。
     * 这条把真机"存储=[] 刷屏"的根因钉在插桩里——以后谁把方言默认值改成 1，
     * 这里立刻红。
     */
    @Test
    fun dataPhaseOneYieldsEmptyPayloads() {
        val photos = mapOf(
            101 to FakePtpCamera.FakeObject("DSC_0001.JPG", 4, byteArrayOf(1)))
        val cam = FakePtpCamera(photos, listOf(101))
        cam.start()
        try {
            val conn = PtpIpConn(null, "127.0.0.1", cam.port,
                                 ByteArray(16) { it.toByte() },
                                 dialect = PtpDialect(dataPhase = PtpIp.DATA_PHASE_NO_DATA))
            conn.connect()
            conn.openSession()
            assertArrayEquals("DataPhase=1 时相机只回 OK-空",
                              IntArray(0), conn.getStorageIds())
            conn.close()
        } finally {
            cam.stop()
        }
    }

    /**
     * 双卡槽机型（Z8/Z9/Z7II/Z6II/D780…）：相机不认 0xFFFFFFFF 聚合存储时，
     * 也必须把**两张卡**的照片都枚举到。旧实现"第一个非空就返回"会静默漏掉副卡。
     */
    @Test
    fun dualSlotUnionEnumeratesAllStorages() {
        val cam = FakePtpCamera(
            objects = mapOf(
                201 to FakePtpCamera.FakeObject("A_0001.JPG", 4, byteArrayOf(1)),
                202 to FakePtpCamera.FakeObject("A_0002.JPG", 4, byteArrayOf(2)),
                301 to FakePtpCamera.FakeObject("B_0001.JPG", 4, byteArrayOf(3)),
            ),
            handleList = emptyList(),
            storageHandles = mapOf(
                0x00010001 to listOf(201, 202),
                0x00010002 to listOf(301),
            ),
            aggregateStorage = false,
        )
        cam.start()
        try {
            val bridge = PtpIpBridge(null, "127.0.0.1", cam.port,
                                     ByteArray(16) { it.toByte() })
            assertArrayEquals("两张卡的句柄应并集返回",
                              intArrayOf(201, 202, 301), bridge.listPhotoHandles())
            bridge.close()
        } finally {
            cam.stop()
        }
    }
}
