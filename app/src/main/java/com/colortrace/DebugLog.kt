package com.colortrace

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 轻量日志：logcat 与 `files/colortrace.log` 双写。文件是必须的——OriginOS 会限流
 * 前台应用的 logd 输出（`log.ratelimit.level=3`，工程菜单才能关），文件不受影响，
 * 可用 `adb shell run-as com.colortrace.poc cat files/colortrace.log` 拉取。
 *
 * 能力：[i] 阶段信息、[e] 带完整堆栈的错误、启动横幅、未捕获异常兜底（含 OOM），
 * 超过 512KB 保留**后半段**而不是清空。放根包 `com.colortrace` 是因为引擎层
 * 也要落盘。调用频率是阶段/错误级（无逐像素），单锁 synchronized。
 */
object DebugLog {
    private const val TAG = "colortrace"
    private const val FILE_NAME = "colortrace.log"
    private const val MAX_BYTES = 512 * 1024
    private const val KEEP_BYTES = 256 * 1024
    private val TIME = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    private var file: File? = null

    /**
     * 启动横幅原文（机型 / API / App 版本 / OpenCV / native）。帮助页的「关于」直接显示它
     * ——排查版本差异时用户能自己念出来，不必再教他跑 adb。
     */
    var startBanner: String = ""
        private set

    fun init(context: Context) {
        if (file != null) return
        file = File(context.filesDir, FILE_NAME)
        val version = runCatching {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            "v${pi.versionName}(${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pi)})"
        }.getOrElse { "v?" }
        val opencv = runCatching { org.opencv.core.Core.VERSION }.getOrElse { "?" }
        // native 版本是第一次排查"快/慢、逐位与否"必须先看的一项（加载失败会是 n/a）
        val native = runCatching { com.colortrace.engine.NativeLab.version }.getOrElse { "?" }
        startBanner = "${Build.MODEL} / API ${Build.VERSION.SDK_INT} / " +
                "app $version / opencv $opencv / native $native"
        i("──── app start ──── $startBanner")
        // 设备事实与兼容自检（2026-10-20 跨机型适配）：别人报"我这儿不行"时，
        // 日志开头就有型号/ABI/USB Host/通知/后台这些关键项，不用再教他跑 adb。
        // 只记型号与堆，不碰任何可识别个人的信息（无 IMEI / 序列号 / 账号）。
        runCatching {
            val f = com.colortrace.compat.DeviceCompat.facts(context)
            val ck = com.colortrace.compat.DeviceCompat.checks(context)
                .joinToString(" ") { "${it.name}=${if (it.ok) "✓" else "✗"}" }
            i("──── device ──── ${f.summary()} · ${f.diagnostics()} · $ck")
        }.onFailure { i("──── device ──── 采集失败 ${it.message}") }
        installCrashHandler()
    }

    /**
     * 读日志尾部（帮助页「查看运行日志」用）：最多 [maxBytes] 字节，从下一个换行边界
     * 开始，避免首行被截成半条。读不到时返回一句说明而**不抛异常**——帮助页不该因为
     * 日志读失败而崩掉。
     */
    fun readTail(maxBytes: Int = 128 * 1024): String {
        val f = file ?: return "（日志尚未初始化）"
        return try {
            if (!f.exists()) return "（暂无日志）"
            val len = f.length()
            if (len <= maxBytes) f.readText()
            else {
                val bytes = f.readBytes()
                val tail = bytes.copyOfRange((len - maxBytes).toInt(), len.toInt())
                val start = tail.indexOfFirst { it == '\n'.code.toByte() }
                String(tail.copyOfRange(if (start >= 0) start + 1 else 0, tail.size),
                    Charsets.UTF_8)
            }
        } catch (e: Exception) {
            "（读取日志失败：${e.message}）"
        }
    }

    /** 常规信息（logcat + 文件）。 */
    fun i(msg: String) = write('I', msg, null)

    /** 错误：写完整堆栈（诊断报错必须带栈，否则只知道"失败了"不知道在哪）。 */
    fun e(msg: String, t: Throwable? = null) = write('E', msg, t)

    private fun installCrashHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            write('E', "UNCAUGHT on ${thread.name}", throwable)
            prev?.uncaughtException(thread, throwable)
        }
    }

    @Synchronized
    private fun write(level: Char, msg: String, t: Throwable?) {
        if (t == null) {
            if (level == 'E') Log.e(TAG, msg) else Log.i(TAG, msg)
        } else {
            Log.e(TAG, msg, t)
        }
        val f = file ?: return
        try {
            rotateIfNeeded(f)
            val sb = StringBuilder()
            sb.append(TIME.format(Date())).append(' ').append(level).append(' ')
                .append(msg).append('\n')
            if (t != null) {
                sb.append(t.stackTraceToString())
                var cause = t.cause
                var depth = 0
                while (cause != null && depth < 5) {          // 链式 cause
                    sb.append("Caused by: ").append(cause.stackTraceToString())
                    cause = cause.cause; depth++
                }
            }
            f.appendText(sb.toString())
        } catch (_: Exception) {
            // 日志失败不影响主流程
        }
    }

    /** 超限时保留后半段（丢最旧），而不是清空——一次溢出不该丢掉全部现场。 */
    private fun rotateIfNeeded(f: File) {
        if (f.length() <= MAX_BYTES) return
        val bytes = f.readBytes()
        val tail = bytes.copyOfRange(bytes.size - KEEP_BYTES, bytes.size)
        // 从下一个换行开始，避免首行被截成半条
        val start = tail.indexOfFirst { it == '\n'.code.toByte() }
        f.writeBytes(tail.copyOfRange(if (start >= 0) start + 1 else 0, tail.size))
    }
}
