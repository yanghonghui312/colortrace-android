package com.colortrace.poc

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.engine.DevelopSpec
import com.colortrace.poc.ui.AdjustPanel
import com.colortrace.poc.ui.ColortraceTheme
import com.colortrace.poc.ui.PortraitControls
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 显式启用的精修组件测试，无需读取相册、加载预设或写入会话。 */
class PortraitControlsTest {
    @Test fun portraitTab() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("portraitUi") == "1")
        val ins = InstrumentationRegistry.getInstrumentation()
        val app = ins.targetContext
        val mode = mutableStateOf(false)
        val boxes = mutableStateOf(false)
        val develop = mutableStateOf(false)
        val values = mutableStateOf(DevelopSpec.DEFAULTS)
        var history = 0
        val monitor = ins.addMonitor(MainActivity::class.java.name, null, false)
        val activity = try {
            val command = "am start -W -n ${app.packageName}/${MainActivity::class.java.name}"
            android.os.ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand(command))
                .use { it.readBytes() }
            checkNotNull(ins.waitForMonitorWithTimeout(monitor, 10000)) as MainActivity
        } finally {
            ins.removeMonitor(monitor)
        }
        fun find(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
            if (node == null || node.packageName != app.packageName) return null
            if (node.text?.toString() == text) return node
            for (i in 0 until node.childCount) find(node.getChild(i), text)?.let { return it }
            return null
        }
        fun click(text: String, switch: Boolean = false) {
            repeat(35) {
                if (android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
                var item = find(ins.uiAutomation.rootInActiveWindow, text)
                if (switch) {
                    val label = android.graphics.Rect()
                    item?.getBoundsInScreen(label)
                    fun toggle(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                        if (n == null) return null
                        if (n.isCheckable && n.isClickable) {
                            val bounds = android.graphics.Rect()
                            n.getBoundsInScreen(bounds)
                            if (label.centerY() in bounds.top..bounds.bottom) return n
                        }
                        for (i in 0 until n.childCount) toggle(n.getChild(i))?.let { return it }
                        return null
                    }
                    item = toggle(item?.parent)
                }
                while (item != null && !item.isClickable) item = item.parent
                if (item?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                    SystemClock.sleep(450)
                    ins.waitForIdleSync()
                    return
                }
                SystemClock.sleep(120)
            }
            error("未找到 $text")
        }
        try {
            ins.runOnMainSync {
                activity.setContent {
                    ColortraceTheme {
                        AdjustPanel(isNp3 = false, busy = false, contentMaxHeight = 400.dp,
                            devValues = values.value, developEnabled = develop.value,
                            onDevelopToggle = { error("意外切换精修") },
                            onDevelopValue = { key, v -> values.value = values.value + (key to v) },
                            np3Recipe = null, np3Baseline = null, onNp3Change = {}, onNp3Reset = {},
                            onFinished = { history++ }, onDismiss = {},
                            portraitContent = {
                                PortraitControls(boxes.value, null, { boxes.value = it },
                                    mode.value, null, { mode.value = it }, true)
                            })
                    }
                }
            }
            click("人像")
            for (enabled in listOf(true, false)) {
                click("显示人像蒙版", true)
                check(mode.value == enabled && !boxes.value)
            }
            click("显示人脸框与关键点", true)
            check(boxes.value && !mode.value)
            click("显示人像蒙版", true)
            check(boxes.value && mode.value)
            check(history == 0)
            ins.runOnMainSync { develop.value = true }
            ins.waitForIdleSync()
            click("纹理保留磨皮", true)
            check(values.value["skin_on"] == 1f && history == 1)
            click("纹理保留磨皮", true)
            check(values.value["skin_on"] == 0f && history == 2)
        } finally {
            ins.runOnMainSync { activity.finish() }
        }
    }
}
