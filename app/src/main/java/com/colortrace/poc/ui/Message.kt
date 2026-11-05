package com.colortrace.poc.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * 反馈条（2026-10-21 UI 评审 P2）：此前错误、警告、成功、普通提示共用一条
 * **灰色小字**（`statusMsg`），颜色与字号完全一样——"追色失败"和"已加入 3 张照片"
 * 长得一模一样，用户扫不出来哪句要紧。
 *
 * 分级模型只有两个视觉档，避免把界面做成告警台：
 * - **信息级**（Info/Success）不带容器，就是一行次要色文字（保持现在的克制）；
 * - **需要动作**（Warning/Error）才升级成带左侧色条的浅色卡片，可带一个动作。
 *
 * 容器不用 M3 的 errorContainer（深色主题下过于醒目），用 10% 级别色 + 3dp 色条：
 * 视线扫得到，但不会把照片区照红。
 */
enum class MessageLevel { Info, Success, Warning, Error }

/** 一条带级别的用户可见消息（`UiMessage.Info("已加入 3 张照片")`）。 */
data class UiMessage(val text: String, val level: MessageLevel = MessageLevel.Info)

@Composable
private fun MessageLevel.accent(): Color = when (this) {
    MessageLevel.Error -> MaterialTheme.colorScheme.error
    MessageLevel.Warning -> MaterialTheme.colorScheme.primary
    MessageLevel.Success -> MaterialTheme.colorScheme.tertiary
    MessageLevel.Info -> MaterialTheme.colorScheme.onSurfaceVariant
}

/**
 * 反馈条。[actionLabel]/[onAction] 给"可以马上做点什么"的提示用
 * （例：分区保护没检测到人 → "改用肤色锁定"）。
 */
@Composable
fun MessageBar(
    message: UiMessage,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val accent = message.level.accent()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            // 无障碍（2026-10-21 P4）：反馈条是"环境里的新信息"，用 polite 主动播报
            // ——TalkBack 用户否则要自己摸到画布下方才知道刚才失败了。
            .semantics { liveRegion = LiveRegionMode.Polite }
            .background(accent.copy(alpha = 0.10f), MaterialTheme.shapes.small)
            .padding(horizontal = CtSpace.s, vertical = CtSpace.xs + 1.dp),
    ) {
        // 左侧色条：比图标更安静，也比纯文字更扫得到
        Box(
            Modifier
                .width(3.dp)
                .height(if (actionLabel != null) 28.dp else 16.dp)
                .background(accent, RoundedCornerShape(2.dp)),
        )
        Spacer(Modifier.width(CtSpace.s))
        Text(
            message.text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) {
                Text(actionLabel, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** 信息级提示：不套容器，保持画布下方那一行的克制观感。 */
@Composable
fun InfoLine(text: String, modifier: Modifier = Modifier, maxLines: Int = 2) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = maxLines,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        modifier = modifier.fillMaxWidth(),
    )
}
