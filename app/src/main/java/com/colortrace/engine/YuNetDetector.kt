package com.colortrace.engine

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.FaceDetectorYN
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.hypot
import kotlin.math.abs

/** 相对 EXIF 摆正后的画面归一化。顺序为人物右眼、左眼、鼻尖、右嘴角、左嘴角。 */
data class FacePoint(val x: Float, val y: Float)
data class DetectedFace(
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    val points: List<FacePoint>, val score: Float,
)

internal class YuNetDetector(model: ByteArray) {
    private val detector: FaceDetectorYN

    init {
        val weights = MatOfByte()
        val config = MatOfByte()
        try {
            weights.fromArray(*model)
            detector = FaceDetectorYN.create("onnx", weights, config, Size(320.0, 320.0),
                0.6f, 0.3f, 5000)
        } finally {
            weights.release()
            config.release()
        }
    }

    // setInputSize 与 detect 共享可变网络状态，必须串行。复用已缩放的预览。
    @Synchronized
    fun detect(preview: Bitmap): List<DetectedFace> {
        val w = preview.width
        val h = preview.height
        if (minOf(w, h) < 10) return emptyList()
        val rgba = Mat()
        val bgr = Mat()
        val faces = Mat()
        try {
            Utils.bitmapToMat(preview, rgba)
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
            detector.setInputSize(bgr.size())
            detector.detect(bgr, faces)
            val row = FloatArray(15)
            val initial = buildList {
                for (i in 0 until faces.rows()) {
                    faces.get(i, 0, row)
                    if (!row.all { it.isFinite() }) continue
                    val left = (row[0] / w).coerceAtLeast(0f)
                    val top = (row[1] / h).coerceAtLeast(0f)
                    val right = ((row[0] + row[2]) / w).coerceAtMost(1f)
                    val bottom = ((row[1] + row[3]) / h).coerceAtMost(1f)
                    if (right <= left || bottom <= top) continue
                    // 画面外的点交给画布裁切，避免在边缘堆点。
                    val points = List(5) { k -> FacePoint(row[4 + k * 2] / w, row[5 + k * 2] / h) }
                    val face = DetectedFace(left, top, right, bottom, points, row[14])
                    add(face)
                }
            }
            // 多张弱候选常见于围拍。仅此时尝试多方向，避免普通预览重复整图推理。
            val candidates = if (initial.count { it.score < 0.85f } >= 2)
                recoverGroup(bgr, initial) else initial
            return candidates.mapNotNull { refineFace(bgr, it) }
        } finally {
            faces.release()
            bgr.release()
            rgba.release()
        }
    }

    // 在低分辨率方形画布中旋转，逆变换后再按原图像素距离去重。
    private fun recoverGroup(src: Mat, initial: List<DetectedFace>): List<DetectedFace> {
        val w = src.cols().toFloat()
        val h = src.rows().toFloat()
        val scale = 640f / hypot(w, h)
        val candidates = initial.toMutableList()
        val transform = Mat(2, 3, org.opencv.core.CvType.CV_32F)
        val rotated = Mat()
        val result = Mat()
        try {
            val size = Size(640.0, 640.0)
            detector.setInputSize(size)
            val row = FloatArray(15)
            for (degrees in listOf(45, 135, 180, 225, 315)) {
                val angle = Math.toRadians(degrees.toDouble())
                val c = cos(angle).toFloat()
                val s = sin(angle).toFloat()
                transform.put(0, 0, floatArrayOf(c * scale, s * scale, 320f - (c*w + s*h)*scale/2,
                    -s * scale, c * scale, 320f + (s*w - c*h)*scale/2))
                Imgproc.warpAffine(src, rotated, transform, size)
                detector.detect(rotated, result)
                fun original(x: Float, y: Float) = FacePoint(
                    0.5f + (c*(x-320f) - s*(y-320f)) / (scale*w),
                    0.5f + (s*(x-320f) + c*(y-320f)) / (scale*h))
                for (i in 0 until result.rows()) {
                    result.get(i, 0, row)
                    if (!row.all { it.isFinite() } || row[14] < 0.85f) continue
                    val center = original(row[0] + row[2]/2, row[1] + row[3]/2)
                    if (center.x !in 0f..1f || center.y !in 0f..1f) continue
                    val dx = hypot(c*row[2], s*row[3]) / (2*scale*w)
                    val dy = hypot(s*row[2], c*row[3]) / (2*scale*h)
                    candidates.add(DetectedFace(maxOf(0f, center.x-dx), maxOf(0f, center.y-dy),
                        minOf(1f, center.x+dx), minOf(1f, center.y+dy),
                        List(5) { original(row[4+2*it], row[5+2*it]) }, row[14]))
                }
            }
        } finally {
            transform.release()
            rotated.release()
            result.release()
        }
        val kept = mutableListOf<DetectedFace>()
        for (f in candidates.sortedByDescending { it.score }) {
            if (kept.none { k ->
                val dx = abs(f.left + f.right - k.left - k.right)
                val dy = abs(f.top + f.bottom - k.top - k.bottom)
                dx < 0.5f * (f.right - f.left + k.right - k.left) &&
                    dy < 0.5f * (f.bottom - f.top + k.bottom - k.top)
            }) kept.add(f)
        }
        return kept
    }

    // 大脸修正五点，低分小脸用放大后的局部确认，减少插画误检。
    private fun refineFace(src: Mat, face: DetectedFace): DetectedFace? {
        val w = src.cols().toFloat()
        val h = src.rows().toFloat()
        val side = maxOf((face.right - face.left) * w, (face.bottom - face.top) * h)
        val verify = side < 100f && face.score < 0.8f
        if (side < 240f && !verify) return face
        val cx = (face.left + face.right) * w / 2
        val cy = (face.top + face.bottom) * h / 2
        val (a, b) = face.points
        val angle = atan2((b.y - a.y) * h, (b.x - a.x) * w)
        val scale = 192f / side
        val c = cos(angle) * scale
        val s = sin(angle) * scale
        val transform = Mat(2, 3, org.opencv.core.CvType.CV_32F)
        val crop = Mat()
        val result = Mat()
        try {
            transform.put(0, 0, floatArrayOf(c, s, 160f - c * cx - s * cy,
                -s, c, 160f + s * cx - c * cy))
            val size = Size(320.0, 320.0)
            Imgproc.warpAffine(src, crop, transform, size)
            detector.setInputSize(size)
            detector.detect(crop, result)
            val row = FloatArray(15)
            for (i in 0 until result.rows()) {
                result.get(i, 0, row)
                // 只接受中心、尺寸匹配且分数更高的同一张脸。
                if (!row.all { it.isFinite() } || row[14] <= (if (verify) 0.6f else face.score) ||
                    row[0] + row[2] / 2 !in 112f..208f || row[1] + row[3] / 2 !in 112f..208f ||
                    maxOf(row[2], row[3]) !in 120f..264f) continue
                val points = List(5) { k ->
                    val x = row[4 + 2 * k] - 160f
                    val y = row[5 + 2 * k] - 160f
                    FacePoint((cx + (c * x - s * y) / (scale * scale)) / w,
                        (cy + (s * x + c * y) / (scale * scale)) / h)
                }
                return face.copy(points = points)
            }
            return if (verify) null else face
        } finally {
            transform.release()
            crop.release()
            result.release()
        }
    }
}
