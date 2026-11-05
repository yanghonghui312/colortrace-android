package com.colortrace.poc.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * 页签系统（2026-10-21 UI 评审 P2）：此前同一个"选一个"的交互有 **5 套实现**
 * ——下划线页签（底部面板）、滚动胶囊（精修模块）、FlowRow 胶囊（帮助页）、
 * M3 TabRow（联机页）、FilterChip（预设库）。样式、行高、选中色各不相同，
 * 加一个页面就要再抄一份。
 *
 * 收敛为**两个强调级**（同一套尺寸与字体口径，都在本文件里）：
 *
 * | 组件 | 语义 | 用在哪 |
 * |---|---|---|
 * | [PillTabs] | 页面内的分类/模块切换（可滚动、可等分、可换行） | 精修模块、帮助章节、联机方式、预设库分类 |
 * | [UnderlineTabs] | 容器级"翻页"（等分、恒显示全部项） | 编辑页底部 调整/精修/胶片感 |
 *
 * 选中 = `primary` 18% 底色 + `primary` 文字；**"已调整"用 5dp 圆点**，不再用文字色
 * ——此前精修模块"选中"与"改过"都用颜色表达，两者只差一个色号，用户分不出来。
 */

/** 胶囊页签。[activeDot] 返回 true 的项在文字右侧带一个 primary 圆点（"这一项改过"）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PillTabs(
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** 超宽时横向滚动（模块多于一屏）。 */
    scrollable: Boolean = false,
    /** 等分铺满（每项 weight 1，文案居中）。 */
    fillEqually: Boolean = false,
    /** 自动换行放两排（帮助页 6 章）。 */
    wrap: Boolean = false,
    activeDot: (Int) -> Boolean = { false },
    /** 逐项可用性（如"分区保护"在预设不含分区数据时置灰）。 */
    itemEnabled: (Int) -> Boolean = { true },
) {
    if (wrap) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(CtSpace.s),
            verticalArrangement = Arrangement.spacedBy(CtSpace.xs),
            modifier = modifier,
        ) {
            items.forEachIndexed { i, label ->
                PillItem(label, i == selectedIndex, activeDot(i),
                         enabled = itemEnabled(i)) { onSelect(i) }
            }
        }
        return
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(CtSpace.s),
        verticalAlignment = Alignment.CenterVertically,
        modifier = if (scrollable) modifier.horizontalScroll(rememberScrollState()) else modifier,
    ) {
        items.forEachIndexed { i, label ->
            val item: @Composable (Modifier) -> Unit = { m ->
                PillItem(label, i == selectedIndex, activeDot(i), m,
                         enabled = itemEnabled(i)) { onSelect(i) }
            }
            if (fillEqually) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    item(Modifier.fillMaxWidth())
                }
            } else {
                item(Modifier)
            }
        }
    }
}

@Composable
private fun PillItem(
    label: String,
    selected: Boolean,
    active: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = modifier
            .clip(CircleShape)
            // 选中底色走颜色动画（2026-10-22 P1）：此前是静态 background，
            // 点击瞬间整块变色，在一排胶囊里显得"闪"。
            .background(
                animateColorAsState(
                    if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                    else Color.Transparent,
                    tween(Motion.FAST_MS, easing = Motion.Emphasized), label = "pillBg",
                ).value,
            )
            // 触控高度由 heightIn 保底（视觉 30dp 左右，命中 ≥34dp）——
            // 不套 48dp，否则面板里一行页签要占 48dp，与"UI 压扁"的密度口径冲突
            .heightIn(min = CtSize.controlRow)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = CtSpace.m, vertical = CtSpace.xs + 1.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = when {
                !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                selected -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
        )
        if (active) {
            Spacer(Modifier.width(CtSpace.xs + 2.dp))
            Box(Modifier.size(5.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
        }
    }
}

/**
 * 等分下划线页签（容器级翻页）。
 *
 * 指示条固定 20dp 宽（≈ 旧实现"每项宽度的 1/3"在 1080p 上的实际观感），
 * 不再是"三个各自伸缩的条"——那样看起来像三条在呼吸，而不是一个游标。
 */
@Composable
fun UnderlineTabs(
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    activeDot: (Int) -> Boolean = { false },
    /** 非 Unspecified 时给**整条页签栏铺底色**（2026-10-22 用户要求：这一栏比
     *  面板深一点，与下面的参数内容区分开——现在两者同色，页签像"浮在参数里"）。 */
    containerColor: Color = Color.Unspecified,
) {
    // **一条共享游标做位移**（2026-10-22 P1）。此前每个页签各画一条、靠 alpha
    // 淡入淡出——换页签时是"这边消失、那边出现"，没有"移动"的连续感。
    // 游标位置 = 等分项宽 × 选中下标，用 animateFloatAsState 补间，200ms。
    val cursor by animateFloatAsState(
        selectedIndex.toFloat(),
        tween(Motion.CONTENT_MS, easing = Motion.Emphasized), label = "tabCursor")
    BoxWithConstraints(
        modifier.fillMaxWidth().heightIn(min = CtSize.controlRow)
            .then(if (containerColor != Color.Unspecified)
                      Modifier.background(containerColor) else Modifier)
            .padding(horizontal = CtSpace.l),
    ) {
        val itemW = if (items.isEmpty()) 0.dp else maxWidth / items.size
        // ⚠ 不能用 fillMaxHeight：BoxWithConstraints 的高度是无界的（wrap content），
        // fillMaxHeight 会去顶"最大可用高度"，把整个面板撑满（真机一验就露）。
        // Row 自己按内容高（= controlRow）撑开，游标贴底即可。
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            items.forEachIndexed { i, label ->
                val sel = i == selectedIndex
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.weight(1f)
                        .heightIn(min = CtSize.controlRow)
                        .clip(MaterialTheme.shapes.small)
                        .clickable { onSelect(i) },
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, style = MaterialTheme.typography.labelLarge,
                             color = if (sel) MaterialTheme.colorScheme.primary
                                     else MaterialTheme.colorScheme.onSurfaceVariant)
                        if (activeDot(i)) {
                            Box(Modifier.size(6.dp).background(
                                MaterialTheme.colorScheme.primary, CircleShape))
                        }
                    }
                }
            }
        }
        Box(
            Modifier.align(Alignment.BottomStart)
                .offset {
                    androidx.compose.ui.unit.IntOffset(
                        (itemW * cursor + itemW / 2 - 10.dp).roundToPx(),
                        (-2).dp.roundToPx())
                }
                .height(2.dp).width(20.dp)
                .background(MaterialTheme.colorScheme.primary, CtShape.indicator),
        )
    }
}
