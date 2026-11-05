package com.colortrace

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DebugLogTest {
    @Test
    fun utf8TailStartsAtNextCompleteLine() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        DebugLog.init(ctx)
        val file = File(ctx.filesDir, "colortrace.log")
        val backup = file.takeIf { it.exists() }?.readBytes()
        try {
            file.writeText("旧".repeat(64) + "\n" + "中".repeat(12) + "\n最后一行\n")
            assertEquals("换行的字节偏移不能用作字符串字符下标", "最后一行\n",
                DebugLog.readTail(45))
        } finally {
            if (backup != null) file.writeBytes(backup) else file.delete()
        }
    }
}
