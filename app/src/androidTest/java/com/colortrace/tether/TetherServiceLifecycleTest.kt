package com.colortrace.tether

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.poc.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 真前台服务 + 延迟握手的本地相机，验证取消/换通道不会被旧连接回写。 */
@RunWith(AndroidJUnit4::class)
class TetherServiceLifecycleTest {
    private class DelayedCamera : AutoCloseable {
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        @Volatile private var cmd: Socket? = null
        @Volatile private var evt: Socket? = null
        val thread = Thread {
            try {
                server.soTimeout = 5000
                val c = server.accept().also { cmd = it; it.soTimeout = 5000 }
                val input = c.getInputStream().buffered()
                assertEquals(PtpIp.PKT_INIT_CMD_REQ, PtpIp.readFrame(input)!!.type)
                arrived.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                PtpIp.writeFrame(c.getOutputStream(), PtpIp.PKT_INIT_CMD_ACK,
                    PtpIp.u32(1) + ByteArray(16) + PtpIp.nullTermUtf16("Z30_test") + PtpIp.u32(0x10000))
                val e = server.accept().also { evt = it; it.soTimeout = 5000 }
                val ei = e.getInputStream().buffered()
                assertEquals(PtpIp.PKT_INIT_EVENT_REQ, PtpIp.readFrame(ei)!!.type)
                PtpIp.writeFrame(e.getOutputStream(), PtpIp.PKT_INIT_EVENT_ACK)
                while (true) {
                    val frame = PtpIp.readFrame(input) ?: break
                    val opcode = PtpIp.readU16(frame.payload, 4)
                    val tid = PtpIp.readU32(frame.payload, 6)
                    // DeviceInfo 可被拒，桥仍能完成构造；之后取消方必须释放它。
                    val code = if (opcode == PtpIp.OP_GET_DEVICE_INFO) 0x2005 else PtpIp.RESP_OK
                    PtpIp.writeFrame(c.getOutputStream(), PtpIp.PKT_OP_RESPONSE,
                        PtpIp.u16(code) + PtpIp.u32(tid))
                }
                assertNull(PtpIp.readFrame(ei))
            } catch (t: Throwable) {
                error.set(t)
            } finally {
                closed.countDown()
            }
        }.apply { isDaemon = true; start() }

        fun verifyClosed() {
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            error.get()?.let { throw AssertionError("假相机失败", it) }
        }

        override fun close() {
            release.countDown()
            runCatching { cmd?.close() }
            runCatching { evt?.close() }
            runCatching { server.close() }
            thread.join(1000)
        }
    }

    private fun awaitState(predicate: (TetherBus.State) -> Boolean): TetherBus.State {
        val end = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < end) {
            TetherBus.state.value.let { if (predicate(it)) return it }
            Thread.sleep(20)
        }
        throw AssertionError("等待状态超时：${TetherBus.state.value}")
    }

    private fun runCase(switchToUsb: Boolean) {
        val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use {
            DelayedCamera().use { camera ->
                try {
                    TetherService.startWifi(ctx, "127.0.0.1", camera.server.localPort)
                    assertTrue(camera.arrived.await(5, TimeUnit.SECONDS))
                    if (switchToUsb) TetherService.start(ctx) else TetherService.stop(ctx)
                    val expected = awaitState {
                        if (switchToUsb) it is TetherBus.State.NoDevice || it is TetherBus.State.Failed
                        else it is TetherBus.State.Idle
                    }
                    camera.release.countDown()
                    camera.verifyClosed()
                    Thread.sleep(100)
                    assertEquals("迟到的 Wi-Fi 连接不能改写取消/USB 扫描结果", expected, TetherBus.state.value)
                } finally {
                    TetherService.stop(ctx)
                    awaitState { it is TetherBus.State.Idle }
                }
            }
        }
    }

    @Test fun cancelOpeningWifiDoesNotReviveTheSession() = runCase(false)
    @Test fun switchingToUsbDiscardsThePendingWifiConnection() = runCase(true)
}
