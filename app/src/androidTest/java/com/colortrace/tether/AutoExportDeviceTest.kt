package com.colortrace.tether

import android.content.ContentUris
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore.Images.Media
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.poc.*
import kotlinx.coroutines.*
import org.junit.Test
import java.io.File
import java.util.UUID

/** 显式指定已有联机照片序号才运行。只移除本次 UUID 对应的临时相册成品。 */
class AutoExportDeviceTest {
    @Test fun fullSize() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val index = args.getString("autoPhoto")?.toInt() ?: return@runBlocking
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val resolver = ctx.contentResolver
        val file = TetherStore.dir(ctx).listFiles()!!.filter { GallerySaver.isJpeg(it.name) }
            .sortedByDescending { it.lastModified() }[index]
        val source = digest(file.inputStream())
        val group = args.getString("autoGroup") ?: "np3"
        val entry = PresetStore.list(ctx).first { it.group == group }
        val recipe = AutoRecipe.load(ctx, entry, ExportSize.ORIGINAL)
        val recover = args.getString("restore") == "yes"
        val path = File(ctx.cacheDir, "auto-probe-${UUID.randomUUID()}.db")
        val id = if (recover) AutoJournal.open(path).use { db ->
            checkNotNull(db.add(file, file.contentHash(), recipe.freeze())).output
        } else UUID.randomUUID()
        val db = if (recover) AutoJournal.open(path) else AutoJournal.memory { id }
        fun output() = resolver.query(Media.EXTERNAL_CONTENT_URI, arrayOf(Media._ID),
            "_display_name=?", arrayOf("CT_AUTO_$id.jpg"), null)!!.use {
            check(it.count <= 1)
            if (it.moveToNext()) ContentUris.withAppendedId(Media.EXTERNAL_CONTENT_URI, it.getLong(0))
            else null
        }
        fun now() = SystemClock.elapsedRealtime()
        check(output() == null)
        val done = CompletableDeferred<Unit>()
        try {
            val start = now()
            withContext(Dispatchers.Main) {
                AutoExport.recipe.value = if (recover) null else recipe
                val queue = AutoQueue(ctx, this, { db }, onIdle = { done.complete(Unit) })
                if (recover) queue.recover() else check(queue.receive(file))
                withTimeout(90000) { done.await() }
            }
            val ms = now() - start
            val peak = File("/proc/self/status").readLines().first { it.startsWith("VmHWM:") }
            check(AutoExport.progress.value.saved == 1)
            val uri = checkNotNull(output())
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
            val actual = digest(resolver.openInputStream(uri)!!)
            check(source.contentEquals(digest(file.inputStream())))
            val repo = EngineBox.repository(ctx)
            val manual = EditorSourceLoader.library(repo, ctx, entry)
            val src = FileProvider.getUriForFile(ctx, "com.colortrace.poc.fileprovider", file)
            val reference = renderPhoto(repo, SaveRequest.capture(manual.session, src,
                ExportSize.ORIGINAL, manual.initialAdjustments())).first
            check(reference.w == bounds.outWidth && reference.h == bounds.outHeight)
            check(actual.contentEquals(digest(reference.bytes.inputStream())))
            check(!actual.contentEquals(source))
            ins.sendStatus(0, Bundle().apply {
                putString("stream", " auto recovery=$recover $group #$index ${reference.w}x${reference.h} ${ms}ms $peak matched ")
            })
        } finally {
            db.close()
            if (recover) android.database.sqlite.SQLiteDatabase.deleteDatabase(path)
            AutoExport.recipe.value = null
            AutoExport.progress.value = AutoProgress()
            output()?.let { check(resolver.delete(it, null, null) == 1) }
        }
        Unit
    }
}
