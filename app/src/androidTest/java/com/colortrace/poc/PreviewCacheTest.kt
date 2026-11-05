package com.colortrace.poc

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.DebugLog
import com.colortrace.engine.DevelopSpec
import com.colortrace.engine.np3.Np3Codec
import com.colortrace.engine.np3.Np3Recipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 用真实 Compose 页面验证云创调参只出图、不重建分割缓存；同时留下限定流程的性能证据。 */
@RunWith(AndroidJUnit4::class)
class PreviewCacheTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = instrumentation.targetContext
    private val marker = "preview-audit-${System.nanoTime()}"

    private fun logs(): String = File(ctx.filesDir, "colortrace.log").let {
        if (it.exists()) it.readText().substringAfter(marker, "") else ""
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(100)
        }
        val tree = StringBuilder()
        fun dump(node: AccessibilityNodeInfo?, depth: Int = 0) {
            if (node == null || depth > 14) return
            tree.append("  ".repeat(depth)).append(node.className).append(" text=")
                .append(node.text).append(" desc=").append(node.contentDescription)
                .append(" enabled=").append(node.isEnabled).append(" actions=")
                .append(node.actionList.map { it.id }).append('\n')
            for (i in 0 until node.childCount) dump(node.getChild(i), depth + 1)
        }
        dump(instrumentation.uiAutomation.rootInActiveWindow)
        File(ctx.filesDir, "preview-cache-failure-ui.txt").writeText(tree.toString())
        throw AssertionError("等待超时：$description\n${logs().takeLast(3000)}\n$tree")
    }

    private fun find(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (predicate(node)) return node
        for (i in 0 until node.childCount) find(node.getChild(i), predicate)?.let { return it }
        return null
    }

    private fun freshRoot(): AccessibilityNodeInfo? {
        if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
        return instrumentation.uiAutomation.rootInActiveWindow
    }

    private fun click(text: String) {
        var hit: AccessibilityNodeInfo? = null
        await(text) {
            hit = find(freshRoot()) { it.text?.toString() == text }
            hit != null
        }
        var node = hit
        while (node != null && !node.isClickable) node = node.parent
        assertTrue("点击 $text", node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        instrumentation.waitForIdleSync()
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    @Test
    fun cloudParameterEditsReuseMigration() {
        val snapshot = File(ctx.filesDir, "session_snapshot.json")
        val backup = snapshot.takeIf { it.exists() }?.readBytes()
        val photo = File(ctx.filesDir, "T-preview-cache.png")
        val label = InstrumentationRegistry.getArguments().getString("auditLabel") ?: "regression"
        val artifacts = File(ctx.filesDir, "audit-preview-$label").apply { mkdirs() }
        var activity: Activity? = null
        try {
            val bitmap = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(800 * 600) { i ->
                0xff000000.toInt() or (((i % 800) * 255 / 799) shl 16) or
                    (((i / 800) * 255 / 599) shl 8) or 96
            }
            bitmap.setPixels(pixels, 0, 800, 0, 0, 800, 600)
            photo.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            val recipe = Np3Recipe("T-cache", sharpning = 0.0, midRangeSharpning = 0.0, clarity = 0.0)
            val recipeJson = Np3Codec.toJson(recipe).toString()
            SessionSnapshotStore.save(ctx, SessionSnapshotStore.Snapshot(
                sampleUri = null, presetId = null, presetName = "T-cache", presetJson = null,
                method = "np3", photoUris = listOf(Uri.fromFile(photo).toString()),
                activeIndex = 0, strength = 1f, protect = ProtectMode.REGION.name,
                protectStrength = 0.5f, developEnabled = true, devValues = DevelopSpec.DEFAULTS,
                np3Json = recipeJson, np3BaseJson = recipeJson))
            activity = instrumentation.startActivitySync(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            // Activity 初始化日志后再写标记，保证单独运行时也能截取本轮日志。
            DebugLog.i(marker)
            click("继续上次编辑")
            await("首次出图") { logs().contains("render |") }
            click("精修")
            shell("dumpsys gfxinfo com.colortrace.poc reset")
            val durations = mutableListOf<Long>()
            for (value in listOf(20f, -20f, 40f, -40f)) {
                var slider: AccessibilityNodeInfo? = null
                await("对比度滑杆") {
                    slider = find(freshRoot()) {
                        it.contentDescription?.toString() == "对比度" && it.isEnabled &&
                            it.actionList.any { action -> action.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id }
                    }
                    slider != null
                }
                val count = logs().lineSequence().count { it.contains("render |") }
                val start = SystemClock.elapsedRealtime()
                assertTrue(slider!!.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                    Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) }))
                await("参数 $value 出图") { logs().lineSequence().count { it.contains("render |") } > count }
                durations.add(SystemClock.elapsedRealtime() - start)
                SystemClock.sleep(350) // 覆盖迁移防抖窗口后再做下一次独立编辑。
            }
            val log = logs()
            val builds = log.lineSequence().count { it.contains("migrate| np3 skin mask") }
            File(artifacts, "app.log").writeText(log)
            File(artifacts, "meminfo.txt").writeText(shell("dumpsys meminfo com.colortrace.poc"))
            File(artifacts, "gfxinfo.txt").writeText(shell("dumpsys gfxinfo com.colortrace.poc"))
            instrumentation.uiAutomation.takeScreenshot()?.let { shot ->
                File(artifacts, "preview.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
                shot.recycle()
            }
            val summary = "[preview-audit] label=$label maskBuilds=$builds editWallMs=$durations"
            File(artifacts, "summary.txt").writeText(summary)
            println(summary)
            assertEquals("同一照片/保护档下，连续云创调参只能构建一次迁移缓存", 1, builds)
        } finally {
            activity?.let { a -> instrumentation.runOnMainSync { a.finish() } }
            instrumentation.waitForIdleSync()
            SessionSnapshotStore.clear(ctx)
            backup?.let { snapshot.writeBytes(it) }
            photo.delete()
        }
    }
}
