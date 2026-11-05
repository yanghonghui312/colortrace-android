package com.colortrace.poc

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.engine.DevelopSpec
import com.colortrace.engine.FilmLayer
import com.colortrace.engine.NativeLab
import com.colortrace.engine.np3.Np3Recipe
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
