package com.colortrace.tether

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.colortrace.DebugLog
import java.io.File

/**
 * 联机下载到的原图，再往系统相册存一份。
 *
 * **复制而不是搬家**：`files/tether` 是应用私有地盘（照片列表、拍完自动打开、断点
 * 判断都靠它），相册那份是对外可见的副本。只存 JPEG——NEF / HIF 塞进相册只会多出
 * 一堆系统解不开的文件。
 *
 * 版本分支：
 *  - **API 29+**：MediaStore + `RELATIVE_PATH`，放 `Pictures/Colortrace`，**不需要权限**；
 *  - **API 26-28**：公共 Pictures 目录 + MediaScanner，需 `WRITE_EXTERNAL_STORAGE`
 *    （清单声明 `maxSdkVersion=28`，联机页进入时申请；没授权就跳过并记日志）。
 *
 * 失败一律返回 false 不抛：存相册是附加动作，不能因为它打断下载。
 */
object GallerySaver {

    /** 相册里的子目录名（`Pictures/Colortrace`）。 */
    private const val ALBUM = "Colortrace"
    private const val MIME = "image/jpeg"

    /** 只有 JPEG 进相册；其余（NEF / HIF / 非图片）直接返回 false。 */
    fun isJpeg(name: String): Boolean {
        val n = name.lowercase()
        return n.endsWith(".jpg") || n.endsWith(".jpeg")
    }

    /**
     * 存一份到相册。
     *
     * 同名同大小视为同一张（重连后重下、或第二台手机重复拉同一张），直接跳过，
     * 不制造副本。返回 true 表示"相册里有这张"（含本来就有）。
     */
    fun saveJpeg(context: Context, src: File, name: String = src.name): Boolean {
        if (!isJpeg(name)) return false
        if (!src.isFile || src.length() == 0L) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveViaMediaStore(context, src, name)
            } else {
                saveLegacy(context, src, name)
            }
        } catch (e: SecurityException) {
            // Android 10 以下没给存储权限：只跳过，不打扰联机
            DebugLog.i("gallery| 没有存储权限，跳过存相册 $name")
            false
        } catch (e: Exception) {
            DebugLog.e("gallery| 存相册失败 $name", e)
            false
        }
    }

    /** 相册里是否已有"同名同大小"的这张（回收私有副本前的安全判据）。 */
    fun hasCopy(context: Context, name: String, size: Long): Boolean =
        alreadySaved(context.contentResolver, name, size)

    /** 回收前必须比较内容，换卡后可能出现同名、同大小的不同照片。 */
    internal fun verifiedCopy(ctx: Context, file: File): Boolean = runCatching {
        val resolver = ctx.contentResolver
        val media = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val selection = "_display_name=? AND _size=?" +
            if (Build.VERSION.SDK_INT >= 29) " AND is_pending=0" else ""
        resolver.query(media, arrayOf(MediaStore.Images.Media._ID), selection,
            arrayOf(file.name, file.length().toString()), null)?.use { rows ->
            val expected by lazy { digest(file.inputStream()) }
            while (rows.moveToNext()) {
                val uri = android.content.ContentUris.withAppendedId(media, rows.getLong(0))
                val stream = resolver.openInputStream(uri) ?: continue
                if (digest(stream).contentEquals(expected)) return true
            }
        }
        false
    }.getOrDefault(false)

    private fun saveViaMediaStore(context: Context, src: File, name: String): Boolean {
        val resolver = context.contentResolver
        if (alreadySaved(resolver, name, src.length())) return true
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, MIME)
            put(MediaStore.Images.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_PICTURES}/$ALBUM")
            // IS_PENDING：写完再置 0，避免相册扫到半张图
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false
        try {
            val output = resolver.openOutputStream(uri)
                ?: throw java.io.IOException("相册输出流打开失败")
            output.use { out ->
                src.inputStream().use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) != 1)
                throw java.io.IOException("相册发布失败：照片仍未发布")
            return true
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /** 相册里是否已经有"同名同大小"的一张（重下/重连时去重）。 */
    private fun alreadySaved(resolver: ContentResolver, name: String, size: Long): Boolean {
        val sel = "${MediaStore.Images.Media.DISPLAY_NAME}=? AND " +
                "${MediaStore.Images.Media.SIZE}=?" +
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) " AND ${MediaStore.Images.Media.IS_PENDING}=0" else ""
        return runCatching {
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media._ID),
                sel, arrayOf(name, size.toString()), null,
            )?.use { it.moveToFirst() } ?: false
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(context: Context, src: File, name: String): Boolean {
        val base = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_PICTURES)
        val dir = File(base, ALBUM)
        if (!dir.exists() && !dir.mkdirs()) return false
        // 同名不同图（换卡后重号）加序号，别覆盖相册里已有的那张
        var dest = File(dir, name)
        if (dest.exists()) {
            val stem = name.substringBeforeLast('.', name)
            val ext = name.substringAfterLast('.', "jpg")
            var i = 1
            do {
                dest = File(dir, "$stem (${i++}).$ext")
            } while (dest.exists())
        }
        val tmp = File.createTempFile(".ct-", ".part", dir)
        try {
            tmp.outputStream().use { out -> src.inputStream().use { it.copyTo(out) } }
            if (dest.exists() || !tmp.renameTo(dest)) return false
        } finally {
            tmp.delete()
        }
        MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath),
            arrayOf(MIME), null)
        return true
    }
}
