package com.colortrace.poc

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.dp
import com.colortrace.engine.DevelopSpec
import com.colortrace.engine.np3.Np3Codec
import com.colortrace.engine.np3.Np3Recipe
import com.colortrace.poc.ui.withNp3Value
import com.colortrace.tether.TetherBus
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 用生成图驱动真实页面/组件，覆盖 UI 状态和回调接线。仅允许模拟器。 */
@RunWith(AndroidJUnit4::class)
class UiStateTest {
    private val ins get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = ins.targetContext
    private val token = "T-ui-state-${System.nanoTime()}"
    private val backups = mutableMapOf<String, ByteArray?>()
    private val created = mutableListOf<String>()
    private var activity: Activity? = null
    private var previousBatch: BatchBus.State? = null
    private var previousGalleryFailure: Long? = null
    private val photo get() = File(ctx.filesDir, "$token.png")

    @Before fun prepare() {
        assertTrue("Audit probes must run in the emulator", android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.HARDWARE.contains("ranchu"))
        assertFalse(BatchBus.state.value?.running == true)
        previousBatch = BatchBus.state.value
        BatchBus.state.value = null
        previousGalleryFailure = TetherBus.gallerySaveFailure.value
        TetherBus.gallerySaveFailure.value = null
        for (name in listOf("session_snapshot.json", "tether_snapshot.json", "batch_resume.json")) {
            val f = File(ctx.filesDir, name)
            backups[name] = f.takeIf { it.exists() }?.readBytes()
            f.delete()
        }
        val bmp = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        bmp.setPixels(IntArray(320 * 240) { i ->
            0xff000000.toInt() or (((i % 320) * 255 / 319) shl 16) or
                (((i / 320) * 255 / 239) shl 8) or 96
        }, 0, 320, 0, 0, 320, 240)
        photo.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    @After fun cleanup() {
        activity?.let { a -> ins.runOnMainSync { a.finish() } }
        ins.waitForIdleSync()
        SystemClock.sleep(400)
        created.forEach { PresetStore.delete(ctx, it) }
        backups.forEach { (name, bytes) ->
            val f = File(ctx.filesDir, name)
            f.delete()
            bytes?.let { f.writeBytes(it) }
        }
        photo.delete()
        BatchBus.state.value = previousBatch
        TetherBus.gallerySaveFailure.value = previousGalleryFailure
    }

    private fun await(what: String, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 25000
        while (SystemClock.elapsedRealtime() < end) {
            if (predicate()) return
            SystemClock.sleep(100)
        }
        ins.uiAutomation.takeScreenshot()?.let { bitmap ->
            File(ctx.cacheDir, "ui-state-failure.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
        throw AssertionError("Timed out: $what\n${tree()}")
    }

    private fun find(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (predicate(node)) return node
        for (i in 0 until node.childCount) find(node.getChild(i), predicate)?.let { return it }
        return null
    }

    private fun node(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
        return find(ins.uiAutomation.rootInActiveWindow, predicate)
    }

    private fun tree(): String {
        val out = StringBuilder()
        fun append(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 40) return
            out.append(" ".repeat(d)).append(n.text).append(" / ").append(n.contentDescription)
                .append(" enabled=").append(n.isEnabled).append('\n')
            for (i in 0 until n.childCount) append(n.getChild(i), d + 1)
        }
        append(ins.uiAutomation.rootInActiveWindow, 0)
        return out.toString()
    }

    private fun click(text: String, description: Boolean = false) {
        var found: AccessibilityNodeInfo? = null
        await(text) {
            found = node { (if (description) it.contentDescription else it.text)?.toString() == text }
            found != null
        }
        var n = found
        while (n != null && !n.isClickable) n = n.parent
        assertTrue("Click $text", n?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        SystemClock.sleep(500)
        ins.waitForIdleSync()
    }

    private fun launch() {
        activity = ins.startActivitySync(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    private fun recipe(): Np3Recipe? = SessionSnapshotStore.load(ctx)?.np3Json?.let {
        Np3Codec.fromJson(JSONObject(it))
    }

    private fun setProgress(label: String, value: Float) {
        var found: AccessibilityNodeInfo? = null
        await("slider $label") {
            found = node { it.contentDescription?.toString() == label && it.isEnabled &&
                it.actionList.any { action -> action.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id } }
            found != null
        }
        assertTrue(found!!.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
            Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) }))
        SystemClock.sleep(900)
    }

    private fun doubleTapText(label: String) {
        val target = node { it.text?.toString() == label } ?: error("Missing label $label")
        val rect = Rect().also { target.getBoundsInScreen(it) }
        val x = rect.exactCenterX()
        val y = rect.exactCenterY()
        repeat(2) {
            val time = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, x, y, 0)
            val up = MotionEvent.obtain(time, time + 30, MotionEvent.ACTION_UP, x, y, 0)
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(ins.uiAutomation.injectInputEvent(down, true))
            assertTrue(ins.uiAutomation.injectInputEvent(up, true))
            down.recycle(); up.recycle()
            SystemClock.sleep(70)
        }
    }

    @Test fun np3DoubleTapRetainsAnUnrelatedAdjustment() {
        val recipe = Np3Recipe(token, sharpning = 0.0, midRangeSharpning = 0.0, clarity = 0.0)
        val json = Np3Codec.toJson(recipe).toString()
        SessionSnapshotStore.save(ctx, SessionSnapshotStore.Snapshot(
            null, null, token, null, "np3", listOf(Uri.fromFile(photo).toString()), 0,
            1f, ProtectMode.OFF.name, 1f, true, DevelopSpec.DEFAULTS,
            np3Json = json, np3BaseJson = json))
        launch()
        click("继续上次编辑")
        click("精修")
        setProgress("对比度", 30f)
        setProgress("高光", 25f)
        await("both parameters saved") { recipe()?.let { it.contrast == 30 && it.highlights == 25 } == true }
        doubleTapText("对比度")
        await("double tap reset saved") { recipe()?.contrast == 0 }
        val observed = recipe()!!
        println("[ui-audit] doubleTap contrast=30->${observed.contrast} unrelatedHighlights=25->${observed.highlights}")
        assertEquals("Reset must retain an unrelated edit", 25, observed.highlights)
    }

    @Test fun sourceUndoRetainsLibraryIdAndMethodVariants() {
        val a = PresetStore.save(ctx, "$token-A", mapOf(
            "lab_stats" to JSONObject(TestIO.assetText("goldens/lab_stats_preset.json")),
            "ot_linear" to JSONObject(TestIO.assetText("goldens/ot_preset.json"))), null)
            .also { created.add(it.id) }
        val b = PresetStore.save(ctx, "$token-B", mapOf("np3" to
            Np3Codec.toJson(Np3Recipe("$token-B"))), null).also { created.add(it.id) }
        launch()
        click("打开预设库")
        click(a.name)
        await("library A saved") { SessionSnapshotStore.load(ctx)?.presetId == a.id }
        val originalMethod = SessionSnapshotStore.load(ctx)!!.method
        val before = node { it.contentDescription?.toString() == "切换追色方法" }?.parent
        assertTrue("A starts with two methods", before?.isClickable == true)
        click("更换参考图或预设", true)
        click("更换预设")
        click(b.name)
        await("library B saved before undo") { SessionSnapshotStore.load(ctx)?.method == "np3" }
        click("撤销上一步", true)
        await("undo A saved") { SessionSnapshotStore.load(ctx)?.method == originalMethod }
        val restored = SessionSnapshotStore.load(ctx)!!
        val after = node { it.contentDescription?.toString() == "切换追色方法" }?.parent
        println("[ui-audit] sourceUndo presetIdRetained=${restored.presetId == a.id} methodPickerEnabled=${after?.isEnabled}")
        assertEquals("History must retain library ID", a.id, restored.presetId)
        assertTrue("Library entry still exists", PresetStore.list(ctx).any { it.id == a.id })
        await("method variants enabled after undo") {
            node { it.contentDescription?.toString() == "切换追色方法" }?.parent?.isEnabled == true
        }
        click("切换追色方法", true)
        await("both methods available") { tree().contains("经典统计") && tree().contains("影调保真") }
    }

    @Test fun np3GroupResetsCommitAllKeysOnce() {
        val base = Np3Recipe(token, sharpning = 0.0, midRangeSharpning = 0.0, clarity = 0.0)
        val modified = base.withNp3Value("blender.red.hue", 35f)
            .withNp3Value("blender.red.chroma", 20f)
            .withNp3Value("grading.midTone.hue", 80f).withNp3Value("grading.balance", 25f)
            .copy(contrast = 19)
        val state = mutableStateOf(modified)
        var writes = 0
        launch()
        ins.runOnMainSync {
            (activity as MainActivity).setContent {
                com.colortrace.poc.ui.ColortraceTheme {
                    com.colortrace.poc.ui.AdjustPanel(
                        isNp3 = true, busy = false, contentMaxHeight = 640.dp,
                        devValues = DevelopSpec.DEFAULTS, developEnabled = true,
                        onDevelopToggle = {}, onDevelopValue = { _, _ -> },
                        np3Recipe = state.value, np3Baseline = base,
                        onNp3Change = { state.value = it; writes++ },
                        onNp3Reset = {}, onFinished = {}, onDismiss = {})
                }
            }
        }
        click("色相分离")
        click("重置本组")
        val observed = state.value.colorBlender.red
        println("[ui-audit] mixerReset writes=$writes redHue=${observed.hue} redChroma=${observed.chroma}")
        assertEquals("Group reset must publish once", 1, writes)
        assertEquals("Unrelated contrast must remain", 19, state.value.contrast)
        assertEquals("Red hue must reset", 0, observed.hue)
        assertEquals("Red chroma must reset", 0, observed.chroma)
        assertEquals(80, state.value.colorGrading.midTone.hue)
        click("混色器")
        click("色彩分级")
        click("重置本组")
        assertEquals("Grading reset must publish once", 2, writes)
        assertEquals(base.colorGrading, state.value.colorGrading)
        assertEquals(19, state.value.contrast)
    }

    @Test fun transferApplyFailureIsVisibleInLibrary() {
        val e = PresetStore.save(ctx, token, mapOf(
            "lab_stats" to JSONObject(TestIO.assetText("goldens/lab_stats_preset.json"))), null)
            .also { created.add(it.id) }
        PresetStore.bundleFile(ctx, e.id).writeText("{}")
        launch()
        click("打开预设库")
        click(e.name)
        await("apply failure visible") { tree().contains("预设应用失败") }
        val visible = tree()
        assertTrue("Library stays open", visible.contains("预设库"))
        assertTrue("Failure must be visible in the active sheet", visible.contains("预设应用失败"))
        println("[ui-audit] applyFailure visibleInActiveLibrary=true")
    }

    private fun cloudSnapshot(recipe: Np3Recipe, entry: PresetStore.Entry? = null) {
        val json = Np3Codec.toJson(recipe).toString()
        SessionSnapshotStore.save(ctx, SessionSnapshotStore.Snapshot(
            null, entry?.id, recipe.name, null, "np3", listOf(Uri.fromFile(photo).toString()), 0,
            1f, ProtectMode.OFF.name, 1f, true, DevelopSpec.DEFAULTS,
            np3Json = json, np3BaseJson = json))
    }

    @Test fun failedPresetApplyRetainsCloudRecipe() {
        val recipe = Np3Recipe(token, contrast = 33, sharpning = 0.0, midRangeSharpning = 0.0, clarity = 0.0)
        val bad = PresetStore.save(ctx, "$token-bad", mapOf(
            "lab_stats" to JSONObject(TestIO.assetText("goldens/lab_stats_preset.json"))), null)
            .also { created.add(it.id) }
        PresetStore.bundleFile(ctx, bad.id).writeText("{}")
        cloudSnapshot(recipe)
        launch()
        click("继续上次编辑")
        click("更换参考图或预设", true)
        click("更换预设")
        click(bad.name)
        await("failure shown") { tree().contains("预设应用失败") }
        assertEquals(recipe, recipe())
        assertFalse(SessionSnapshotStore.load(ctx)!!.identity)
    }

    @Test fun removingCloudPresetCreatesRestorableIdentity() {
        val recipe = Np3Recipe(token, sharpning = 0.0, midRangeSharpning = 0.0, clarity = 0.0)
        val entry = PresetStore.save(ctx, token, mapOf("np3" to Np3Codec.toJson(recipe)), null)
            .also { created.add(it.id) }
        cloudSnapshot(recipe, entry)
        launch()
        click("继续上次编辑")
        click("更换参考图或预设", true)
        click("更换预设")
        click(entry.name)
        await("identity saved") { SessionSnapshotStore.load(ctx)?.identity == true }
        val snap = SessionSnapshotStore.load(ctx)!!
        assertTrue(snap.usable)
        assertEquals("identity", snap.method)
        assertNull(snap.np3Json)
        assertNull(snap.presetJson)
        click("撤销上一步", true)
        await("cloud restored by undo") { SessionSnapshotStore.load(ctx)?.method == "np3" }
        assertEquals(recipe, recipe())
    }

    @Test fun activityDoesNotOfferResumeForAnActiveBatch() {
        val job = BatchResumeStore.BatchJob(null, null, "OFF", 1f, 1f, false, emptyMap(),
            listOf(Uri.fromFile(photo).toString()), emptySet(), identity = true)
        BatchResumeStore.save(ctx, job)
        BatchBus.reserve(job)
        launch()
        await("active batch shown") { tree().contains("正在准备批量导出") }
        SystemClock.sleep(800)
        assertFalse(tree().contains("继续未完成的批量导出"))
        assertEquals(job.jobId, BatchResumeStore.load(ctx)!!.jobId)
    }

    @Test fun galleryFailureRemainsVisibleUntilAcknowledged() {
        launch()
        TetherBus.gallerySaveFailure.value = 1L
        await("gallery failure visible") { node { it.text?.toString() == TetherBus.GALLERY_FAILURE_MESSAGE } != null }
        ins.runOnMainSync { activity!!.finish() }
        ins.waitForIdleSync()
        launch()
        await("unconfirmed failure survives page recreation") {
            node { it.text?.toString() == TetherBus.GALLERY_FAILURE_MESSAGE } != null
        }
        assertEquals(1L, TetherBus.gallerySaveFailure.value)
        click("知道了")
        await("failure acknowledged") { TetherBus.gallerySaveFailure.value == null }
        TetherBus.gallerySaveFailure.value = 2L
        await("new gallery failure visible") { node { it.text?.toString() == TetherBus.GALLERY_FAILURE_MESSAGE } != null }
        click("知道了")
        assertNull(TetherBus.gallerySaveFailure.value)
    }

    @Test fun discardDialogCannotClearAReplacedBatch() {
        val old = BatchResumeStore.BatchJob(null, null, "OFF", 1f, 1f, false, emptyMap(),
            listOf(Uri.fromFile(photo).toString()), emptySet(), identity = true)
        BatchResumeStore.save(ctx, old)
        launch()
        await("resume dialog") { tree().contains("继续未完成的批量导出") }
        val next = old.copy(jobId = "next-${System.nanoTime()}")
        BatchResumeStore.save(ctx, next)
        click("不再继续")
        assertEquals(next.jobId, BatchResumeStore.load(ctx)!!.jobId)
    }

    @Test fun tetherResumeWinsAndKeepsManualEdits() {
        val old = Np3Recipe("Previous", contrast = 33)
        cloudSnapshot(old)
        val dir = com.colortrace.tether.TetherStore.dir(ctx).apply { mkdirs() }
        val files = (1..10).map { photo.copyTo(File(dir, "${token}_${it}_原片.jpg")) }
        try {
            val uris = files.map {
                androidx.core.content.FileProvider.getUriForFile(ctx, "com.colortrace.poc.fileprovider", it).toString()
            }
            val first = SessionSnapshotStore.received(ctx, token, uris.first(), true)
            uris.drop(1).forEach { SessionSnapshotStore.received(ctx, token, it, true) }
            assertFalse(SessionSnapshotStore.saveIfCurrent(ctx, first) { true })
            val current = SessionSnapshotStore.latest(ctx)!!
            assertEquals(uris, current.photoUris)
            assertEquals(9, current.activeIndex)
            assertTrue(current.identity)
            assertEquals(old, recipe())
            launch()
            await("tether summary") { tree().contains("联机拍摄 · 10 张照片") }
            click("继续上次编辑")
            await("restored original") { tree().contains("仅精修与胶片效果") || tree().contains("原图") }
            click("返回", true)
            click("继续之前的手动编辑")
            await("restored previous") { tree().contains("Previous") }
            assertEquals(old, recipe())
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test fun autoExportCanBeArmedAndDisarmedBeforeConnecting() {
        val prefs = ctx.getSharedPreferences("auto_export", android.content.Context.MODE_PRIVATE)
        val previous = prefs.getString("preset", null)
        val side = prefs.getInt("side", 0)
        val auto = com.colortrace.tether.AutoExport
        val entry = PresetStore.save(ctx, token,
            mapOf("np3" to Np3Codec.toJson(Np3Recipe("Auto"))), null)
        created.add(entry.id)
        fun toggle() {
            val button = node { it.isCheckable && it.isClickable }
            assertTrue("toggle auto export", button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        }
        try {
            launch()
            click("联机拍摄")
            await("switch") { node { it.text?.toString() == "自动套用预设并保存" } != null }
            assertNull(auto.recipe.value)
            toggle()
            click("$token · 云创")
            click("短边 1920")
            click("开启")
            await("armed") { auto.recipe.value?.name == token }
            assertEquals(ExportSize.SOCIAL, auto.recipe.value?.size)
            toggle()
            await("disabled") { auto.recipe.value == null }
        } finally {
            auto.recipe.value = null
            prefs.edit().putString("preset", previous).putInt("side", side).apply()
        }
    }

    @Test fun phoneHotspotIsSeparateFromBothExistingModes() {
        launch()
        click("联机拍摄")
        click("手机热点")
        await("find camera without IP") { node { it.text?.toString() == "查找相机" } != null }
        await("empty IP disables probe") {
            val button = node { it.text?.toString() == "检测连接" } ?: return@await false
            !button.isEnabled || button.parent?.isEnabled == false
        }
        click("相机热点")
        await("camera hotspot address") { node { it.text?.toString() == "192.168.1.1" } != null }
        click("USB 线缆")
        await("USB button") { node { it.text?.toString() == "连接相机（USB 线缆）" } != null }
    }

    @Test fun helpSheetCanSwitchEveryPageThroughTheActualTetherEntry() {
        launch()
        click("联机拍摄")
        click("帮助", description = true)
        // 走真正的 ModalBottomSheet，不能直接在 Activity 的 setContent 中渲染
        // CompatPage：后者没有包装 Context，无法捕获这次 ClassCastException。
        val pages = listOf(
            "快速上手" to "基本操作",
            "追色与保护" to "追色方法",
            "参数与曲线" to "精修面板",
            "联机拍摄" to "连接相机",
            "机型兼容" to "系统信息",
            "关于" to "关于与诊断",
            "机型兼容" to "系统信息",
            "联机拍摄" to "连接相机",
            "关于" to "关于与诊断",
            "快速上手" to "基本操作",
        )
        for ((tab, heading) in pages) {
            click(tab)
            await("help page $tab") { node { it.text?.toString() == heading } != null }
        }
        assertFalse("Help switching must retain the host activity", activity!!.isFinishing)
    }
}
