package com.colortrace.poc.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * 统一顶栏（2026-10-21 UI 评审 P2）：此前三屏三套头部——
 * 编辑页是"图标 + 居中方法 pill + 保存"的三槽 Box，联机页是"返回 + 标题 + ⓘ"的
 * Row，欢迎屏干脆没有栏。三者的高度、图标间距、标题字号都不一致。
 *
 * 这里只统一**几何与槽位**（高 44dp、左右 4dp、三槽互不影响），内容由调用方给：
 * 编辑页要居中 pill，联机页要"返回 + 左对齐标题"，都能拼出来。
 * 图标按钮用 M3 `IconButton`（自带 48dp 命中区），不在这里再限制尺寸。
 */
@Composable
fun AppTopBar(
    modifier: Modifier = Modifier,
    leading: @Composable RowScope.() -> Unit = {},
    center: @Composable BoxScope.() -> Unit = {},
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = CtSize.topBar)
            .padding(horizontal = CtSpace.xs),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.align(Alignment.CenterStart),
            content = leading,
        )
        center()
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.align(Alignment.CenterEnd),
            content = trailing,
        )
    }
}

/** 顶栏标题：与内容区标题同一字号，但只占一行（长机型名走省略号）。 */
@Composable
fun AppTopBarTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.titleLarge,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}
