package com.colortrace.poc

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.mutableStateMapOf
import com.colortrace.engine.DevelopSpec
import com.colortrace.engine.FilmLayer
import com.colortrace.engine.np3.Np3Recipe
import com.colortrace.engine.np3.Np3ToneCurvePoint

/** 新建来源/切换方法的滑块初值；恢复会话与撤销使用各自保存的参数。 */
internal object EditorDefaults {
    const val PROTECT_STRENGTH = 0.5f
    fun strength(method: String): Float = if (method == "encoder") 0.65f else 0.5f
}

/** 任务只结束自己的令牌，预览完成不会清掉仍在运行的保存/来源任务。主线程使用。 */
internal class UiOperations {
    enum class Kind(val priority: Int) { Render(0), Migration(1), Decode(2), Library(3), Source(4), Save(5) }
    private data class Task(val kind: Kind, val text: String)
    private val tasks = mutableStateMapOf<Long, Task>()
    private var sequence = 0L
    val busy: Boolean get() = tasks.isNotEmpty()
    val changingSource: Boolean get() = tasks.values.any { it.kind == Kind.Source }
    fun has(kind: Kind): Boolean = tasks.values.any { it.kind == kind }
    val text: String get() = tasks.values.maxByOrNull { it.kind.priority }?.text.orEmpty()
    fun begin(kind: Kind, text: String): Long = (++sequence).also { tasks[it] = Task(kind, text) }
    fun finish(token: Long) { tasks.remove(token) }
    fun progress(token: Long, text: String) {
        tasks[token]?.let { tasks[token] = it.copy(text = text) }
    }
}

/** 一次渲染/保存的不可变参数；引擎线程不逐项读取正在变化的 Compose 状态。 */
internal data class EditorAdjustments(
    val strength: Float,
    val mode: ProtectMode,
    val protectStrength: Float,
    val developEnabled: Boolean,
    val devValues: Map<String, Float>,
    val filmValues: Map<String, Float>,
    val np3: Np3Recipe?,
    val curve: List<Np3ToneCurvePoint>?,
) {
    val develop: Map<String, Float>? get() = devValues.takeIf {
        developEnabled && !DevelopSpec.isIdentity(it)
    }
    val film: Map<String, Float>? get() = filmValues.takeIf(FilmLayer::active)
    val activeCurve: List<Np3ToneCurvePoint>? get() = curve.takeIf { developEnabled }
    fun frozen() = copy(devValues = devValues.toMap(), filmValues = filmValues.toMap(), curve = curve?.toList())
}

internal data class PreviewRenderRequest(
    val session: Session,
    val bitmap: Bitmap,
    val migration: TiledPipeline.Migration,
    val adjustments: EditorAdjustments,
    val grainTarget: Pair<Int, Int> = bitmap.width to bitmap.height,
    val masks: com.colortrace.engine.FineMasks? = null,
)

internal class SaveRequest private constructor(
    val session: Session,
    val uri: Uri,
    val size: ExportSize,
    val adjustments: EditorAdjustments,
) {
    companion object {
        fun capture(session: Session, uri: Uri, size: ExportSize, adjustments: EditorAdjustments) =
            SaveRequest(session, uri, size, adjustments.frozen())
    }
}

/** 导入结果明确区分重复与解码失败。 */
internal fun photoImportMessage(added: Int, failed: Int, duplicates: Int): String = when {
    failed > 0 -> "已加入 $added 张，另有 $failed 张照片无法读取" +
        if (duplicates > 0) "（$duplicates 张已在列表中）" else ""
    added > 0 -> "已加入 $added 张照片" + if (duplicates > 0) "（$duplicates 张已在列表中）" else ""
    else -> "所选照片已在列表中"
}
