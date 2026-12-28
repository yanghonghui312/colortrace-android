package com.colortrace.engine

import com.colortrace.DebugLog
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.roundToInt

/** 调色后的 RGB float 图上只修正亮度。保护原有高频，并用局部方差抑制跨边缘混合。 */
class SkinSmoothing internal constructor(
    private val masks: FineMasks,
    private val amount: Float,
    private val preserveTexture: Boolean = true,
) {
    companion object {
        fun amount(values: Map<String, Float>?): Float =
            if ((values?.get("skin_on") ?: 0f) >= .5f)
                (values?.get("skin_amount") ?: 45f).coerceIn(0f, 100f) / 100f else 0f
    }

    internal val notice get() = masks.notice

    internal fun apply(rgb: Mat, bandRows: Int = 128, tiled: Boolean = NativeKernels.useNative) {
        if (amount <= 0f || !masks.canSmooth) return
        val start = System.nanoTime()
        val w = rgb.cols()
        val h = rgb.rows()
        val scale = maxOf(w, h) / 1024.0
        val fine = (scale * 1.1).roundToInt().coerceIn(1, 14)
        val wide = (scale * 5.0).roundToInt().coerceIn(3, 64)
        val near = (scale * 7.0).roundToInt().coerceIn(4, 90)
        val far = (scale * 3.0).roundToInt().coerceIn(2, wide-1)
        if (tiled && rgb.isContinuous && rgb.type() == CvType.CV_32FC3) {
            NativeKernels.smoothTiles(rgb.dataAddr(), w, h, bandRows.coerceIn(near,256),
                masks.face, masks.body, masks.features, masks.scaleBias, masks.width, masks.height,
                if (preserveTexture) fine else 0, far, wide, near, amount)
            DebugLog.i("smooth| ${w}x$h ${(System.nanoTime()-start)/1e6}ms tiles")
            return
        }
        val map = PortraitMaskMapper(masks, w, h)
        val rows = minOf(h, maxOf(near, bandRows))
        val sourceX = IntArray(w) { ((it+.5)*masks.width/w).toInt() }
        val weights = ByteArray(3*w*rows)
        val pending = Mat(rows, w, CvType.CV_32FC3)
        val output by lazy { FloatArray(3*w*rows) }
        val small by lazy { FloatArray(w*rows) }
        val base by lazy { FloatArray(w*rows) }
        val square by lazy { FloatArray(w*rows) }
        val correction by lazy { FloatArray(w*rows) }
        val bias by lazy { ByteArray(w*rows) }
        val gray = Mat()
        val squared = Mat()
        val temp = Mat()
        fun transfer(y: Int, count: Int, write: Boolean) {
            val block = rgb.rowRange(y, y+count)
            val buffer = pending.rowRange(0, count)
            try {
                if (write) buffer.copyTo(block) else block.copyTo(buffer)
            } finally { block.release(); buffer.release() }
        }
        fun means(radius: Int, startRow: Int) {
            val kernel = Size(2.0*radius+1, 2.0*radius+1)
            Imgproc.blur(gray, temp, kernel)
            temp.get(startRow, 0, base)
            Imgproc.blur(squared, temp, kernel)
            temp.get(startRow, 0, square)
        }
        fun adjustment(i: Int): Float {
            val variance = maxOf(0f, square[i] - base[i]*base[i])
            return (base[i] - small[i]) / (1f + variance*400f)
        }
        try {
            for (y in 0 until h step rows) {
                val count = minOf(rows, h-y)
                val top = maxOf(0, y-near)
                val window = rgb.rowRange(top, minOf(h, y+count+near))
                try { Imgproc.cvtColor(window, gray, Imgproc.COLOR_RGB2GRAY) }
                finally { window.release() }
                // 延迟一条写回，当前条的上下邻域都来自未磨皮的图像。
                if (y > 0) transfer(y-rows, rows, true)
                map.read(0, y, w, count, weights)
                rgb.get(y, 0, output)
                if (preserveTexture) {
                    Imgproc.blur(gray, temp, Size(2.0*fine+1, 2.0*fine+1))
                    temp.get(y-top, 0, small)
                } else gray.get(y-top, 0, small)
                Core.multiply(gray, gray, squared)
                means(wide, y-top)
                var hasFar = false
                var hasNear = false
                for (row in 0 until count) {
                    val src = ((y+row+.5)*masks.height/h).toInt()*masks.width
                    for (x in 0 until w) {
                        val i = row*w+x
                        val b = if (weights[3*i].toInt() == 0) 0 else masks.scaleBias[src+sourceX[x]].toInt()
                        bias[i] = b.toByte()
                        if (b < 0) hasFar = true
                        if (b > 0) hasNear = true
                        correction[i] = adjustment(i)
                    }
                }
                // 仅对当前条中存在的尺度计算额外核。高频分界不变，身体沿用原半径。
                fun blend(radius: Int, sign: Int) {
                    means(radius, y-top)
                    for (i in 0 until count*w) {
                        val factor = bias[i]*sign
                        if (factor > 0) {
                            val face = (weights[3*i].toInt() and 255)/255f
                            correction[i] += (adjustment(i) - correction[i]) * (factor/127f) * face
                        }
                    }
                }
                if (hasFar) blend(far, -1)
                if (hasNear) blend(near, 1)
                for (i in 0 until count*w) {
                    val j = i*3
                    val skin = (weights[j].toInt() and 255) + .5f*(weights[j+1].toInt() and 255)
                    if (skin == 0f || weights[j+2].toInt() == -1) continue
                    val delta = correction[i] * amount * (skin/255f)
                    for (k in j..j+2) output[k] = (output[k]+delta).coerceIn(0f, 1f)
                }
                pending.put(0, 0, output)
                if (y+count == h) transfer(y, count, true)
            }
        } finally {
            gray.release()
            pending.release()
            squared.release()
            temp.release()
        }
        DebugLog.i("smooth| ${w}x$h ${(System.nanoTime()-start)/1e6}ms")
    }
}
