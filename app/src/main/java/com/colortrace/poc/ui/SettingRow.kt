package com.colortrace.poc.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.draw.scale
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 开关设置行（2026-10-21 UI 评审 P2）：此前"标题 + 已开启/已关闭 + Switch"这组
 * 手写结构出现 3 次（胶片三组、显示保护区域、联机自动打开），每处间距不同。
 *
 * **默认不再画"已开启/已关闭"文字**：开关本身就是状态，旁边再写一遍是噪音
 * （评审 §3.3 的结论）。确有需要（比如这一行是唯一的状态显示处）再打开
 * [showStateLabel]。
 */
@Composable
fun SettingRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
    showStateLabel: Boolean = false,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        // 行高由 token 统一（34dp）；不再额外加竖向 padding——M3 Switch 本身 32dp，
        // 再垫 2+2 就把行撑到 36，和滑杆行差 2dp，一屏能看出来
        modifier = modifier.fillMaxWidth().heightIn(min = CtSize.row),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (showStateLabel) {
            Text(
                if (checked) "已开启" else "已关闭",
                style = MaterialTheme.typography.labelLarge,
                color = if (checked) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // 行高压不住的真凶（2026-10-22 二修）：Material 的 `toggleable/clickable`
        // 会给控件**强制 48dp 最小命中区**（LocalMinimumInteractiveComponentSize），
        // Switch 因此按 48 布局，外层 `heightIn(min = 34)` 完全无效——
        // 用户截图里"开关行上下还有很大缝隙"就是这个。这里把这个下限显式关掉，
        // 让 Switch 回到自身 32dp，行高才真能收到 34。
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
        ) {
            Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled,
                   modifier = Modifier.scale(0.88f))
        }
    }
}
