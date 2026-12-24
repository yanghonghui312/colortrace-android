package com.colortrace.tether

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class PtpIpLifecycleTest {
    private class Peer(private val dropDeviceInfo: Boolean = false, private val slowEventAck: Boolean = false) : AutoCloseable {
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val done = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        @Volatile private var cmd: Socket? = null
        @Volatile private var evt: Socket? = null
        val thread = Thread {
            try {
                val c = server.accept().also { cmd = it; it.soTimeout = 3000 }
                val input = c.getInputStream().buffered()
                assertEquals(PtpIp.PKT_INIT_CMD_REQ, PtpIp.readFrame(input)!!.type)
                server.soTimeout = 100
                try {
                    server.accept().use { fail("事件 TCP 必须在命令 ACK 之后建立") }
                } catch (_: SocketTimeoutException) { }
                server.soTimeout = 3000
                PtpIp.writeFrame(c.getOutputStream(), PtpIp.PKT_INIT_CMD_ACK,
                    PtpIp.u32(1) + ByteArray(16) + PtpIp.nullTermUtf16("Z30_test") + PtpIp.u32(0x10000))
                val e = server.accept().also { evt = it; it.soTimeout = 3000 }
                val ei = e.getInputStream().buffered()
                assertEquals(PtpIp.PKT_INIT_EVENT_REQ, PtpIp.readFrame(ei)!!.type)
                if (slowEventAck) Thread.sleep(1200)
                PtpIp.writeFrame(e.getOutputStream(), PtpIp.PKT_INIT_EVENT_ACK)
                if (dropDeviceInfo) {
                    val open = PtpIp.readFrame(input)!!
                    val tid = PtpIp.readU32(open.payload, 6)
                    PtpIp.writeFrame(c.getOutputStream(), PtpIp.PKT_OP_RESPONSE,
                        PtpIp.u16(PtpIp.RESP_OK) + PtpIp.u32(tid))
                    val info = PtpIp.readFrame(input)!!
                    assertEquals(PtpIp.OP_GET_DEVICE_INFO, PtpIp.readU16(info.payload, 4))
                    c.close() // GetDeviceInfo 期间断线，桥的构造必须释放事件 socket。
                } else {
                    assertNull(PtpIp.readFrame(input))
                }
                assertNull("构造失败/主动关闭后，事件通道也必须关闭", PtpIp.readFrame(ei))
            } catch (t: Throwable) {
                error.set(t)
            } finally {
                done.countDown()
            }
        }.apply { isDaemon = true; start() }

        fun verify() {
            assertTrue("对端应观察到两条连接关闭", done.await(4, TimeUnit.SECONDS))
            error.get()?.let { throw AssertionError("假相机失败", it) }
        }

        override fun close() {
            runCatching { cmd?.close() }
            runCatching { evt?.close() }
            runCatching { server.close() }
            thread.join(1000)
        }
    }

    @Test fun opensEventTcpAfterCommandAckAndClosesBothSockets() {
        Peer().use { peer ->
            PtpIpConn(null, "127.0.0.1", peer.server.localPort, ByteArray(16)).use { it.connect() }
            peer.verify()
        }
    }

    @Test fun eventHandshakeCanTakeLongerThanTheEventPollInterval() {
        Peer(slowEventAck = true).use { peer ->
            PtpIpConn(null, "127.0.0.1", peer.server.localPort, ByteArray(16)).use { it.connect() }
            peer.verify()
        }
    }

    @Test fun deviceInfoFailureDuringBridgeConstructionClosesEventChannel() {
        Peer(dropDeviceInfo = true).use { peer ->
            assertThrows(IOException::class.java) {
                PtpIpBridge(null, "127.0.0.1", peer.server.localPort, ByteArray(16))
            }
            peer.verify()
        }
    }
}
