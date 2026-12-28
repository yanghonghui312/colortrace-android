package com.colortrace.engine

/** 预览和目标均已按 EXIF 摆正。按整图像素中心采样，分块边缘不单独对齐。单线程复用。 */
internal class PortraitMaskMapper(
    private val masks: FineMasks, val width: Int, val height: Int,
) {
    init { require(width > 0 && height > 0) }

    // 10 位小数，两次线性插值后只舍入一次。横向插值结果缓存两行。
    private fun position(i: Int, source: Int, target: Int): Int =
        (((i + .5) * source / target - .5).coerceIn(0.0, source - 1.0) * 1024 + .5).toInt()

    private val columns = IntArray(width) { position(it, masks.width, width) }
    private val rows = Array(2) { IntArray(width * 3) }
    private val cached = intArrayOf(-1, -1)
    private val channels = arrayOf(masks.face, masks.body, masks.features)

    private fun row(y: Int): IntArray {
        val slot = y and 1
        val data = rows[slot]
        if (cached[slot] == y) return data
        for (x in columns.indices) {
            val pos = columns[x]
            val a = y * masks.width + (pos shr 10)
            val b = minOf(a + 1, (y + 1) * masks.width - 1)
            val t = pos and 1023
            for (c in 0..2) {
                val field = channels[c]
                val lo = field[a].toInt() and 255
                val hi = field[b].toInt() and 255
                data[3*x+c] = (lo shl 10) + (hi - lo)*t
            }
        }
        cached[slot] = y
        return data
    }

    /** 调用方提供连续缓冲区，每像素按面部、身体、五官保护顺序写入三个无符号字节。 */
    fun read(left: Int, top: Int, w: Int, h: Int, out: ByteArray) {
        require(w in 1..width && h in 1..height && left in 0..width-w && top in 0..height-h)
        require(w.toLong()*h <= out.size / 3)
        var index = 0
        for (y in top until top+h) {
            val pos = position(y, masks.height, height)
            val y0 = pos shr 10
            val a = row(y0)
            val b = row(minOf(y0+1, masks.height-1))
            val t = pos and 1023
            for (j in 3*left until 3*(left+w)) {
                out[index++] = (((a[j] shl 10) + (b[j]-a[j])*t + 524288) shr 20).toByte()
            }
        }
    }
}
