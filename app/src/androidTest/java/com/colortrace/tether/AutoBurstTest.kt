package com.colortrace.tether

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.colortrace.engine.np3.Np3Recipe
import com.colortrace.poc.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Test

/** 通过显式参数在独立数据库制造积压。仅删除本次生成的测试文件与 UUID 成品。 */
class AutoBurstTest {
    @Test fun backlog() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val count = args.getString("burst")?.toInt() ?: return@runBlocking
        require(count in 2..20)
        val real = args.getString("inputs") == "tether"
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val dir = TetherStore.dir(ctx).apply { mkdirs() }
        val tmp = mutableListOf<File>()
        val jobs = mutableListOf<AutoJournal.Job>()
        val path = File(ctx.cacheDir, "burst-${UUID.randomUUID()}.db")
        val recipe = if (real) {
            val entry = PresetStore.list(ctx).first { it.group == "np3" }
            AutoRecipe.load(ctx, entry, ExportSize.ORIGINAL)
        } else {
            val prepared = PreparedSource(EngineBox.repository(ctx).np3Session(), EditSource(),
                np3 = Np3Recipe("Burst", contrast = 32))
            AutoRecipe("Burst", prepared.session, prepared.initialAdjustments(), ExportSize.ORIGINAL)
        }
        try {
            val files = if (real) {
                dir.listFiles().orEmpty().filter { GallerySaver.isJpeg(it.name) }
                    .sortedByDescending { it.lastModified() }.take(count)
            } else {
                val bitmap = Bitmap.createBitmap(5568, 3712, Bitmap.Config.ARGB_8888)
                try {
                    List(count) { i ->
                        val paint = Paint().apply {
                            shader = LinearGradient(0f, 0f, 5568f, 3712f, 0xff306699.toInt() + i * 5,
                                0xffeeddaa.toInt(), Shader.TileMode.CLAMP)
                        }
                        Canvas(bitmap).drawPaint(paint)
                        File.createTempFile("burst-", ".jpg", dir).also { f ->
                            tmp.add(f)
                            f.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, it)) }
                        }
                    }
                } finally { bitmap.recycle() }
            }
            require(files.size == count)
            AutoJournal.open(path).use { db ->
                files.forEach { file ->
                    jobs.add(checkNotNull(db.add(file, file.contentHash(), recipe.freeze())))
                }
            }
            val done = CompletableDeferred<Unit>()
            AutoJournal.open(path).use { db ->
                val start = SystemClock.elapsedRealtime()
                withContext(Dispatchers.Main) {
                    val queue = AutoQueue(ctx, this, { db }, onIdle = { done.complete(Unit) })
                    queue.recover()
                    withTimeout(600000) { done.await() }
                }
                val ms = SystemClock.elapsedRealtime() - start
                check(db.protectedNames().isEmpty() && db.failures() == 0)
                check(AutoExport.progress.value == AutoProgress(saved = count))
                val hashes = jobs.map { job ->
                    check(File(dir, job.source).contentHash() == job.hash)
                    val uri = Uri.parse(checkNotNull(publishedOutput(ctx, job.output)))
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, opts) }
                    check(setOf(opts.outWidth, opts.outHeight) == setOf(5568, 3712))
                    digest(ctx.contentResolver.openInputStream(uri)!!).toList()
                }
                check(hashes.distinct().size == count)
                ins.sendStatus(0, Bundle().apply {
                    putString("stream", " burst count=$count elapsedMs=$ms unique=${hashes.distinct().size} ")
                })
            }
        } finally {
            AutoExport.progress.value = AutoProgress()
            tmp.forEach { it.delete() }
            SQLiteDatabase.deleteDatabase(path)
            jobs.forEach { job ->
                publishedOutput(ctx, job.output)?.let {
                    ctx.contentResolver.delete(Uri.parse(it), null, null)
                }
            }
        }
        Unit
    }
}
