package com.colortrace.engine

import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Shared by non-nested pixel reads and grading. Lane zero runs on the caller. */
internal object BandWorkers {
    val lanes = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
    private val pool by lazy {
        ThreadPoolExecutor(lanes - 1, lanes - 1, 15L, TimeUnit.SECONDS,
            LinkedBlockingQueue<Runnable>()) { task -> Thread(task, "ColorTrace-Band") }
            .apply { allowCoreThreadTimeOut(true) }
    }

    fun run(workers: Int, work: (Int) -> Unit) {
        if (workers <= 1 || lanes == 1) return work(0)
        val tasks = ArrayList<CompletableFuture<Void>>(lanes - 1)
        try {
            repeat(minOf(workers, lanes) - 1) {
                tasks.add(CompletableFuture.runAsync({ work(it + 1) }, pool))
            }
            work(0)
        } finally {
            // 调用者可立即释放原图，异常或中断时也必须等所有写入结束。
            CompletableFuture.allOf(*tasks.toTypedArray()).join()
        }
    }
}
