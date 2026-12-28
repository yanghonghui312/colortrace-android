package com.colortrace.engine.np3

import com.colortrace.DebugLog

/**
 * NP3 二进制编解码（解析 + 写出）。
 *
 * **MIT 移植声明**：格式布局与读写逻辑逐行移植自
 * ssssota/nikon-flexible-color-picture-control（MIT License，(c) ssssota），
 * TypeScript → Kotlin；base 模板由脚本从 TS 源逐字节生成（[Np3Base]）。
 * 署名口径见根 README「参考项目与致谢」。金标 = 13 个官方样本
 * **字节级往返**（parse→write 逐字节等于原文件）+ TS 期望值 JSON 逐字段对拍。
 *
 * 与 TS 实现的**有意偏差**（防御性，均记录在案）：
 *  - 缓冲区 < 392B 直接抛 [IllegalArgumentException]（TS 会静默返回 NaN 字段）；
 *  - 写曲线 raw 只写前 257 项（TS 会越界续写，实为隐患）。
 */
object Np3Codec {

    // ---- 偏移（镜像 ssssota src/offset.ts）----
    private const val OFF_NAME = 0x18
    private const val OFF_SHARPENING = 0x52
    private const val OFF_MID_RANGE_SHARPENING = 0xF2
    private const val OFF_CLARITY = 0x5C
    private const val OFF_CONTRAST = 0x110
    private const val OFF_HIGHLIGHTS = 0x11A
    private const val OFF_SHADOWS = 0x124
    private const val OFF_WHITE_LEVEL = 0x12E
    private const val OFF_BLACK_LEVEL = 0x138
    private const val OFF_SATURATION = 0x142
    private const val OFF_BLENDER_RED = 0x14C
    // NX Studio 单区显影验证。与基础影调的高光、阴影偏移无关。
    private const val OFF_GRADING_SHADOWS = 0x170
    private const val OFF_GRADING_MIDTONE = 0x174
    private const val OFF_GRADING_HIGHLIGHTS = 0x178
    private const val OFF_GRADING_BLENDING = 0x180
    private const val OFF_GRADING_BALANCE = 0x182
    private const val OFF_COMMENT_FLAG_A = 0x185
    private const val OFF_COMMENT_FLAG_B = 0x186
    private const val OFF_TONE_CURVE_FLAG = 0x187
    private const val OFF_TONE_CURVE_POINTS = 0x194
    private const val OFF_TONE_CURVE_RAW = 0x1CC

    private val BASE_LEN = Np3Base.BASE.size
    private val CURVE_EXT_LEN = Np3Base.TONE_CURVE_EXTENSION.size
    private const val NAME_LEN = 19
    private const val RAW_LEN = 257
    private const val MAX_POINTS = 20
    private const val MAX_COMMENT_CODE_UNITS = 256
    private val COMMENT_LEN_OFF = BASE_LEN                 // 注释块 u32BE 长度
    private val COMMENT_PAYLOAD_OFF = COMMENT_LEN_OFF + 4
    private const val CHUNK_TYPE_LEN = 4
    private const val CHUNK_TYPE_TONE_CURVE = 0x02

    // ---- 预设 JSON（PresetStore 库条目格式；kind="np3" 档的 methods 值） ----

    /** 配方 → JSON（全字段直出；toneCurve/comment 缺省不写键）。 */
    fun toJson(r: Np3Recipe): org.json.JSONObject {
        val o = org.json.JSONObject()
        o.put("name", r.name)
        o.put("gradingVersion", r.gradingVersion)
        if (r.comment != null) o.put("comment", r.comment)
        o.put("sharpning", r.sharpning)
        o.put("midRangeSharpning", r.midRangeSharpning)
        o.put("clarity", r.clarity)
        o.put("contrast", r.contrast)
        o.put("highlights", r.highlights)
        o.put("shadows", r.shadows)
        o.put("whiteLevel", r.whiteLevel)
        o.put("blackLevel", r.blackLevel)
        o.put("saturation", r.saturation)
        val blender = org.json.JSONObject()
        for ((k, v) in linkedMapOf(
            "red" to r.colorBlender.red, "orange" to r.colorBlender.orange,
            "yellow" to r.colorBlender.yellow, "green" to r.colorBlender.green,
            "cyan" to r.colorBlender.cyan, "blue" to r.colorBlender.blue,
            "purple" to r.colorBlender.purple, "magenta" to r.colorBlender.magenta)) {
            blender.put(k, org.json.JSONObject()
                .put("hue", v.hue).put("chroma", v.chroma).put("brightness", v.brightness))
        }
        o.put("colorBlender", blender)
        val grading = org.json.JSONObject()
        for ((k, v) in linkedMapOf(
            "highlights" to r.colorGrading.highlights,
            "midTone" to r.colorGrading.midTone,
            "shadows" to r.colorGrading.shadows)) {
            grading.put(k, org.json.JSONObject()
                .put("hue", v.hue).put("chroma", v.chroma).put("brightness", v.brightness))
        }
        grading.put("blending", r.colorGrading.blending)
        grading.put("balance", r.colorGrading.balance)
        o.put("colorGrading", grading)
        r.toneCurve?.let { c ->
            val raw = org.json.JSONArray()
            for (v in c.raw) raw.put(v)
            val pts = org.json.JSONArray()
            for (p in c.points) pts.put(org.json.JSONObject().put("x", p.x).put("y", p.y))
            o.put("toneCurve", org.json.JSONObject().put("raw", raw).put("points", pts))
        }
        return o
    }

    /** JSON → 配方（缺键取默认；坏结构抛 org.json 异常）。 */
    fun fromJson(o: org.json.JSONObject): Np3Recipe {
        fun blenderV(b: org.json.JSONObject?, key: String) = b?.optJSONObject(key)?.let {
            Np3ColorBlenderValues(it.optInt("hue"), it.optInt("chroma"),
                                  it.optInt("brightness"))
        } ?: Np3ColorBlenderValues()
        fun gradingV(g: org.json.JSONObject?, key: String) = g?.optJSONObject(key)?.let {
            Np3ColorGradingValues(it.optInt("hue"), it.optInt("chroma"),
                                  it.optInt("brightness"))
        } ?: Np3ColorGradingValues()
        val curve = o.optJSONObject("toneCurve")?.let { c ->
            val raw = c.getJSONArray("raw")
            val pts = c.getJSONArray("points")
            require(raw.length() == RAW_LEN && pts.length() <= MAX_POINTS) {
                "NP3 曲线须有 257 个采样值且控制点不超过 20 个"
            }
            Np3ToneCurve(
                raw = IntArray(RAW_LEN) { i ->
                    raw.getInt(i).also { require(it in 0..32767) { "NP3 曲线采样值越界" } }
                },
                points = List(pts.length()) {
                    val p = pts.getJSONObject(it)
                    Np3ToneCurvePoint(p.getInt("x"), p.getInt("y")).also {
                        require(it.x in 0..255 && it.y in 0..255) { "NP3 曲线控制点越界" }
                    }
                },
            )
        }
        return Np3Recipe(
            name = o.optString("name", "NP3"),
            gradingVersion = o.optInt("gradingVersion", 1),
            comment = if (o.isNull("comment") || o.optString("comment").isEmpty()) null
                      else o.getString("comment"),
            sharpning = o.optDouble("sharpning", 2.0),
            midRangeSharpning = o.optDouble("midRangeSharpning", 1.0),
            clarity = o.optDouble("clarity", 0.5),
            contrast = o.optInt("contrast"),
            highlights = o.optInt("highlights"),
            shadows = o.optInt("shadows"),
            whiteLevel = o.optInt("whiteLevel"),
            blackLevel = o.optInt("blackLevel"),
            saturation = o.optInt("saturation"),
            colorBlender = Np3ColorBlender(
                red = blenderV(o.optJSONObject("colorBlender"), "red"),
                orange = blenderV(o.optJSONObject("colorBlender"), "orange"),
                yellow = blenderV(o.optJSONObject("colorBlender"), "yellow"),
                green = blenderV(o.optJSONObject("colorBlender"), "green"),
                cyan = blenderV(o.optJSONObject("colorBlender"), "cyan"),
                blue = blenderV(o.optJSONObject("colorBlender"), "blue"),
                purple = blenderV(o.optJSONObject("colorBlender"), "purple"),
                magenta = blenderV(o.optJSONObject("colorBlender"), "magenta"),
            ),
            colorGrading = Np3ColorGrading(
                highlights = gradingV(o.optJSONObject("colorGrading"), "highlights"),
                midTone = gradingV(o.optJSONObject("colorGrading"), "midTone"),
                shadows = gradingV(o.optJSONObject("colorGrading"), "shadows"),
                blending = o.optJSONObject("colorGrading")?.optInt("blending", 50) ?: 50,
                balance = o.optJSONObject("colorGrading")?.optInt("balance") ?: 0,
            ),
            toneCurve = curve,
        )
    }

    // ---- 解析 ----

    /** 解析 NP3 二进制；缓冲区过短或文件头非 "NCP\0" 抛 [IllegalArgumentException]。 */
    fun parse(buf: ByteArray): Np3Recipe {
        require(buf.size >= BASE_LEN) {
            "NP3 缓冲区过短（${buf.size}B < $BASE_LEN B），文件可能损坏或不完整"
        }
        require(buf[0] == 'N'.code.toByte() && buf[1] == 'C'.code.toByte() &&
                buf[2] == 'P'.code.toByte() && buf[3] == 0.toByte()) {
            "非 NP3（柔性色彩优化校准）文件"
        }
        val hasCurve = toneCurveStart(buf) != null
        return Np3Recipe(
            name = readName(buf),
            comment = readComment(buf),
            sharpning = readQuarter(buf, OFF_SHARPENING),
            midRangeSharpning = readQuarter(buf, OFF_MID_RANGE_SHARPENING),
            clarity = readQuarter(buf, OFF_CLARITY),
            contrast = if (hasCurve) 0 else readOffsetByte(buf, OFF_CONTRAST),
            highlights = if (hasCurve) 0 else readOffsetByte(buf, OFF_HIGHLIGHTS),
            shadows = if (hasCurve) 0 else readOffsetByte(buf, OFF_SHADOWS),
            whiteLevel = if (hasCurve) 0 else readOffsetByte(buf, OFF_WHITE_LEVEL),
            blackLevel = if (hasCurve) 0 else readOffsetByte(buf, OFF_BLACK_LEVEL),
            saturation = readOffsetByte(buf, OFF_SATURATION),
            colorBlender = readBlender(buf),
            colorGrading = readGrading(buf),
            toneCurve = readToneCurve(buf),
        )
    }

    private fun readName(buf: ByteArray): String {
        val raw = buf.copyOfRange(OFF_NAME, OFF_NAME + NAME_LEN)
        val end = raw.indexOf(0.toByte())
        val len = if (end < 0) NAME_LEN else end
        return String(raw, 0, len, Charsets.ISO_8859_1)
    }

    /** 锐化族编码：byte = 0x80 + 值×4（0.25 步进）。 */
    private fun readQuarter(buf: ByteArray, off: Int): Double =
        ((buf[off].toInt() and 0xFF) - 0x80) / 4.0

    /** 影调族编码：byte = 0x80 + 值（-100~100）。 */
    private fun readOffsetByte(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) - 0x80

    private fun readBlender(buf: ByteArray): Np3ColorBlender {
        fun v(off: Int) = Np3ColorBlenderValues(
            hue = readOffsetByte(buf, off),
            chroma = readOffsetByte(buf, off + 1),
            brightness = readOffsetByte(buf, off + 2),
        )
        return Np3ColorBlender(
            red = v(OFF_BLENDER_RED),
            orange = v(OFF_BLENDER_RED + 3),
            yellow = v(OFF_BLENDER_RED + 6),
            green = v(OFF_BLENDER_RED + 9),
            cyan = v(OFF_BLENDER_RED + 12),
            blue = v(OFF_BLENDER_RED + 15),
            purple = v(OFF_BLENDER_RED + 18),
            magenta = v(OFF_BLENDER_RED + 21),
        )
    }

    private fun readGrading(buf: ByteArray): Np3ColorGrading {
        fun v(off: Int) = Np3ColorGradingValues(
            hue = ((buf[off].toInt() and 0x0F) shl 8) + (buf[off + 1].toInt() and 0xFF),
            chroma = readOffsetByte(buf, off + 2),
            brightness = readOffsetByte(buf, off + 3),
        )
        return Np3ColorGrading(
            highlights = v(OFF_GRADING_HIGHLIGHTS),
            midTone = v(OFF_GRADING_MIDTONE),
            shadows = v(OFF_GRADING_SHADOWS),
            blending = readOffsetByte(buf, OFF_GRADING_BLENDING),
            balance = readOffsetByte(buf, OFF_GRADING_BALANCE),
        )
    }

    private fun readToneCurve(buf: ByteArray): Np3ToneCurve? {
        val start = toneCurveStart(buf) ?: return null
        val delta = start - BASE_LEN
        val raw = IntArray(RAW_LEN) { i ->
            val o = OFF_TONE_CURVE_RAW + delta + i * 2
            ((buf[o].toInt() and 0xFF) shl 8) or (buf[o + 1].toInt() and 0xFF)
        }
        val count = buf[OFF_TONE_CURVE_POINTS + delta].toInt() and 0xFF
        require(count <= MAX_POINTS) { "NP3 曲线控制点过多" }
        val points = buildList {
            for (i in 0 until count) {
                val o = OFF_TONE_CURVE_POINTS + delta + 1 + i * 2
                add(Np3ToneCurvePoint(
                    x = buf[o].toInt() and 0xFF,
                    y = buf[o + 1].toInt() and 0xFF,
                ))
            }
        }
        return Np3ToneCurve(raw, points)
    }

    private fun readComment(buf: ByteArray): String? {
        val chunk = commentChunk(buf) ?: return null
        val payload = buf.copyOfRange(COMMENT_PAYLOAD_OFF,
                                      COMMENT_PAYLOAD_OFF + chunk.payloadLength)
        val terminator = payload.indexOf(0.toByte())
        val text = payload.copyOfRange(0, if (terminator < 0) payload.size else terminator)
        return String(text, Charsets.UTF_8)
    }

    private class CommentChunk(val payloadLength: Int, val nextChunkType: Int)

    private fun commentChunk(buf: ByteArray): CommentChunk? {
        if (buf[OFF_COMMENT_FLAG_A].toInt() != 1 || buf[OFF_COMMENT_FLAG_B].toInt() != 1) {
            return null
        }
        if (buf.size < COMMENT_PAYLOAD_OFF + CHUNK_TYPE_LEN) return null
        val payloadLength = readU32BE(buf, COMMENT_LEN_OFF)
        if (payloadLength <= 0 || payloadLength % 2 != 0 ||
            payloadLength > buf.size - COMMENT_PAYLOAD_OFF - CHUNK_TYPE_LEN) return null
        val payloadEnd = COMMENT_PAYLOAD_OFF + payloadLength
        val payload = buf.copyOfRange(COMMENT_PAYLOAD_OFF, payloadEnd)
        val terminator = payload.indexOf(0.toByte())
        if (terminator < 0) return null
        if (!isZeroFilled(payload, terminator, payload.size - terminator)) return null
        return CommentChunk(payloadLength, readU32BE(buf, payloadEnd))
    }

    /** 曲线扩展起始（相对文件头）；无曲线返回 null。 */
    private fun toneCurveStart(buf: ByteArray): Int? {
        val chunk = commentChunk(buf)
        if (chunk != null) {
            if (chunk.nextChunkType != CHUNK_TYPE_TONE_CURVE) return null
            val start = COMMENT_PAYLOAD_OFF + chunk.payloadLength + CHUNK_TYPE_LEN
            return if (start <= buf.size - CURVE_EXT_LEN) start else null
        }
        if (buf.size < BASE_LEN + CURVE_EXT_LEN) return null
        return if (buf[OFF_TONE_CURVE_FLAG].toInt() == 0x02) BASE_LEN else null
    }

    private fun isZeroFilled(buf: ByteArray, start: Int, length: Int): Boolean {
        for (i in 0 until length) {
            if (buf[start + i].toInt() != 0) return false
        }
        return true
    }

    private fun readU32BE(buf: ByteArray, off: Int): Int {
        // 作为长度使用时由调用方检查正值和剩余空间。
        return ((buf[off].toInt() and 0xFF) shl 24) or
               ((buf[off + 1].toInt() and 0xFF) shl 16) or
               ((buf[off + 2].toInt() and 0xFF) shl 8) or
               (buf[off + 3].toInt() and 0xFF)
    }

    // ---- 写出 ----

    fun write(r: Np3Recipe): ByteArray {
        require(r.name.length <= NAME_LEN) {
            "NP3 名称超长（${r.name.length} > $NAME_LEN 字符）"
        }
        var out = Np3Base.BASE.copyOf()
        for (i in r.name.indices) out[OFF_NAME + i] = r.name[i].code.toByte()
        out[OFF_SHARPENING] = quarterByte(r.sharpning, -3.0, 9.0)
        out[OFF_MID_RANGE_SHARPENING] = quarterByte(r.midRangeSharpning, -5.0, 5.0)
        out[OFF_CLARITY] = quarterByte(r.clarity, -5.0, 5.0)
        out[OFF_CONTRAST] = offsetByte(r.contrast)
        out[OFF_HIGHLIGHTS] = offsetByte(r.highlights)
        out[OFF_SHADOWS] = offsetByte(r.shadows)
        out[OFF_WHITE_LEVEL] = offsetByte(r.whiteLevel)
        out[OFF_BLACK_LEVEL] = offsetByte(r.blackLevel)
        out[OFF_SATURATION] = offsetByte(r.saturation)
        writeBlender(out, r.colorBlender)
        writeGrading(out, r.colorGrading)
        val hasComment = !r.comment.isNullOrEmpty()
        out = writeComment(out, r.comment, if (r.toneCurve != null) CHUNK_TYPE_TONE_CURVE else 0)
        if (r.toneCurve == null) return out
        out = out + Np3Base.TONE_CURVE_EXTENSION
        applyToneCurveHeader(out, hasNoComment = !hasComment)
        return writeToneCurve(out, r.toneCurve)
    }

    private fun quarterByte(v: Double, min: Double, max: Double): Byte =
        (0x80 + clamp(v, min, max) * 4).toInt().toByte()

    private fun offsetByte(v: Int): Byte = (0x80 + clamp(v, -100, 100)).toByte()

    private fun writeBlender(out: ByteArray, b: Np3ColorBlender) {
        fun w(off: Int, v: Np3ColorBlenderValues) {
            out[off] = offsetByte(v.hue)
            out[off + 1] = offsetByte(v.chroma)
            out[off + 2] = offsetByte(v.brightness)
        }
        w(OFF_BLENDER_RED, b.red)
        w(OFF_BLENDER_RED + 3, b.orange)
        w(OFF_BLENDER_RED + 6, b.yellow)
        w(OFF_BLENDER_RED + 9, b.green)
        w(OFF_BLENDER_RED + 12, b.cyan)
        w(OFF_BLENDER_RED + 15, b.blue)
        w(OFF_BLENDER_RED + 18, b.purple)
        w(OFF_BLENDER_RED + 21, b.magenta)
    }

    private fun writeGrading(out: ByteArray, g: Np3ColorGrading) {
        fun w(off: Int, v: Np3ColorGradingValues) {
            val hue = (v.hue % 360 + 360) % 360
            out[off] = (0x80 + (hue shr 8)).toByte()
            out[off + 1] = (hue and 0xFF).toByte()
            out[off + 2] = offsetByte(v.chroma)
            out[off + 3] = offsetByte(v.brightness)
        }
        w(OFF_GRADING_HIGHLIGHTS, g.highlights)
        w(OFF_GRADING_MIDTONE, g.midTone)
        w(OFF_GRADING_SHADOWS, g.shadows)
        out[OFF_GRADING_BLENDING] = offsetByte(g.blending)
        out[OFF_GRADING_BALANCE] = offsetByte(g.balance)
    }

    private fun writeComment(buf: ByteArray, comment: String?, nextChunkType: Int): ByteArray {
        if (comment.isNullOrEmpty()) return buf
        val payload = encodeComment(comment)
        val ret = ByteArray(buf.size + 4 + payload.size + 4)
        buf.copyInto(ret)
        ret[OFF_COMMENT_FLAG_A] = 1
        ret[OFF_COMMENT_FLAG_B] = 1
        writeU32BE(ret, buf.size, payload.size)
        payload.copyInto(ret, buf.size + 4)
        writeU32BE(ret, buf.size + 4 + payload.size, nextChunkType)
        return ret
    }

    private fun writeToneCurve(buf: ByteArray, curve: Np3ToneCurve): ByteArray {
        val start = writeSideToneCurveStart(buf)
        val delta = start - BASE_LEN
        val n = minOf(curve.raw.size, RAW_LEN)   // 有意偏差：TS 会越界续写
        for (i in 0 until n) {
            writeU16BE(buf, OFF_TONE_CURVE_RAW + delta + i * 2,
                       clamp(curve.raw[i], 0, 32767))
        }
        val points = curve.points.take(MAX_POINTS)
        buf[OFF_TONE_CURVE_POINTS + delta] = points.size.toByte()
        for ((i, p) in points.withIndex()) {
            val o = OFF_TONE_CURVE_POINTS + delta + 1 + i * 2
            buf[o] = clamp(p.x, 0, 255).toByte()
            buf[o + 1] = clamp(p.y, 0, 255).toByte()
        }
        return buf
    }

    private fun applyToneCurveHeader(buf: ByteArray, hasNoComment: Boolean) {
        for (off in intArrayOf(OFF_CONTRAST, OFF_HIGHLIGHTS, OFF_SHADOWS,
                               OFF_WHITE_LEVEL, OFF_BLACK_LEVEL)) {
            buf[off] = 0x01
        }
        if (hasNoComment) buf[OFF_TONE_CURVE_FLAG] = 0x02
    }

    private fun writeSideToneCurveStart(buf: ByteArray): Int {
        val payloadLength = commentPayloadLength(buf)
        return if (payloadLength == null) BASE_LEN
               else BASE_LEN + 4 + payloadLength + 4
    }

    private fun commentPayloadLength(buf: ByteArray): Int? {
        if (buf[OFF_COMMENT_FLAG_A].toInt() != 1 || buf[OFF_COMMENT_FLAG_B].toInt() != 1) {
            return null
        }
        if (buf.size < BASE_LEN + 8) return null
        val len = readU32BE(buf, BASE_LEN)
        if (len == 0 || len % 2 != 0) return null
        return len
    }

    private fun encodeComment(comment: String): ByteArray {
        require(!comment.contains('\u0000')) { "注释不能包含 NUL 字符" }
        val encoded = trimComment(comment).toByteArray(Charsets.UTF_8)
        val ret = ByteArray(alignToEven(encoded.size + 1))
        encoded.copyInto(ret)
        return ret
    }

    /** 256 UTF-16 code units 截断（悬空高代理回退一位——官方 App 同口径）。 */
    private fun trimComment(comment: String): String {
        if (comment.length <= MAX_COMMENT_CODE_UNITS) return comment
        var trimmed = comment.substring(0, MAX_COMMENT_CODE_UNITS)
        val last = trimmed[trimmed.length - 1]
        if (last.code in 0xD800..0xDBFF) trimmed = trimmed.substring(0, trimmed.length - 1)
        return trimmed
    }

    private fun alignToEven(v: Int) = if (v % 2 == 0) v else v + 1

    private fun clamp(v: Double, min: Double, max: Double): Double =
        minOf(max, maxOf(min, v))

    private fun clamp(v: Int, min: Int, max: Int): Int = minOf(max, maxOf(min, v))

    private fun writeU16BE(buf: ByteArray, off: Int, v: Int) {
        buf[off] = ((v shr 8) and 0xFF).toByte()
        buf[off + 1] = (v and 0xFF).toByte()
    }

    private fun writeU32BE(buf: ByteArray, off: Int, v: Int) {
        buf[off] = ((v ushr 24) and 0xFF).toByte()
        buf[off + 1] = ((v shr 16) and 0xFF).toByte()
        buf[off + 2] = ((v shr 8) and 0xFF).toByte()
        buf[off + 3] = (v and 0xFF).toByte()
    }
}

// ---- 配方键值读取单源（2026-10-14 质量轮从 poc.ui.AdjustPanel 迁入）----
// 消费方：AdjustPanel（面板读写）与 EditHistory（历史 diff 文案）——键位漂移
// 只改这一处。写路径（withNp3Value/withBlenderAttr/withGradingAttr）仍留
// AdjustPanel（UI 专属）。

/** 混色器色族 → 分量（hue/chroma/brightness）。 */
internal fun Np3Recipe.blenderAttr(family: String, attr: String): Int {
    val v = when (family) {
        "red" -> colorBlender.red
        "orange" -> colorBlender.orange
        "yellow" -> colorBlender.yellow
        "green" -> colorBlender.green
        "cyan" -> colorBlender.cyan
        "blue" -> colorBlender.blue
        "purple" -> colorBlender.purple
        "magenta" -> colorBlender.magenta
        else -> throw IllegalArgumentException("未知混色器色族 $family")
    }
    return when (attr) {
        "hue" -> v.hue
        "chroma" -> v.chroma
        "brightness" -> v.brightness
        else -> throw IllegalArgumentException("未知混色器属性 $attr")
    }
}

/** 分级区 → 分量（hue/chroma/brightness）。 */
internal fun Np3Recipe.gradingAttr(zone: String, attr: String): Int {
    val z = when (zone) {
        "highlights" -> colorGrading.highlights
        "midTone" -> colorGrading.midTone
        "shadows" -> colorGrading.shadows
        else -> throw IllegalArgumentException("未知分级区 $zone")
    }
    return when (attr) {
        "hue" -> z.hue
        "chroma" -> z.chroma
        "brightness" -> z.brightness
        else -> throw IllegalArgumentException("未知分级属性 $attr")
    }
}

/** 统一键读取：`blender.<族>.<属性>` / `grading.<区>.<属性>` / 基础九项。 */
internal fun Np3Recipe.np3Value(key: String): Float = when {
    key.startsWith("blender.") ->
        blenderAttr(
            key.removePrefix("blender.").substringBefore('.'),
            key.substringAfterLast('.')).toFloat()
    key.startsWith("grading.") -> when (val k = key.removePrefix("grading.")) {
        "blending" -> colorGrading.blending.toFloat()
        "balance" -> colorGrading.balance.toFloat()
        else -> gradingAttr(k.substringBefore('.'), k.substringAfter('.')).toFloat()
    }
    else -> when (key) {
        "sharpning" -> sharpning.toFloat()
        "midRangeSharpning" -> midRangeSharpning.toFloat()
        "clarity" -> clarity.toFloat()
        "contrast" -> contrast.toFloat()
        "highlights" -> highlights.toFloat()
        "shadows" -> shadows.toFloat()
        "whiteLevel" -> whiteLevel.toFloat()
        "blackLevel" -> blackLevel.toFloat()
        "saturation" -> saturation.toFloat()
        else -> throw IllegalArgumentException("未知 NP3 参数键 $key")
    }
}
