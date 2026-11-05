@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.colortrace.poc.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * 历史记录跳转面板（M14a，PixCake 式「历史记录」+ LR/PS 同构交互）：
 * 贴底 ModalBottomSheet（与 CurveSheet 同款惯例——scrim 全透明，点行后
 * 对着照片看效果，可连续点行对比）；时间序列表（最新在底部，PS 惯例），
 * 每行 `#N + 步骤文案`；**当前行高亮不可点、cursor 之后的行降透明度**
 * （"继续编辑将丢弃这些步骤"的视觉提示，Photoshop 同款语义——
 * 跳转后继续编辑 = push 截断 redo 分支，EditHistory 既有行为）。
 *
 * 纯展示组件：数据来自 EditHistoryView（labels/cursor），跳转回调
 * MainActivity.jumpToHistory（cursor 连续移动、目标态一次恢复）。
 */

@Composable
fun HistorySheet(
    labels: List<String>,
    cursor: Int,
    busy: Boolean,
    onJump: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    // 步骤多时打开面板/跳转后自动滚到当前行可见
    LaunchedEffect(cursor, labels.size) {
        if (labels.isNotEmpty()) listState.animateScrollToItem(cursor)
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        scrimColor = Color.Transparent,          // 不变暗：跳转对着照片看
        containerColor = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = CtAlpha.sheet),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("历史记录", style = MaterialTheme.typography.titleMedium,
                     modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "关闭")
                }
            }
            if (labels.size <= 1) {
                EmptyState(
                    title = "还没有可回退的步骤",
                    description = "每一步调整都会记录在这里——点击即可回退状态。",
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                ) {
                    itemsIndexed(labels) { i, label ->
                        val isCurrent = i == cursor
                        val discarded = i > cursor
                        Surface(
                            color = if (isCurrent) MaterialTheme.colorScheme.secondaryContainer
                                    else Color.Transparent,
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth()
                                .padding(vertical = 1.dp)
                                .alpha(if (discarded) 0.45f else 1f)
                                .clickable(enabled = !isCurrent && !busy) { onJump(i) },
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                                Text("#${i + 1}",
                                     style = MaterialTheme.typography.labelMedium,
                                     color = MaterialTheme.colorScheme.onSurfaceVariant,
                                     modifier = Modifier.padding(end = 10.dp))
                                Text(label,
                                     style = MaterialTheme.typography.bodyMedium,
                                     fontWeight = if (isCurrent) FontWeight.SemiBold else null,
                                     color = if (isCurrent) MaterialTheme.colorScheme.onSecondaryContainer
                                             else MaterialTheme.colorScheme.onSurface,
                                     maxLines = 1, overflow = TextOverflow.Ellipsis,
                                     modifier = Modifier.weight(1f))
                                if (isCurrent) {
                                    Spacer(Modifier.padding(2.dp))
                                    Text("当前",
                                         style = MaterialTheme.typography.labelSmall,
                                         color = MaterialTheme.colorScheme.onSecondaryContainer)
                                }
                            }
                        }
                    }
                }
                Text("点击回到该状态，可在其后继续编辑。",
                     style = MaterialTheme.typography.bodySmall,
                     color = MaterialTheme.colorScheme.onSurfaceVariant,
                     modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}
