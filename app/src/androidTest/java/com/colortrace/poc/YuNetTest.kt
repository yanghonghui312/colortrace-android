package com.colortrace.poc

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.engine.DetectedFace
import com.colortrace.engine.FacePoint
import com.colortrace.engine.np3.Np3Codec
import com.colortrace.poc.ui.drawFaces
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File

class YuNetTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val repo = EngineRepository(app)

    /** 按数字顺序检查私有目录中的 0.jpg、1.jpg …，输出原片局部和归一化点位供对照。 */
    @Test fun references() {
        val name = InstrumentationRegistry.getArguments().getString("faceRefs")
        assumeNotNull(name)
        require(name!!.matches(Regex("ctperf-[a-z0-9]+")))
        val dir = File(app.cacheDir, name)
        val log = File(dir, "points.txt")
        log.writeText("")
        var i = 0
        while (File(dir, "$i.jpg").exists()) {
            val uri = Uri.fromFile(File(dir, "$i.jpg"))
            val image = repo.decodeCapped(uri, EngineRepository.PREVIEW_MAX)
            val start = System.nanoTime()
            val faces = repo.detectFaces(image)
            val ms = (System.nanoTime() - start) / 1e6
            log.appendText("$i $ms ${faces.size} ${image.width} ${image.height}\n")
            for (f in faces) {
                val values = listOf(f.left, f.top, f.right, f.bottom, f.score) +
                    f.points.flatMap { listOf(it.x, it.y) }
                check(values.all { it.isFinite() })
                log.appendText(values.joinToString(" ") + "\n")
            }
            val copy = image.copy(Bitmap.Config.ARGB_8888, true)
            image.recycle()
            overlay(copy, faces)
            File(dir, "$i.png").outputStream().use { check(copy.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            copy.recycle()
            i++
        }
        check(i > 0)
    }

    private fun overlay(bitmap: Bitmap, faces: List<DetectedFace>, margin: Int = 0) {
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()),
            androidx.compose.ui.geometry.Size(bitmap.width.toFloat(), bitmap.height.toFloat())) {
            drawFaces(faces, IntOffset(margin, margin),
                IntSize(bitmap.width - 2 * margin, bitmap.height - 2 * margin))
        }
    }

    @Test fun emptyAndLetterbox() {
        val image = Bitmap.createBitmap(241, 161, Bitmap.Config.ARGB_8888)
        image.eraseColor(android.graphics.Color.BLACK)
        check(repo.detectFaces(image).isEmpty())
        val face = DetectedFace(.1f, .1f, .9f, .9f, listOf(FacePoint(.25f, .5f)), .9f)
        overlay(image, listOf(face), 20)
        check(image.getPixel(70, 80) == 0xffffd54f.toInt())
        check(image.getPixel(60, 80) == android.graphics.Color.BLACK)
        image.recycle()
    }

    /** 仅显式传入私有测试目录时运行。对照同一 Bitmap 检测前后的 NP3 预览和 JPEG。 */
    @Test fun portraits() {
        val name = InstrumentationRegistry.getArguments().getString("portraitPerf")
        assumeNotNull(name)
        require(name!!.matches(Regex("ctperf-[a-z0-9]+")))
        val dir = File(app.cacheDir, name)
        val recipe = Np3Codec.parse(File(dir, "portrait.NP3").readBytes())
        val pipe = TiledPipeline(repo.np3Session().model, checkNotNull(repo.selfieNet))
        val pair = Bitmap.createBitmap(1024, 768, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(pair)
        fun proof(id: String, source: Bitmap, faces: List<DetectedFace>) {
            val copy = source.copy(Bitmap.Config.ARGB_8888, true)
            overlay(copy, faces)
            File(dir, "$id.png").outputStream().use { check(copy.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            copy.recycle()
        }
        for ((index, id) in listOf("A", "B").withIndex()) {
            val image = repo.decodeCapped(Uri.fromFile(File(dir, "$id.jpg")), EngineRepository.PREVIEW_MAX)
            fun render(): Bitmap {
                val m = pipe.migrate(image, ProtectMode.REGION)
                return try { pipe.renderResult(m, 1f, protect = .8f, np3 = recipe).bitmap }
                finally { m.release() }
            }
            fun jpeg() = pipe.processToJpeg(image.copy(Bitmap.Config.ARGB_8888, false),
                ProtectMode.REGION, 1f, protect = .8f, np3 = recipe).bytes
            val before = render()
            val bytes = jpeg()
            val start = System.nanoTime()
            val faces = repo.detectFaces(image)
            val ms = (System.nanoTime() - start) / 1e6
            File(dir, "faces.txt").appendText("$id $ms ms count=${faces.size} scores=${faces.map { it.score }}\n")
            proof(id, image, faces)
            check(faces.size == 1 && faces.single().points.size == 5)
            check(faces == repo.detectFaces(image))
            val after = render()
            check(before.sameAs(after) && bytes.contentEquals(jpeg()))
            before.recycle()
            after.recycle()
            val w = image.width * 680 / image.height
            val x = index * 512 + (512 - w) / 2
            canvas.drawBitmap(image, null, android.graphics.Rect(x, 44, x + w, 724), null)
            image.recycle()
        }
        val faces = repo.detectFaces(pair)
        proof("pair", pair, faces)
        check(faces.size == 2 && faces.count { it.left < .5f } == 1)
        pair.recycle()
    }
}
