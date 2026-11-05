package com.colortrace.poc

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

/** 使用本地 Provider 模拟“写入成功、发布失败”，不依赖真实磁盘写满或系统故障。 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class EngineRepositorySaveTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class SaveProvider(val file: File, val updateResult: Int = 1,
                               val updateError: Boolean = false) : ContentProvider() {
        var deletes = 0
        var published = false
        override fun onCreate() = true
        override fun getType(uri: Uri) = "image/jpeg"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            assertEquals(1, values!!.getAsInteger(MediaStore.Images.Media.IS_PENDING))
            return Uri.withAppendedPath(uri, "123")
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY)
        override fun update(uri: Uri, values: ContentValues?, selection: String?,
                            selectionArgs: Array<out String>?): Int {
            assertTrue("必须先写完再发布", file.length() > 0)
            assertEquals(0, values!!.getAsInteger(MediaStore.Images.Media.IS_PENDING))
            if (updateError) throw IOException("injected publication failure")
            published = updateResult == 1
            return updateResult
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deletes++
            file.delete()
            return 1
        }
    }

    private fun withProvider(updateResult: Int = 1, updateError: Boolean = false,
                             block: (EngineRepository, SaveProvider) -> Unit) {
        val file = File(ctx.cacheDir, "T-save-${System.nanoTime()}.jpg")
        val provider = SaveProvider(file, updateResult, updateError)
        provider.attachInfo(ctx, ProviderInfo().apply { authority = "media" })
        val resolver = ContentResolver.wrap(provider)
        val context = object : ContextWrapper(ctx) {
            override fun getContentResolver(): ContentResolver = resolver
        }
        try { block(EngineRepository(context), provider) } finally { file.delete() }
    }

    @Test
    fun saveReturnsSuccessOnlyAfterPublication() = withProvider { repo, provider ->
        val bytes = byteArrayOf(1, 2, 3, 4)
        val saved = repo.saveJpegBytes(bytes, "T-save")
        assertNotNull(saved)
        assertTrue(saved!!.second)
        assertTrue(provider.published)
        assertArrayEquals(bytes, provider.file.readBytes())
        assertEquals(0, provider.deletes)
    }

    @Test
    fun zeroRowPublicationFailsAndRemovesPendingPhoto() = withProvider(updateResult = 0) { repo, provider ->
        var error: IOException? = null
        try { repo.saveJpegBytes(byteArrayOf(1, 2, 3), "T-save") }
        catch (e: IOException) { error = e }
        assertNotNull("发布零行不能报告保存成功", error)
        assertTrue(error!!.message!!.contains("相册发布失败"))
        assertEquals(1, provider.deletes)
        assertFalse(provider.file.exists())
    }

    @Test
    fun publicationExceptionRemovesPendingPhotoAndPropagates() =
        withProvider(updateError = true) { repo, provider ->
            var error: IOException? = null
            try { repo.saveJpegBytes(byteArrayOf(1, 2, 3), "T-save") }
            catch (e: IOException) { error = e }
            assertNotNull(error)
            assertEquals(1, provider.deletes)
            assertFalse(provider.file.exists())
        }
}
