package com.colortrace.poc

import com.colortrace.engine.np3.Np3Recipe
import com.colortrace.engine.np3.np3Value
import com.colortrace.engine.np3.Np3ToneCurvePoint
import kotlin.math.roundToInt

/**
 * 编辑历史（撤销/前进，M12e+）：**memento 全量状态栈 + cursor**——LR History 面板
 * 同构（每步一个完整状态、时间序、可回跳），不是双栈；未来加"历史记录跳转面板"
 * 只是加个 UI，栈不用动。
 *
 * **为什么不是日志回退**（2026-10-11 调研结论，LR/像素蛋糕皆是状态栈）：
 * DebugLog 是追加式诊断文本——没有完整状态、顺序不可靠、无法还原；两家的撤销
 * 都记录"每步编辑后的状态"（LR Classic：每次调整存为一个 state 列入 History
 * 面板；像素蛋糕：效果类指令可撤销、导入/导出不可撤销）。本类即状态栈本体，
 * 日志只做审计输出（[describeChange] 的 diff 摘要）。
 *
 * 口径（对齐像素蛋糕"效果类指令可撤销、导入类不可撤销"）：
 *  - **入栈** = 调整参数（强度/保护档/保护强度/精修/胶片感/云创配方）+ 应用
 *    预设/云创（M14b：[EditSource] 来源入栈，undo 跨来源走会话重建——
 *    presetJson/np3Json 自包含零 refit）；
 *  - **不入栈** = 照片增删/选片切换/导出。
 *  - 滑杆**拖动结束**才算一步（onValueChangeFinished），拖动中的中间值不入栈。
 */

/**
 * 编辑来源（M14b 预设撤销）：一步编辑所属的会话来源三元组（与
 * SessionSnapshotStore 的 sampleUri/presetJson/np3Json 同构）。undo 跨来源时
 * MainActivity 据此重建会话（presetJson/np3Json 自包含零 refit；样片会话走
 * fitSample，128² 缩略统计毫秒级）。历史栈不跨重启持久——快照格式无需携带。
 */
data class EditSource(
    val sampleUri: String? = null,
    val presetJson: String? = null,
    val np3Json: String? = null,
    /** 样片会话的算法档（"encoder"/"reinhard"/"ot"）与是否分区档（REGION 升档）。 */
    val method: String? = null,
    val region: Boolean = false,
    val presetId: String? = null,
    val sourceName: String? = null,
    val variants: Map<String, String> = emptyMap(),
    val identity: Boolean = false,
) {
    val isNone: Boolean get() = !identity && sampleUri == null && presetJson == null && np3Json == null
}

/** 一步编辑快照：全部可撤销的调整参数 + 所属来源（M14b）+ 追色曲线（M14c）。
 *  小对象，整份拷贝廉价。 */
data class EditState(
    val strength: Float,
    val protect: ProtectMode,
    val protectStrength: Float,
    val developEnabled: Boolean,
    val devValues: Map<String, Float>,
    val filmValues: Map<String, Float>,
    val np3Recipe: Np3Recipe?,
    val source: EditSource = EditSource(),
    /** 追色会话色调曲线（M14c develop 原生扩展；null = 未启用）。 */
    val devCurve: List<Np3ToneCurvePoint>? = null,
)

/** 历史视图（Compose 重组用：栈内部可变，操作后取新 view 触发刷新）。
 *  M14a 历史跳转面板扩展：cursor + labels（与 states 索引一一对应的步骤文案）。 */
data class EditHistoryView(val canUndo: Boolean, val canRedo: Boolean, val size: Int,
                           val cursor: Int = 0, val labels: List<String> = emptyList())

class EditHistory(initial: EditState, private val limit: Int = 100,
                  baseLabel: String = "原图") {

    private val states = ArrayList<EditState>(listOf(initial))
    /** 与 [states] 索引一一对应的步骤文案（M14a 跳转面板展示用）。
     *  基线行按会话来源命名（2026-10-12 用户反馈："原图"对云创/预设会话歧义）。 */
    private val labels = ArrayList<String>(listOf(baseLabel))
    private var cursor = 0

    val view: EditHistoryView
        get() = EditHistoryView(canUndo = cursor > 0,
                                canRedo = cursor < states.size - 1,
                                size = states.size,
                                cursor = cursor,
                                labels = labels.toList())

    /** 当前状态（cursor 处）。 */
    fun current(): EditState = states[cursor]

    /** 当前 cursor 位置（跳转面板/日志用，免构造 view 副本）。 */
    fun cursorPos(): Int = cursor

    /** 异步来源重建先取目标，成功后才提交 cursor；失败不移动历史。 */
    fun stateAt(index: Int): EditState? = states.getOrNull(index)

    fun moveTo(index: Int): EditState? = states.getOrNull(index)?.also { cursor = index }

    /**
     * 提交一步：截断 cursor 之后的 redo 分支、追加新状态。
     * 与当前状态相同则忽略（防重复步进）；超 [limit] 淘汰最旧（基线可被淘汰——
     * 撤到底即"最早可回退的状态"，与 LR 一致）。
     *
     * @param op 操作名（"重置本组"/"应用预设 X"等；滑杆类留 null 由 diff 自说明）
     * @return 发生的变化摘要（无变化返回 null——调用方据此写日志）
     */
    fun push(state: EditState, op: String? = null): String? {
        val prev = states[cursor]
        if (prev == state) return null
        while (states.size > cursor + 1) {
            states.removeAt(states.size - 1)
            labels.removeAt(labels.size - 1)
        }
        val diff = describeChange(prev, state)
        states.add(state)
        labels.add(if (op.isNullOrBlank()) diff else "$op（$diff）")
        cursor = states.size - 1
        if (states.size > limit) {
            states.removeAt(0)
            labels.removeAt(0)
            cursor--
        }
        return diff
    }

    /** 撤销一步：cursor 左移，返回应恢复的状态；到底返回 null。 */
    fun undo(): Pair<EditState, String>? {
        if (cursor <= 0) return null
        val from = states[cursor]
        cursor--
        return states[cursor] to describeChange(states[cursor], from)
    }

    /** 前进一步：cursor 右移，返回应恢复的状态；到顶返回 null。 */
    fun redo(): Pair<EditState, String>? {
        if (cursor >= states.size - 1) return null
        val from = states[cursor]
        cursor++
        return states[cursor] to describeChange(states[cursor], from)
    }

    companion object {
        // ---- 历史文案的"人话"化（2026-10-12 用户反馈：工程键名看不懂）----
        // 云创配方键 → 中文标签（口径与 AdjustPanel 的 NP3 规格一致；键漂移只
        // 影响历史文案、不参与路由——Np3PanelSpecTest 锁路由那份）。
        private val NP3_KEY_LABELS: Map<String, String> = buildMap {
            put("sharpning", "快速锐化"); put("midRangeSharpning", "中间调锐化")
            put("clarity", "清晰度"); put("contrast", "对比度")
            put("highlights", "高光"); put("shadows", "阴影")
            put("whiteLevel", "白色色阶"); put("blackLevel", "黑色色阶")
            put("saturation", "饱和度")
            val fams = linkedMapOf("red" to "红", "orange" to "橙", "yellow" to "黄",
                                   "green" to "绿", "cyan" to "青", "blue" to "蓝",
                                   "purple" to "紫", "magenta" to "洋红")
            val attrs = mapOf("hue" to "色相", "chroma" to "饱和度", "brightness" to "明度")
            fams.forEach { (f, fl) ->
                attrs.forEach { (a, al) -> put("blender.$f.$a", "混色器·$fl·$al") }
            }
            val zones = mapOf("highlights" to "亮部", "midTone" to "中间调",
                              "shadows" to "阴影")
            zones.forEach { (z, zl) ->
                attrs.forEach { (a, al) -> put("grading.$z.$a", "分级·$zl·$al") }
            }
            put("grading.blending", "分级·混合"); put("grading.balance", "分级·平衡")
        }

        /** 数值格式化：整数域显整数，小数显至多两位（9.761963 → 9.76）。 */
        private fun fmtNum(v: Float): String =
            if (kotlin.math.abs(v - kotlin.math.round(v)) < 1e-4f)
                v.roundToInt().toString()
            else "%.2f".format(v)

        /** 胶片感键 → 中文（开关键用组名，滑杆键走 SPEC 表）。 */
        private fun filmLabel(k: String): String = when (k) {
            "soft_on" -> "柔光"; "bloom_on" -> "光晕"; "grain_on" -> "颗粒"
            "grain_style" -> "颗粒风格"
            else -> com.colortrace.engine.FilmLayer.SPEC_BY_KEY[k]?.cn ?: k
        }

        /** 两状态的差异摘要（历史面板行 + 日志）：全部用户语言，键名 → 参数标签。 */
        fun describeChange(from: EditState, to: EditState): String {
            val parts = mutableListOf<String>()
            if (from.strength != to.strength)
                parts += "强度 ${(from.strength * 100).toInt()}→${(to.strength * 100).toInt()}%"
            if (from.protect != to.protect)
                parts += "保护 ${from.protect.label}→${to.protect.label}"
            if (from.protectStrength != to.protectStrength)
                parts += "保护强度 ${(from.protectStrength * 100).toInt()}" +
                        "→${(to.protectStrength * 100).toInt()}%"
            if (from.developEnabled != to.developEnabled)
                parts += "精修开关 ${if (to.developEnabled) "开" else "关"}"
            for (k in (from.devValues.keys + to.devValues.keys).distinct().sorted()) {
                val a = from.devValues[k]; val b = to.devValues[k]
                if (a != b) {
                    val label = com.colortrace.engine.DevelopSpec.BY_KEY[k]?.cn ?: k
                    val fmt: (Float?) -> String =
                        { v -> v?.let { fmtNum(it) } ?: "默认" }
                    parts += "$label ${fmt(a)}→${fmt(b)}"
                }
            }
            for (k in (from.filmValues.keys + to.filmValues.keys).distinct()) {
                if (k in com.colortrace.engine.GrainLevels.controls &&
                    com.colortrace.engine.GrainLevels.selected(to.filmValues) != null) continue
                val a = from.filmValues[k]; val b = to.filmValues[k]
                if (a != b && a != null && b != null) {
                    if (k == com.colortrace.engine.GrainLevels.LEVEL) {
                        fun level(v: Float) = if (v < 1f) "自定义" else "${v.toInt()} 档"
                        parts += "颗粒强度 ${level(a)}→${level(b)}"
                        continue
                    }
                    val label = filmLabel(k)
                    val isSwitch = k.endsWith("_on")
                    val fmt: (Float) -> String =
                        if (k == "grain_style") { v -> com.colortrace.engine.FilmLayer.run {
                            grainStyles[grainStyle(v)]
                        } }
                        else if (isSwitch) { v -> if (v >= 0.5f) "开" else "关" }
                        else { v -> fmtNum(v) }
                    parts += "$label ${fmt(a)}→${fmt(b)}"
                }
            }
            if (from.np3Recipe != to.np3Recipe) {
                val a = from.np3Recipe; val b = to.np3Recipe
                when {
                    a == null && b != null -> parts += "应用云创「${b.name}」"
                    a != null && b == null -> parts += "移除云创「${a.name}」"
                    a != null && b != null -> {
                        // 字段级 diff（2026-10-12 用户反馈：整配方只报名字 =
                        // "云创路线没有历史记录供选择"——逐键比对出动了哪个参数）
                        val changed = NP3_KEY_LABELS.keys.filter {
                            kotlin.math.abs(a.np3Value(it) - b.np3Value(it)) > 1e-6f
                        }
                        changed.take(3).forEach { k ->
                            parts += "${NP3_KEY_LABELS[k]} " +
                                    "${fmtNum(a.np3Value(k))}→${fmtNum(b.np3Value(k))}"
                        }
                        if (changed.size > 3) parts += "等 ${changed.size} 项"
                        if (changed.isEmpty() && a.toneCurve != b.toneCurve)
                            parts += "曲线调整"
                        if (changed.isEmpty() && a.toneCurve == b.toneCurve)
                            parts += "云创配方调整"
                    }
                    else -> {}
                }
            }
            if (from.devCurve != to.devCurve)
                parts += "追色曲线 " + when {
                    to.devCurve == null -> "移除"
                    from.devCurve == null -> "启用（${to.devCurve.size} 点）"
                    else -> "调整"
                }
            if (from.source != to.source) {
                val s = to.source
                parts += when {
                    s.identity -> "来源→原图精修"
                    s.np3Json != null -> "来源→云创"
                    s.presetJson != null -> "来源→追色预设"
                    s.sampleUri != null -> "来源→样片"
                    else -> "来源变化"
                }
            }
            return if (parts.isEmpty()) "无变化" else parts.joinToString("、")
        }
    }
}
