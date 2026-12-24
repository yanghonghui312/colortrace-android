package com.colortrace.tether

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class HotspotJpegTest {
    @Test fun validatesZ30DescriptorAndRejectsTruncation() {
        val time = PtpIp.ptpString("20261223T123456")
        val job = byteArrayOf(2) + PtpIp.u32(0x30001234) +
            PtpIp.ptpString("DCIM/100NZ_30/DSC_0123.JPG") + PtpIp.u32(11000000) + time + time
        assertEquals(130, job.size)
        assertEquals(Z30Job(0x30001234, "DSC_0123.JPG", 11000000), parseZ30Job(job))
        for (n in job.indices) assertNull(parseZ30Job(job.copyOf(n)))
        assertNull(parseZ30Job(job + byteArrayOf(0)))
        assertNull(parseZ30Job(job.clone().apply { this[5] = -1 }))
    }

    private val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir

    @Test fun originalSurvivesTempCleanupAndOpensThroughEditorProvider() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val bytes = sample()
        val name = "Z30_${java.util.UUID.randomUUID()}.jpg"
        val root = TetherStore.dir(ctx)
        val file = java.io.File(root, name)
        try {
            val info = PtpObjectInfo("DSC_0001.JPG", PtpIp.FORMAT_JPEG, bytes.size.toLong())
            assertTrue(receiveHotspotJpeg(dir, info, { _, _ -> bytes }) { tmp ->
                assertEquals(file, keepHotspotOriginal(root, tmp, name))
                true
            })
            val uri = androidx.core.content.FileProvider.getUriForFile(ctx,
                "com.colortrace.poc.fileprovider", file)
            assertArrayEquals(bytes, ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
            assertTrue(runCatching { keepHotspotOriginal(root, file, "../$name") }.isFailure)
        } finally {
            file.delete()
        }
    }
    private fun sample() = ByteArrayOutputStream().apply {
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        try { assertTrue(bmp.compress(Bitmap.CompressFormat.JPEG, 90, this)) }
        finally { bmp.recycle() }
    }.toByteArray()

    @Test fun shortChunksReassembledAndCleaned() = runBlocking {
        val data = sample()
        val info = PtpObjectInfo("TEST.JPG", PtpIp.FORMAT_JPEG, data.size.toLong())
        var published: java.io.File? = null
        assertTrue(receiveHotspotJpeg(dir, info, { offset, len ->
            data.copyOfRange(offset, offset + minOf(37, len))
        }) {
            assertArrayEquals(data, it.readBytes())
            published = it
            true
        })
        assertFalse(published!!.exists())
    }

    @Test fun truncatedOrInvalidDataNeverPublished() = runBlocking {
        val data = sample()
        val info = PtpObjectInfo("TEST.JPG", PtpIp.FORMAT_JPEG, data.size.toLong())
        for (bad in listOf(byteArrayOf(), data + 0.toByte(), ByteArray(data.size),
            data.clone().apply { this[lastIndex] = 0 })) {
            try {
                receiveHotspotJpeg(dir, info, { _, _ -> bad }) { error("published invalid file") }
                fail("invalid data accepted")
            } catch (_: IllegalArgumentException) {}
        }
    }
}
