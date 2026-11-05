package com.colortrace.tether

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 联机原图存相册（[GallerySaver]）的插桩测试。
 *
 * 这条链路只在真机/模拟器上成立（MediaStore 依赖系统服务），所以用例就放在这里：
 *  - 存档能查到（MediaStore 里有这条记录）；
 *  - 同名同大小**不重复存**（重连重下、两台手机拉同一张都不该出现第二份）；
 *  - 非 JPEG（NEF / HIF）直接忽略——相册里不该出现系统解不开的 RAW；
 *  - 空文件忽略（下载中断留下的 0 字节）。
 *
 * 用例结束会自己清理插进去的相册记录，不留垃圾。
 */
@RunWith(AndroidJUnit4::class)
class GallerySaverTest {

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun savesJpegAndSkipsDuplicate() {
        val name = "colortrace_test_${System.currentTimeMillis()}.jpg"
        val src = tempJpeg()
        try {
            assertTrue("第一次应写入成功", GallerySaver.saveJpeg(ctx, src, name))
            assertEquals("相册里应正好一条", 1, count(name))

            // 同名同大小 = 同一张（重连重下 / 第二台手机拉同一张）→ 跳过，不产生副本
            assertTrue("重复调用应返回 true（已在相册）",
                GallerySaver.saveJpeg(ctx, src, name))
            assertEquals("不该出现第二份", 1, count(name))
        } finally {
            delete(name)
            src.delete()
        }
    }

    @Test
    fun ignoresNonJpegAndEmptyFile() {
        val src = tempJpeg()
        try {
            // 相机也可能把 RAW/HEIF 传进来，但相册那份只留 JPEG
            assertFalse(GallerySaver.saveJpeg(ctx, src, "DSC_0001.NEF"))
            assertFalse(GallerySaver.saveJpeg(ctx, src, "DSC_0001.HIF"))

            val empty = File(ctx.cacheDir, "colortrace_empty.jpg").apply {
                writeBytes(ByteArray(0))
            }
            assertFalse("0 字节（下载中断）不该进相册",
                GallerySaver.saveJpeg(ctx, empty, "colortrace_empty.jpg"))
            assertFalse("空文件也不该建记录", exists("colortrace_empty.jpg"))
            empty.delete()
        } finally {
            src.delete()
        }
    }

    // ---- 工具 ----

    private fun tempJpeg(): File {
        val bmp = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.RED)
        val f = File(ctx.cacheDir, "colortrace_src_${System.nanoTime()}.jpg")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
        return f
    }

    private fun count(name: String): Int {
        ctx.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.DISPLAY_NAME}=?", arrayOf(name), null,
        )?.use { return it.count }
        return 0
    }

    private fun exists(name: String): Boolean = count(name) > 0

    private fun delete(name: String) {
        runCatching {
            ctx.contentResolver.delete(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "${MediaStore.Images.Media.DISPLAY_NAME}=?", arrayOf(name))
        }
    }
}
