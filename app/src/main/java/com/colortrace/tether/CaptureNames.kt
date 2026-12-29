package com.colortrace.tether

import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore.Images.Media
import java.io.File

/** 文件名只作展示。内容摘要、任务 UUID 仍用于内部去重和恢复。 */
internal object CaptureNames {
    private val invalid = Regex("""[^\p{L}\p{N}_-]+""")
    private fun clean(text: String, fallback: String) = text.trim().replace(invalid, "_")
        .take(32).trim('_', '-').ifBlank { fallback }

    fun stem(camera: String) = clean(camera.substringBeforeLast('.'), "CT")
    fun original(base: String) = "${base}_原片.jpg"
    fun output(base: String, preset: String): String {
        val label = clean(preset, "成品").takeUnless { it == "原片" } ?: "成品"
        return "${base}_$label"
    }

    @Suppress("DEPRECATION")
    private fun exists(ctx: Context, name: String): Boolean {
        if (Build.VERSION.SDK_INT < 29)
            return File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "Colortrace/$name").exists()
        return ctx.contentResolver.query(Media.EXTERNAL_CONTENT_URI, arrayOf(Media._ID),
            "_display_name=?", arrayOf(name), null)?.use { it.moveToFirst() } == true
    }

    fun next(ctx: Context, camera: String, preset: String?): String {
        val stem = stem(camera)
        var suffix = 1
        while (true) {
            val base = if (suffix == 1) stem else "${stem}_$suffix"
            val raw = original(base)
            if (!File(TetherStore.dir(ctx), raw).exists() && !exists(ctx, raw) &&
                (preset == null || !exists(ctx, output(base, preset) + ".jpg"))) return raw
            suffix++
        }
    }

    fun availableOutput(ctx: Context, base: String, preset: String): String {
        val name = output(base, preset)
        var candidate = name
        var i = 2
        while (AutoExport.journal(ctx).reserves(candidate) || exists(ctx, "$candidate.jpg")) candidate = "${name}_${i++}"
        return candidate
    }
}
