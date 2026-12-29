package com.colortrace.tether

import android.content.ContentUris
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Environment
import android.provider.MediaStore.Images.Media
import com.colortrace.engine.np3.Np3Codec
import com.colortrace.engine.np3.Np3ToneCurvePoint
import com.colortrace.poc.*
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** 每张照片只认第一次接单时的配方。成功后丢弃配方、源文件名，只留去重回执。 */
internal class AutoJournal(private val db: SQLiteDatabase, private val newId: () -> UUID = UUID::randomUUID) : AutoCloseable {
    init {
        db.execSQL("""CREATE TABLE IF NOT EXISTS exports(
            seq INTEGER PRIMARY KEY, hash TEXT UNIQUE NOT NULL, output TEXT UNIQUE NOT NULL,
            source TEXT, snapshot TEXT, state TEXT NOT NULL, uri TEXT, title TEXT)""")
        // 07-B 已登记的任务继续按旧 UUID 文件名查重。
        if (db.rawQuery("SELECT * FROM exports LIMIT 0", null).use { it.getColumnIndex("title") < 0 })
            db.execSQL("ALTER TABLE exports ADD COLUMN title TEXT")
        db.execSQL("CREATE INDEX IF NOT EXISTS by_state ON exports(state,seq)")
    }

    data class Job(val hash: String, val output: UUID, val source: String, val title: String? = null)

    fun add(file: File, hash: String, snapshot: String, title: String? = null): Job? {
        val job = Job(hash, newId(), file.name, title)
        if (db.rawQuery("SELECT 1 FROM exports WHERE hash=?", arrayOf(hash)).use { it.moveToFirst() })
            return null
        db.execSQL("INSERT INTO exports(hash,output,source,snapshot,state,title) VALUES(?,?,?,?,'waiting',?)",
            arrayOf(hash, job.output.toString(), file.name, snapshot, title))
        return job
    }

    fun waiting(): List<Job> = db.rawQuery(
        "SELECT hash,output,source,title FROM exports WHERE state='waiting' ORDER BY seq", null
    ).use { rows ->
        buildList {
            while (rows.moveToNext()) add(Job(rows.getString(0), UUID.fromString(rows.getString(1)), rows.getString(2), rows.getString(3)))
        }
    }

    fun reserves(title: String) = db.rawQuery(
        "SELECT 1 FROM exports WHERE title=? LIMIT 1", arrayOf(title)
    ).use { it.moveToFirst() }

    fun protectedNames(): Set<String> =
        db.rawQuery("SELECT source FROM exports WHERE state!='done'", null).use { rows ->
            buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
        }

    fun failures() = db.compileStatement("SELECT count(*) FROM exports WHERE state='failed'")
        .use { it.simpleQueryForLong().toInt() }

    fun retry() = db.execSQL("UPDATE exports SET state='waiting' WHERE state='failed'")

    // 避免通过 CursorWindow 读取可能较大的编码器预设。
    fun snapshot(job: Job): String =
        db.compileStatement("SELECT snapshot FROM exports WHERE hash=?").use {
            it.bindString(1, job.hash)
            it.simpleQueryForString()
        }

    fun fail(job: Job) = db.execSQL("UPDATE exports SET state='failed' WHERE hash=? AND state='waiting'",
        arrayOf(job.hash))

    fun complete(job: Job, uri: String) = db.execSQL(
        "UPDATE exports SET state='done',source=NULL,snapshot=NULL,title=NULL,uri=? WHERE hash=?",
        arrayOf(uri, job.hash))

    override fun close() = db.close()

    companion object {
        fun open(file: File) = AutoJournal(SQLiteDatabase.openOrCreateDatabase(file, null))
        fun memory(newId: () -> UUID = UUID::randomUUID) = AutoJournal(SQLiteDatabase.create(null), newId)
    }
}

internal fun AutoRecipe.freeze(): String = JSONObject().apply {
    put("version", 1)
    put("name", name)
    put("size", size.name)
    if (params.np3 != null) put("np3", Np3Codec.toJson(params.np3))
    else if (!session.identityOnly) put("preset", presetJson ?: session.toPresetJson())
    put("strength", params.strength.toDouble())
    put("mode", params.mode.name)
    put("protect", params.protectStrength.toDouble())
    put("develop", params.developEnabled)
    put("values", JSONObject(params.devValues))
    put("film", JSONObject(params.filmValues))
    params.curve?.let { put("curve", JSONArray(it.map { p -> JSONArray(listOf(p.x, p.y)) })) }
}.toString()

internal suspend fun restoreRecipe(ctx: Context, snapshot: String): AutoRecipe {
    val data = JSONObject(snapshot)
    require(data.getInt("version") == 1)
    val np3 = data.optJSONObject("np3")?.let(Np3Codec::fromJson)
    val repo = EngineBox.repository(ctx)
    val session = withContext(EngineBox.engineDispatcher) {
        when {
            np3 != null -> repo.np3Session()
            data.has("preset") -> repo.loadPreset(data.getString("preset"))
            else -> repo.identitySession()
        }
    }
    fun values(key: String) = data.getJSONObject(key).let { node ->
        node.keys().asSequence().associateWith { node.getDouble(it).toFloat() }
    }
    val curve = data.optJSONArray("curve")?.let { a ->
        List(a.length()) { i ->
            val p = a.getJSONArray(i)
            Np3ToneCurvePoint(p.getInt(0), p.getInt(1))
        }
    }
    val params = EditorAdjustments(data.getDouble("strength").toFloat(),
        ProtectMode.valueOf(data.getString("mode")), data.getDouble("protect").toFloat(),
        data.getBoolean("develop"), values("values"), values("film"), np3, curve)
    return AutoRecipe(data.getString("name"), session, params, ExportSize.valueOf(data.getString("size")))
}

/** 回收进程可能发生在相册已发布、数据库尚未记成功之间。按登记的成品名核对本应用的行，旧任务使用 UUID。 */
@Suppress("DEPRECATION")
internal fun publishedOutput(ctx: Context, id: UUID, title: String? = null): String? {
    val name = (title ?: "CT_AUTO_$id") + ".jpg"
    if (Build.VERSION.SDK_INT < 29) {
        val file = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "Colortrace/$name")
        if (!file.isFile || file.length() == 0L) return null
        android.media.MediaScannerConnection.scanFile(ctx, arrayOf(file.path), arrayOf("image/jpeg"), null)
        return android.net.Uri.fromFile(file).toString()
    }
    val resolver = ctx.contentResolver
    val collection = Media.EXTERNAL_CONTENT_URI
    val pending = mutableListOf<android.net.Uri>()
    val rows = resolver.query(android.provider.MediaStore.setIncludePending(collection),
        arrayOf(Media._ID, Media.IS_PENDING, Media.SIZE, Media.OWNER_PACKAGE_NAME, Media.RELATIVE_PATH),
        "_display_name=?", arrayOf(name), null) ?: error("无法核对成品")
    rows.use {
        while (it.moveToNext()) {
            if (it.getString(3) != ctx.packageName || !it.getString(4).equals("Pictures/colortrace/", true)) continue
            val uri = ContentUris.withAppendedId(collection, it.getLong(0))
            if (it.getInt(1) == 0 && it.getLong(2) > 0) return uri.toString()
            if (it.getInt(1) == 1) pending.add(uri)
        }
    }
    pending.forEach { check(resolver.delete(it, null, null) == 1) }
    return null
}
