package com.colortrace.tether

import android.content.ContentUris
import android.graphics.Bitmap
import android.provider.MediaStore.Images.Media
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.engine.np3.Np3Codec
import com.colortrace.engine.np3.Np3Recipe
import com.colortrace.poc.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AutoExportTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = ctx.contentResolver

    private fun jpeg(w: Int, h: Int): File {
        val file = File(TetherStore.dir(ctx).apply { mkdirs() }, "test-${UUID.randomUUID()}.jpg")
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(IntArray(w*h) { i -> android.graphics.Color.rgb(i % w % 256, i / w % 256, 85) },
            0, w, 0, 0, w, h)
        file.outputStream().use { check(bmp.compress(Bitmap.CompressFormat.JPEG, 98, it)) }
        bmp.recycle()
        return file
    }

    private fun copies(name: String) = buildList {
        resolver.query(Media.EXTERNAL_CONTENT_URI, arrayOf(Media._ID),
            "_display_name=?", arrayOf(name), null)!!.use {
            while (it.moveToNext()) add(ContentUris.withAppendedId(Media.EXTERNAL_CONTENT_URI, it.getLong(0)))
        }
    }

    private suspend fun compare(np3: Boolean) {
        val id = UUID.randomUUID()
        val db = AutoJournal.memory { id }
        val camera = "DSC_" + id.toString().take(8)
        val style = "Forest_Test"
        val name = if (np3) "${camera}_$style.jpg" else "CT_AUTO_$id.jpg"
        val file = if (np3) jpeg(240, 320) else jpeg(320, 240)
        // 给热点原片加入唯一 JPEG 注释，避免与设备上已有照片去重。
        if (np3) {
            val raw = file.readBytes()
            file.writeBytes(raw.copyOfRange(0, 2) + byteArrayOf(-1, -2, 0, 38) +
                id.toString().toByteArray() + raw.copyOfRange(2, raw.size))
        }
        val bytes = file.readBytes()
        var original = file
        val methods = if (np3) mapOf("np3" to Np3Codec.toJson(Np3Recipe("Test", contrast = 45)))
            else mapOf("lab_stats" to JSONObject(TestIO.assetText("goldens/lab_stats_preset.json")))
        val dev = if (np3) null else JSONObject().put("developEnabled", true)
            .put("devValues", JSONObject().put("exposure", 0.6))
        val entry = PresetStore.save(ctx, "test-$id", methods, null, dev)
        val repo = EngineBox.repository(ctx)
        val uri = FileProvider.getUriForFile(ctx, "com.colortrace.poc.fileprovider", file)
        try {
            val manual = EditorSourceLoader.library(repo, ctx, entry)
            val params = EditorAdjustments(EditorDefaults.strength(manual.session.methodId),
                ProtectMode.OFF, EditorDefaults.PROTECT_STRENGTH, !np3, manual.develop?.values.orEmpty(),
                com.colortrace.engine.FilmLayer.DEFAULTS, manual.np3, null)
            val expected = renderPhoto(repo, SaveRequest.capture(manual.session, uri,
                ExportSize.ORIGINAL, params)).first
            val recipe = AutoRecipe.load(ctx, entry, ExportSize.ORIGINAL).copy(name = style)
            PresetStore.delete(ctx, entry.id)
            AutoExport.recipe.value = recipe
            AutoExport.progress.value = AutoProgress()
            val done = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) {
                val queue = AutoQueue(ctx, this, { db }, onIdle = { done.complete(Unit) })
                if (np3) {
                    withContext(Dispatchers.IO) {
                        val info = PtpObjectInfo("TEST.JPG", PtpIp.FORMAT_JPEG, bytes.size.toLong())
                        check(receiveHotspotJpeg(ctx.cacheDir, info, { _, _ -> bytes }) { tmp ->
                            publishHotspotJpeg(ctx, tmp, "$camera.JPG") { galleryName ->
                                original = keepHotspotOriginal(TetherStore.dir(ctx), tmp, galleryName)
                            }
                        })
                    }
                    assertEquals("${camera}_原片.jpg", original.name)
                    assertTrue(queue.receive(original, camera = "$camera.JPG"))
                } else {
                    // USB / 直连 Wi-Fi：相册归档与出片独立。
                    assertTrue(queue.receive(file) { GallerySaver.saveJpeg(ctx, file) })
                }
                AutoExport.recipe.value = null
                withTimeout(30000) { done.await() }
            }
            assertEquals(AutoProgress(saved = 1), AutoExport.progress.value)
            if (np3) {
                assertEquals("${camera}_2_原片.jpg", CaptureNames.next(ctx, "$camera.JPG", style))
                assertTrue(publishHotspotJpeg(ctx, original, "RENAMED.JPG") {
                    assertEquals(original.name, it)
                })
            }
            assertArrayEquals(bytes, original.readBytes())
            assertArrayEquals(bytes, resolver.openInputStream(copies(original.name).single())!!.use { it.readBytes() })
            assertArrayEquals(expected.bytes, resolver.openInputStream(copies(name).single())!!.use { it.readBytes() })
            assertFalse(bytes.contentEquals(expected.bytes))
            assertEquals(if (np3) 240 else 320, expected.w)
            assertEquals(if (np3) 320 else 240, expected.h)
        } finally {
            db.close()
            AutoExport.recipe.value = null
            AutoExport.progress.value = AutoProgress()
            PresetStore.delete(ctx, entry.id)
            file.delete()
            original.delete()
            (copies(original.name) + copies(name)).forEach { resolver.delete(it, null, null) }
        }
    }

    @Test fun readableNames() {
        assertEquals("DSC_0123", CaptureNames.stem("DSC_0123.JPG"))
        assertEquals("DSC_0123_原片.jpg", CaptureNames.original("DSC_0123"))
        assertEquals("DSC_0123_Forest_Test", CaptureNames.output("DSC_0123", "Forest_Test"))
        assertEquals("DSC_0123_夜景_暖色", CaptureNames.output("DSC_0123", "../夜景 : 暖色"))
        assertEquals("DSC_0123_成品", CaptureNames.output("DSC_0123", "原片"))
    }

    @Test fun np3Portrait() = runBlocking { compare(true) }
    @Test fun transferWithDevelopLandscape() = runBlocking { compare(false) }

    @Test fun invalidJpegDoesNotPublishOrRemoveOriginal() = runBlocking {
        val file = jpeg(40, 30)
        val original = byteArrayOf(-1, -40, 1, 2, -1, -39)
        file.writeBytes(original)
        val id = UUID.randomUUID()
        val db = AutoJournal.memory { id }
        val prepared = PreparedSource(EngineBox.repository(ctx).identitySession(), EditSource(identity = true))
        val recipe = AutoRecipe("test", prepared.session, prepared.initialAdjustments(), ExportSize.ORIGINAL)
        try {
            val done = CompletableDeferred<Unit>()
            AutoExport.progress.value = AutoProgress()
            AutoExport.recipe.value = recipe
            val queue = AutoQueue(ctx, this, { db }, onIdle = { done.complete(Unit) })
            assertTrue(queue.receive(file))
            withTimeout(10000) { done.await() }
            assertEquals(AutoProgress(failed = 1), AutoExport.progress.value)
            assertArrayEquals(original, file.readBytes())
            assertTrue(copies("CT_AUTO_$id.jpg").isEmpty())
        } finally {
            db.close()
            AutoExport.recipe.value = null
            AutoExport.progress.value = AutoProgress()
            file.delete()
            copies("CT_AUTO_$id.jpg").forEach { resolver.delete(it, null, null) }
        }
    }

    @Test fun queueKeepsSnapshotProtectsOriginalAndSurvivesFailure() = runBlocking {
        val first = jpeg(320, 240)
        val second = jpeg(240, 320)
        val db = AutoJournal.memory()
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val prepared = PreparedSource(EngineBox.repository(ctx).identitySession(), EditSource(identity = true))
        val a = AutoRecipe("A", prepared.session, prepared.initialAdjustments(), ExportSize.ORIGINAL)
        try {
            assertTrue(GallerySaver.saveJpeg(ctx, first))
            AutoExport.progress.value = AutoProgress()
            AutoExport.recipe.value = null
            val queue = AutoQueue(ctx, this, { db }, { _, recipe, _ ->
                calls.add(recipe.name)
                started.complete(Unit)
                gate.await()
                if (recipe.name == "A") error("模拟保存失败")
                null
            }, { if (calls.size == 2) "test" else null }, { done.complete(Unit) })
            assertFalse(queue.receive(first))
            AutoExport.recipe.value = a
            assertTrue(queue.receive(first) { true })
            withTimeout(5000) { started.await() }
            AutoExport.recipe.value = a.copy(name = "B")
            assertTrue(queue.receive(second) { true })
            assertTrue(queue.receive(first) { true })
            AutoExport.recipe.value = null
            assertTrue(AutoExport.progress.value.pending >= 2)
            val keep = first.parentFile!!.list().orEmpty().toSet() - first.name
            TetherStore.reclaim(ctx, keep)
            TetherStore.archiveAndReclaim(ctx, keep)
            assertTrue(first.exists())
            gate.complete(Unit)
            withTimeout(5000) { done.await() }
            assertEquals(listOf("A", "B"), calls)
            assertEquals(AutoProgress(saved = 1, failed = 1, skipped = 1), AutoExport.progress.value)
            assertTrue(first.exists())
            val content = first.readBytes()
            content[50] = (content[50] + 1).toByte()
            first.writeBytes(content)
            TetherStore.reclaim(ctx, keep)
            assertTrue(first.exists())
        } finally {
            db.close()
            gate.complete(Unit)
            AutoExport.recipe.value = null
            AutoExport.progress.value = AutoProgress()
            first.delete()
            second.delete()
            copies(first.name).forEach { resolver.delete(it, null, null) }
        }
    }

    @Test fun reopenAfterPublishAndBeforeRender() = runBlocking {
        val first = jpeg(160, 120)
        val second = jpeg(120, 160)
        val path = File(ctx.cacheDir, "journal-${UUID.randomUUID()}.db")
        val np3 = Np3Recipe("Frozen", contrast = 32)
        val prepared = PreparedSource(EngineBox.repository(ctx).np3Session(), EditSource(), np3 = np3)
        val recipe = AutoRecipe("original", prepared.session, prepared.initialAdjustments(), ExportSize.SOCIAL)
        val ids = mutableListOf<UUID>()
        val title = "DSC_${UUID.randomUUID().toString().take(8)}_Forest_Test"
        try {
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(path, null).use {
                it.execSQL("""CREATE TABLE exports(
                    seq INTEGER PRIMARY KEY, hash TEXT UNIQUE NOT NULL, output TEXT UNIQUE NOT NULL,
                    source TEXT, snapshot TEXT, state TEXT NOT NULL, uri TEXT)""")
            }
            AutoJournal.open(path).use { db ->
                val a = checkNotNull(db.add(first, first.contentHash(), recipe.freeze(), title))
                assertTrue(db.reserves(title))
                val b = checkNotNull(db.add(second, second.contentHash(), recipe.freeze()))
                ids.addAll(listOf(a.output, b.output))
                exportReceived(ctx, first, recipe, a.output, title = title)
                // 模拟第二张在写入相册时中断，留下不可见的待发布行。
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    checkNotNull(resolver.insert(Media.EXTERNAL_CONTENT_URI, android.content.ContentValues().apply {
                        put(Media.DISPLAY_NAME, "CT_AUTO_${b.output}.jpg")
                        put(Media.MIME_TYPE, "image/jpeg")
                        put(Media.RELATIVE_PATH, "Pictures/colortrace")
                        put(Media.IS_PENDING, 1)
                    }))
                }
            }
            AutoJournal.open(path).use { db ->
                assertEquals(setOf(first.name, second.name), db.protectedNames())
                val finished = CompletableDeferred<Unit>()
                val calls = mutableListOf<UUID>()
                val queue = AutoQueue(ctx, this, { db }, { src, restored, id ->
                    calls.add(id)
                    assertEquals("original", restored.name)
                    assertEquals(ExportSize.SOCIAL, restored.size)
                    assertEquals(32, restored.params.np3!!.contrast)
                    exportReceived(ctx, src, restored, id)
                }, onIdle = { finished.complete(Unit) })
                queue.recover()
                queue.recover()
                withTimeout(30000) { finished.await() }
                assertEquals(listOf(ids.last()), calls)
                assertEquals(2, AutoExport.progress.value.saved)
                assertTrue(db.protectedNames().isEmpty())
                assertFalse(db.reserves(title))
                assertEquals(1, copies("$title.jpg").size)
                assertEquals(1, copies("CT_AUTO_${ids.last()}.jpg").size)
            }
            AutoJournal.open(path).use { db ->
                assertTrue(db.waiting().isEmpty())
                assertNull(db.add(first, first.contentHash(), recipe.copy(name = "changed").freeze()))
            }
        } finally {
            copies("$title.jpg").forEach { resolver.delete(it, null, null) }
            ids.forEach { id -> copies("CT_AUTO_$id.jpg").forEach { resolver.delete(it, null, null) } }
            android.database.sqlite.SQLiteDatabase.deleteDatabase(path)
            first.delete()
            second.delete()
            AutoExport.progress.value = AutoProgress()
        }
    }

    @Test fun retryAfterStorageFailureWithFrozenTransfer() = runBlocking {
        val file = jpeg(128, 96)
        val db = AutoJournal.memory()
        val repo = EngineBox.repository(ctx)
        val preset = TestIO.assetText("goldens/lab_stats_preset.json")
        val prepared = PreparedSource(repo.loadPreset(preset), EditSource(presetJson = preset))
        val params = prepared.initialAdjustments().copy(developEnabled = true,
            devValues = mapOf("exposure" to .6f))
        val recipe = AutoRecipe("frozen", prepared.session, params, ExportSize.ORIGINAL, preset)
        val job = checkNotNull(db.add(file, file.contentHash(), recipe.freeze()))
        var attempts = 0
        var finished = CompletableDeferred<Unit>()
        try {
            val queue = AutoQueue(ctx, this, { db }, { src, restored, id ->
                check(restored.params == params)
                check(restored.session.methodId == prepared.session.methodId)
                if (++attempts == 1) throw java.io.IOException("模拟空间不足")
                exportReceived(ctx, src, restored, id)
            }, onIdle = { finished.complete(Unit) })
            queue.recover()
            withTimeout(10000) { finished.await() }
            assertEquals(1, db.failures())
            assertTrue(file.name in db.protectedNames())
            finished = CompletableDeferred()
            queue.recover()
            withTimeout(10000) { finished.await() }
            assertEquals(1, attempts)
            finished = CompletableDeferred()
            queue.recover(retry = true)
            withTimeout(10000) { finished.await() }
            assertEquals(2, attempts)
            assertEquals(0, db.failures())
            assertEquals(1, copies("CT_AUTO_${job.output}.jpg").size)
        } finally {
            db.close()
            file.delete()
            copies("CT_AUTO_${job.output}.jpg").forEach { resolver.delete(it, null, null) }
            AutoExport.progress.value = AutoProgress()
        }
    }

    /** 两个插桩进程之间正常启动主应用，验证真实入口、原片清理与跨会话去重。 */
    @Test fun processRestart() = runBlocking {
        val step = InstrumentationRegistry.getArguments().getString("restartStep") ?: return@runBlocking
        check(android.os.Build.HARDWARE.contains("ranchu") ||
            android.os.Build.FINGERPRINT.contains("generic"))
        val marker = File(ctx.cacheDir, "auto-restart-probe.txt")
        val db = AutoExport.journal(ctx)
        when (step) {
            "seed" -> {
                check(!marker.exists())
                val src = jpeg(480, 360)
                val raw = src.readBytes()
                src.writeBytes(raw.copyOfRange(0, 2) + byteArrayOf(-1, -2, 0, 38) +
                    UUID.randomUUID().toString().toByteArray() + raw.copyOfRange(2, raw.size))
                check(GallerySaver.saveJpeg(ctx, src))
                val prepared = PreparedSource(EngineBox.repository(ctx).np3Session(),
                    EditSource(), np3 = Np3Recipe("Restart", contrast = 45))
                val recipe = AutoRecipe("restart", prepared.session, prepared.initialAdjustments(), ExportSize.ORIGINAL)
                val job = checkNotNull(db.add(src, src.contentHash(), recipe.freeze()))
                marker.writeText(listOf(src.name, job.output, job.hash, android.os.Process.myPid()).joinToString("\n"))
                val keep = src.parentFile!!.list().orEmpty().toSet() - src.name
                TetherStore.reclaim(ctx, keep)
                TetherStore.archiveAndReclaim(ctx, keep)
                check(src.exists())
            }
            "verify" -> {
                val (name, id, hash, pid) = marker.readLines()
                check(pid.toInt() != android.os.Process.myPid())
                val src = File(TetherStore.dir(ctx), name)
                check(src.contentHash() == hash)
                check(name !in db.protectedNames())
                val output = copies("CT_AUTO_$id.jpg").single()
                check(db.add(src, hash, "ignored") == null)
                check(resolver.delete(output, null, null) == 1)
                copies(name).forEach { resolver.delete(it, null, null) }
                check(src.delete())
                check(marker.delete())
            }
            else -> error("unknown probe")
        }
        Unit
    }
}
