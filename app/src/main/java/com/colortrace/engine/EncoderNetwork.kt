package com.colortrace.engine

import com.colortrace.DebugLog
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.dnn.Net
import java.util.Locale

/** 与共享 Net 同生命周期的小型数组工作区；调用仍须由引擎单车道串行化。 */
internal class EncoderNetwork(private val net: Net) {
    private var chw = FloatArray(0)
    private var flat = FloatArray(0)

    fun forward(thumb: FloatArray, side: Int): DoubleArray {
        require(side > 0 && thumb.size.toLong() == side.toLong() * side * 3)
        val started = System.nanoTime()
        val px = side * side
        if (chw.size != thumb.size) chw = FloatArray(thumb.size)
        for (p in 0 until px) {
            chw[p] = thumb[3 * p]
            chw[px + p] = thumb[3 * p + 1]
            chw[2 * px + p] = thumb[3 * p + 2]
        }
        val flatIn = Mat(1, chw.size, CvType.CV_32F)
        var input: Mat? = null
        var raw: Mat? = null
        var output: Mat? = null
        try {
            flatIn.put(0, 0, chw)
            input = flatIn.reshape(1, intArrayOf(1, 3, side, side))
            val prepared = System.nanoTime()
            net.setInput(input)
            val fed = System.nanoTime()
            raw = net.forward()
            val inferred = System.nanoTime()
            output = raw.reshape(1, 1)
            if (flat.size != output.cols()) flat = FloatArray(output.cols())
            output.get(0, 0, flat)
            // 返回独立权重，后续前向复用 flat 时不得改写已经生成的样片/内容权重。
            val result = DoubleArray(flat.size) { flat[it].toDouble() }
            val ended = System.nanoTime()
            DebugLog.i(String.format(Locale.US,
                "encoderForward| prep=%.3f input=%.3f infer=%.3f output=%.3f side=%d",
                (prepared - started) / 1e6, (fed - prepared) / 1e6,
                (inferred - fed) / 1e6, (ended - inferred) / 1e6, side))
            return result
        } finally {
            output?.release()
            raw?.release()
            input?.release()
            flatIn.release()
        }
    }
}
