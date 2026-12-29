package com.colortrace.poc

import android.content.Context
import com.colortrace.DebugLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 编辑会话快照（`files/session_snapshot.json`，P2.20）。
 *
 * 为什么需要它：v1 没有 ViewModel，会话状态全在 `AppRoot` 的 `remember` 里——
 * **覆盖安装（`adb install -r`）、系统回收、被强杀**都会让"参考图 + 照片条 + 一路
 * 调好的参数"全部消失，只剩重启后重新选图重调。这里把**重建会话所需的最小信息**
 * 落盘，重启后欢迎屏出现「继续上次编辑」，一键回到原来的编辑现场。
 *
 * 存什么 / 不存什么（与 [BatchResumeStore] 同一取舍）：存**来源**（样片 uri 或
 * 预设 JSON + 库条目 id）、照片 uri 列表、当前选中项、以及全部参数（强度 / 保护档 /
 * 保护强度 / 精修开关与参数表）；**不存**像素与拟合结果——样片重新 refit 即可
 * （代价与首次选图相当，故恢复做成**用户点一下**才发生，不压冷启动）。
 *
 * 前提：样片/照片 uri 在选择器回调里做过 `takePersistableUriPermission`
 * （见 MainActivity），否则进程死后 uri 读不了——恢复时报错并清除快照，
 * 不留下"每次启动都失败"的空壳。
 *
 * 与批量续传的关系：两者是**独立的文件**（`batch_resume.json` 管"哪几张还没导完"，
 * 本文件管"编辑现场"）。批量在前台服务里跑时本文件照常写着当前会话。
 */
object SessionSnapshotStore {

    const val VERSION = 1

    /**
     * 一次编辑会话的完整快照。字段全部是**能跨进程重放**的原始值
     * （uri 字符串 / 预设 JSON 文本 / 参数），不含任何 Bitmap 或引擎对象。
     */
    data class Snapshot(
        val sampleUri: String?,      // 设备端 fit 的参考图（与 presetJson / np3Json 三选一）
        val presetId: String?,       // 预设库条目 id（用于把**全部方法档**一起带回来）
        val presetName: String?,     // 条目名（来源面板显示用；云创会话 = "NP3 · 配方名"）
        val presetJson: String?,     // 当前档的预设 JSON 全文（自包含，条目没了也能恢复）
        val method: String,          // 当前方法档 id（encoder / reinhard / ot / np3）
        val photoUris: List<String>, // 照片条（按加入顺序）
        val activeIndex: Int,        // 当前选中项（<0 = 无）
        val strength: Float,
        val protect: String,         // ProtectMode.name
        val protectStrength: Float,
        val developEnabled: Boolean,
        val devValues: Map<String, Float>,
        /** 胶片感参数全表（含三个 *_on 开关；2026-10-02）。旧快照缺省 =
         *  emptyMap → 恢复时按 [com.colortrace.engine.FilmLayer.DEFAULTS] 补全
         *  （开关默认关 = 不启用）。**不进预设库**（用户拍板：预设只互通追色）。 */
        val filmValues: Map<String, Float> = emptyMap(),
        /** 云创配方 JSON（M12g）：云创会话的来源（与 sampleUri/presetJson 三选一）。
         *  旧快照缺省 null——恢复时走既有两条路径，不受影响。 */
        val np3Json: String? = null,
        /** 云创基线 JSON（M12g）：应用/导入时的配方原值（"已调整"比较基准 +
         *  重置目标）。缺省 = 与 np3Json 同值（恢复后视为未调整）。 */
        val np3BaseJson: String? = null,
        /** 追色会话色调曲线控制点（M14c）：[[x,y],...]，null/缺省 = 未启用。
         *  恢复后经 Np3CurveEdit 重建 raw（曲线哨兵随之恢复）。 */
        val devCurvePts: List<List<Int>>? = null,
        /** 无追色/云创风格，但保留精修与胶片的原图会话。旧快照缺省 false。 */
        val identity: Boolean = false,
        /** 联机服务批次与收图序号。普通编辑不占用联机记录。 */
        val tetherId: String? = null,
        val received: Long = 0,

    ) {
        /** 来源三选一必须在——否则无从重建会话，视为无效快照。 */
        val usable: Boolean
            get() = identity || sampleUri != null || presetJson != null || np3Json != null
    }

    private fun file(ctx: Context, tether: Boolean) =
        File(ctx.filesDir, if (tether) "tether_snapshot.json" else "session_snapshot.json")
    private fun tmpFile(ctx: Context, tether: Boolean) = File(file(ctx, tether).path + ".tmp")

    /** 原子写：先写 .tmp 再 rename 覆盖——崩溃最多丢新状态，不会留半截 JSON。 */
    @Synchronized
    fun save(ctx: Context, snap: Snapshot) {
        val tether = snap.tetherId != null
        val o = JSONObject()
        o.put("tetherId", snap.tetherId)
        o.put("received", snap.received)
        o.put("version", VERSION)
        o.put("sampleUri", snap.sampleUri ?: JSONObject.NULL)
        o.put("presetId", snap.presetId ?: JSONObject.NULL)
        o.put("presetName", snap.presetName ?: JSONObject.NULL)
        o.put("presetJson", snap.presetJson ?: JSONObject.NULL)
        o.put("method", snap.method)
        o.put("identity", snap.identity)
        o.put("photoUris", JSONArray(snap.photoUris))
        o.put("activeIndex", snap.activeIndex)
        o.put("strength", snap.strength.toDouble())
        o.put("protect", snap.protect)
        o.put("protectStrength", snap.protectStrength.toDouble())
        o.put("developEnabled", snap.developEnabled)
        o.put("devValues", JSONObject().apply {
            for ((k, v) in snap.devValues) put(k, v.toDouble())
        })
        o.put("filmValues", JSONObject().apply {
            for ((k, v) in snap.filmValues) put(k, v.toDouble())
        })
        o.put("np3Json", snap.np3Json ?: JSONObject.NULL)
        o.put("np3BaseJson", snap.np3BaseJson ?: JSONObject.NULL)
        if (snap.devCurvePts != null) {
            o.put("devCurvePts", JSONArray(snap.devCurvePts.map { JSONArray(it) }))
        }
        val tmp = tmpFile(ctx, tether)
        tmp.writeText(o.toString())
        if (!tmp.renameTo(file(ctx, tether))) {
            file(ctx, tether).delete()
            check(tmp.renameTo(file(ctx, tether))) { "session_snapshot.json 写入失败" }
        }
    }

    /**
     * 读取快照；不存在、损坏、或**来源缺失**（无从重建）返回 null。
     * 后两种顺手删掉——不让坏状态每次启动都来打扰一次（同 BatchResumeStore 口径）。
     * 字段一律按 `opt*` 读：旧快照缺字段时取保守默认值，不因新增字段而整段作废。
     */
    @Synchronized
    fun load(ctx: Context, tether: Boolean = false): Snapshot? {
        val f = file(ctx, tether)
        if (!f.exists()) return null
        val snap = runCatching {
            val o = JSONObject(f.readText())
            val dev = mutableMapOf<String, Float>()
            o.optJSONObject("devValues")?.let { dv ->
                for (k in dv.keys()) dev[k] = dv.getDouble(k).toFloat()
            }
            val film = mutableMapOf<String, Float>()
            o.optJSONObject("filmValues")?.let { fv ->
                for (k in fv.keys()) film[k] = fv.getDouble(k).toFloat()
            }
            val uris = mutableListOf<String>()
            o.optJSONArray("photoUris")?.let { a ->
                for (i in 0 until a.length()) uris.add(a.getString(i))
            }
            val method = o.optString("method", "encoder")
            Snapshot(
                sampleUri = if (o.isNull("sampleUri")) null else o.optString("sampleUri"),
                presetId = if (o.isNull("presetId")) null else o.optString("presetId"),
                presetName = if (o.isNull("presetName")) null else o.optString("presetName"),
                presetJson = if (o.isNull("presetJson")) null else o.optString("presetJson"),
                method = method,
                tetherId = if (tether) o.getString("tetherId") else null,
                received = o.optLong("received"),
                identity = o.optBoolean("identity", false),
                photoUris = uris,
                activeIndex = o.optInt("activeIndex", -1),
                strength = o.optDouble("strength", EditorDefaults.strength(method).toDouble()).toFloat(),
                protect = o.optString("protect", ProtectMode.OFF.name),
                protectStrength = o.optDouble("protectStrength", EditorDefaults.PROTECT_STRENGTH.toDouble()).toFloat(),
                developEnabled = o.optBoolean("developEnabled", false),
                devValues = dev,
                filmValues = film,
                np3Json = if (o.isNull("np3Json")) null else o.optString("np3Json"),
                np3BaseJson = if (o.isNull("np3BaseJson")) null
                              else o.optString("np3BaseJson"),
                devCurvePts = o.optJSONArray("devCurvePts")?.let { a ->
                    (0 until a.length()).map { i ->
                        val p = a.getJSONArray(i)
                        listOf(p.getInt(0), p.getInt(1))
                    }
                },
            )
        }.onFailure {
            DebugLog.e("会话快照损坏（忽略并清除）", it)
        }.getOrNull()
        if (snap != null && !snap.usable) {
            DebugLog.i("会话快照无来源（无从重建）——已清除")
            clear(ctx, tether)
            return null
        }
        if (snap == null) clear(ctx, tether)
        return snap
    }

    @Synchronized
    fun clear(ctx: Context, tether: Boolean = false) {
        file(ctx, tether).delete()
        tmpFile(ctx, tether).delete()
    }

    @Synchronized
    fun latest(ctx: Context): Snapshot? {
        val tether = file(ctx, true).lastModified() >= file(ctx, false).lastModified()
        return load(ctx, tether) ?: load(ctx, !tether)
    }

    /** 服务先记住原片，Activity 已关闭或尚未解码缩略图时仍然可恢复。 */
    @Synchronized
    fun received(ctx: Context, id: String, uri: String, autoOpen: Boolean): Snapshot {
        val previous = load(ctx, true)?.takeIf { it.tetherId == id }
        val base = previous ?: Snapshot(null, null, null, null, "identity", emptyList(), -1,
            EditorDefaults.strength("identity"), ProtectMode.OFF.name,
            EditorDefaults.PROTECT_STRENGTH, false, emptyMap(), identity = true, tetherId = id)
        val photos = if (uri in base.photoUris) base.photoUris else base.photoUris + uri
        val selected = if (autoOpen || base.activeIndex !in photos.indices || base.identity)
            photos.indexOf(uri) else base.activeIndex
        return base.copy(photoUris = photos, activeIndex = selected, received = base.received + 1)
            .also { save(ctx, it) }
    }

    /** 等待磁盘锁期间已经过时的 UI 请求不覆盖较新的现场。 */
    @Synchronized
    fun saveIfCurrent(ctx: Context, snap: Snapshot, current: () -> Boolean): Boolean {
        if (!current()) return false
        if (snap.tetherId != null) {
            val latest = load(ctx, true)
            if (latest != null && (latest.tetherId != snap.tetherId || latest.received > snap.received))
                return false
        }
        save(ctx, snap)
        return true
    }
}
