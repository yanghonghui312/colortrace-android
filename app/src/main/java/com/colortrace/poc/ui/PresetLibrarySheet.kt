package com.colortrace.poc.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.colortrace.poc.PresetStore
import com.colortrace.poc.methodLabelOf
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 预设库面板（P2.14）：列表 / 应用 / 删除 + 「从文件导入」。
 * P2.17：导入/导出统一在库里——每条目加**导出按钮**（SAF 存为 bundle JSON，
 * 含全部档 + 样片缩略图），「从文件导入」升级为识别 bundle/单档预设两种格式。
 *
 * 存储与格式见 [PresetStore]：一个条目可含多档（同一张样片 fit 出的 encoder/
 * reinhard/ot…），应用时取默认档（encoder 优先，其次按名字典序）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PresetLibrarySheet(
    entries: List<PresetStore.Entry>,
    busy: Boolean = false,
    busyText: String = "",
    message: UiMessage? = null,
    onDismissMessage: () -> Unit = {},
    onApply: (PresetStore.Entry) -> Unit,
    onDelete: (PresetStore.Entry) -> Unit,
    onExport: (PresetStore.Entry) -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current.applicationContext
    val thumbnails = remember(context) { PresetThumbnailCache(context) }
    // 删除二次确认（2026-10-21 UI 评审 P0-4）：此前点垃圾桶**即时永久删除**，
    // 误触即丢预设（桌面端要重新 fit 才能找回）。现在先弹确认。
    var pendingDelete by remember { mutableStateOf<PresetStore.Entry?>(null) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding()
                // ⚠ 2026-10-21 回滚：这里曾加 animateContentSize，结果"全部 → 云创预设"
                // 会**闪一下编辑页的来源行**——ModalBottomSheet 自己就在做高度/位置的
                // 布局动画，再套一层尺寸动画，测量会在中途给出一个偏矮的高度，
                // 弹层瞬间没盖住下面那一行。列表的过渡交给 animateItem() 就够。
                .padding(horizontal = 20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("预设库", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onImport, enabled = !busy) { Text("从文件导入") }
            }
            if (busy) InfoLine(busyText.ifEmpty { "正在处理…" }, Modifier.padding(vertical = 8.dp))
            message?.let { m ->
                if (m.level == MessageLevel.Error || m.level == MessageLevel.Warning)
                    MessageBar(m, Modifier.padding(vertical = 8.dp), actionLabel = "知道了", onAction = onDismissMessage)
                else InfoLine(m.text, Modifier.padding(vertical = 4.dp))
            }

            if (entries.isEmpty()) {
                EmptyState(
                    title = "预设库还是空的",
                    description = "用参考图追色后点「存入预设库」，也可以直接从文件导入。",
                    actionLabel = "从文件导入",
                    onAction = if (busy) null else onImport,
                )
            } else {
                // 分类页签（M12c）：全部 / 追色 / 云创预设——group 是派生属性，
                // 过滤零存储成本。2026-10-21 收敛：FilterChip → PillTabs（与其它页签同款）
                var filter by remember { mutableStateOf("all") }
                val filters = listOf("all" to "全部", "transfer" to "追色", "np3" to "云创预设")
                PillTabs(
                    items = filters.map { it.second },
                    selectedIndex = filters.indexOfFirst { it.first == filter }
                        .coerceAtLeast(0),
                    onSelect = { filter = filters[it].first },
                )
                val shown = remember(entries, filter) { when (filter) {
                    "np3" -> entries.filter { it.group == "np3" }
                    "transfer" -> entries.filter { it.group == "transfer" }
                    else -> entries
                } }
                if (shown.isEmpty()) {
                    EmptyState(
                        title = if (filter == "np3") "还没有云创预设" else "该分类下暂无预设",
                        description = if (filter == "np3") "从文件导入 .np3 文件后出现在这里。"
                                      else "换一个分类看看，或从文件导入。",
                        actionLabel = "从文件导入",
                        onAction = if (busy) null else onImport,
                    )
                } else {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(shown, key = { it.id }) { e ->
                        val createdLabel = remember(e.created) { formatCreated(e.created) }
                        var thumbnail by remember(e.id, e.created) { mutableStateOf<ImageBitmap?>(null) }
                        LaunchedEffect(e.id, e.created) {
                            thumbnail = withContext(Dispatchers.IO) { thumbnails.get(e)?.asImageBitmap() }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Start,
                            modifier = Modifier.fillMaxWidth()
                                // 分类切换时条目增删/位移走 300ms，不再"整块换掉"
                                .animateItem()
                                .clickable(enabled = !busy) { onApply(e) }
                                .padding(vertical = 8.dp),
                        ) {
                            Box(
                                Modifier.size(48.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        if (e.group == "np3")
                                            MaterialTheme.colorScheme.secondaryContainer
                                        else MaterialTheme.colorScheme.surfaceContainerHighest),
                                contentAlignment = Alignment.Center,
                            ) {
                                val t = thumbnail
                                if (t != null) {
                                    Image(t, contentDescription = null,
                                          modifier = Modifier.fillMaxSize(),
                                          contentScale = ContentScale.Crop)
                                } else {
                                    // 统计类预设不含图像（只有统计量）——用档位占位；
                                    // NP3 条目无缩略图时以此作徽标
                                    Text(
                                        e.methods.firstOrNull()
                                            ?.let { methodLabelOf(it) } ?: "预设",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(e.name, style = MaterialTheme.typography.bodyLarge,
                                     maxLines = 1, overflow = TextOverflow.Ellipsis)
                                // 档名与日期**分成两行**：三档并列 + 日期挤在一行会在词中间
                                // 折行（实测"影调保 / 真"），拆开后两行各自完整、左对齐。
                                Text(
                                    e.methods.joinToString(" · ") { methodLabelOf(it) },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                                Text(
                                    createdLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                            IconButton(onClick = { onExport(e) }, enabled = !busy) {
                                Icon(Icons.Filled.Share, contentDescription = "导出预设")
                            }
                            IconButton(onClick = { pendingDelete = e }, enabled = !busy) {
                                Icon(Icons.Filled.Delete, contentDescription = "删除预设")
                            }
                        }
                    }
                }
                }
            }
            Spacer(Modifier.height(16.dp))
        }

        // 删除确认：不可撤销的破坏性操作必须先问一句（导出到文件的副本不受影响，
        // 文案里点明，否则用户会以为整个预设"没了"）。
        pendingDelete?.let { e ->
            AlertDialog(
                onDismissRequest = { pendingDelete = null },
                title = { Text("删除预设？") },
                text = {
                    Text("「${e.name}」删除后无法恢复。" +
                            "已导出的预设不受影响。",
                         style = MaterialTheme.typography.bodyMedium)
                },
                confirmButton = {
                    TextButton(enabled = !busy, onClick = {
                        pendingDelete = null
                        onDelete(e)
                    }) {
                        Text("删除", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDelete = null }) { Text("取消") }
                },
            )
        }
    }
}

private fun formatCreated(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
