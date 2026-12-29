package com.colortrace.poc

import android.graphics.Bitmap
import com.colortrace.engine.FilmLayer
import com.colortrace.engine.FineMasks
import com.colortrace.engine.SkinSmoothing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun PreparedSource.initialAdjustments() = EditorAdjustments(
    EditorDefaults.strength(session.methodId), adoptProtect(session, ProtectMode.OFF),
    EditorDefaults.PROTECT_STRENGTH, develop?.enabled == true, develop?.values.orEmpty(),
    FilmLayer.DEFAULTS, np3, develop?.curve,
).frozen()

/** 单张保存、颗粒校样和联机出片共用同一条导出路径。 */
internal suspend fun renderPhoto(
    repo: EngineRepository, request: SaveRequest, masks: FineMasks? = null,
    onAcquired: () -> Unit = {},
    progress: (Int, Int) -> Unit = { _, _ -> },
): Pair<TiledPipeline.JpegExport, String?> = EngineBox.exportLock.withLock {
    onAcquired()
    val p = request.adjustments
    var full: Bitmap? = null
    try {
        val smoothing = masks?.let { SkinSmoothing(it, SkinSmoothing.amount(p.develop)) }
            ?: withContext(EngineBox.engineDispatcher) { repo.exportSmoothing(request.uri, p.develop) }
        withContext(Dispatchers.IO) { full = repo.decodeForExport(request.uri, request.size.shortSide) }
        val jpeg = withContext(EngineBox.engineDispatcher) {
            TiledPipeline(request.session.model, repo.selfieNet).processToJpeg(
                full!!, p.mode, p.strength, p.develop, p.protectStrength,
                film = FilmLayer.normalize(p.filmValues), np3 = p.np3, np3Strength = p.strength,
                devCurve = p.activeCurve, smoothing = smoothing, onProgress = progress)
        }
        jpeg to smoothing?.notice
    } finally {
        full?.takeUnless { it.isRecycled }?.recycle()
    }
}
