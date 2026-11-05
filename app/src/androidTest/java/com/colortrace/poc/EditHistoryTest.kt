package com.colortrace.poc

import com.colortrace.engine.np3.Np3Recipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/**
 * 编辑历史（撤销/前进）关卡（M12e+）：memento 状态栈的纯逻辑。
 *
 * 关卡：①push/undo/redo 基本流 + **redo 分支截断**（回退后提交新状态，前进作废——
 * LR 同款语义）；②相同状态不压栈（防重复步进）；③超限淘汰最旧；④diff 摘要
 * 含变化键（日志审计口径）。栈本身是纯 Kotlin 逻辑，模拟器跑只为统一套件。
 */
@RunWith(AndroidJUnit4::class)
class EditHistoryTest {

    private fun st(strength: Float = 0.5f, contrast: Float = 0f,
                   filmStrength: Float = 0f, np3: Np3Recipe? = null) = EditState(
        strength = strength, protect = ProtectMode.OFF, protectStrength = 1f,
        developEnabled = contrast != 0f,
        devValues = if (contrast == 0f) mapOf() else mapOf("contrast" to contrast),
        filmValues = mapOf("film_strength" to filmStrength),
        np3Recipe = np3)

    @Test
    fun pushUndoRedoBasicFlowAndRedoTruncation() {
        val h = EditHistory(st())
        assertTrue(h.view.let { !it.canUndo && !it.canRedo })

        h.push(st(contrast = 30f))
        assertTrue(h.view.let { it.canUndo && !it.canRedo })
        assertEquals(30f, h.current().devValues["contrast"]!!, 0f)

        // 回退：恢复基线（contrast 回到缺省）
        val (undoTo, _) = h.undo()!!
        assertNull(undoTo.devValues["contrast"])
        assertTrue(h.view.canRedo)

        // 回退后提交新状态 → redo 分支截断（LR 同款：前进作废）
        h.push(st(contrast = 50f))
        assertFalse(h.view.canRedo)
        assertEquals(50f, h.current().devValues["contrast"]!!, 0f)

        // 前进只在有 redo 分支时可用
        assertNull(h.redo())
        val (back, _) = h.undo()!!
        assertNull(back.devValues["contrast"])
        val (fwd, _) = h.redo()!!
        assertEquals(50f, fwd.devValues["contrast"]!!, 0f)
    }

    @Test
    fun sameStateDoesNotPush() {
        val h = EditHistory(st())
        assertNull(h.push(st()))
        assertEquals(1, h.view.size)
        assertTrue(h.view.let { !it.canUndo && !it.canRedo })
    }

    @Test
    fun limitDropsOldest() {
        val h = EditHistory(st(), limit = 3)
        h.push(st(strength = 0.6f))
        h.push(st(strength = 0.7f))
        h.push(st(strength = 0.8f))
        assertEquals(3, h.view.size)
        // 撤到最早可回退处 = 0.6 那步（0.5 基线已被淘汰）
        h.undo(); h.undo()
        assertEquals(0.6f, h.current().strength, 0f)
        assertFalse(h.view.canUndo)
    }

    @Test
    fun diffSummaryNamesChangedKeys() {
        val a = st()
        val b = st(contrast = 30f, np3 = Np3Recipe(name = "测试配方"))
        val desc = EditHistory.describeChange(a, b)
        // 2026-10-12 历史文案人话化：键名 → 中文参数标签；缺键 = "默认"；
        // 配方差异 → 字段级
        assertTrue("摘要应含中文标签：$desc", desc.contains("对比度 默认→30"))
        assertTrue("配方差异应报应用动作：$desc", desc.contains("应用云创「测试配方」"))
        val same = EditHistory.describeChange(a, a)
        assertTrue(same.contains("无变化"))
    }

    /** M14a 历史跳转面板关卡：labels 与 states 索引一一对应、操作名前缀、
     *  截断同步收缩、cursorPos 同步。 */
    @Test
    fun labelsTrackStepsTruncationAndCursor() {
        val h = EditHistory(st())
        assertEquals(1, h.view.labels.size)
        assertEquals("原图", h.view.labels[0])
        assertEquals(0, h.cursorPos())

        h.push(st(contrast = 30f), "调对比")
        assertEquals(2, h.view.labels.size)
        assertTrue("带操作名的步骤标签：${h.view.labels[1]}",
                   h.view.labels[1].startsWith("调对比") &&
                           h.view.labels[1].contains("对比度"))
        h.push(st(contrast = 50f))
        assertEquals(3, h.view.labels.size)
        assertTrue("无操作名 = 纯 diff：${h.view.labels[2]}",
                   h.view.labels[2].contains("对比度"))

        // 回退一步再提交 → redo 分支截断，标签同步收缩
        h.undo()
        assertEquals(1, h.cursorPos())
        h.push(st(contrast = 80f))
        assertEquals(3, h.view.labels.size)
        assertFalse(h.view.canRedo)
        assertTrue("截断后新分支标签：${h.view.labels[2]}",
                   h.view.labels[2].contains("80"))
    }

    /** M14b 预设撤销关卡：来源差异入 diff 摘要（"来源→云创"等）；同来源不提。 */
    @Test
    fun sourceChangeDescribedInDiff() {
        val a = st()
        val np3b = st(np3 = Np3Recipe(name = "X")).copy(
            source = EditSource(np3Json = "{\"name\":\"X\"}"))
        val desc = EditHistory.describeChange(a, np3b)
        assertTrue("来源变化应入摘要：$desc", desc.contains("来源→云创"))
        // 同 source（值相等）不产生来源摘要
        val plain = st().copy(source = EditSource())
        val same = EditHistory.describeChange(a, plain)
        assertFalse("同来源不该出现在摘要：$same", same.contains("来源"))
    }
}
