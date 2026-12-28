package com.colortrace.poc

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.engine.DevelopSpec
import com.colortrace.engine.FilmLayer
import com.colortrace.engine.NativeLab
import com.colortrace.engine.np3.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/** 同一测试 APK 可分别运行于前后两个生产 APK，输入仅为生成的渐变，不读取用户照片/预设。 */
@RunWith(AndroidJUnit4::class)
class PerformanceProbeTest {
    @Test fun protectedDevelopMatchesWholeImage() {
        assertTrue(OpenCVLoader.initLocal())
        val repo = EngineRepository(InstrumentationRegistry.getInstrumentation().targetContext)
        val pipe = TiledPipeline(repo.np3Session().model, checkNotNull(repo.selfieNet))
        val recipe = Np3Recipe("region", colorGrading = Np3ColorGrading(
            midTone = Np3ColorGradingValues(230, 60)))
        val dev = mapOf("exposure" to 0.35f, "contrast" to 12f, "highlights" to -24f,
            "shadows" to 18f, "saturation" to 8f)
        val w = 827
        val h = 657
        val pixels = IntArray(w * h) { 0xff000000.toInt() or (it * 713 and 0xffffff) }
        fun compare(mode: ProtectMode, gain: Float, preset: Np3Recipe, values: Map<String, Float>?) {
            fun export(workers: Int): ByteArray {
                pipe.np3ExportWorkers = workers
                val bitmap = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
                val result = pipe.processToJpeg(bitmap, mode, 1f, values, gain, np3 = preset)
                assertTrue(bitmap.isRecycled)
                return result.bytes
            }
            org.junit.Assert.assertArrayEquals(export(0), export(8))
        }
        compare(ProtectMode.REGION, 0.8f, recipe, dev)
        compare(ProtectMode.REGION, 1f, recipe, null)
        compare(ProtectMode.REGION, 0f, recipe, dev)
        compare(ProtectMode.OFF, 1f, recipe, dev)
        // 带邻域操作的配方仍走全图，覆盖精修就地应用。
        compare(ProtectMode.REGION, 0.8f, recipe.copy(clarity = 1.5), dev)
    }

    @Test fun bandReaderPreservesP3AndSrgbPixels() {
        val w = 1537
        val rows = TiledPipeline.BAND_PIXELS / w
        val h = rows * 2 + 7
        for (space in listOf(android.graphics.ColorSpace.Named.DISPLAY_P3, android.graphics.ColorSpace.Named.SRGB)) {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888, true,
                android.graphics.ColorSpace.get(space))
            try {
                // Direct buffer includes saturated primaries and valid premultiplied alpha.
                val raw = ByteBuffer.allocateDirect(bmp.byteCount)
                repeat(h) { y ->
                    raw.position(y * bmp.rowBytes)
                    repeat(w) { x ->
                        val a = if (x % 3 == 0) 127 else 255
                        raw.put((x and a).toByte()).put((y and a).toByte())
                            .put(((x * y) and a).toByte()).put(a.toByte())
                    }
                }
                raw.rewind()
                bmp.copyPixelsFromBuffer(raw)
                val reader = BitmapBandReader(bmp, rows)
                for (y in 0 until h step rows) {
                    val count = minOf(rows, h - y)
                    val expected = IntArray(w * count)
                    val actual = IntArray(w * count)
                    bmp.getPixels(expected, 0, w, 0, y, w, count)
                    reader.read(actual, y, count)
                    org.junit.Assert.assertArrayEquals(expected, actual)
                }
            } finally { bmp.recycle() }
        }
    }

    @Test
    fun streamingGradeMatchesFullImageAndReleasesInput() {
        assertTrue(OpenCVLoader.initLocal())
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val pipe = TiledPipeline(EngineRepository(ctx).np3Session().model, null)
        val recipe = Np3Recipe("bands", colorBlender = Np3ColorBlender(
            blue = Np3ColorBlenderValues(50, -12, 5)), colorGrading = Np3ColorGrading(
            shadows = Np3ColorGradingValues(200, 75), highlights = Np3ColorGradingValues(45, 90)))
        assertTrue(Np3Renderer.labOnlyParams(recipe) != null)
        assertTrue(Np3Renderer.labOnlyParams(recipe.copy(clarity = 2.0)) == null)
        assertTrue(Np3Renderer.labOnlyParams(recipe.copy(saturation = -10)) == null)
        val caller = Thread.currentThread()
        val w = 1203
        val h = 527
        val input = IntArray(w * h) { 0xff000000.toInt() or (it * 713 and 0xffffff) }
        fun render(workers: Int, cancel: Boolean = false): ByteArray {
            val src = Bitmap.createBitmap(input, w, h, Bitmap.Config.ARGB_8888)
            pipe.np3ExportWorkers = workers
            var prev = 0
            var total = -1
            try {
                val result = pipe.processToJpeg(src, ProtectMode.OFF, 1f, quality = 93, np3 = recipe) { d, t ->
                    assertTrue(caller === Thread.currentThread() && d > prev && d <= t)
                    if (cancel) throw java.util.concurrent.CancellationException()
                    prev = d
                    total = t
                }
                assertTrue(prev == total)
                return result.bytes
            } finally { assertTrue(src.isRecycled) }
        }
        val expected = render(0)
        for (workers in listOf(1, 4, 8)) org.junit.Assert.assertArrayEquals(expected, render(workers))
        try {
            render(8, cancel = true)
            org.junit.Assert.fail("Cancellation was swallowed")
        } catch (_: java.util.concurrent.CancellationException) { }
    }

    @Test
    fun previewIsReusableAndExportMatchesPreview() {
        assertTrue(OpenCVLoader.initLocal())
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val pipe = TiledPipeline(EngineRepository(ctx).np3Session().model, null)
        val recipe = Np3Recipe("grade", colorGrading = Np3ColorGrading(
            midTone = Np3ColorGradingValues(240, 50)))
        val w = 827
        val h = 657
        val src = Bitmap.createBitmap(IntArray(w*h) { 0xff000000.toInt() or (it * 713 and 0xffffff) },
            w, h, Bitmap.Config.ARGB_8888)
        val m = pipe.migrate(src, ProtectMode.OFF)
        try {
            val first = pipe.render(m, 1f, np3 = recipe)
            val second = pipe.render(m, 1f, np3 = recipe)
            try {
                assertTrue(first.sameAs(second))
                val expected = encodeJpeg444(first, 100)
                val actual = pipe.processToJpeg(src.copy(Bitmap.Config.ARGB_8888, false),
                    ProtectMode.OFF, 1f, np3 = recipe)
                org.junit.Assert.assertArrayEquals(expected, actual.bytes)
            } finally { first.recycle(); second.recycle() }
        } finally { m.release(); src.recycle() }
    }

    @Test
    fun np3ExportProbe() {
        assertTrue(OpenCVLoader.initLocal())
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        // 跨三个段，保留非整段尾部。输入同时含灰阶、渐变和高频纹理。
        val w = 1280
        val h = 963
        val input = Bitmap.createBitmap(IntArray(w*h) { i ->
            val r = (i % w) * 255 / (w - 1)
            val g = (i / w) * 255 / (h - 1)
            val b = if (i % w < 256) g else (i * 31) and 255
            0xff000000.toInt() or ((if (i % w < 256) g else r) shl 16) or (g shl 8) or b
        }, w, h, Bitmap.Config.ARGB_8888)
        val recipe = Np3Recipe("probe", colorBlender = Np3ColorBlender(
            blue = Np3ColorBlenderValues(50, -12, 5)),
            colorGrading = Np3ColorGrading(shadows = Np3ColorGradingValues(200, 35),
                highlights = Np3ColorGradingValues(45, 30)))
        val pipe = TiledPipeline(EngineRepository(ctx).np3Session().model, null)
        val times = JSONArray()
        var hash = ""
        try {
            repeat(7) { i ->
                val src = input.copy(Bitmap.Config.ARGB_8888, false)
                val t = SystemClock.elapsedRealtimeNanos()
                val jpg = pipe.processToJpeg(src, ProtectMode.OFF, 1f, np3 = recipe)
                if (i >= 2) times.put((SystemClock.elapsedRealtimeNanos() - t) / 1e6)
                val digest = MessageDigest.getInstance("SHA-256").digest(jpg.bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                if (i > 0) org.junit.Assert.assertEquals(hash, digest)
                hash = digest
            }
            File(ctx.filesDir, "np3-export-probe.json").writeText(
                JSONObject().put("ms", times).put("sha256", hash).toString())
        } finally { input.recycle() }
    }

    @Test
    fun deterministicPreviewAndLabProbe() {
        assertTrue(OpenCVLoader.initLocal())
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = EngineRepository(ctx)
        val w = 800; val h = 600
        val pixels = IntArray(w * h) { i ->
            0xff000000.toInt() or (((i % w) * 255 / (w - 1)) shl 16) or
                    (((i / w) * 255 / (h - 1)) shl 8) or ((i * 13) and 255)
        }
        val input = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        val pipe = TiledPipeline(repo.np3Session().model, null)
        val migration = pipe.migrate(input, ProtectMode.OFF)
        val develop = DevelopSpec.DEFAULTS + mapOf("exposure" to 0.25f, "temp" to 15f)
        val film = FilmLayer.DEFAULTS + mapOf("soft_on" to 1f, "bloom_on" to 1f, "grain_on" to 1f)
        val recipe = Np3Recipe("synthetic-probe", sharpning = 0.0, midRangeSharpning = 0.0,
            clarity = 0.0, contrast = 20, saturation = 15)
        val times = JSONArray(); val hashes = JSONArray()
        try {
            repeat(7) { iteration ->
                val start = SystemClock.elapsedRealtimeNanos()
                val result = pipe.renderResult(migration, 1f, develop, film = film, np3 = recipe)
                val ms = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
                assertTrue(result.filmApplied)
                if (iteration >= 2) times.put(ms)
                if (iteration == 6) {
                    val out = IntArray(w * h)
                    result.bitmap.getPixels(out, 0, w, 0, 0, w, h)
                    val buffer = ByteBuffer.allocate(out.size * 4)
                    for (p in out) buffer.putInt(p)
                    hashes.put(MessageDigest.getInstance("SHA-256").digest(buffer.array())
                        .joinToString("") { "%02x".format(it.toInt() and 255) })
                }
                result.bitmap.recycle()
            }
        } finally { migration.release(); input.recycle() }
        val labTimes = JSONObject(); val labHashes = JSONObject()
        for (quantized in listOf(true, false)) {
            val rgb = FloatArray(w * h * 3) { i ->
                if (quantized) ((i * 37) and 255) / 255f else ((i * 97L % 65521L).toFloat() + 0.25f) / 65521f
            }
            val timings = JSONArray()
            repeat(7) { i ->
                val start = SystemClock.elapsedRealtimeNanos()
                val out = NativeLab.rgbToLab(rgb)!!
                if (i >= 2) timings.put((SystemClock.elapsedRealtimeNanos() - start) / 1e6)
                if (i == 6) {
                    val bytes = ByteBuffer.allocate(out.size * 4)
                    for (v in out) bytes.putInt(v.toRawBits())
                    labHashes.put(quantized.toString(), MessageDigest.getInstance("SHA-256")
                        .digest(bytes.array()).joinToString("") { "%02x".format(it.toInt() and 255) })
                }
            }
            labTimes.put(quantized.toString(), timings)
        }
        File(ctx.filesDir, "T-performance-probe.json").writeText(JSONObject()
            .put("renderMs", times).put("renderHashes", hashes)
            .put("labMs", labTimes).put("labHashes", labHashes).toString(2))
    }
}
