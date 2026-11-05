package com.colortrace.tether

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 私有原图回收（[TetherStore]）的插桩测试。
 *
 * 这条链路只在真机/模拟器成立（要 MediaStore），而它又是**会删文件**的逻辑，
 * 所以判据必须逐条钉死：
 *  - 相册有同名同大小副本 → 可回收；
 *  - 相册没有副本 → 一张都不许删（那是唯一的一份）；
 *  - 当前会话在用的（keep）→ 不许删（删了预览/导出会失败）；
 *  - 自动回收的 24 小时门槛：新文件不碰。
 */
@RunWith(AndroidJUnit4::class)
class TetherStoreTest {

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val stamp = System.currentTimeMillis()

    @Test
    fun onlyReclaimsFilesThatExistInGalleryAndAreNotInUse() {
        val dir = TetherStore.dir(ctx).apply { mkdirs() }
        val withCopy = jpeg(dir, "ct_store_copy_$stamp.jpg")
        val noCopy = jpeg(dir, "ct_store_nocopy_$stamp.jpg")
        val inUse = jpeg(dir, "ct_store_inuse_$stamp.jpg")
        val savedA = GallerySaver.saveJpeg(ctx, withCopy)
        val savedC = GallerySaver.saveJpeg(ctx, inUse)
        try {
            assertTrue("两张都要写进相册（saved=$savedA/$savedC）", savedA && savedC)
            assertTrue("统计应看到这几张", TetherStore.size(ctx).count >= 3)

            val freed = TetherStore.reclaim(ctx, keep = setOf(inUse.name))
            assertTrue("应释放出字节", freed > 0)
            assertFalse("有相册副本且在用集合外 → 删", withCopy.exists())
            assertTrue("相册没有副本 → 必须留", noCopy.exists())
            assertTrue("当前会话在用 → 必须留", inUse.exists())
        } finally {
            listOf(withCopy, noCopy, inUse).forEach { it.delete() }
            listOf(withCopy, inUse).forEach { deleteGallery(it.name) }
        }
    }

    @Test
    fun autoReclaimSkipsFreshFiles() {
        val dir = TetherStore.dir(ctx).apply { mkdirs() }
        val fresh = jpeg(dir, "ct_store_fresh_$stamp.jpg")
        GallerySaver.saveJpeg(ctx, fresh)
        try {
            // 刚下载的（mtime = now）在 24h 门槛内，自动回收不许动它
            val freed = TetherStore.reclaim(ctx, keep = emptySet(), minAgeMs = 24 * 3600_000L)
            assertTrue("刚写下的文件不该被自动回收", fresh.exists())

            // 把 mtime 改成两天前 → 变成可回收
            val old = System.currentTimeMillis() - 48 * 3600_000L
            assertTrue(fresh.setLastModified(old))
            TetherStore.reclaim(ctx, keep = emptySet(), minAgeMs = 24 * 3600_000L)
            assertFalse("过了门槛且有相册副本 → 回收", fresh.exists())
        } finally {
            fresh.delete()
            deleteGallery(fresh.name)
        }
    }

    @Test
    fun reconcileSessionDropsOnlyUnreferencedOldCopies() {
        val dir = TetherStore.dir(ctx).apply { mkdirs() }
        val kept = jpeg(dir, "ct_rc_keep_$stamp.jpg")       // 在会话里
        val drop = jpeg(dir, "ct_rc_drop_$stamp.jpg")       // 不在会话、有副本、已落盘 2 小时
        val fresh = jpeg(dir, "ct_rc_fresh_$stamp.jpg")     // 不在会话、有副本、刚写
        val orphan = jpeg(dir, "ct_rc_orphan_$stamp.jpg")   // 不在会话、相册没副本
        listOf(kept, drop, fresh).forEach { GallerySaver.saveJpeg(ctx, it) }
        drop.setLastModified(System.currentTimeMillis() - 2 * 3600_000L)
        try {
            val freed = TetherStore.reconcileSession(
                ctx,
                listOf("content://com.colortrace.poc.fileprovider/tether/${kept.name}"),
                minAgeMs = TetherStore.SESSION_GRACE_MS,
                minIntervalMs = 0,
            )
            assertTrue("应释放出字节", freed > 0)
            assertTrue("会话在用的必须留", kept.exists())
            assertFalse("不在会话、有副本、过宽限 → 删", drop.exists())
            assertTrue("刚落盘的在宽限内 → 留", fresh.exists())
            assertTrue("相册没副本 → 留（唯一一份）", orphan.exists())
        } finally {
            listOf(kept, drop, fresh, orphan).forEach { it.delete() }
            listOf(kept, drop, fresh).forEach { deleteGallery(it.name) }
        }
    }

    @Test
    fun archiveAndReclaimCopiesToGalleryBeforeDeleting() {
        val dir = TetherStore.dir(ctx).apply { mkdirs() }
        val legacy = jpeg(dir, "ct_arch_legacy_$stamp.jpg")   // 相册里没有
        val kept = jpeg(dir, "ct_arch_keep_$stamp.jpg")       // 会话在用
        val size = legacy.length()                            // 删掉后读不到了，先记住
        try {
            assertFalse("前置：相册里确实没有这张",
                GallerySaver.hasCopy(ctx, legacy.name, size))
            val r = TetherStore.archiveAndReclaim(ctx, keep = setOf(kept.name))
            assertTrue("应归档至少 1 张", r.archived >= 1)
            assertFalse("归档后私有副本应删除", legacy.exists())
            assertTrue("相册里必须有它（先存后删，顺序不能反）",
                GallerySaver.hasCopy(ctx, legacy.name, size))
            assertTrue("会话在用的不能被归档清理", kept.exists())
        } finally {
            listOf(legacy, kept).forEach { it.delete() }
            listOf(legacy, kept).forEach { deleteGallery(it.name) }
        }
    }

    @Test
    fun encodedFileProviderUriProtectsPhotoStillInSession() {
        val photo = jpeg(TetherStore.dir(ctx).apply { mkdirs() },
            "ct_inuse 空格+中文_$stamp.jpg")
        val uri = FileProvider.getUriForFile(ctx, "com.colortrace.poc.fileprovider", photo)
        try {
            assertTrue(GallerySaver.saveJpeg(ctx, photo))
            photo.setLastModified(System.currentTimeMillis() - 2 * 3600_000L)
            TetherStore.reconcileSession(ctx, listOf(uri.toString()),
                minAgeMs = TetherStore.SESSION_GRACE_MS, minIntervalMs = 0)
            assertTrue("URI 编码不能让当前在编的原图被回收", photo.exists())
        } finally {
            photo.delete()
            deleteGallery(photo.name)
        }
    }

    // ---- 工具 ----

    private fun jpeg(dir: File, name: String): File {
        val bmp = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.GREEN)
        val f = File(dir, name)
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        bmp.recycle()
        return f
    }

    private fun deleteGallery(name: String) {
        runCatching {
            ctx.contentResolver.delete(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "${MediaStore.Images.Media.DISPLAY_NAME}=?", arrayOf(name))
        }
    }
}
