package com.colortrace.tether

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NikonHotspotTest {
    private var publishResult: Boolean? = null
    private var truncatePhoto = false
    private val published = java.util.concurrent.atomic.AtomicInteger()
    @Test fun onlyPrivateNumericAddresses() {
        for (s in listOf("10.0.0.7", "172.16.2.2", "172.31.5.4", "192.168.43.22"))
            assertTrue(s, isCameraAddress(s))
        for (s in listOf("", "localhost", "127.0.0.1", "192.168.1", "10.0.0.256",
            "172.32.0.1", "8.8.8.8", "10.01.1.2", "10.0.0.1:15740"))
            assertFalse(s, isCameraAddress(s))
    }

    private fun exchange(pin: String? = null, monitor: ((Boolean) -> Unit)? = null,
                         task: (suspend () -> Unit)? = null, progress: (String) -> Unit = {},
                         block: (ServerSocket, Socket) -> Unit): String {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3500
            val peerTask = FutureTask {
                server.accept().use { cmd ->
                    cmd.soTimeout = 3500
                    val init = PtpIp.readFrame(cmd.getInputStream())!!
                    assertEquals(PtpIp.PKT_INIT_CMD_REQ, init.type)
                    block(server, cmd)
                    assertNull(PtpIp.readFrame(cmd.getInputStream()))
                }
            }
            Thread(peerTask).start()
            val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
            val result = NikonHotspot(ByteArray(16), ctx) { _, file ->
                assertTrue(file.length() > 0)
                published.incrementAndGet()
                checkNotNull(publishResult)
            }.use {
                val enter: (suspend () -> String)? = if (pin != null) ({ pin }) else null
                runBlocking { it.inspect(server.localSocketAddress as InetSocketAddress, enter, monitor, task, progress) }
            }
            peerTask.get(5, TimeUnit.SECONDS)
            return result
        }
    }

    @Test fun rejectsBeforeEventAndShowsReason() {
        val result = exchange { _, cmd ->
            PtpIp.writeFrame(cmd.getOutputStream(), PtpIp.PKT_INIT_FAIL, PtpIp.u32(1))
        }
        assertTrue(result, result.contains("InitFail 1"))
    }

    private fun session(error: Int = 0, wrongTid: Boolean = false, pin: String? = null,
        name: String = "NIKON Z 30", monitor: ((Boolean) -> Unit)? = null,
        task: (suspend () -> Unit)? = null, progress: (String) -> Unit = {}) =
        exchange(pin, monitor, task, progress) { server, cmd ->
        val out = cmd.getOutputStream()
        val input = cmd.getInputStream()
        PtpIp.writeFrame(out, PtpIp.PKT_INIT_CMD_ACK, PtpIp.u32(8) + ByteArray(16) +
            PtpIp.nullTermUtf16(name) + PtpIp.u32(65536))
        if (pin != null && name == "Other") return@exchange
        server.accept().use { event ->
            event.soTimeout = 3500
            val init = PtpIp.readFrame(event.getInputStream())!!
            assertEquals(PtpIp.PKT_INIT_EVENT_REQ, init.type)
            assertArrayEquals(PtpIp.u32(8), init.payload)
            PtpIp.writeFrame(event.getOutputStream(), PtpIp.PKT_INIT_EVENT_ACK)
            fun request(phase: Int, op: Int, tid: Int, params: ByteArray = byteArrayOf()) {
                val frame = PtpIp.readFrame(input)!!
                assertEquals(PtpIp.PKT_OP_REQUEST, frame.type)
                assertArrayEquals(PtpIp.u32(phase) + PtpIp.u16(op) + PtpIp.u32(tid) + params, frame.payload)
            }
            fun response(tid: Int, code: Int = PtpIp.RESP_OK) {
                PtpIp.writeFrame(out, PtpIp.PKT_OP_RESPONSE, PtpIp.u16(code) + PtpIp.u32(tid))
            }
            request(1, 0x1002, 0, PtpIp.u32(1))
            if (error != 0) response(0, error)
            else if (wrongTid) response(3)
            else if (pin != null) {
                response(0)
                request(2, 0x952B, 1)
                val data = PtpIp.u32(4) + byteArrayOf(0, 4, 7, 9)
                PtpIp.writeFrame(out, PtpIp.PKT_START_DATA, PtpIp.u32(1) + PtpIp.u64(8L))
                PtpIp.writeFrame(out, PtpIp.PKT_END_DATA, PtpIp.u32(1) + data)
                response(1)
                if (pin == "0479") {
                    request(1, 0x935A, 2, PtpIp.u32(0x2001))
                    response(2)
                    PtpIp.writeFrame(event.getOutputStream(), PtpIp.PKT_PROBE_REQ)
                    assertEquals(PtpIp.PKT_PROBE_RESP, PtpIp.readFrame(event.getInputStream())!!.type)
                    PtpIp.writeFrame(event.getOutputStream(), PtpIp.PKT_EVENT,
                        PtpIp.u16(0x4008) + PtpIp.u32(-1))
                }
            }
            else {
                response(0)
                request(2, 0x1001, 1)
                fun str(s: String) = byteArrayOf((s.length + 1).toByte()) + PtpIp.nullTermUtf16(s)
                val data = ByteArray(6) + str("PTP") + ByteArray(2) + PtpIp.u32(1) +
                    PtpIp.u16(0x9010) + ByteArray(16) + str("Nikon") + str("Z 30")
                assertTrue(PtpIp.parseDeviceInfo(data)!!.advancedTransfer)
                PtpIp.writeFrame(out, PtpIp.PKT_START_DATA, PtpIp.u32(1) + PtpIp.u64(data.size.toLong()))
                PtpIp.writeFrame(out, PtpIp.PKT_END_DATA, PtpIp.u32(1) + data)
                response(1)
                if (monitor != null) {
                    if (task != null) {
                        request(2, 0x9010, 2, PtpIp.u32(PtpIp.RESP_OK))
                        if (publishResult != null) {
                            val bmp = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
                            val jpg = java.io.ByteArrayOutputStream().apply {
                                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, this)
                            }.toByteArray()
                            bmp.recycle()
                            fun send(t: Int, b: ByteArray) {
                                PtpIp.writeFrame(out, PtpIp.PKT_START_DATA, PtpIp.u32(t) + PtpIp.u64(b.size.toLong()))
                                val mid = b.size / 2
                                PtpIp.writeFrame(out, PtpIp.PKT_DATA, PtpIp.u32(t) + b.copyOfRange(0, mid))
                                val end = if (truncatePhoto && t == 4) b.lastIndex else b.size
                                PtpIp.writeFrame(out, PtpIp.PKT_END_DATA, PtpIp.u32(t) + b.copyOfRange(mid, end))
                                if (end != b.size) return
                                response(t)
                            }
                            for (i in 0..1) {
                                val id = PtpIp.u32(11 + i)
                                val t = 2 + i * 3
                                val name = "DSC_000$i.JPG"
                                val date = str("20261223T123456")
                                send(t, byteArrayOf(2) + id + str("DCIM/$name") + PtpIp.u32(jpg.size) + date + date)
                                request(2, 0x1008, t + 1, id)
                                send(t + 1, ByteArray(4) + PtpIp.u16(PtpIp.FORMAT_JPEG) + ByteArray(2) +
                                    PtpIp.u32(jpg.size) + ByteArray(40) + str(name))
                                request(2, 0x101B, t + 2, id + PtpIp.u32(0) + PtpIp.u32(jpg.size))
                                send(t + 2, jpg)
                                if (publishResult == false || truncatePhoto) {
                                    assertNull("failed publication must not advance queue", PtpIp.readFrame(input))
                                    return@exchange
                                }
                                request(2, 0x9010, t + 3, PtpIp.u32(PtpIp.RESP_OK))
                                assertEquals(i + 1, published.get())
                            }
                            return@exchange
                        }
                        PtpIp.writeFrame(out, PtpIp.PKT_START_DATA, PtpIp.u32(2) + PtpIp.u64(8))
                        PtpIp.writeFrame(out, PtpIp.PKT_END_DATA, PtpIp.u32(2) + ByteArray(8))
                        PtpIp.writeFrame(out, PtpIp.PKT_OP_RESPONSE,
                            PtpIp.u16(0x2001) + PtpIp.u32(2) + PtpIp.u32(11))
                        assertNull("unknown jobs must not advance queue", PtpIp.readFrame(input))
                        return@exchange
                    }
                    PtpIp.writeFrame(event.getOutputStream(), PtpIp.PKT_EVENT,
                        PtpIp.u16(0x4009) + PtpIp.u32(-1) + PtpIp.u32(10))
                    PtpIp.writeFrame(event.getOutputStream(), PtpIp.PKT_PROBE_REQ)
                    assertEquals(PtpIp.PKT_PROBE_RESP, PtpIp.readFrame(event.getInputStream())!!.type)
                    return@exchange
                }
                request(1, 0x1003, 2)
                response(2)
            }
            assertNull(PtpIp.readFrame(event.getInputStream()))
        }
    }

    @Test fun readsOnlyDeviceInfoAndClosesOwnSession() {
        val result = session()
        assertTrue(result, result.contains("Z 30") && result.contains("尚未验证"))
    }

    @Test fun leavesExistingSessionAlone() {
        assertTrue(session(error = 0x201E).contains("0x201E"))
    }

    @Test fun mismatchedTransactionStopsImmediately() {
        assertTrue(session(wrongTid = true).contains("无效"))
    }

    @Test fun pairingRequiresMatchingCodeIncludingLeadingZeros() {
        assertTrue(session(pin = "0479").contains("状态变化"))
    }

    @Test fun wrongCodeNeverConfirms() {
        assertTrue(session(pin = "1479").contains("不一致"))
    }

    @Test fun otherModelNeverReceivesPairingOperations() {
        assertTrue(session(pin = "0479", name = "Other").contains("未识别"))
    }

    @Test fun keepsPairedSessionUntilPeerDisconnects() {
        val states = mutableListOf<Boolean>()
        session(monitor = { states.add(it) })
        assertEquals(listOf(true, false), states)
    }

    @Test fun twoPhotosAcknowledgedInOrder() {
        publishResult = true
        session(monitor = {}, task = {})
        assertEquals(2, published.get())
    }

    @Test fun failedPublicationStopsBeforeAck() {
        publishResult = false
        session(monitor = {}, task = {})
        assertEquals(1, published.get())
    }

    @Test fun truncatedPartialObjectNeverPublishesOrAcknowledges() {
        publishResult = true
        truncatePhoto = true
        session(monitor = {}, task = {})
        assertEquals(0, published.get())
    }

    @Test fun requestsOneJobWithoutAcknowledgingIt() {
        val stages = java.util.concurrent.CopyOnWriteArrayList<String>()
        session(monitor = {}, task = {}, progress = { stages.add(it) })
        assertTrue(stages.toString(), stages.any { it.contains("任务不支持或重复") })
    }

    @Test fun reconnectWaitsForUploadAdvertisementAfterPair() = runBlocking {
        var n = 0
        val msg = reconnectWhenReady(true, {}, {
            NikonDiscovery.Status(if (++n == 1) "PAIR" else "WT3T", 15740)
        }) { "opened" }
        assertEquals("opened", msg)
        assertEquals(2, n)
    }

    @Test fun manualConnectNeverPairsOrUsesWrongPort() = runBlocking {
        for (status in listOf(NikonDiscovery.Status("PAIR", 15740), NikonDiscovery.Status("WT3T", 80))) {
            assertEquals(status.describe(), reconnectWhenReady(false, {}, { status }) { error("no TCP") })
        }
    }

    @Test fun transportDropRechecksAdvertisementAndRetriesOnlyOnce() = runBlocking {
        var queries = 0
        var opens = 0
        var recoveries = 0
        val message = reconnectWhenReady(false, {}, {
            queries++
            NikonDiscovery.Status("WT3T", 15740)
        }, { recoveries++ }) {
            opens++
            null
        }
        assertTrue(message, message.contains("再次断开"))
        assertEquals(2, queries)
        assertEquals(2, opens)
        assertEquals(1, recoveries)
    }

    @Test fun handshakeRefusalIsTerminal() = runBlocking {
        var opens = 0
        val message = reconnectWhenReady(false, {}, { NikonDiscovery.Status("WT3T", 15740) },
            { error("must not retry InitFail") }) {
            opens++
            "InitFail 1"
        }
        assertEquals("InitFail 1", message)
        assertEquals(1, opens)
    }

    @Test fun cancellationStopsRecoveryBeforeSecondQuery() = runBlocking {
        var queries = 0
        val work = launch {
            reconnectWhenReady(false, {}, {
                queries++
                NikonDiscovery.Status("WT3T", 15740)
            }, { cancel() }) { null }
        }
        work.join()
        assertTrue(work.isCancelled)
        assertEquals(1, queries)
    }
}
