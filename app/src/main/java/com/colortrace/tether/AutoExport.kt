package com.colortrace.tether

import android.content.Context
import android.os.Build
import androidx.core.content.FileProvider
import com.colortrace.poc.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 已解析的独立会话和不可变参数，切换预设不影响已接收照片。 */
internal data class AutoRecipe(
    val name: String, val session: Session, val params: EditorAdjustments, val size: ExportSize,
    val presetJson: String? = null,
) {
    companion object {
        suspend fun load(ctx: Context, entry: PresetStore.Entry, size: ExportSize): AutoRecipe {
            val prepared = EditorSourceLoader.library(EngineBox.repository(ctx), ctx, entry)
            prepared.presetThumb?.recycle()
            return AutoRecipe(entry.name, prepared.session, prepared.initialAdjustments(), size, prepared.source.presetJson)
        }
    }
}

internal data class AutoProgress(
    val pending: Int = 0, val running: String? = null, val saved: Int = 0,
    val failed: Int = 0, val warning: String? = null, val skipped: Int = 0,
    val storageError: Boolean = false,
)

internal object AutoExport {
    data class Result(val name: String, val saved: Boolean, val warning: String? = null)
    val results = kotlinx.coroutines.flow.MutableSharedFlow<Result>(extraBufferCapacity = 8)
    val recipe = MutableStateFlow<AutoRecipe?>(null)
    val progress = MutableStateFlow(AutoProgress())
    private var database: AutoJournal? = null
    @Synchronized fun journal(ctx: Context): AutoJournal = database ?:
        AutoJournal.open(File(ctx.noBackupFilesDir, "auto-export.db")).also { database = it }

    private var worker: AutoQueue? = null
    // 主线程入口，Activity 和前台服务共享同一个消费者。
    fun queue(ctx: Context): AutoQueue {
        val app = ctx.applicationContext
        return worker ?: AutoQueue(app, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            { journal(app) }).also { worker = it }
    }
}

internal suspend fun exportReceived(ctx: Context, file: File, recipe: AutoRecipe,
    outputId: UUID = UUID.randomUUID(), timing: AutoTiming? = null, title: String? = null): String? {
    val repo = EngineBox.repository(ctx)
    val uri = FileProvider.getUriForFile(ctx, "com.colortrace.poc.fileprovider", file)
    val request = SaveRequest.capture(recipe.session, uri, recipe.size, recipe.params)
    val (ex, notice) = renderPhoto(repo, request, onAcquired = { timing?.renderStart() })
    timing?.encodeEnd()
    withContext(Dispatchers.IO) {
        val name = title ?: "CT_AUTO_" + outputId
        if (Build.VERSION.SDK_INT >= 29) {
            check(repo.saveJpegBytes(ex.bytes, name)?.second == true)
        } else {
            val tmp = File.createTempFile("auto-", ".part", ctx.cacheDir)
            try {
                tmp.writeBytes(ex.bytes)
                check(GallerySaver.saveJpeg(ctx, tmp, "$name.jpg"))
            } finally {
                tmp.delete()
            }
        }
    }
    timing?.publishEnd()
    return if (!ex.filmApplied) "胶片效果未完整应用" else notice
}

/** 主线程串行管理状态。接单只等待摘要和数据库，绝不等前一张渲染。 */
internal class AutoQueue(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val journal: () -> AutoJournal,
    private val render: (suspend (File, AutoRecipe, UUID) -> String?)? = null,
    private val lookup: ((UUID) -> String?)? = null,
    var onIdle: () -> Unit = {},
) {
    private val intake = Mutex()
    private val serial = Mutex()
    private val active = mutableSetOf<String>()
    private var progress: AutoProgress
        get() = AutoExport.progress.value
        set(value) { AutoExport.progress.value = value }

    val busy get() = progress.pending > 0
    private fun begin() { progress = progress.copy(pending = progress.pending + 1) }
    private fun end() {
        progress = progress.copy(pending = progress.pending - 1)
        if (!busy) onIdle()
    }

    fun recover(retry: Boolean = false) {
        begin()
        scope.launch {
            try {
                intake.withLock {
                    val (jobs, failed) = withContext(Dispatchers.IO) {
                        val db = journal()
                        if (retry) db.retry()
                        db.waiting() to db.failures()
                    }
                    progress = progress.copy(failed = failed, storageError = false)
                    jobs.forEach { schedule(it, null) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                progress = progress.copy(storageError = true)
            } finally { end() }
        }
    }

    suspend fun receive(file: File, started: Long? = null, camera: String? = null, archive: (() -> Boolean)? = null): Boolean {
        val recipe = AutoExport.recipe.value ?: return false
        if (!GallerySaver.isJpeg(file.name)) return false
        val timing = AutoTiming.start(ctx, started)
        begin()
        TetherStore.retain(file)
        if (archive != null) {
            begin()
            TetherStore.retain(file)
            scope.launch {
                try {
                    val ok = withContext(Dispatchers.IO) { runCatching { archive() }.getOrDefault(false) }
                    if (!ok) TetherBus.gallerySaveFailure.value = android.os.SystemClock.elapsedRealtimeNanos()
                } finally {
                    TetherStore.release(file)
                    end()
                }
            }
        }
        try {
            intake.withLock {
                val job = withContext(Dispatchers.IO) {
                    val hash = if (archive == null && file.name.matches(Regex("Z30_[a-f0-9]{64}\\.jpg")))
                        file.name.substring(4, 68) else file.contentHash()
                    val title = camera?.let {
                        val base = if (file.name.endsWith("_原片.jpg")) file.name.removeSuffix("_原片.jpg")
                            else CaptureNames.stem(it)
                        CaptureNames.availableOutput(ctx, base, recipe.name)
                    }
                    journal().add(file, hash, recipe.freeze(), title)
                }
                if (job != null) schedule(job, recipe, timing)
                else progress = progress.copy(skipped = progress.skipped + 1)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            progress = progress.copy(storageError = true)
            AutoExport.results.tryEmit(AutoExport.Result(recipe.name, false))
        } finally {
            TetherStore.release(file)
            end()
        }
        return true
    }

    private fun schedule(job: AutoJournal.Job, captured: AutoRecipe?,
                         timing: AutoTiming? = AutoTiming.start(ctx)) {
        fun findOutput() = if (lookup == null) publishedOutput(ctx, job.output, job.title)
            else lookup.invoke(job.output)
        if (!active.add(job.hash)) return
        timing?.enqueued(active.size)
        val file = File(TetherStore.dir(ctx), job.source)
        TetherStore.retain(file)
        begin()
        scope.launch {
            try {
                serial.withLock {
                    var name = captured?.name.orEmpty()
                    try {
                        val existing = withContext(Dispatchers.IO) { findOutput() }
                        var warning: String? = null
                        val uri = existing ?: run {
                            require(file.name == job.source)
                            val recipe = captured ?: withContext(Dispatchers.IO) {
                                check(file.contentHash() == job.hash)
                                restoreRecipe(ctx, journal().snapshot(job))
                            }
                            name = recipe.name
                            progress = progress.copy(running = name)
                            warning = if (render != null) render(file, recipe, job.output)
                                else exportReceived(ctx, file, recipe, job.output, timing, job.title)
                            withContext(Dispatchers.IO) { checkNotNull(findOutput()) }
                        }
                        withContext(Dispatchers.IO) {
                            journal().complete(job, uri)
                            timing?.report(ctx)
                        }
                        AutoExport.results.tryEmit(AutoExport.Result(name, true, warning))
                        progress = progress.copy(saved = progress.saved + 1, warning = warning ?: progress.warning)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        com.colortrace.DebugLog.e("自动出片失败 " + e.javaClass.simpleName)
                        AutoExport.results.tryEmit(AutoExport.Result(name, false))
                        intake.withLock {
                            try {
                                val failed = withContext(Dispatchers.IO) {
                                    journal().fail(job)
                                    journal().failures()
                                }
                                progress = progress.copy(failed = failed)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                progress = progress.copy(storageError = true)
                            }
                        }
                    } finally { progress = progress.copy(running = null) }
                }
            } finally {
                TetherStore.release(file)
                active.remove(job.hash)
                end()
            }
        }
    }
}

internal fun File.contentHash() = digest(inputStream()).joinToString("") { "%02x".format(it) }
