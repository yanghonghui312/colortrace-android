package com.colortrace.poc

import org.junit.Assert.*
import org.junit.Test

class PresetInputTest {
    @Test fun exactBoundaryPreservesBytes() {
        val data = ByteArray(8193) { it.toByte() }
        assertArrayEquals(data, data.inputStream().readPresetBytes(data.size))
    }

    @Test fun overLimitStopsEarly() {
        val stream = ByteArray(50000).inputStream()
        assertThrows(IllegalArgumentException::class.java) { stream.readPresetBytes(8192) }
        assertEquals(50000 - 8193, stream.available())
    }
}
