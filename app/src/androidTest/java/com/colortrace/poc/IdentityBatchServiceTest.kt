package com.colortrace.poc

import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.engine.DevelopSpec
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 生成图走真实前台服务，覆盖预占状态和移除风格后的来源自举。仅允许模拟器。 */
@RunWith(AndroidJUnit4::class)
class IdentityBatchServiceTest {
    @Test fun reservedIdentityJobExportsEveryPhoto() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        assertTrue(Build.HARDWARE.contains("ranchu") || Build.FINGERPRINT.contains("generic"))
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val previousBus = BatchBus.state.value
        assertFalse(previousBus?.running == true)
        val files = listOf("session_snapshot.json", "batch_resume.json").associateWith { name ->
            File(ctx.filesDir, name).takeIf { it.exists() }?.readBytes()
        }
        val token = "T-identity-service-${System.nanoTime()}"
        val photos = (0..1).map { File(ctx.filesDir, "$token-$it.png") }
        fun galleryIds(): Set<Long> = ctx.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.RELATIVE_PATH),
            "owner_package_name=?", arrayOf(ctx.packageName), null
        )?.use { cursor -> buildSet {
            while (cursor.moveToNext()) {
                if (cursor.getString(1).equals("Pictures/colortrace/", ignoreCase = true)) add(cursor.getLong(0))
            }
        } }.orEmpty()
        val before = galleryIds()
        var activity: Activity? = null
        try {
            files.keys.forEach { File(ctx.filesDir, it).delete() }
            BatchBus.state.value = null
            photos.forEachIndexed { i, file ->
                val image = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
                image.eraseColor(if (i == 0) 0xff6588aa.toInt() else 0xffaa8865.toInt())
                file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            activity = ins.startActivitySync(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            ins.waitForIdleSync()
            val job = BatchResumeStore.BatchJob(null, null, "OFF", 0.8f, 1f, true,
                DevelopSpec.DEFAULTS + ("exposure" to 0.4f), photos.map { Uri.fromFile(it).toString() },
                emptySet(), identity = true)
            BatchResumeStore.save(ctx, job)
            assertTrue(BatchBus.reserve(job))
            BatchExportService.start(ctx)
            val deadline = SystemClock.elapsedRealtime() + 30000
            while (SystemClock.elapsedRealtime() < deadline) {
                if (BatchBus.state.value?.let { it.jobId == job.jobId && !it.running } == true) break
                SystemClock.sleep(50)
            }
            val result = BatchBus.state.value
            assertEquals(job.jobId, result?.jobId)
            assertFalse("Service must finish", result?.running == true)
            assertFalse("Identity batch must not fail source reconstruction", result?.hasFailures == true)
            assertEquals(2, result?.done)
            assertNull("Completed job must clear its continuation", BatchResumeStore.load(ctx))
            assertEquals("Both generated photos must actually publish", 2, (galleryIds() - before).size)
        } finally {
            ctx.stopService(Intent(ctx, BatchExportService::class.java))
            activity?.let { a -> ins.runOnMainSync { a.finish() } }
            ins.waitForIdleSync()
            (galleryIds() - before).forEach { id ->
                ctx.contentResolver.delete(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id), null, null)
            }
            photos.forEach { it.delete() }
            files.forEach { (name, bytes) ->
                File(ctx.filesDir, name).apply { delete(); bytes?.let { writeBytes(it) } }
            }
            BatchBus.state.value = previousBus
        }
    }
}
