package com.colortrace.tether

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.colortrace.DebugLog
import java.io.File

/** 仅调试包采集，使用单调时钟。无来源计时（恢复、回放）记为 -1。 */
internal class AutoTiming private constructor(private val received: Long, private val started: Long?) {
    private var queued = received
    private var rendering = 0L
    private var encoded = 0L
    private var published = 0L
    private var depth = 0

    fun enqueued(count: Int) {
        queued = SystemClock.elapsedRealtime()
        depth = count
    }
    fun renderStart() { rendering = SystemClock.elapsedRealtime() }
    fun encodeEnd() { encoded = SystemClock.elapsedRealtime() }
    fun publishEnd() { published = SystemClock.elapsedRealtime() }

    /** IO 线程调用。采样异常绝不能把已保存的任务改判为失败。 */
    fun report(ctx: Context) {
        if (rendering == 0L || published == 0L) return
        runCatching {
            val finished = SystemClock.elapsedRealtime()
            val status = File("/proc/self/status").readLines()
            fun kb(key: String) = status.firstOrNull { it.startsWith("$key:") }
                ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull() ?: -1L
            val power = ctx.getSystemService(PowerManager::class.java)
            val heat = if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
            val locked = ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked
            val battery = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
            DebugLog.i("autoPerf| rx=${started?.let { received - it } ?: -1} admit=${queued-received}" +
                " wait=${rendering-queued} render=${encoded-rendering} save=${published-encoded}" +
                " finish=${finished-published} depth=$depth rssKB=${kb("VmRSS")} peakKB=${kb("VmHWM")}" +
                " battery10=$battery thermal=$heat interactive=${power.isInteractive} locked=$locked")
        }
    }

    companion object {
        fun start(ctx: Context, started: Long? = null): AutoTiming? =
            if (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
                AutoTiming(SystemClock.elapsedRealtime(), started) else null
    }
}
