package com.colortrace.tether

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

/** 只把已发布的相册行视为安全副本；故障不能授权删除私有原图。 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class GalleryPublicationTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class RejectingProvider(val destination: File, val failWithException: Boolean) : ContentProvider() {
        var deletes = 0
        override fun onCreate() = true
        override fun getType(uri: Uri) = "image/jpeg"
        override fun insert(uri: Uri, values: ContentValues?) = Uri.parse("content://media/external/images/media/1")
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor =
            MatrixCursor(arrayOf(MediaStore.Images.Media._ID))
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(destination,
            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE)
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
            assertTrue(destination.length() > 0)
            if (failWithException) throw IOException("injected publication failure")
            return 0
        }
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
            deletes++
            destination.delete()
            return 1
        }
    }

    private fun source() = File(ctx.cacheDir, "T-publication-${System.nanoTime()}.jpg").apply {
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff6688aa.toInt())
        outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
    }

    private fun rejection(throws: Boolean) {
        val original = source()
        val destination = File(ctx.cacheDir, "T-rejected-${System.nanoTime()}.jpg")
        val provider = RejectingProvider(destination, throws)
        provider.attachInfo(ctx, ProviderInfo().apply { authority = "media" })
        val resolver = ContentResolver.wrap(provider)
        val context = object : ContextWrapper(ctx) { override fun getContentResolver() = resolver }
        try {
            assertFalse("Unpublished row must not count as a saved original", GallerySaver.saveJpeg(context, original))
            assertTrue("Original must remain available", original.isFile && original.length() > 0)
            assertEquals("Failed pending row must be removed", 1, provider.deletes)
            assertFalse(destination.exists())
        } finally { original.delete(); destination.delete() }
    }

    @Test fun zeroRowPublicationRetainsOriginal() = rejection(false)
    @Test fun publicationExceptionRetainsOriginal() = rejection(true)

    @Test fun pendingPhotoCannotAuthorizePrivateCopyReclaim() {
        val original = source()
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, original.name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Colortrace")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        try {
            resolver.openOutputStream(uri)!!.use { out -> original.inputStream().use { it.copyTo(out) } }
            assertFalse("Pending photo is not an available gallery copy", GallerySaver.hasCopy(ctx, original.name, original.length()))
            assertEquals(1, resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null))
            assertTrue("Published photo can serve as a safe copy", GallerySaver.hasCopy(ctx, original.name, original.length()))
        } finally { resolver.delete(uri, null, null); original.delete() }
    }
}
