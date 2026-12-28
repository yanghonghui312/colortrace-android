package com.colortrace.poc

import android.graphics.Bitmap
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.DebugLog
import com.colortrace.engine.*
import com.colortrace.engine.np3.Np3Codec
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.opencv.core.Core
import org.opencv.core.Mat
import java.io.File

class SmoothingTest {
    private val args = InstrumentationRegistry.getArguments()
    private val repo = EngineRepository(InstrumentationRegistry.getInstrumentation().targetContext)
    private val dir: File by lazy {
        val name = args.getString("skinRefs")
        assumeNotNull(name)
        require(name!!.matches(Regex("ctperf-[a-z0-9]+")))
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, name)
    }
    private fun exportStage(target: Uri, values: Map<String, Float>) =
        kotlinx.coroutines.runBlocking { repo.exportSmoothing(target, values) }
    private fun uri(id: Int) = Uri.fromFile(File(dir, "$id.jpg"))
    private val dev = mapOf("skin_on" to 1f, "skin_amount" to 45f, "exposure" to .2f)
    private val film = FilmLayer.DEFAULTS + mapOf("grain_on" to 1f, "soft_on" to 1f, "bloom_on" to 1f)
    private fun ms() = System.nanoTime()/1_000_000

    @Test fun adaptiveSize() {
        check(FineMasks.faceBias(50f, 1000) == -1f)
        check(FineMasks.faceBias(250f, 1000) == 0f)
        check(FineMasks.faceBias(600f, 1000) == 1f)
        check(FineMasks.faceBias(300f, 1000) == FineMasks.faceBias(600f, 2000))
    }

    /** 21、22 为 Z30 尺寸竖版与横版，23 为 EXIF 8、背景多人、5328×4000 的回归样片。 */
    @Test fun z30Export() {
        val id = args.getString("z30")?.toInt() ?: return
        val mode = args.getString("mesh") ?: "full"
        val target = uri(id)
        val sample = repo.decodeCapped(uri(1), EngineRepository.PROC_MAX)
        val session = try { repo.fitSample(sample) } finally { sample.recycle() }
        val pipe = TiledPipeline(session.model, checkNotNull(repo.selfieNet))
        if (mode == "short") {
            val values = mapOf("skin_on" to 1f, "skin_amount" to 57.31f)
            val stage = checkNotNull(exportStage(target, values))
            fun render(smoothing: SkinSmoothing?) = pipe.processToJpeg(
                repo.decodeForExport(target, 1920), ProtectMode.REGION, .65f, values,
                .6951876f, smoothing = smoothing)
            val out = render(stage)
            check(out.w == 1920 && out.h == 2557 && !out.bytes.contentEquals(render(null).bytes))
            return
        }
        val start = ms()
        val stage = when (mode) {
            "off" -> null
            "full" -> checkNotNull(exportStage(target, dev))
            else -> {
                val image = repo.decodeCapped(target, EngineRepository.PREVIEW_MAX)
                try {
                    val boxes = repo.detectFaces(image)
                    check(boxes.isNotEmpty())
                    val masks = repo.portraitMasks(image, boxes) { bmp, faces ->
                        repo.faceMeshes(bmp, faces).mapIndexed { i, mesh -> if (i == 0) null else mesh }
                    }
                    check(masks.missed > 0 && masks.canSmooth)
                    if (id == 21) {
                        check(masks.cheeks == 1 && masks.body.all { it.toInt() == 0 })
                        for (p in boxes.first().points) {
                            val x = (p.x*image.width).toInt()
                            val y = (p.y*image.height).toInt()
                            check(masks.face[y*image.width+x].toInt() == 0)
                        }
                    } else check(masks.meshCount > 0)
                    SkinSmoothing(masks, .45f)
                } finally { image.recycle() }
            }
        }
        val analysis = ms()-start
        val full = repo.decodeForExport(target,0)
        val jpeg = pipe.processToJpeg(full, ProtectMode.REGION, .65f, dev, .7f, film=film, smoothing=stage)
        check(jpeg.filmApplied && jpeg.bytes.isNotEmpty())
        val expected = when (id) {
            21 -> 3712 to 5568
            22 -> 5568 to 3712
            23 -> 4000 to 5328
            else -> error("未知样片")
        }
        check(jpeg.w == expected.first && jpeg.h == expected.second)
        val peak = File("/proc/self/status").readLines().first { it.startsWith("VmHWM:") }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(jpeg.bytes)
            .joinToString("") { "%02x".format(it) }
        File(dir,"z30.txt").appendText("$id $mode ${jpeg.w}x${jpeg.h} $analysis ${ms()-start} $peak $sha\n")
        val previous = File(dir, "$id-off.txt")
        if (mode == "off") previous.writeText(sha)
        else if (previous.exists()) check(previous.readText() != sha)
    }

    /** 输出同源亮度平面供离线对拍，排除迁移、胶片和 JPEG 二次压缩的干扰。 */
    @Test fun lumaProof() {
        val id = args.getString("z30")?.toInt() ?: return
        val preview = repo.decodeCapped(uri(id), EngineRepository.PREVIEW_MAX)
        val boxes = repo.detectFaces(preview)
        val masks = repo.portraitMasks(preview, boxes)
        File(dir,"$id-check.txt").writeText("faces=${boxes.size} mesh=${masks.meshCount} missed=${masks.missed} cheeks=${masks.cheeks}")
        File(dir,"$id-boxes.txt").writeText("${preview.width} ${preview.height}\n" +
            boxes.joinToString("\n") { "${it.left} ${it.top} ${it.right} ${it.bottom}" })
        preview.recycle()
        val bmp = repo.decodeForExport(uri(id),0)
        val rgb = Mat()
        val gray = Mat()
        try {
            org.opencv.android.Utils.bitmapToMat(bmp, rgb)
            bmp.recycle()
            org.opencv.imgproc.Imgproc.cvtColor(rgb, rgb, org.opencv.imgproc.Imgproc.COLOR_RGBA2RGB)
            rgb.convertTo(rgb, org.opencv.core.CvType.CV_32F, 1.0/255)
            fun dump(label: String) {
                org.opencv.imgproc.Imgproc.cvtColor(rgb, gray, org.opencv.imgproc.Imgproc.COLOR_RGB2GRAY)
                gray.convertTo(gray, org.opencv.core.CvType.CV_8U, 255.0)
                check(org.opencv.imgcodecs.Imgcodecs.imwrite(File(dir,"$id-$label.png").path, gray))
            }
            dump("before")
            SkinSmoothing(masks,.45f).apply(rgb)
            dump("after")
        } finally { rgb.release(); gray.release(); if (!bmp.isRecycled) bmp.recycle() }
    }

    @Test fun portraits() {
        val pipe = TiledPipeline(repo.np3Session().model, repo.selfieNet)
        val log = File(dir, "smooth.txt")
        log.writeText("")
        for (id in 0..16) {
            val image = repo.decodeCapped(uri(id), EngineRepository.PREVIEW_MAX)
            val cache = PreviewSegmentation()
            val migration = pipe.migrate(image, ProtectMode.REGION, cache)
            try {
                val boxes = repo.detectFaces(image)
                val masks = repo.portraitMasks(image, boxes, preview = cache)
                check(masks.meshCount > 0 && masks.meshCount == boxes.size && cache.hits == 1)
                if (id == 11) check(masks.scaleBias.any { it > 0 })
                if (id == 15) check(masks.scaleBias.any { it < 0 })
                val stage = SkinSmoothing(masks, .45f)
                val src = migration.src
                val band = src.clone()
                val whole = src.clone()
                val dual = src.clone()
                try {
                    val t = ms()
                    stage.apply(band, 73)
                    val t1 = ms()
                    SkinSmoothing(masks, .45f, false).apply(dual, 73)
                    val t2 = ms()
                    stage.apply(whole, 256)
                    val seam = Core.norm(band, whole, Core.NORM_INF)
                    check(seam < .00001) { "seam=$seam" }
                    src.copyTo(whole)
                    stage.apply(whole, 73, tiled = false)
                    val error = Core.norm(band, whole, Core.NORM_INF)
                    check(error < .00002) { "integral difference=$error" }
                    check(Core.norm(band, src, Core.NORM_INF) > 0)
                    val before = FloatArray(image.width*3)
                    val after = FloatArray(before.size)
                    var guarded = 0
                    for (y in 0 until image.height) {
                        src.get(y, 0, before)
                        band.get(y, 0, after)
                        for (x in 0 until image.width) {
                            val i = y*image.width+x
                            if (masks.features[i].toInt() == -1) guarded++
                            if (masks.features[i].toInt() == -1 ||
                                (masks.face[i].toInt() == 0 && masks.body[i].toInt() == 0))
                                for (c in 0..2) check(before[x*3+c] == after[x*3+c])
                        }
                    }
                    check(guarded > 0)
                    fun texture(mat: Mat): Double {
                        val lap = Mat()
                        try {
                            org.opencv.imgproc.Imgproc.Laplacian(mat, lap, -1)
                            return Core.norm(lap, Core.NORM_L2)
                        } finally { lap.release() }
                    }
                    val reference = texture(src)
                    log.appendText("$id ${boxes.size} $guarded $seam ${t1-t} ${t2-t1} ${texture(band)/reference} ${texture(dual)/reference}\n")
                } finally { band.release(); whole.release(); dual.release() }
                fun proof(label: String, smooth: SkinSmoothing?) {
                    val out = pipe.renderResult(migration, 1f, smoothing = smooth).bitmap
                    File(dir,"$id-$label.png").outputStream().use { check(out.compress(Bitmap.CompressFormat.PNG,100,it)) }
                    out.recycle()
                }
                proof("source", null)
                proof("three", stage)
                proof("two", SkinSmoothing(masks,.45f,false))
            } finally { migration.release(); image.recycle() }
        }
    }

    @Test fun tileBoundaries() {
        check(NativeKernels.useNative)
        val image = repo.decodeCapped(uri(11), EngineRepository.PREVIEW_MAX)
        val masks = try { repo.portraitMasks(image, repo.detectFaces(image)) }
            finally { image.recycle() }
        // 非整数缩放、跨 192 列边界、最后一条仅剩一行、宽度不足一块与无皮肤分支。
        for ((w,h) in listOf(1153 to 769, 191 to 257, 1 to 73, 192 to 1, 5568 to 129)) {
            val src = Mat(h,w,org.opencv.core.CvType.CV_32FC3)
            Core.randu(src,0.2,0.7)
            val expected = src.clone()
            try {
                val stage = SkinSmoothing(masks,1f)
                stage.apply(src,128)
                stage.apply(expected,128,tiled=false)
                val error = Core.norm(src,expected,Core.NORM_INF)
                check(error < 2e-5) { "${w}x$h max error $error" }
            } finally { src.release(); expected.release() }
        }
    }

    @Test fun gradeHashes() {
        val sample = repo.decodeCapped(uri(1), EngineRepository.PROC_MAX)
        val session = try { repo.fitSample(sample) } finally { sample.recycle() }
        val pipe = TiledPipeline(session.model, checkNotNull(repo.selfieNet))
        val out = File(dir, "grade.txt")
        out.writeText("")
        fun hash(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        val values = dev + ("skin_on" to 0f)
        for (i in 0..16) {
            val image = repo.decodeCapped(uri(i), EngineRepository.PREVIEW_MAX)
            val migration = pipe.migrate(image, ProtectMode.REGION)
            val strength = if (i%2 == 0) 1f else .65f
            val protect = if (i%3 == 0) 1f else .8f
            val preview = try { pipe.render(migration, strength, values, protect, film) }
                finally { migration.release(); image.recycle() }
            val pixels = java.nio.ByteBuffer.allocate(preview.byteCount)
            preview.copyPixelsToBuffer(pixels)
            preview.recycle()
            val jpeg = pipe.processToJpeg(repo.decodeForExport(uri(i), 1920),
                ProtectMode.REGION, strength, values, protect, film = film)
            check(jpeg.filmApplied)
            out.appendText("$i ${hash(pixels.array())} ${hash(jpeg.bytes)}\n")
        }
    }

    @Test fun exportParity() {
        val target = uri(0)
        val pipe = TiledPipeline(repo.np3Session().model, checkNotNull(repo.selfieNet))
        val off = mapOf("skin_on" to 0f, "skin_amount" to 80f)
        check(exportStage(target, off) == null)
        check(exportStage(target, dev + ("skin_amount" to 0f)) == null)
        val image = repo.decodeCapped(target, EngineRepository.PREVIEW_MAX)
        val boxes = repo.detectFaces(image)
        val masks = repo.portraitMasks(image, boxes)
        val saved = SkinSmoothing(masks, SkinSmoothing.amount(dev))
        val rebuilt = checkNotNull(exportStage(target, dev))
        val migration = pipe.migrate(image, ProtectMode.OFF)
        try {
            val plain = pipe.render(migration, 1f)
            val disabled = pipe.render(migration, 1f, develop = off)
            check(plain.sameAs(disabled))
            plain.recycle()
            disabled.recycle()
        } finally { migration.release(); image.recycle() }
        fun jpeg(values: Map<String, Float>?, stage: SkinSmoothing?) =
            pipe.processToJpeg(repo.decodeForExport(target, 0), ProtectMode.REGION, 1f,
                values, .8f, smoothing = stage).bytes
        check(jpeg(null, null).contentEquals(jpeg(off, null)))
        val full = jpeg(dev, saved)
        check(full.contentEquals(jpeg(dev, rebuilt)))
        check(!full.contentEquals(jpeg(dev, null)))
    }

    @Test fun flow() {
        val log = File(dir, "flow.txt")
        log.writeText("")
        val recipe = Np3Codec.parse(File(dir, "portrait.NP3").readBytes())
        val rounds = args.getString("rounds")?.toInt() ?: 1
        var preset = ""
        for (round in 0 until rounds) for (kind in listOf("encoder","preset","np3")) {
            val target = uri(args.getString("target")?.toInt() ?: 0)
            DebugLog.i("flow06| $round $kind start")
            val t = ms()
            val session = when (kind) {
                "encoder" -> {
                    val sample = repo.decodeCapped(uri(1), EngineRepository.PROC_MAX)
                    try { repo.fitSample(sample) } finally { sample.recycle() }
                }
                "preset" -> repo.loadPreset(preset)
                else -> repo.np3Session()
            }
            val prepared = ms()-t
            if (kind == "encoder") preset = session.toPresetJson()
            val np3 = if (kind == "np3") recipe else null
            val pipe = TiledPipeline(session.model, checkNotNull(repo.selfieNet))
            val cache = PreviewSegmentation()
            val t0 = ms()
            val image = repo.decodeCapped(target, EngineRepository.PREVIEW_MAX)
            val t1 = ms()
            val migration = pipe.migrate(image, ProtectMode.REGION, cache)
            val t2 = ms()
            val masks = repo.portraitMasks(image, repo.detectFaces(image), preview = cache)
            check(masks.meshCount > 0 && cache.hits == 1)
            val smooth = SkinSmoothing(masks, SkinSmoothing.amount(dev))
            val t3 = ms()
            fun render(stage: SkinSmoothing?): Bitmap {
                val r = pipe.renderResult(migration, 1f, dev, .8f, film, np3 = np3, smoothing = stage)
                check(r.filmApplied)
                return r.bitmap
            }
            val result = render(smooth)
            val t4 = ms()
            val repeat = render(smooth)
            val t5 = ms()
            val off = render(null)
            check(!off.sameAs(result))
            off.recycle(); repeat.recycle(); result.recycle()
            migration.release(); image.recycle()
            val t6 = ms()
            val full = repo.decodeForExport(target, 0)
            val t7 = ms()
            val exportStage = if (args.getString("batch") == "1")
                checkNotNull(exportStage(target,dev)) else smooth
            val t8 = ms()
            val jpeg = pipe.processToJpeg(full, ProtectMode.REGION, 1f, dev, .8f,
                film = film, np3 = np3, smoothing = exportStage)
            val t9 = ms()
            check(jpeg.filmApplied && jpeg.bytes.isNotEmpty())
            val peak = File("/proc/self/status").readLines().first { it.startsWith("VmHWM:") }
                .substringAfter(':').trim().substringBefore(' ')
            log.appendText("$round $kind ${jpeg.w}x${jpeg.h} $prepared ${t1-t0} ${t2-t1} ${t3-t2} ${t4-t3} ${t5-t4} ${t7-t6} ${t8-t7} ${t9-t8} ${prepared+t4-t0} ${t9-t6} $peak\n")
        }
    }
}
