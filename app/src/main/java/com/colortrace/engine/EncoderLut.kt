package com.colortrace.engine

/** 原始 double 网格的构建与迁移；native 部分写入失败后，禁止把半成品作为回退输入。 */
internal fun buildEncoderLutProbes(
    size: Int,
    content: FlowWeights,
    style: FlowWeights,
    nativeApply: ((DoubleArray) -> Boolean)? = null,
): DoubleArray {
    require(size >= 2)
    val probes = DoubleArray(size * size * size * 3)
    val axis = DoubleArray(size) { it.toDouble() / (size - 1) }
    fun resetGrid() {
        var q = 0
        for (r in 0 until size) for (g in 0 until size) for (b in 0 until size) {
            probes[q++] = axis[r]; probes[q++] = axis[g]; probes[q++] = axis[b]
        }
    }
    resetGrid()
    if (nativeApply != null) {
        if (nativeApply(probes)) return probes
        // VM 返回原数组指针时，JNI_ABORT 无法撤销已经发生的写入。
        resetGrid()
    }
    val x = DoubleArray(3)
    var q = 0
    repeat(size * size * size) {
        x[0] = probes[q]; x[1] = probes[q + 1]; x[2] = probes[q + 2]
        transfer(x, content, style, 1.0, 1)
        probes[q] = x[0]; probes[q + 1] = x[1]; probes[q + 2] = x[2]
        q += 3
    }
    return probes
}
