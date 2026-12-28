package com.colortrace.poc.ui

import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.colortrace.engine.FilmLayer
import com.colortrace.engine.GrainLevels
import com.colortrace.poc.ExportSize
import com.colortrace.poc.TiledPipeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
private fun ChoiceRow(labels: List<String>, selected: Int?, enabled: Boolean, pick: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        labels.forEachIndexed { i, label ->
            val active = selected == i
            val colors = MaterialTheme.colorScheme
            Surface(
                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                    .selectable(active, enabled, Role.RadioButton) { if (!active) pick(i) },
                color = if (active) colors.primary else colors.surfaceContainerHighest,
                shape = MaterialTheme.shapes.medium,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(label, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
internal fun GrainControls(
    values: Map<String, Float>, enabled: Boolean, advanced: Boolean, toggle: () -> Unit,
    size: ExportSize, onSize: (ExportSize) -> Unit, canProof: Boolean, proof: () -> Unit,
    change: (Map<String, Float>) -> Unit
) {
    val style = FilmLayer.grainStyle(values["grain_style"])
    val level = GrainLevels.selected(values)
    val last = GrainLevels.last(values)
    ChoiceRow(FilmLayer.grainStyles, style, enabled) { change(GrainLevels.switchStyle(values, it)) }
    if (style == 3) Text("黑白颗粒保留照片色彩", style = MaterialTheme.typography.bodySmall)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("强度", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.weight(1f))
        Text(level?.let { "$it 档 · ${GrainLevels.labels[it-1]}" } ?: "自定义",
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
        TextButton(onClick = toggle) { Text(if (advanced) "收起调节" else "高级调节") }
    }
    ChoiceRow((1..6).map { it.toString() }, level?.minus(1), enabled) {
        change(GrainLevels.preset(style, it+1))
    }
    if (advanced && level == null) {
        TextButton(onClick = { change(GrainLevels.preset(style, last)) }, enabled = enabled) {
            Text("恢复第 $last 档 · ${GrainLevels.labels[last-1]}")
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("预览基准", style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.weight(1f))
        TextButton(enabled = enabled && canProof, onClick = proof) { Text("100% 查看成片") }
    }
    ChoiceRow(listOf("原始尺寸", "短边 ${ExportSize.SOCIAL.shortSide}"), size.ordinal, enabled) {
        onSize(ExportSize.entries[it])
    }
}

/** 与保存相同的 JPEG 字节。只解码概览和当前窗口，不解码全尺寸第二幅图。 */
@Composable
internal fun GrainProofDialog(proof: TiledPipeline.JpegExport, dismiss: () -> Unit) {
    var point by remember(proof) { mutableStateOf(Offset(.5f, .5f)) }
    val small by produceState<ImageBitmap?>(null, proof) {
        value = withContext(Dispatchers.Default) {
            val options = BitmapFactory.Options().apply {
                inSampleSize = 1
                while (maxOf(proof.w, proof.h) / inSampleSize > 768) inSampleSize *= 2
            }
            BitmapFactory.decodeByteArray(proof.bytes, 0, proof.bytes.size, options)?.asImageBitmap()
        }
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text("成片局部 · 100%") },
        confirmButton = { TextButton(onClick = dismiss) { Text("完成") } },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("${proof.w} × ${proof.h}  ·  点按小图选择位置")
                val ratio = proof.w.toFloat() / proof.h
                val thumb = small
                Box(Modifier.padding(vertical = 8.dp).heightIn(max = 128.dp).aspectRatio(ratio)
                    .pointerInput(proof) {
                        detectTapGestures { point = Offset(it.x / size.width, it.y / size.height) }
                    }) {
                    if (thumb != null) Image(thumb, "选择查看区域", Modifier.fillMaxSize(),
                        contentScale = ContentScale.FillBounds)
                    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                        val center = Offset(point.x * size.width, point.y * size.height)
                        drawCircle(androidx.compose.ui.graphics.Color.Black, 7.dp.toPx(), center, style = Stroke(3.dp.toPx()))
                        drawCircle(androidx.compose.ui.graphics.Color.White, 7.dp.toPx(), center, style = Stroke(1.5.dp.toPx()))
                    }
                }
                BoxWithConstraints(Modifier.fillMaxWidth().heightIn(max = 240.dp).aspectRatio(1.1f),
                    contentAlignment = Alignment.Center) {
                    val w = minOf(proof.w, constraints.maxWidth).coerceAtLeast(1)
                    val h = minOf(proof.h, constraints.maxHeight).coerceAtLeast(1)
                    val x = (point.x * proof.w - w / 2).toInt().coerceIn(0, proof.w-w)
                    val y = (point.y * proof.h - h / 2).toInt().coerceIn(0, proof.h-h)
                    val crop by produceState<ImageBitmap?>(null, proof, x, y, w, h) {
                        value = withContext(Dispatchers.Default) {
                            @Suppress("DEPRECATION")
                            val decoder = BitmapRegionDecoder.newInstance(proof.bytes, 0, proof.bytes.size, false)
                            try { decoder?.decodeRegion(Rect(x,y,x+w,y+h), null)?.asImageBitmap() }
                            finally { decoder?.recycle() }
                        }
                    }
                    crop?.let { Image(it, "成片原像素", Modifier.fillMaxSize(), contentScale = ContentScale.None) }
                }
            }
        })
}
