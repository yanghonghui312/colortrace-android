package com.colortrace.tether

import android.graphics.BitmapFactory
import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore.Images.Media
import java.io.InputStream
import java.security.MessageDigest
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class Z30Job(val handle: Int, val filename: String, val size: Long)
private val originalName = Regex("""(?:Z30_(?:[a-f0-9]{64}|[a-f0-9-]{36})|[\p{L}\p{N}_-]{1,48}_原片)\.jpg""")

internal fun digest(input: InputStream): ByteArray = input.use {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val count = it.read(buffer)
        if (count < 0) break
        hash.update(buffer, 0, count)
    }
    hash.digest()
}

/** Read back the published bytes before acknowledging, including old UUID-named copies. */
@Suppress("DEPRECATION")
internal fun publishHotspotJpeg(context: Context, file: File, camera: String? = null, verifiedCopy: (String) -> Unit = {}): Boolean {
    val expected = digest(file.inputStream())
    val name = camera?.let { CaptureNames.next(context, it, AutoExport.recipe.value?.name) }
        ?: "Z30_" + expected.joinToString("") { "%02x".format(it) } + ".jpg"
    var actualName = name
    fun verified(): Boolean {
        if (Build.VERSION.SDK_INT < 29) {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            for (dest in File(dir, "Colortrace").listFiles().orEmpty()) {
                if (originalName.matches(dest.name) && dest.isFile && dest.length() == file.length() &&
                    expected.contentEquals(digest(dest.inputStream()))) {
                    actualName = dest.name
                    return true
                }
            }
            return false
        }
        val resolver = context.contentResolver
        val uri = Media.EXTERNAL_CONTENT_URI
        val selection = "${Media.SIZE}=? AND ${Media.IS_PENDING}=0"
        resolver.query(uri, arrayOf(Media._ID, Media.DISPLAY_NAME, Media.RELATIVE_PATH),
            selection, arrayOf(file.length().toString()), null)?.use { rows ->
            while (rows.moveToNext()) {
                if (!originalName.matches(rows.getString(1)) ||
                    !rows.getString(2).equals("Pictures/Colortrace/", true)) continue
                val src = ContentUris.withAppendedId(uri, rows.getLong(0))
                val stream = resolver.openInputStream(src) ?: continue
                if (expected.contentEquals(digest(stream))) {
                    actualName = rows.getString(1)
                    return true
                }
            }
        }
        return false
    }
    if (!verified() && !(GallerySaver.saveJpeg(context, file, name) && verified())) return false
    verifiedCopy(actualName)
    return true
}

/** Atomically expose a verified original to FileProvider and the shared tether store. */
internal fun keepHotspotOriginal(dir: File, source: File, galleryName: String): File {
    require(originalName.matches(galleryName))
    if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("无法创建联机目录")
    val dest = File(dir, galleryName)
    // The staged JPEG is already synced. App cache and files normally share a volume.
    if (source.renameTo(dest)) return dest
    val tmp = File.createTempFile("incoming-", ".part", dir)
    try {
        tmp.outputStream().use { out ->
            source.inputStream().use { it.copyTo(out) }
            out.fd.sync()
        }
        if (tmp.length() != source.length() || !tmp.renameTo(dest)) throw java.io.IOException("联机原图保存失败")
        return dest
    } finally {
        tmp.delete()
    }
}

// Z30: type, object handle, PTP path, byte count, two PTP timestamps.
internal fun parseZ30Job(data: ByteArray): Z30Job? {
    if (data.size !in 15..1024 || data[0].toInt() != 2) return null
    val id = PtpIp.readU32(data, 1)
    if (id == 0 || id == -1) return null
    var pos = 5
    fun string(): String? {
        if (pos >= data.size) return null
        val count = data[pos].toInt() and 255
        val end = pos + 1 + 2 * count
        if (count < 2 || end > data.size || PtpIp.readU16(data, end - 2) != 0) return null
        val value = String(data, pos + 1, 2 * (count - 1), Charsets.UTF_16LE)
        pos = end
        return value.takeUnless { '\u0000' in it }
    }
    val name = string()?.substringAfterLast('/')?.substringAfterLast('\\') ?: return null
    if (pos + 4 > data.size || !GallerySaver.isJpeg(name)) return null
    val size = PtpIp.readU32(data, pos).toLong()
    pos += 4
    if (size !in 4L..64L * 1024 * 1024 || string() == null || string() == null || pos != data.size) return null
    return Z30Job(id, name, size)
}

/** Stage one camera-assigned JPEG. Never publish a partial file. */
internal suspend fun receiveHotspotJpeg(
    directory: File, info: PtpObjectInfo,
    read: (offset: Int, length: Int) -> ByteArray,
    publish: suspend (File) -> Boolean,
): Boolean {
    require(info.format == PtpIp.FORMAT_JPEG && GallerySaver.isJpeg(info.name))
    require(info.size in 4L..64L * 1024 * 1024)
    val tmp = File.createTempFile("z30-", ".part", directory)
    try {
        tmp.outputStream().use { out ->
            var offset = 0
            while (offset < info.size) {
                currentCoroutineContext().ensureActive()
                val count = minOf(256 * 1024, info.size.toInt() - offset)
                val bytes = read(offset, count)
                require(bytes.size in 1..count)
                out.write(bytes)
                offset += bytes.size
            }
            out.fd.sync()
        }
        RandomAccessFile(tmp, "r").use {
            require(it.length() == info.size && it.readUnsignedShort() == 0xffd8)
            it.seek(info.size - 2)
            require(it.readUnsignedShort() == 0xffd9)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(tmp.path, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outMimeType == "image/jpeg")
        currentCoroutineContext().ensureActive()
        return publish(tmp)
    } finally {
        tmp.delete()
    }
}
