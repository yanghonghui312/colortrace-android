package com.colortrace.tether

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.colortrace.poc.ExportSize
import com.colortrace.poc.PresetStore
import com.colortrace.poc.ui.SettingRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun AutoExportControls() {
    val ctx = LocalContext.current.applicationContext
    val prefs = remember { ctx.getSharedPreferences("auto_export", Context.MODE_PRIVATE) }
    val recipe by AutoExport.recipe.collectAsState()
    val progress by AutoExport.progress.collectAsState()
    var choosing by remember { mutableStateOf(false) }
    SettingRow(
        title = "自动套用预设并保存",
        subtitle = if (recipe == null) "保留原片，另存成品。断开后自动关闭" else "已开启，原片和成品分别保存",
        checked = recipe != null,
        onCheckedChange = { if (it) choosing = true else AutoExport.recipe.value = null },
    )
    recipe?.let {
        OutlinedButton(onClick = { choosing = true }, modifier = Modifier.fillMaxWidth()) {
            val method = when (it.session.methodKind) {
                "np3" -> "云创"
                "lab_stats" -> "统计追色"
                "ot_linear" -> "OT 追色"
                else -> "编码器追色"
            }
            Text(it.name + " · " + method + " · " + it.size.label + "  ›")
        }
    }
    val p = progress
    if (p.saved + p.failed + p.pending + p.skipped > 0 || p.storageError) {
        Text("已出片 ${p.saved} 张 · 待完成 ${p.pending} 张" +
            (p.running?.let { " · 正在处理「$it」" } ?: ""), style = MaterialTheme.typography.bodySmall)
        if (p.skipped > 0) Text("重复收图已跳过 ${p.skipped} 张")
        if (p.storageError) Text("队列读写失败。请检查空间，未登记的照片需手动导出。", color = MaterialTheme.colorScheme.error)
        if (p.failed > 0) Text("${p.failed} 张出片失败，重试将使用收图时的预设",
            color = MaterialTheme.colorScheme.error)
        if (p.failed > 0 || p.storageError) {
            TextButton(enabled = p.pending == 0, onClick = { AutoExport.queue(ctx).recover(retry = true) }) {
                Text("检查队列并重试")
            }
        }
        p.warning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    Spacer(Modifier.height(12.dp))
    if (!choosing) return

    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<PresetStore.Entry>?>(null) }
    var selected by remember { mutableStateOf(prefs.getString("preset", null)) }
    var size by remember { mutableStateOf(recipe?.size ?: if (prefs.getInt("side", 0) == 1920)
        ExportSize.SOCIAL else ExportSize.ORIGINAL) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entries = withContext(Dispatchers.IO) { PresetStore.list(ctx) } }
    val entry = entries?.find { it.id == selected }
    AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text("选择出片预设") },
        text = {
            Column {
                Text("仅用于之后收到的 JPEG，不改变当前编辑。")
                Row {
                    ExportSize.entries.forEach { item ->
                        FilterChip(selected = size == item, onClick = { size = item },
                            enabled = !loading, label = { Text(if (item.shortSide == 0) "原始尺寸" else "短边 1920") })
                        Spacer(Modifier.width(8.dp))
                    }
                }
                if (entries == null) Text("正在读取预设…")
                else if (entries.isNullOrEmpty()) Text("请先在调色页保存或导入预设。")
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    items(entries.orEmpty(), key = { it.id }) { item ->
                        Row(Modifier.fillMaxWidth().clickable(enabled = !loading) {
                            selected = item.id
                            error = false
                        }.padding(vertical = 12.dp)) {
                            RadioButton(selected == item.id, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Text(item.name + if (item.group == "np3") " · 云创" else " · 追色")
                        }
                    }
                }
                if (error) Text("无法读取该预设，原设置未变", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = entry != null && !loading, onClick = {
                val chosen = entry ?: return@TextButton
                loading = true
                scope.launch {
                    try {
                        val next = AutoRecipe.load(ctx, chosen, size)
                        prefs.edit().putString("preset", chosen.id).putInt("side", size.shortSide).apply()
                        AutoExport.recipe.value = next
                        choosing = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        error = true
                    } finally {
                        loading = false
                    }
                }
            }) { Text(if (loading) "准备中…" else if (recipe == null) "开启" else "应用") }
        },
        dismissButton = { TextButton(onClick = { choosing = false }) { Text("取消") } },
    )
}
