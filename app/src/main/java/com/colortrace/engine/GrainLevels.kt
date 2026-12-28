package com.colortrace.engine

import kotlin.math.abs

/** 档位只管理界面。渲染和旧快照始终以原三个数值为准。 */
object GrainLevels {
    const val LEVEL = "grain_level"
    val labels = listOf("极轻", "轻柔", "标准", "明显", "浓郁", "强烈")
    val controls = listOf("grain_amount", "grain_size", "grain_rough")

    // 每组三列依次为数量、大小、粗糙度。低档从原标准档起步，放大低档粒径以保留缩图纹理。
    private val curves = listOf(
        intArrayOf(35,30,45, 48,31,47, 61,32,49, 74,34,51, 87,36,53, 100,38,55),
        intArrayOf(35,30,45, 48,33,48, 61,36,51, 74,41,56, 87,48,63, 100,56,72),
        intArrayOf(35,23,33, 47,24,34, 59,26,36, 71,28,39, 83,30,42,  95,33,46),
        intArrayOf(35,32,48, 48,35,52, 61,38,57, 74,42,63, 87,47,70, 100,53,78),
        intArrayOf(35,39,54, 48,43,59, 61,48,64, 74,54,70, 87,60,76, 100,67,83)
    )

    fun preset(style: Int, level: Int): Map<String, Float> {
        require(level in 1..6)
        val row = curves[style]
        return buildMap {
            put("grain_style", style.toFloat())
            put(LEVEL, level.toFloat())
            controls.forEachIndexed { i, key -> put(key, row[3*(level-1)+i].toFloat()) }
        }
    }

    // 负数记住进入自定义前的档位，旧快照不反推档位。
    fun last(values: Map<String, Float>) = abs(values[LEVEL] ?: 0f).toInt().takeIf { it in 1..6 } ?: 3
    fun selected(values: Map<String, Float>): Int? {
        val n = last(values)
        if (values[LEVEL] != n.toFloat()) return null
        val row = preset(FilmLayer.grainStyle(values["grain_style"]), n)
        return n.takeIf { controls.all { values[it] == row[it] } }
    }

    fun switchStyle(values: Map<String, Float>, style: Int): Map<String, Float> =
        selected(values)?.let { preset(style, it) }
            ?: mapOf("grain_style" to style.toFloat(), LEVEL to -last(values).toFloat())
}
