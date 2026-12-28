package com.colortrace.poc

import android.content.*
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.engine.NativeKernels
import com.colortrace.engine.StyleOps
import com.colortrace.engine.np3.Np3Renderer
import com.colortrace.engine.np3.Np3Codec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.CvType
import org.opencv.imgproc.Imgproc
import com.colortrace.engine.FilmLayer
import com.colortrace.engine.GrainLevels

/** Opt in with -e portraitPerf <private cache subdirectory>. No gallery writes. */
class PortraitPerfTest {
    /** Compare the change caused by grain alone, excluding unrelated decoder differences. */
    @Test fun previewProof() {
        val name = InstrumentationRegistry.getArguments().getString("portraitPerf") ?: return
        require(name.matches(Regex("ctperf-[a-z0-9]+")))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(app.cacheDir, name)
        val repo = EngineRepository(app)
        val model = repo.np3Session().model
        val pipe = TiledPipeline(model, repo.selfieNet)
        val params = GrainLevels.preset(1, 3) + ("grain_on" to 1f)
        for (id in listOf("A", "B")) {
            val uri = Uri.fromFile(File(dir, "$id.jpg"))
            var source = 0 to 0
            val bmp = repo.decodeCapped(uri, EngineRepository.PREVIEW_MAX) { w,h -> source = w to h }
            val m = try { pipe.migrate(bmp, ProtectMode.OFF) } finally { bmp.recycle() }
            fun gray(bitmap: android.graphics.Bitmap): Mat {
                val rgba = Mat()
                val y = Mat()
                try {
                    org.opencv.android.Utils.bitmapToMat(bitmap, rgba)
                    Imgproc.cvtColor(rgba, y, Imgproc.COLOR_RGBA2GRAY)
                    rgba.release()
                    y.convertTo(y, CvType.CV_32F)
                    val out = Mat()
                    Imgproc.resize(y, out, org.opencv.core.Size(m.w.toDouble(),m.h.toDouble()), 0.0,0.0,Imgproc.INTER_AREA)
                    return out
                } finally { rgba.release(); y.release(); bitmap.recycle() }
            }
            try {
                for (size in ExportSize.entries) {
                    val (w,h) = size.dimensions(source.first, source.second)
                    fun jpeg(film: Map<String, Float>?): Mat {
                        val full = repo.decodeForExport(uri, size.shortSide)
                        val result = pipe.processToJpeg(full, ProtectMode.OFF, 1f, film = film)
                        check(result.filmApplied && result.w == w && result.h == h)
                        return gray(checkNotNull(android.graphics.BitmapFactory.decodeByteArray(result.bytes, 0, result.bytes.size)))
                    }
                    val ref = jpeg(params)
                    val plain = jpeg(null)
                    Core.subtract(ref, plain, ref)
                    plain.release()
                    val preview = TiledPipeline(model, repo.selfieNet) { mat, film ->
                        FilmLayer.applyPreview(mat, film, w, h)
                    }
                    val base = gray(pipe.renderResult(m, 1f).bitmap)
                    val old = gray(pipe.renderResult(m, 1f, film = params).bitmap)
                    val t = now()
                    val rendered = preview.renderResult(m, 1f, film = params)
                    val elapsed = now()-t
                    check(rendered.filmApplied)
                    val current = gray(rendered.bitmap)
                    Core.subtract(old, base, old)
                    Core.subtract(current, base, current)
                    val count = kotlin.math.sqrt(ref.total().toDouble())
                    val before = Core.norm(old, ref)/count
                    val after = Core.norm(current, ref)/count
                    File(dir, "preview.txt").appendText("$id $size ${w}x$h ${Core.norm(ref)/count} ${Core.norm(old)/count} ${Core.norm(current)/count} $before $after $elapsed\n")
                    listOf(base,old,current,ref).forEach { it.release() }
                    check(after < before)
                }
            } finally { m.release() }
        }
    }

    @Test fun grainPairs() {
        val name = InstrumentationRegistry.getArguments().getString("portraitPerf") ?: return
        require(name.matches(Regex("ctperf-[a-z0-9]+")))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(app.cacheDir, name)
        val repo = EngineRepository(app)
        val pipe = TiledPipeline(repo.np3Session().model, repo.selfieNet)
        for (id in listOf("A", "B")) {
            val bitmap = repo.decodeForExport(Uri.fromFile(File(dir, "$id.jpg")), 0)
            val m = try { pipe.migrate(bitmap, ProtectMode.OFF) } finally { bitmap.recycle() }
            val work = org.opencv.core.Mat()
            try {
                repeat(5) { i ->
                    for (style in if (i % 2 == 0) listOf(1, 0) else listOf(0, 1)) {
                        m.src.copyTo(work)
                        val film = mapOf("grain_on" to 1f, "grain_style" to style.toFloat())
                        val t = System.nanoTime()
                        check(com.colortrace.engine.FilmLayer.apply(work, film))
                        val ms = (System.nanoTime() - t) / 1e6
                        File(dir, "grain.txt").appendText("$id $i $style $ms\n")
                    }
                }
            } finally { work.release(); m.release() }
        }
    }

    @Test fun protectedExport() {
        val args = InstrumentationRegistry.getArguments()
        val name = args.getString("portraitPerf") ?: return
        require(name.matches(Regex("ctperf-[a-z0-9]+")))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(app.cacheDir, name)
        val repo = EngineRepository(app)
        val pipe = TiledPipeline(repo.np3Session().model, checkNotNull(repo.selfieNet))
        val detailFilm = args.getString("detailFilm") == "1"
        val base = Np3Codec.parse(File(dir, "portrait.NP3").readBytes())
        val recipe = if (detailFilm) base.copy(sharpning = 4.0, midRangeSharpning = 2.0, clarity = 1.5) else base
        val film = if (detailFilm) mapOf("soft_on" to 1f, "bloom_on" to 1f, "grain_on" to 1f) +
            (args.getString("grainStyle")?.let { mapOf("grain_style" to it.toFloat()) } ?: emptyMap()) else null
        val dev = mapOf("exposure" to 0.35f, "contrast" to 12f, "highlights" to -24f,
            "shadows" to 18f, "saturation" to 8f)
        val log = File(dir, if (detailFilm) "detail.txt" else "protected.txt")
        val id = args.getString("photo") ?: "A"
        require(id in listOf("A", "B"))
        check(NativeKernels.useNative)
        repeat(if (detailFilm) 2 else 3) {
            val start = now()
            val bmp = repo.decodeForExport(Uri.fromFile(File(dir, "$id.jpg")), 0)
            val decoded = now()
            val result = pipe.processToJpeg(bmp, ProtectMode.REGION, 1f, dev, 0.8f, film = film, np3 = recipe)
            val end = now()
            check(bmp.isRecycled)
            check(result.filmApplied)
            val hwm = File("/proc/self/status").readLines().first { it.startsWith("VmHWM:") }
                .filter { it.isDigit() }
            log.appendText("$id $it ${result.w}x${result.h} ${decoded-start} ${end-decoded} ${end-start} $hwm ${hash(result.bytes)}\n")
        }
    }

    @Test fun p3Pairs() {
        val name = InstrumentationRegistry.getArguments().getString("portraitPerf") ?: return
        require(name.matches(Regex("ctperf-[a-z0-9]+")))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(app.cacheDir, name)
        val repo = EngineRepository(app)
        val bmp = repo.decodeForExport(Uri.fromFile(File(dir, "B.jpg")), 0)
        try {
            check(bmp.colorSpace == android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.DISPLAY_P3))
            check(bmp.config == android.graphics.Bitmap.Config.ARGB_8888)
            val w = bmp.width
            val rows = TiledPipeline.BAND_PIXELS / w
            val ref = IntArray(rows * w)
            val out = IntArray(rows * w)
            for (workers in listOf(4, 8)) {
                val reader = BitmapBandReader(bmp, rows, workers)
                for (y in 0 until bmp.height step rows) {
                    val count = minOf(rows, bmp.height - y)
                    bmp.getPixels(ref, 0, w, 0, y, w, count)
                    reader.read(out, y, count)
                    check(ref.contentEquals(out)) { "different pixels in band at $y" }
                }
            }
            repeat(9) { i ->
                val order = listOf(1, 4, 8)
                for (j in order.indices) {
                    val workers = order[(i + j) % order.size]
                    val start = now()
                    val reader = BitmapBandReader(bmp, rows, workers)
                    for (y in 0 until bmp.height step rows) {
                        reader.read(out, y, minOf(rows, bmp.height - y))
                    }
                    Log.i("PortraitPerf", "p3 $i $workers ${now() - start}")
                }
            }
        } finally { bmp.recycle() }
    }

    /** Alternate the previous scheduler and the parallel scheduler in the same process. */
    @Test fun labPairs() {
        val name = InstrumentationRegistry.getArguments().getString("portraitPerf") ?: return
        require(name.matches(Regex("ctperf-[a-z0-9]+")))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(app.cacheDir, name)
        val repo = EngineRepository(app)
        val params = checkNotNull(StyleOps.buildStyleParams(
            Np3Codec.parse(File(dir, "portrait.NP3").readBytes())))
        check(NativeKernels.useNative)
        val pipeline = TiledPipeline(repo.np3Session().model, repo.selfieNet)
        for (id in listOf("A", "B")) {
            val bmp = repo.decodeForExport(Uri.fromFile(File(dir, "$id.jpg")), 0)
            val m = try { pipeline.migrate(bmp, ProtectMode.OFF) } finally { bmp.recycle() }
            val work = org.opencv.core.Mat()
            try {
                repeat(7) { pair ->
                    for (workers in if (pair % 2 == 0) listOf(1, 8) else listOf(8, 1)) {
                        m.src.copyTo(work)
                        val start = now()
                        Np3Renderer.applyLabBands(work, params, workers)
                        File(dir, "pairs.txt").appendText("$id $pair $workers ${now()-start}\n")
                    }
                }
            } finally { work.release(); m.release() }
        }
    }

    @Test fun pixelRead() {
        val name = InstrumentationRegistry.getArguments().getString("portraitPerf") ?: return
        require(name.matches(Regex("ctperf-[a-z0-9]+")))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(app.cacheDir, name)
        val report = File(dir, "read.txt")
        for (id in listOf("A", "B")) {
            val file = File(dir, "$id.jpg")
            for (force in listOf(false, true)) {
                val options = android.graphics.BitmapFactory.Options()
                if (force) options.inPreferredColorSpace =
                    android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
                val t = now()
                val bmp = file.inputStream().use {
                    checkNotNull(android.graphics.BitmapFactory.decodeStream(it, null, options))
                }
                val decode = now() - t
                val stride = bmp.width
                val rows = 524288 / stride
                val ints = IntArray(stride * rows)
                val reads = List(5) {
                    val start = now()
                    for (y in 0 until bmp.height step rows) {
                        bmp.getPixels(ints, 0, stride, 0, y, stride, minOf(rows, bmp.height-y))
                    }
                    now() - start
                }
                report.appendText("$id forceSrgb=$force ${bmp.colorSpace?.name} ${bmp.config} decode=$decode reads=$reads\n")
                bmp.recycle()
            }
        }
    }

    private fun now() = System.nanoTime() / 1_000_000
    private fun hash(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun measure() {
        val name = InstrumentationRegistry.getArguments().getString("portraitPerf") ?: return
        require(name.matches(Regex("ctperf-[a-z0-9]+")))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(app.cacheDir, name)
        val photos = listOf("A", "B")
        fun input(id: String) = Uri.fromFile(File(dir, "$id.jpg"))
        val results = File(dir, "results.txt")
        val status = File("/proc/self/status")
        fun record(line: String) {
            val memory = status.readLines().filter { it.startsWith("VmRSS:") || it.startsWith("VmHWM:") }
                .joinToString(" ") { it.replace(Regex("[^0-9]"), "") }
            results.appendText("$line $memory\n")
            Log.i("PortraitPerf", line)
        }
        check(NativeKernels.useNative)
        val recipe = Np3Codec.parse(File(dir, "portrait.NP3").readBytes())
        val dest = File(dir, "batch.jpg")
        // Redirect the production batch writer to one disposable file and isolate resume state.
        val sink = object : ContentProvider() {
            override fun onCreate() = true
            override fun insert(uri: Uri, values: ContentValues?) = Uri.fromFile(dest)
            override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) = 1
            override fun delete(uri: Uri, where: String?, args: Array<out String>?) = 0
            override fun getType(uri: Uri) = "image/jpeg"
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
                ParcelFileDescriptor.open(dest, ParcelFileDescriptor.MODE_WRITE_ONLY or
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
            override fun query(uri: Uri, p: Array<out String>?, s: String?,
                               a: Array<out String>?, o: String?): Cursor? = null
        }
        sink.attachInfo(app, android.content.pm.ProviderInfo().apply { authority = "ctperf" })
        val resolver = ContentResolver.wrap(sink)
        val isolated = object : ContextWrapper(app) {
            override fun getFilesDir() = dir
            override fun getContentResolver() = resolver
        }
        val repo = EngineRepository(isolated)
        val probe = InstrumentationRegistry.getArguments().getString("skinBatch")
        if (probe != null) {
            require(probe in listOf("base", "new", "smoke"))
            val sample = repo.decodeCapped(input("1"), EngineRepository.PROC_MAX)
            val fitted = try { repo.fitSample(sample) } finally { sample.recycle() }
            val pm = app.getSystemService(android.os.PowerManager::class.java)
            fun thermal(): String {
                val level = if (android.os.Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else -1
                val temp = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    ?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, -1)
                return "$level $temp"
            }
            val ids = if (probe == "smoke") listOf(0, 15) else (0..16).toList()
            val order = ids + ids
            val job = BatchResumeStore.BatchJob(null, fitted.toPresetJson(), "REGION", 1f, .8f, true,
                mapOf("skin_on" to 1f, "skin_amount" to 45f, "exposure" to .2f),
                order.map { input(it.toString()).toString() }, emptySet(), shortSide = 1920,
                filmValues = com.colortrace.engine.FilmLayer.DEFAULTS +
                    mapOf("grain_on" to 1f, "soft_on" to 1f, "bloom_on" to 1f))
            results.writeText("")
            record("start $probe ${thermal()}")
            val begin = now()
            val hashes = mutableMapOf<Int, String>()
            val done = runBlocking {
                runBatchCore(isolated, repo, Dispatchers.Default, fitted, job, job.pending, false,
                    object : BatchCallbacks {
                        override fun onPhotoDone(idx: Int, total: Int, w: Int, h: Int, ms: Long) {
                            val id = order[idx]
                            val digest = hash(dest.readBytes())
                            record("photo $idx $id ${w}x$h $ms ${now()-begin} ${thermal()} $digest")
                            check(digest == hashes.getOrPut(id) { digest })
                        }
                    })
            }
            record("done ${done.done.size} ${now()-begin} ${thermal()}")
            check(done.pending.isEmpty() && done.done.size == order.size)
            return
        }
        record("start")
        val init = now()
        val session = repo.np3Session()
        record("session ${now()-init}")
        fun pipeline() = TiledPipeline(session.model, repo.selfieNet)
        val batchWorkers = InstrumentationRegistry.getArguments().getString("batchWorkers")?.toInt()
        if (batchWorkers == null) for (id in photos) {
            val start = now()
            val bmp = repo.decodeCapped(input(id), EngineRepository.PREVIEW_MAX)
            val decoded = now()
            val migration = pipeline().migrate(bmp, ProtectMode.OFF)
            val ready = now()
            try {
                repeat(11) { i ->
                    val t = now()
                    val out = pipeline().render(migration, 1f, np3 = recipe)
                    val end = now()
                    record("preview $id $i ${out.width}x${out.height} ${decoded-start} ${ready-decoded} ${end-t}")
                    out.recycle()
                }
            } finally { migration.release(); bmp.recycle() }
        }
        val hashes = mutableMapOf<String, String>()
        fun single(id: String, phase: String) {
            val start = now()
            val bitmap = repo.decodeForExport(input(id), 0)
            val decoded = now()
            val out = pipeline().processToJpeg(bitmap, ProtectMode.OFF, 1f, np3 = recipe)
            val encoded = now()
            File(dir, "$id-out.jpg").writeBytes(out.bytes)
            val end = now()
            val digest = hash(out.bytes)
            record("$phase $id ${out.w}x${out.h} ${decoded-start} ${encoded-decoded} ${end-encoded} ${end-start} ${out.bytes.size} $digest")
            check(hashes.getOrPut(id) { digest } == digest)
        }
        val order = List(6) { photos[it % 2] }
        if (batchWorkers == null) {
            photos.forEach { single(it, "first") }
            order.forEach { single(it, "serial") }
        }
        val renderer = pipeline()
        if (batchWorkers != null) renderer.np3ExportWorkers = batchWorkers
        val job = BatchResumeStore.BatchJob(null, null, "OFF", 1f, 1f, false, emptyMap(),
            order.map { input(it).toString() }, emptySet(), np3Json = Np3Codec.toJson(recipe).toString())
        val start = now()
        val done = runBlocking {
            runBatchCore(isolated, repo, Dispatchers.Default, session, job, job.pending, false,
                object : BatchCallbacks {
                    override fun onPhotoDone(idx: Int, total: Int, w: Int, h: Int, ms: Long) {
                        val id = order[idx]
                        record("batch $id ${w}x$h $ms")
                        val digest = hash(dest.readBytes())
                        check(digest == hashes.getOrPut(id) { digest })
                        if (batchWorkers != null) record("digest $id $digest")
                    }
                }, pipeline = renderer)
        }
        record("done ${done.done.size} ${now()-start}")
        check(done.pending.isEmpty())
    }
}
