package com.colortrace.poc

import android.graphics.Bitmap
import android.graphics.ColorSpace
import com.colortrace.engine.BandWorkers

/** 复用 Android 的 Display P3 → sRGB 转换。每个实例只服务一次串行分段遍历。 */
internal class BitmapBandReader(
    private val bitmap: Bitmap,
    bandRows: Int,
    workers: Int = BandWorkers.lanes
) {
    private val width = bitmap.width
    private val lanes = if (bitmap.config == Bitmap.Config.ARGB_8888 &&
        bitmap.colorSpace == ColorSpace.get(ColorSpace.Named.DISPLAY_P3)) {
        minOf(workers, BandWorkers.lanes, bandRows, width * bandRows / MIN_PIXELS)
    } else 1

    // 各自持有 JNI 目标数组，避免设备对同一数组进行并发复制回写。
    private val scratch = if (lanes > 1) {
        Array(lanes) { IntArray(width * ((bandRows + lanes - 1) / lanes)) }
    } else null

    fun read(out: IntArray, y: Int, rows: Int) {
        if (scratch == null || rows < lanes || width * rows < MIN_PIXELS * 2) {
            bitmap.getPixels(out, 0, width, 0, y, width, rows)
            return
        }
        BandWorkers.run(lanes) { lane ->
            val start = rows * lane / lanes
            val count = rows * (lane + 1) / lanes - start
            val pixels = scratch[lane]
            bitmap.getPixels(pixels, 0, width, 0, y + start, width, count)
            pixels.copyInto(out, start * width, 0, count * width)
        }
    }

    private companion object {
        const val MIN_PIXELS = 32768
    }
}
