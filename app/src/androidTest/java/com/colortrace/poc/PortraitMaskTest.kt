package com.colortrace.poc

import android.graphics.Bitmap
import android.graphics.Canvas
import com.colortrace.engine.PortraitMasks
import com.colortrace.engine.FineMasks
import com.colortrace.engine.PortraitMaskMapper
import kotlin.math.abs
import kotlin.math.roundToInt
import com.colortrace.engine.PreviewSegmentation
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.engine.np3.Np3Codec
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class PortraitMaskTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val repo = EngineRepository(app)

    private fun directory(): File {
        val name = InstrumentationRegistry.getArguments().getString("skinRefs")
        assumeNotNull(name)
        require(name!!.matches(Regex("ctperf-[a-z0-9]+")))
        return File(app.cacheDir, name)
    }

    @Test fun landmarks() {
        val dir = directory()
        val log = File(dir, "mesh.txt")
        log.writeText("")
        for (i in 0..16) {
            val image = repo.decodeCapped(Uri.fromFile(File(dir, "$i.jpg")), EngineRepository.PREVIEW_MAX)
            val boxes = repo.detectFaces(image)
            val meshes = repo.faceMeshes(image, boxes)
            log.appendText("$i ${boxes.size} ${meshes.count { it != null }}\n")
            for (mesh in meshes.filterNotNull()) {
                check(mesh.points.size == 468)
                check(mesh.points.all { it.x.isFinite() && it.y.isFinite() })
            }
            image.recycle()
        }
        check(log.readLines().size == 17)
    }

    @Test fun sharedStatPreview() {
        val net = checkNotNull(repo.selfieNet)
        val model = com.colortrace.engine.ContentModel.LabStats(
            doubleArrayOf(55.0, 2.0, 3.0), doubleArrayOf(18.0, 7.0, 8.0), 1f)
        val pipe = TiledPipeline(model, net)
        val image = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        val cache = PreviewSegmentation()
        try {
            image.eraseColor(0xffac8866.toInt())
            pipe.migrate(image, ProtectMode.OFF, cache).release()
            check(cache.inferences == 0)
            repo.portraitMasks(image, emptyList(), preview = cache)
            pipe.migrate(image, ProtectMode.REGION, cache).release()
            check(cache.inferences == 1 && cache.hits == 1)
            image.eraseColor(0xff226688.toInt())
            pipe.migrate(image, ProtectMode.REGION, cache).release()
            check(cache.inferences == 2)
        } finally { image.recycle() }
    }

    @Test fun failures() {
        val image = repo.decodeCapped(Uri.fromFile(File(directory(), "16.jpg")), EngineRepository.PREVIEW_MAX)
        try {
            val failed = repo.tryDetectFaces(image) { error("detector unavailable") }
            val semantic = repo.portraitMasks(image, failed.orEmpty())
            check(failed == null)
            check(semantic.face.any { it != 0.toByte() } && semantic.features.all { it == 0.toByte() })
            val boxes = checkNotNull(repo.tryDetectFaces(image))
            check(boxes.size >= 2)
            val coarse = repo.portraitMasks(image, boxes) { _, _ -> error("mesh unavailable") }
            check(coarse.meshCount == 0 && coarse.features.all { it == 0.toByte() })
            check(coarse.face.any { it != 0.toByte() })
            val partial = repo.portraitMasks(image, boxes) { bmp, faces ->
                repo.faceMeshes(bmp, faces).mapIndexed { i, mesh -> if (i == 0) null else mesh }
            }
            check(partial.meshCount == boxes.size - 1)
            val unavailable = runCatching { repo.portraitMasks(image, boxes, net = null) }.exceptionOrNull()
            check(unavailable is IllegalStateException && unavailable.message == "人像语义分割不可用")
            check(repo.portraitMasks(image, boxes).meshCount == boxes.size)
        } finally { image.recycle() }
    }

    private fun expected(data: ByteArray, masks: FineMasks, map: PortraitMaskMapper, x: Int, y: Int): Int {
        val u = ((x+.5)*masks.width/map.width-.5).coerceIn(0.0, masks.width-1.0)
        val v = ((y+.5)*masks.height/map.height-.5).coerceIn(0.0, masks.height-1.0)
        fun line(row: Int): Double {
            val i = row*masks.width + u.toInt()
            val a = data[i].toInt() and 255
            val b = data[if (u.toInt()+1 < masks.width) i+1 else i].toInt() and 255
            return a + (b-a)*(u-u.toInt())
        }
        val top = line(v.toInt())
        return (top + (line(minOf(v.toInt()+1, masks.height-1))-top)*(v-v.toInt())).roundToInt()
    }

    private fun verifyBands(masks: FineMasks, w: Int, h: Int): Long {
        val map = PortraitMaskMapper(masks, w, h)
        val band = ByteArray(3*w*64)
        val fields = listOf(masks.face, masks.body, masks.features)
        var elapsed = 0L
        val tile = ByteArray(3*7*3)
        val previous = ByteArray(3*7)
        for (y in 0 until h step 64) {
            val rows = minOf(64, h-y)
            val start = System.nanoTime()
            map.read(0, y, w, rows, band)
            elapsed += System.nanoTime()-start
            for (row in intArrayOf(0, rows-1)) for (k in 0..64) {
                val x = (w-1)*k/64
                for (c in 0..2) {
                    val value = band[3*(row*w+x)+c].toInt() and 255
                    check(abs(value-expected(fields[c], masks, map, x, y+row)) <= 1)
                }
            }
            if (rows >= 3 && w >= 7) {
                val left = (w-7)/2
                val overlap = if (y == 0) 0 else 1
                map.read(left, y-overlap, 7, 3, tile)
                for (i in tile.indices) {
                    val row = i/21 - overlap
                    check(tile[i] == if (row < 0) previous[i] else band[(row*w+left)*3 + i%21])
                }
                val offset = ((rows-1)*w+left)*3
                band.copyInto(previous, 0, offset, offset + previous.size)
            }
        }
        return elapsed
    }

    @Test fun mapping() {
        val dir = directory()
        val log = File(dir, "mapping.txt")
        fun memory() = File("/proc/self/status").readLines().first { it.startsWith("VmHWM:") }
            .substringAfter(':').trim().substringBefore(' ').toLong()
        log.writeText("initialHwmKiB " + memory() + "\n")
        for (i in 0..16) {
            var w = 0
            var h = 0
            val image = repo.decodeCapped(Uri.fromFile(File(dir, "$i.jpg")), EngineRepository.PREVIEW_MAX) {
                width, height -> w = width; h = height
            }
            check(File(dir, "before.txt").readLines()[i].startsWith("$i ${w}x$h "))
            val start = System.nanoTime()
            val masks = repo.portraitMasks(image, repo.detectFaces(image))
            val ms = (System.nanoTime()-start)/1e6
            image.recycle()
            val mapping = verifyBands(masks, w, h)/1e6
            log.appendText("$i $w $h $ms $mapping ${memory()}\n")
            if (i == 0) {
                verifyBands(masks, 1919, 2879)
                verifyBands(masks, 1, 1)
            }
        }
    }

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun channelsAndTransparency() {
        val n = PortraitMasks.SIDE * PortraitMasks.SIDE
        val chw = FloatArray(6 * n)
        chw[3*n] = 1f
        chw[2*n+1] = 1f
        chw[2*n+2] = .25f
        chw[3*n+2] = .25f
        chw[4*n+3] = 1f
        val blank = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        val masks = FineMasks.refine(blank, PortraitMasks.fromProbabilities(chw), emptyList())
        blank.recycle()
        val both = masks.overlay()
        check((both.getPixel(2, 0) ushr 24) == 72 && both.getPixel(3, 0) == 0)
        check(android.graphics.Color.green(both.getPixel(0, 0)) > 200)
        check(android.graphics.Color.blue(both.getPixel(1, 0)) > 200)
        check(masks.features.all { it.toInt() == 0 })
        both.recycle()
    }

    @Test fun correctionOnlyRedistributesExistingSkin() {
        val side = PortraitMasks.SIDE
        val n = side * side
        val center = n / 2 + side / 2
        val chw = FloatArray(6 * n)
        chw[2*n + center] = .75f
        chw[2*n] = 1f
        val masks = PortraitMasks.fromProbabilities(chw)
        val box = com.colortrace.engine.DetectedFace(.25f, .25f, .75f, .75f, emptyList(), .9f)
        masks.correctFaceLabels(listOf(box.copy(score = .5f)))
        check(masks.face[center] == 0f)
        masks.correctFaceLabels(listOf(box, box))
        check(masks.face[center] == .75f && masks.body[center] == 0f)
        check(masks.face[center+1] == 0f && masks.body[0] == 1f)
    }

    private fun proof(image: Bitmap, dir: File, i: Int, cache: PreviewSegmentation) {
        val original = image.copy(image.config!!, false)
        val start = System.nanoTime()
        val boxes = repo.detectFaces(image)
        val masks = repo.portraitMasks(image, boxes, preview = cache)
        val ms = (System.nanoTime() - start) / 1e6
        check(masks.meshCount > 0 && masks.meshCount == boxes.size)
        var area = 0
        for (p in masks.face.indices) {
            val f = masks.face[p].toInt() and 255
            val b = masks.body[p].toInt() and 255
            val guard = masks.features[p].toInt() and 255
            check(f + b + guard <= 257)
            if (guard == 255) {
                check(f == 0 && b == 0)
                area++
            }
        }
        check(area > 0)
        val overlay = masks.overlay()
        val first = masks.features.indexOfFirst { (it.toInt() and 255) == 255 }
        val sample = overlay.getPixel(first % image.width, first / image.width)
        check(android.graphics.Color.red(sample) > 240 && android.graphics.Color.alpha(sample) == 175)
        File(dir, "stats.txt").appendText("$i $ms ${masks.meshCount} $area\n")
        val w = image.width
        val h = image.height
        val sheet = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawBitmap(image, 0f, 0f, null)
        canvas.drawBitmap(overlay, 0f, 0f, null)
        overlay.recycle()
        check(original.sameAs(image))
        original.recycle()
        File(dir, "$i.jpg.proof").outputStream().use { check(sheet.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
        sheet.recycle()
    }

    /** 先用旧包写基准，新包检查同一批原片及配方。 */
    @Test fun exports() {
        val dir = directory()
        val baseline = InstrumentationRegistry.getArguments().getString("baseline") == "1"
        val pipe = TiledPipeline(repo.np3Session().model, checkNotNull(repo.selfieNet))
        val recipe = Np3Codec.parse(File(dir, "portrait.NP3").readBytes())
        val log = File(dir, if (baseline) "before.txt" else "after.txt")
        check(log.createNewFile())
        val cache = PreviewSegmentation()
        for (i in 0..16) {
            val uri = Uri.fromFile(File(dir, "$i.jpg"))
            val image = repo.decodeCapped(uri, EngineRepository.PREVIEW_MAX)
            if (!baseline && i%2 == 0) proof(image, dir, i, cache)
            val m = pipe.migrate(image, ProtectMode.REGION, if (baseline) null else cache)
            if (!baseline) {
                if (i%2 == 1) proof(image, dir, i, cache)
                check(cache.inferences == i+1 && cache.hits == i+1) {
                    "image=$i inferences=${cache.inferences} hits=${cache.hits}"
                }
            }
            val preview = try { pipe.renderResult(m, 1f, protect = .8f, np3 = recipe).bitmap }
                finally { m.release(); image.recycle() }
            val data = java.nio.ByteBuffer.allocate(preview.byteCount)
            preview.copyPixelsToBuffer(data)
            preview.recycle()
            val result = pipe.processToJpeg(repo.decodeForExport(uri, 0), ProtectMode.REGION,
                1f, protect = .8f, np3 = recipe)
            log.appendText("$i ${result.w}x${result.h} ${hash(data.array())} ${hash(result.bytes)}\n")
        }
        if (!baseline) check(log.readText() == File(dir, "before.txt").readText())
    }
}
