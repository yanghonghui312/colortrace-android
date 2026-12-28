package com.colortrace.poc

import java.io.ByteArrayOutputStream
import java.io.InputStream

// SAF 提供的长度可能为空或不准确，按实际读取量限制。预设只含参数和缩略图。
internal fun InputStream.readPresetBytes(limit: Int = 16 * 1024 * 1024): ByteArray {
    require(limit in 1 until Int.MAX_VALUE)
    val out = ByteArrayOutputStream(minOf(8192, limit))
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer, 0, minOf(buffer.size, limit - out.size() + 1))
        if (count < 0) break
        require(count > 0) { "预设文件读取中断" }
        require(count <= limit - out.size()) { "预设文件过大，请选择不超过 16 MiB 的预设" }
        out.write(buffer, 0, count)
    }
    return out.toByteArray()
}
