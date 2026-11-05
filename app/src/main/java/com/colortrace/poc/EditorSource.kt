package com.colortrace.poc

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.colortrace.engine.DevelopSpec
import com.colortrace.engine.np3.Np3Codec
import com.colortrace.engine.np3.Np3CurveEdit
import com.colortrace.engine.np3.Np3Recipe
import com.colortrace.engine.np3.Np3ToneCurvePoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class PresetDevelop(
    val enabled: Boolean,
    val values: Map<String, Float>,
    val curve: List<Np3ToneCurvePoint>?,
) {
    companion object {
        fun fromJson(dev: JSONObject) = PresetDevelop(
            dev.optBoolean("developEnabled", false),
            DevelopSpec.clamp(buildMap {
                dev.optJSONObject("devValues")?.let { values ->
                    for (key in values.keys()) put(key, values.getDouble(key).toFloat())
                }
            }),
            dev.optJSONArray("devCurvePts")?.let { a ->
                Np3CurveEdit.sanitize((0 until a.length()).mapNotNull { i ->
                    a.optJSONArray(i)?.takeIf { it.length() >= 2 }?.let {
                        Np3ToneCurvePoint(it.optInt(0), it.optInt(1))
                    }
                }).takeIf { it.size >= 2 }
            },
        )
    }
}

/** 准备阶段不改 UI；所有可能失败的读取/解析完成后才一次提交。 */
internal data class PreparedSource(
    val session: Session,
    val source: EditSource,
    val sampleThumb: ByteArray? = null,
    val presetThumb: Bitmap? = null,
    val np3: Np3Recipe? = null,
    val develop: PresetDevelop? = null,
)

internal object EditorSourceLoader {
    suspend fun library(
        repo: EngineRepository, ctx: Context, entry: PresetStore.Entry,
        io: CoroutineDispatcher = Dispatchers.IO, engine: CoroutineDispatcher = EngineBox.engineDispatcher,
    ): PreparedSource {
        val bundle = withContext(io) {
            PresetStore.load(ctx, entry.id) ?: throw IllegalArgumentException("预设条目不存在或已损坏")
        }
        val methods = bundle.getJSONObject("methods")
        if (methods.length() == 1 && methods.has("np3")) {
            val recipe = withContext(io) { Np3Codec.fromJson(methods.getJSONObject("np3")) }
            val session = withContext(engine) { repo.np3Session() }
            return PreparedSource(session, EditSource(np3Json = Np3Codec.toJson(recipe).toString(),
                presetId = entry.id, sourceName = "NP3 · ${recipe.name}"), np3 = recipe)
        }
        val data = withContext(io) {
            val variants = linkedMapOf<String, String>()
            for (kind in methods.keys()) {
                if (kind !in setOf("encoder", "lab_stats", "ot_linear", "region")) continue
                methods.optJSONObject(kind)?.let { variants[methodIdOfKind(kind)] = it.toString() }
            }
            require(variants.isNotEmpty()) { "预设没有可用的方法档" }
            val json = variants["encoder"] ?: variants.values.first()
            Triple(json, variants.toMap(), bundle.optJSONObject("dev")?.let(PresetDevelop::fromJson))
        }
        val thumb = withContext(io) { PresetStore.thumbBitmap(bundle) }
        val session = withContext(engine) { repo.loadPreset(data.first, data.second) }
        return PreparedSource(session, EditSource(presetJson = data.first,
            presetId = entry.id, sourceName = entry.name, variants = data.second),
            presetThumb = thumb, develop = data.third)
    }

    suspend fun sample(
        repo: EngineRepository, uri: String, method: String, region: Boolean,
        io: CoroutineDispatcher = Dispatchers.IO, engine: CoroutineDispatcher = EngineBox.engineDispatcher,
    ): PreparedSource {
        val bitmap = withContext(io) { repo.decodeCapped(Uri.parse(uri), EngineRepository.PROC_MAX) }
        try {
            val thumb = withContext(io) { PresetStore.encodeThumbPng(bitmap) }
            val session = withContext(engine) { repo.fitSample(bitmap, method, region) }
            return PreparedSource(session, EditSource(sampleUri = uri, method = session.methodId,
                region = session.isRegion), sampleThumb = thumb)
        } finally {
            bitmap.recycle()
        }
    }

    suspend fun restore(
        repo: EngineRepository, ctx: Context, source: EditSource,
        io: CoroutineDispatcher = Dispatchers.IO, engine: CoroutineDispatcher = EngineBox.engineDispatcher,
    ): PreparedSource = when {
        source.identity -> PreparedSource(withContext(engine) { repo.identitySession() }, source)
        source.np3Json != null -> {
            val recipe = withContext(io) { Np3Codec.fromJson(JSONObject(source.np3Json)) }
            PreparedSource(withContext(engine) { repo.np3Session() }, source, np3 = recipe)
        }
        source.presetJson != null -> {
            val variants = source.variants.ifEmpty { SessionRestore.variantsOf(ctx, source.presetId, io) }
            val thumb = withContext(io) { source.presetId?.let { PresetStore.thumbBitmap(ctx, it) } }
            val session = withContext(engine) { repo.loadPreset(source.presetJson, variants) }
            PreparedSource(session, source.copy(variants = variants), presetThumb = thumb)
        }
        source.sampleUri != null -> sample(repo, source.sampleUri, source.method ?: "encoder", source.region, io, engine)
        else -> throw IllegalArgumentException("历史记录没有可恢复的来源")
    }
}
