package com.colortrace.engine

import android.graphics.Bitmap
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.dnn.Dnn
import org.opencv.dnn.Net
import org.opencv.imgproc.Imgproc
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** 直接在预览像素坐标中描述轮廓，不将非正方形照片的归一化坐标用于角度计算。 */
internal class FaceMesh(val points: List<FacePoint>)

internal class FaceMeshEngine(model: ByteArray) {
    private val net: Net
    init {
        val bytes = MatOfByte()
        try {
            bytes.fromArray(*model)
            // Android 5.0 的 TFLite 导入器只提供坐标输出，用 YuNet 和几何一致性核验。
            net = Dnn.readNetFromTFLite(bytes)
        } finally { bytes.release() }
    }

    @Synchronized
    fun detect(image: Bitmap, boxes: List<DetectedFace>): List<FaceMesh?> {
        val src = Mat()
        val rgba = Mat()
        try {
            org.opencv.android.Utils.bitmapToMat(image, rgba)
            Imgproc.cvtColor(rgba, src, Imgproc.COLOR_RGBA2RGB)
            return boxes.map { infer(src, it) }
        } finally {
            rgba.release()
            src.release()
        }
    }

    private fun infer(src: Mat, box: DetectedFace): FaceMesh? {
        val w = src.cols()
        val h = src.rows()
        val cx = (box.left + box.right) * w / 2
        val cy = (box.top + box.bottom) * h / 2
        val side = maxOf((box.right - box.left)*w, (box.bottom - box.top)*h)
        if (side < 24 || box.points.size != 5) return null
        val (a, b) = box.points
        val roll = atan2((b.y - a.y)*h, (b.x - a.x)*w)
        val scale = 192f / (side * 1.5f)
        val c = cos(roll)
        val s = sin(roll)
        val affine = Mat(2, 3, CvType.CV_32F)
        val crop = Mat()
        val xyz = FloatArray(468 * 3)
        try {
            affine.put(0, 0, floatArrayOf(scale*c, scale*s, 96f - scale*(c*cx + s*cy),
                -scale*s, scale*c, 96f - scale*(c*cy - s*cx)))
            val size = Size(192.0, 192.0)
            Imgproc.warpAffine(src, crop, affine, size)
            val input = Dnn.blobFromImage(crop, 1.0/255, size, Scalar(0.0))
            try {
                net.setInput(input)
                val coords = net.forward()
                try {
                    check(coords.total() * coords.channels() == 1404L)
                    coords.get(IntArray(coords.dims()), xyz)
                } finally { coords.release() }
            } finally { input.release() }
            if (!xyz.all { it.isFinite() }) return null
            val points = List(468) { i ->
                val u = (xyz[3*i] - 96f) / scale
                val v = (xyz[3*i+1] - 96f) / scale
                FacePoint(cx + c*u - s*v, cy + s*u + c*v)
            }
            // 拥挤合影的裁片可能含邻脸，鼻尖必须和原检测相符。
            val nose = box.points[2]
            val length = kotlin.math.hypot(points[10].x - points[152].x, points[10].y - points[152].y)
            if (length !in side*.45f..side*1.55f) return null
            if (kotlin.math.hypot(points[1].x - nose.x*w, points[1].y - nose.y*h) > side*.3f)
                return null
            return FaceMesh(points)
        } finally {
            crop.release()
            affine.release()
        }
    }
}
