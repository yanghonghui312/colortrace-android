package com.colortrace.tether

import android.content.Context
import android.net.Uri
import com.colortrace.DebugLog
import com.colortrace.poc.SessionSnapshotStore
import java.io.File

/**
 * 联机原图的存储管理。
 *
 * 背景（2026-10-21 用户反馈"app 数据越占越多、缓存却没多少可清"）：应用数据里
 * 涨的**不是日志**（日志封顶 512KB，实测 152KB），是 [dir] 里下载过的原图——
 * 一张 8MB，拍一轮就上百 MB。这些文件不能随手删：照片条、拍完自动打开、会话快照
 * 恢复都要按文件路径读。
 *
 * 回收前确认相册里有同名、同大小且内容一致的副本（[GallerySaver.verifiedCopy]）。
 * 满足这一条，删私有副本不会丢任何东西；不满足的一律保留，宁可不回收。
 * 另外自动出片占用和当前会话正在用的文件（[keepNames]）不删——删了预览与导出会失败。
 *
 * 自动回收只在**建立连接时**跑，且只清 24 小时前的（刚拍的可能还在编辑）；
 * 手动清理走「帮助 → 关于 → 存储」，不受时间限制但仍受 keep 与相册副本约束。
 */
object TetherStore {
    private val pins = mutableMapOf<File, Int>()

    @Synchronized internal fun retain(file: File) {
        pins[file] = (pins[file] ?: 0) + 1
    }

    @Synchronized internal fun release(file: File) {
        val count = pins.getValue(file)
        if (count == 1) pins.remove(file) else pins[file] = count - 1
    }

    // 相册查询和摘要计算不持锁，删除前再次核对在途任务。
    @Synchronized private fun deleteUnused(file: File) =
        file !in pins && runCatching { file.delete() }.getOrDefault(false)


    /** 会话回收的宽限期：刚下载、还没进快照的文件不碰。 */
    const val SESSION_GRACE_MS = 30 * 60 * 1000L

    /** 两次会话回收的最小间隔——快照是防抖写，可能一分钟内写好几次。 */
    private const val RECONCILE_INTERVAL_MS = 60 * 1000L

    @Volatile
    private var lastReconcile = 0L

    /** 只统计张数与占用（不查相册，打开面板时不必为每个文件做一次查询）。 */
    data class Size(val count: Int, val bytes: Long) {
        val mb: Long get() = bytes / (1024 * 1024)
    }

    fun size(ctx: Context): Size {
        var bytes = 0L
        var count = 0
        for (f in listFiles(ctx)) {
            bytes += f.length()
            count++
        }
        return Size(count, bytes)
    }

    fun dir(ctx: Context): File = File(ctx.filesDir, "tether")

    /** 当前会话（快照）引用的文件名——这些不能删。 */
    fun keepNames(ctx: Context): Set<String> =
        runCatching {
            namesOf(SessionSnapshotStore.load(ctx)?.photoUris.orEmpty() +
                SessionSnapshotStore.load(ctx, true)?.photoUris.orEmpty())
        }.getOrDefault(emptySet())

    /**
     * 回收可安全删除的私有副本，返回释放的字节数。
     * 删不掉（被占用/权限）就跳过，不抛。
     */
    fun reclaim(ctx: Context, keep: Set<String> = keepNames(ctx), minAgeMs: Long = 0L): Long {
        val retained = retainedNames(ctx, keep) ?: return 0L
        val now = System.currentTimeMillis()
        var freed = 0L
        for (f in listFiles(ctx)) {
            if (!reclaimable(ctx, f, retained, now, minAgeMs)) continue
            val len = f.length()
            if (deleteUnused(f)) freed += len
        }
        if (freed > 0) {
            DebugLog.i("store| 回收私有原图 ${freed / (1024 * 1024)}MB" +
                    (if (keep.isNotEmpty()) "（保留当前会话 ${keep.size} 张）" else ""))
        }
        return freed
    }

    /**
     * 会话回收（2026-10-21）：会话快照一变，就把**不再被这个会话引用**的私有原图
     * 清掉——它们已经在相册里，留着只是占地方。
     *
     * 判据是三条与：不在 [photoUris] 里、相册有同名同大小副本、且落盘超过
     * [minAgeMs]。三条缺一不可——少了"不在列表"会删掉正在编辑的，少了"相册有副本"
     * 会删掉唯一一份，少了宽限会跟下载/快照写入抢时序。
     *
     * 触发点：快照落盘之后（[photoUris] 就是刚写进磁盘的列表）与退出编辑时，所以调用方
     * 不需要知道任何会话切换点——新增/删除照片、换会话、放弃会话都自然覆盖。
     * 用 [minIntervalMs] 节流：防抖写可能一分钟内触发多次（退出编辑传 0，用户动作不留延迟）。
     *
     * @return 释放的字节数（0 = 这次没东西可清，或还在节流窗口内）
     */
    fun reconcileSession(
        ctx: Context,
        photoUris: List<String>,
        minAgeMs: Long = SESSION_GRACE_MS,
        minIntervalMs: Long = RECONCILE_INTERVAL_MS,
    ): Long {
        val now = System.currentTimeMillis()
        if (now - lastReconcile < minIntervalMs) return 0L
        lastReconcile = now
        val keep = namesOf(photoUris)
        return reclaim(ctx, keep, minAgeMs)
    }

    // FileProvider 会对空格、中文、+ 等路径字符编码，文件名比较前必须解码。
    private fun namesOf(photoUris: List<String>): Set<String> =
        photoUris.mapNotNullTo(HashSet()) { uri ->
            Uri.parse(uri).lastPathSegment?.takeIf { it.isNotEmpty() }
        }

    /**
     * 把**相册里还没有副本**的私有原图先存进相册，再删私有副本（[keep] 除外）。
     *
     * 用途：相册副本功能上线（2026-10-21）之前下载的那批历史原图——它们只有私有
     * 一份，会话回收和手动回收都不敢动，等于永久占着空间。这里先补齐相册副本再删，
     * 保证任何一张都不会丢。存不进相册的一律不删。
     */
    fun archiveAndReclaim(
        ctx: Context,
        keep: Set<String> = keepNames(ctx),
    ): Archived {
        val retained = retainedNames(ctx, keep) ?: return Archived(0, 0, 1)
        var archived = 0
        var freed = 0L
        var failed = 0
        for (f in listFiles(ctx)) {
            if (f.name in retained || synchronized(this) { f in pins }) continue
            val len = f.length()
            if (!GallerySaver.verifiedCopy(ctx, f)) {
                if (!GallerySaver.saveJpeg(ctx, f) || !GallerySaver.verifiedCopy(ctx, f)) { failed++; continue }   // 存不进相册 → 不删
                archived++
            }
            if (deleteUnused(f)) freed += len else failed++
        }
        if (freed > 0 || archived > 0) {
            DebugLog.i("store| 归档 $archived 张进相册，释放 ${freed / (1024 * 1024)}MB")
        }
        return Archived(archived, freed, failed)
    }

    data class Archived(val archived: Int, val freed: Long, val failed: Int = 0)

    private fun retainedNames(ctx: Context, keep: Set<String>): Set<String>? =
        runCatching { keep + keepNames(ctx) + AutoExport.journal(ctx).protectedNames() }.getOrNull()

    private fun listFiles(ctx: Context): List<File> =
        dir(ctx).listFiles()?.filter { it.isFile && !it.name.endsWith(".part") } ?: emptyList()

    private fun reclaimable(
        ctx: Context,
        f: File,
        keep: Set<String>,
        now: Long,
        minAgeMs: Long,
    ): Boolean {
        if (f.name in keep || synchronized(this) { f in pins }) return false
        if (minAgeMs > 0 && now - f.lastModified() < minAgeMs) return false
        return GallerySaver.verifiedCopy(ctx, f)
    }
}
