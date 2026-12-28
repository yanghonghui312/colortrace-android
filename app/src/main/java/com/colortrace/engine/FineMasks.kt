package com.colortrace.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.hypot
import kotlin.math.roundToInt

/** 三个单通道权重与脸部局部尺度。调色保护仍使用未经五官修正的原始分区。 */
internal class FineMasks private constructor(
    val width: Int, val height: Int,
    val face: ByteArray, val body: ByteArray,
    val features: ByteArray, val meshCount: Int,
) {
    // -127 .. 127，对应小脸到近景。0 为身体和标准尺度，轮廓边缘平滑过渡。
    val scaleBias = ByteArray(width*height)
    var missed = 0
        private set
    var cheeks = 0
        private set
    val canSmooth get() = meshCount + cheeks > 0
    val notice: String? get() = when {
        missed == 0 -> null
        !canSmooth -> "五官未定位，已跳过磨皮"
        else -> "精细磨皮 ${meshCount} 张脸，局部脸颊 $cheeks 张，跳过 ${missed-cheeks} 张"
    }

    companion object {
        internal fun faceBias(length: Float, longSide: Int): Float =
            ((length / longSide - .25f) / .20f).coerceIn(-1f, 1f)

        fun refine(image: Bitmap, coarse: PortraitMasks, meshes: List<FaceMesh?>,
                   missing: List<DetectedFace> = emptyList()): FineMasks {
            val w = image.width
            val h = image.height
            val valid = meshes.filterNotNull()
            val masks = FineMasks(w, h, expand(coarse.face, w, h), expand(coarse.body, w, h),
                ByteArray(w*h), valid.size)
            for (mesh in valid) masks.refineFace(image, mesh.points)
            if (missing.isNotEmpty()) masks.restrictMissing(missing)
            return masks
        }

        private fun expand(field: FloatArray, w: Int, h: Int): ByteArray {
            val src = Mat(PortraitMasks.SIDE, PortraitMasks.SIDE, CvType.CV_8U)
            val dst = Mat()
            try {
                src.put(0, 0, ByteArray(field.size) { (field[it] * 255).roundToInt().toByte() })
                Imgproc.resize(src, dst, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
                return ByteArray(w*h).also { dst.get(0, 0, it) }
            } finally {
                src.release()
                dst.release()
            }
        }
    }

    // 缺少网格时不让粗分割直接覆盖五官。只保留高置信度五点定位下的两小块脸颊。
    private fun restrictMissing(boxes: List<DetectedFace>) {
        missed = boxes.size
        val keep = ByteArray(width*height) { if (meshCount == 0) 0 else -1 }
        for (box in boxes) {
            val left = (box.left*width).toInt().coerceIn(0, width)
            val right = (box.right*width).roundToInt().coerceIn(left, width)
            val top = (box.top*height).toInt().coerceIn(0, height)
            val bottom = (box.bottom*height).roundToInt().coerceIn(top, height)
            for (y in top until bottom) keep.fill(0, y*width+left, y*width+right)
            if (box.score < .85f || box.points.size != 5) continue
            val p = box.points.map { FacePoint(it.x*width, it.y*height) }
            val span = hypot(p[1].x-p[0].x, p[1].y-p[0].y)
            if (span < 12f || span > maxOf(right-left, bottom-top)*.8f) continue
            var used = false
            for (side in 0..1) {
                val eye = p[side]
                val mouth = p[side+3]
                val d = hypot(eye.x-mouth.x, eye.y-mouth.y)
                if (d !in span*.45f..span*1.7f) continue
                val cx = eye.x + .55f*(mouth.x-eye.x)
                val cy = eye.y + .55f*(mouth.y-eye.y)
                val r = minOf(span*.22f, d*.24f, hypot(cx-p[2].x,cy-p[2].y)-span*.16f)
                if (r < 2f) continue
                for (y in maxOf(top,(cy-r).toInt()) until minOf(bottom,(cy+r).roundToInt()))
                    for (x in maxOf(left,(cx-r).toInt()) until minOf(right,(cx+r).roundToInt())) {
                        val i = y*width+x
                        val dx = x+.5f-cx
                        val dy = y+.5f-cy
                        val a = (180*ramp(1f-(dx*dx+dy*dy)/(r*r))).roundToInt()
                        keep[i] = maxOf(keep[i].u(),a).toByte()
                        if (a*face[i].u() >= 128) used = true
                    }
            }
            if (used) cheeks++
        }
        for (i in keep.indices) {
            val k = keep[i].u()
            if (k == 255) continue
            face[i] = ((face[i].u()*k+127)/255).toByte()
            body[i] = 0
        }
    }

    private fun Byte.u() = toInt() and 255
    private fun ramp(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t*t*(3f - 2f*t)
    }

    private fun refineFace(image: Bitmap, p: List<FacePoint>) {
        val length = hypot(p[10].x - p[152].x, p[10].y - p[152].y)
        val pad = length * .21f
        val left = (p.minOf { it.x } - pad).toInt().coerceAtLeast(0)
        val top = (p.minOf { it.y } - pad).toInt().coerceAtLeast(0)
        val w = (p.maxOf { it.x } + pad).roundToInt().coerceAtMost(width) - left
        val h = (p.maxOf { it.y } + pad).roundToInt().coerceAtMost(height) - top
        if (w <= 0 || h <= 0) return
        val shape = contours(p, left, top, w, h, length)
        val pixels = IntArray(w*h)
        image.getPixels(pixels, 0, w, left, top, w, h)
        val light = ByteArray(w*h)
        val hist = IntArray(256)
        var count = 0
        var facial = 0L
        var other = 0L
        var redBias = 0f
        var blueBias = 0f
        for (y in 0 until h) for (x in 0 until w) {
            val i = y*w + x
            val j = (top+y)*width + left+x
            val rgb = pixels[i]
            val l = (77*Color.red(rgb) + 150*Color.green(rgb) + 29*Color.blue(rgb)) shr 8
            light[i] = l.toByte()
            if (Color.green(shape[i]) > 200 && face[j].u() + body[j].u() > 128) {
                hist[l]++
                count++
                facial += face[j].u()
                other += body[j].u()
                redBias += (Color.red(rgb) - l) / (l + 32f)
                blueBias += (Color.blue(rgb) - l) / (l + 32f)
            }
        }
        // 有足够面部语义时保留原始身体分类（尤其是手贴脸）。倒置脸大面积错分时才补回。
        val recover = count > 0 && facial * 2 < other
        redBias /= count.coerceAtLeast(1)
        blueBias /= count.coerceAtLeast(1)
        var median = 0
        var n = 0
        while (median < 255 && n + hist[median] < count/2) n += hist[median++]
        val local = blur(light, w, h, maxOf(1.0, length*.024))
        // 只在轮廓外且附近有身体语义支持时，降低贴脸手指被归入面部的概率。
        // 用软边界保留脸颊，额头不参与重分配。
        val contactSigma = maxOf(1.0, length*.05)
        val outline = blur(ByteArray(w*h) { Color.alpha(shape[it]).toByte() }, w, h, contactSigma)
        val nearbyBody = blur(ByteArray(w*h) { body[(top + it/w)*width + left + it%w] },
            w, h, contactSigma)
        val guard = ByteArray(w*h)
        val keep = ByteArray(w*h)
        val eye = p[33]
        val dx = p[263].x - eye.x
        val dy = p[263].y - eye.y
        val span = hypot(dx, dy).coerceAtLeast(1f)
        // 鼻孔在侧脸时可偏离网格下缘，额外覆盖鼻翼附近相对四周明显偏暗的像素。
        val noseL = p[98]
        val noseR = p[327]
        val noseRadius = (.064f * length).coerceAtLeast(2f)
        val radius = (length * .013f).roundToInt().coerceIn(1, 6)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y*w + x
            val j = (top+y)*width + left+x
            val l = light[i].u()
            val mean = local[i].u()
            val v = ((top+y-eye.y)*dx - (left+x-eye.x)*dy) / (span*length)
            val u = ((left+x-eye.x)*dx + (top+y-eye.y)*dy) / (span*span)
            val inside = Color.alpha(shape[i]) / 255f
            val feature = Color.red(shape[i]) / 255f
            val dark = ramp((median*.74f - l) / maxOf(18f, median*.32f))
            val strand = ramp((mean - l - 5f) / maxOf(12f, mean*.22f))
            // 按眼线方向的局部明暗差检测镜框、睫毛和反光。额头和轮廓附近压低暗发权重。
            val eyeBand = ramp((.25f - kotlin.math.abs(v - .035f)) / .055f) *
                ramp((.79f - kotlin.math.abs(u - .5f)) / .15f)
            val glint = ramp((l - mean - 18f) / 32f)
            val support = ramp((face[j].u() + body[j].u()) / 160f)
            // 细框两边都比框线亮（反光时相反）。单边的发际、帽檐阴影不满足这个条件。
            var ridge = 0f
            if (eyeBand > 0 && x in radius until w-radius && y in radius until h-radius) {
                val horizontal = ridgeContrast(light, i, radius, l)
                val vertical = ridgeContrast(light, i, radius*w, l)
                ridge = ramp((maxOf(horizontal, vertical) - 4f) / maxOf(10f, mean*.12f))
            }
            val frame = eyeBand * maxOf(ridge, strand, glint) * inside * support
            val nx = left + x
            val ny = top + y
            val dist2 = minOf(
                (nx-noseL.x)*(nx-noseL.x) + (ny-noseL.y)*(ny-noseL.y),
                (nx-noseR.x)*(nx-noseR.x) + (ny-noseR.y)*(ny-noseR.y))
            val nostril = ramp((1f - dist2 / (noseRadius*noseRadius)) * 2f) *
                ramp((mean - l - 4f) / maxOf(8f, mean*.14f))
            guard[i] = (255f * maxOf(feature, frame, nostril)).roundToInt().toByte()
            val edge = ramp((pad - minOf(x, y, w-1-x, h-1-y)) / pad)
            val hairline = maxOf(1f - inside, ramp((-v - .06f) / .14f),
                ramp((kotlin.math.abs(u - .5f) - .48f) / .19f))
            val hair = maxOf(dark, strand, hairline * ramp((mean - l - 3f) / maxOf(9f, mean*.14f)))
            val rgb = pixels[i]
            val diff = kotlin.math.abs((Color.red(rgb) - l)/(l + 32f) - redBias) +
                kotlin.math.abs((Color.blue(rgb) - l)/(l + 32f) - blueBias)
            val colorMatch = 1f - ramp((diff - .10f) / .24f)
            // 网格只用作空间先验，允许高置信度的额头、侧脸皮肤延伸到网格外。
            val fit = maxOf(inside * (.8f - .65f * hairline), colorMatch)
            val weight = fit * (1f - hair)
            keep[i] = (255f * (weight + (1f - weight)*edge)).roundToInt().toByte()
            if (inside < .5f && v > -.08f) {
                val contact = ramp((.55f - outline[i].u()/255f) / .45f) *
                    ramp((nearbyBody[i].u() - 5f) / 35f) * ramp((v + .08f) / .16f)
                val move = (face[j].u() * contact * weight).roundToInt()
                body[j] = minOf(255, body[j].u() + move).toByte()
                face[j] = (face[j].u() - move).toByte()
            } else if (recover && inside > .9f) {
                val transferred = (body[j].u() * inside * weight).roundToInt()
                face[j] = minOf(255, face[j].u() + transferred).toByte()
                body[j] = (body[j].u() - transferred).toByte()
            }
        }
        val sigma = maxOf(.55, length*.004)
        val bias = faceBias(length, maxOf(width, height))
        val soft = blur(guard, w, h, sigma)
        val skin = blur(keep, w, h, sigma)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y*w+x
            val j = (top+y)*width+left+x
            val exclusion = maxOf(soft[i].u(), guard[i].u())
            val localBias = (127f * bias * ramp(outline[i].u()/255f)).roundToInt()
            if (kotlin.math.abs(localBias) > kotlin.math.abs(scaleBias[j].toInt()))
                scaleBias[j] = localBias.toByte()
            features[j] = maxOf(features[j].u(), exclusion).toByte()
            val remaining = (255 - exclusion) / 255f
            val coverage = minOf(skin[i].u(), keep[i].u())
            face[j] = (face[j].u()*remaining*coverage/255f).roundToInt().toByte()
            body[j] = (body[j].u()*remaining).roundToInt().toByte()
        }
    }

    private fun ridgeContrast(light: ByteArray, i: Int, step: Int, l: Int): Int {
        val a = light[i-step].u() - l
        val b = light[i+step].u() - l
        return maxOf(minOf(a, b), minOf(-a, -b))
    }

    private fun blur(data: ByteArray, w: Int, h: Int, sigma: Double): ByteArray {
        val mat = Mat(h, w, CvType.CV_8U)
        try {
            mat.put(0, 0, data)
            Imgproc.GaussianBlur(mat, mat, Size(0.0, 0.0), sigma)
            return ByteArray(data.size).also { mat.get(0, 0, it) }
        } finally { mat.release() }
    }

    // Face Mesh 468 点索引。透明度标记脸部轮廓，红色标记保护区，绿色为肤色采样候选。
    private fun contours(p: List<FacePoint>, left: Int, top: Int, w: Int, h: Int, length: Float): IntArray {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.translate(-left.toFloat(), -top.toFloat())
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL_AND_STROKE
                strokeJoin = Paint.Join.ROUND
                color = Color.GREEN
            }
            fun polygon(margin: Float, vararg indices: Int) {
                val path = Path()
                for ((i, id) in indices.withIndex()) {
                    val point = p[id]
                    if (i == 0) path.moveTo(point.x, point.y) else path.lineTo(point.x, point.y)
                }
                path.close()
                paint.strokeWidth = maxOf(.8f, length*margin*2)
                canvas.drawPath(path, paint)
            }
            polygon(.008f, 10,338,297,332,284,251,389,356,454,323,361,288,397,365,379,378,400,377,
                152,148,176,149,150,136,172,58,132,93,234,127,162,21,54,103,67,109)
            paint.color = Color.RED
            polygon(.018f, 33,160,159,158,157,173,133,155,154,153,145,144,163)
            polygon(.018f, 263,387,386,385,384,398,362,382,381,380,374,373,390)
            polygon(.014f, 70,63,105,66,107,55,65,52,53,46)
            polygon(.014f, 300,293,334,296,336,285,295,282,283,276)
            polygon(.012f, 61,185,40,39,37,0,267,269,270,409,291,375,321,405,314,17,84,181,91,146)
            polygon(.011f, 98,97,99,60,75,240)
            polygon(.011f, 327,326,328,290,305,460)
            return IntArray(w*h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
        } finally { bitmap.recycle() }
    }

    fun overlay(): Bitmap {
        val colors = IntArray(width*height)
        for (i in colors.indices) {
            val f = face[i].u()*144
            val b = body[i].u()*144
            val r = features[i].u()*175
            val total = f + b + r
            if (total == 0) continue
            colors[i] = Color.argb(total/255, 255*r/total,
                (240*f + 120*b + 46*r)/total, (126*f + 255*b + 72*r)/total)
        }
        return Bitmap.createBitmap(colors, width, height, Bitmap.Config.ARGB_8888)
    }
}
