package com.colortrace.poc

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.DebugLog
import com.colortrace.engine.EncoderEngine
import com.colortrace.engine.EncoderPreset
import com.colortrace.engine.NativeKernels
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.opencv.core.Mat
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/** 仅用生成图，可将同一测试 APK 运行于 Mat 快路径前后的生产 APK。 */
@RunWith(AndroidJUnit4::class)
class EncoderPipelineProbeTest {
    private fun hashMat(mat: Mat): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val rows = 64
        val full = FloatArray(mat.cols() * rows * 3)
        val bytes = ByteBuffer.allocate(full.size * 4)
        var y = 0
        while (y < mat.rows()) {
            val r = minOf(rows, mat.rows() - y)
            val segment = if (r == rows) full else FloatArray(mat.cols() * r * 3)
            mat.get(y, 0, segment)
            bytes.clear()
            for (v in segment) bytes.putInt(v.toRawBits())
            digest.update(bytes.array(), 0, segment.size * 4)
            y += r
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    @Test
    fun generatedEncoderMigrationProbe() {
        assertTrue(OpenCVLoader.initLocal())
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        DebugLog.init(ctx)
        val preset = EncoderPreset(TestIO.assetText("goldens/encoder_preset.json"))
        val engine = EncoderEngine(preset, TestIO.assetBytes(preset.onnxName))
        val pipe = TiledPipeline(engine, null)
        val w = 2048; val h = 1537
        val pixels = IntArray(w * h)
        val input = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val saved = NativeKernels.useNative
        val report = JSONObject().put("width", w).put("height", h)
        try {
            NativeKernels.useNative = true
            for (kind in listOf("warm_lut", "distinct_content")) {
                val totalMs = JSONArray(); val mappedMs = JSONArray()
                var hash = ""
                repeat(7) { iteration ->
                    val variant = if (kind == "warm_lut") 0 else iteration + 1
                    for (i in pixels.indices) {
                        val r = ((i % w) * 255 / (w - 1) + variant * 11) and 255
                        val g = ((i / w) * 255 / (h - 1) + variant * 7) and 255
                        val b = (i * 13 + variant * 17) and 255
                        pixels[i] = 0xff000000.toInt() or (r shl 16) or (g shl 8) or b
                    }
                    input.setPixels(pixels, 0, w, 0, 0, w, h)
                    val started = SystemClock.elapsedRealtimeNanos()
                    val migration = pipe.migrate(input, ProtectMode.OFF)
                    val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1e6
                    try {
                        if (iteration >= 2) {
                            totalMs.put(elapsed)
                            val measured = Regex("migrate\\| model=encoder .*? mapped=([0-9.]+)")
                                .findAll(DebugLog.readTail()).lastOrNull()
                            assertTrue("缺少本轮映射阶段计时", measured != null)
                            mappedMs.put(measured!!.groupValues[1].toDouble())
                        }
                        if (iteration == 6) hash = hashMat(migration.mapped)
                    } finally { migration.release() }
                }
                report.put(kind, JSONObject().put("totalMs", totalMs)
                    .put("mappedMs", mappedMs).put("mappedSha256", hash))
            }
        } finally { input.recycle(); NativeKernels.useNative = saved }
        File(ctx.filesDir, "T-encoder-pipeline-probe.json").writeText(report.toString(2))
    }
}
