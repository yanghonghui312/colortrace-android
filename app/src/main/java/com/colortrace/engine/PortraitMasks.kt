package com.colortrace.engine

import android.graphics.Bitmap
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.dnn.Net

/** 仅随当前预览存活。共享原始分类与概率，消费者不得原地修改。 */
internal class PreviewSegmentation {
    private var source = java.lang.ref.WeakReference<Bitmap>(null)
    private var generation = 0
    private var input: ByteArray? = null
    private var model: Net? = null
    private var result: Pair<ByteArray, FloatArray>? = null
    var inferences = 0
        private set
    var hits = 0
        private set

    @Synchronized
    fun get(image: Bitmap, net: Net, rgb: Mat? = null): Pair<ByteArray, FloatArray> {
        check(!image.isRecycled)
        val id = image.generationId
        val same = image === source.get() && net === model
        if (same && generation == id) {
            hits++
            return checkNotNull(result)
        }
        // 原生读图也可能改变 generationId。核对模型实际输入，避免误判或复用旧像素。
        val bytes = if (rgb == null) PortraitMasks.inputBytes(image)
            else SemanticSegmentation.inputBytes(rgb)
        if (same && bytes.contentEquals(input)) {
            generation = id
            hits++
            return checkNotNull(result)
        }
        val value = SemanticSegmentation.infer(net, bytes)
        input = bytes
        inferences++
        source = java.lang.ref.WeakReference(image)
        generation = id
        model = net
        result = value
        return value
    }
}

/** 仅保留 256² 两个概率平面。保留其余类别的概率余量，避免把背景归一成皮肤。 */
internal class PortraitMasks private constructor(val face: FloatArray, val body: FloatArray) {
    companion object {
        const val SIDE = SemanticSegmentation.INPUT_SIDE
        private const val N = SIDE * SIDE

        internal fun fromProbabilities(chw: FloatArray): PortraitMasks {
            require(chw.size == 6 * N)
            return PortraitMasks(chw.copyOfRange(3 * N, 4 * N), chw.copyOfRange(2 * N, 3 * N))
        }

        /** 与调色分割同用 getPixels 的 sRGB 和 RGB8 输入。调用方仅传已摆正的预览。 */
        fun inputBytes(image: Bitmap): ByteArray {
            val w = image.width
            val h = image.height
            val src = Mat(h, w, CvType.CV_8UC3)
            try {
                val pixels = IntArray(w)
                val rgb = ByteArray(w * 3)
                for (y in 0 until h) {
                    image.getPixels(pixels, 0, w, 0, y, w, 1)
                    for (x in 0 until w) {
                        val p = pixels[x]
                        rgb[3*x] = (p ushr 16).toByte()
                        rgb[3*x+1] = (p ushr 8).toByte()
                        rgb[3*x+2] = p.toByte()
                    }
                    src.put(y, 0, rgb)
                }
                return SemanticSegmentation.inputBytes(src)
            } finally {
                src.release()
            }
        }
    }

    /** 围拍倒脸、小脸有时落入身体类。只在可信框的内椭圆中重分配已有皮肤概率。
     * 使用目标权重的最大值，避免重叠框反复累加。仅在首次生成后、交给 UI 前执行。 */
    fun correctFaceLabels(faces: List<DetectedFace>) {
        for (box in faces) {
            if (box.score < 0.85f) continue
            val cx = (box.left + box.right) * SIDE / 2
            val cy = (box.top + box.bottom) * SIDE / 2
            val rx = (box.right - box.left) * SIDE / 2
            val ry = (box.bottom - box.top) * SIDE / 2
            if (rx < 2f || ry < 2f) continue
            val xs = (cx - rx).toInt().coerceAtLeast(0)..(cx + rx).toInt().coerceAtMost(SIDE - 1)
            val ys = (cy - ry).toInt().coerceAtLeast(0)..(cy + ry).toInt().coerceAtMost(SIDE - 1)
            for (y in ys) for (x in xs) {
                val dx = (x + .5f - cx) / rx
                val dy = (y + .5f - cy) / ry
                val t = ((1f - dx*dx - dy*dy) / .55f).coerceIn(0f, 1f)
                val i = y * SIDE + x
                val target = (face[i] + body[i]) * t * t * (3f - 2f*t)
                val move = (target - face[i]).coerceIn(0f, body[i])
                face[i] += move
                body[i] -= move
            }
        }
    }
}
