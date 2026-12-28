package com.colortrace.engine

import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/** 输入与输出必须独立。非隔离 ROI 让高斯核跨分界线读相邻像素，只有原图边缘反射。 */
internal fun gaussianPass(src: Mat, dst: Mat, sigma: Double) {
    val vertical = src.cols() > src.rows() * 2
    val length = if (vertical) src.cols() else src.rows()
    val count = minOf(BandWorkers.lanes, length / 128, (src.total() / 65536).toInt())
    if (count < 2) {
        Imgproc.GaussianBlur(src, dst, Size(), sigma)
        return
    }
    dst.create(src.rows(), src.cols(), src.type())
    BandWorkers.run(count) { i ->
        val start = i * length / count
        val end = (i + 1) * length / count
        fun slice(m: Mat) = if (vertical) m.colRange(start, end) else m.rowRange(start, end)
        val input = slice(src)
        val output = slice(dst)
        try { Imgproc.GaussianBlur(input, output, Size(), sigma) }
        finally { input.release(); output.release() }
    }
}
