package com.colortrace.poc.ui

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import com.colortrace.poc.PresetStore
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** 只解码可见项，最多两路；按像素内存限制为 2MiB。驱逐时不回收屏幕仍引用的 Bitmap。 */
internal class PresetThumbnailCache(private val context: Context) {
    private data class Thumbnail(val bitmap: Bitmap?)
    private val cache = object : LruCache<String, Thumbnail>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Thumbnail) = maxOf(32 * 1024,
            (value.bitmap?.allocationByteCount ?: 0) + 128)
    }
    private val gate = Semaphore(2)
    suspend fun get(entry: PresetStore.Entry): Bitmap? {
        val key = "${entry.id}:${entry.created}"
        cache.get(key)?.let { return it.bitmap }
        return gate.withPermit {
            cache.get(key)?.bitmap ?: PresetStore.thumbBitmap(context, entry.id).also {
                cache.put(key, Thumbnail(it))
            }
        }
    }
}
