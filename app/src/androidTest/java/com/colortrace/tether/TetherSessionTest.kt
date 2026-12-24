package com.colortrace.tether

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 联机差分下载会话关卡（M11a）：**模拟器可跑，无需真相机**——TetherSession
 * 是纯逻辑（Fake bridge 喂句柄/详情）。关卡：初次 prime 只记忆不下载存量、
 * 新句柄取详情下载、同名去重、扩展名甄别、连败 3 次放弃、重连 prime 天然
 * 不重拉。
 *
 * 契约对应 Z30 实测的**句柄级增量**设计（2026-10-10）：全量走树 2533 对象
 * 27s 不可接受；句柄快照 1 次调用 + 只对新句柄取详情。
 */
@RunWith(AndroidJUnit4::class)
class TetherSessionTest {

    /** 句柄 → 详情表驱动的 Fake：pushPhoto 模拟新拍照片。
     *  photoInfo 与真身同契约——非照片扩展名返回 null。 */
    private class FakeBridge : MtpBridge {
        override val displayName = "Nikon Corporation Z 30"
        val info = LinkedHashMap<Int, MtpPhoto>()     // 句柄 → 对象详情
        val failNames = HashSet<String>()              // 这些名字下载必败

        override fun listPhotoHandles(): IntArray = info.keys.toIntArray()
        override fun photoInfo(handle: Int): MtpPhoto? =
            info[handle]?.takeIf { AndroidMtpBridge.isPhoto(it.name) }
        override fun download(photo: MtpPhoto, dest: File): Boolean {
            if (photo.name in failNames) return false
            dest.writeBytes(ByteArray(8) { it.toByte() })
            return true
        }
        override fun nextEvent(): Int? = null
        override fun close() {}

        fun pushPhoto(name: String, handle: Int = 100 + info.size) {
            info[handle] = MtpPhoto(handle, name, 8L)
        }
    }

    private class RecordingListener : TetherSession.Listener {
        val starts = mutableListOf<String>()
        val done = mutableListOf<String>()
        val failed = mutableListOf<String>()
        override fun onDownloadStart(name: String) { starts += name }
        override fun onDownloaded(file: File, pending: Int) { done += file.name }
        override fun onDownloadFailed(name: String, e: Exception) { failed += name }
    }

    private fun newDir(): File {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        return File(ctx.cacheDir, "tether_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @Test
    fun primeSkipsExistingThenDownloadsNewShots() {
        val dir = newDir()
        val fake = FakeBridge()
        fake.pushPhoto("DSC_0001.JPG", 1)
        fake.pushPhoto("DSC_0002.JPG", 2)
        val li = RecordingListener()
        val s = TetherSession(fake, dir, li)

        // 初次 prime：卡内存量零下载、零 info 调用（句柄级快照的提速点）
        assertTrue("prime 轮不应有下载", s.syncOnce().isEmpty())
        assertEquals(0, s.downloaded)
        assertEquals(2, s.cardCount)
        assertTrue("prime 轮不应有文件落地", dir.listFiles().isNullOrEmpty())

        // 拍新片 → 取详情 → 下载落地
        fake.pushPhoto("DSC_0003.JPG", 3)
        val got = s.syncOnce()
        assertEquals("新片应下载 1 张", 1, got.size)
        assertEquals("DSC_0003.JPG", got[0].name)
        assertEquals(8L, got[0].length())
        assertEquals(listOf("DSC_0003.JPG"), li.done)
        assertEquals(1, s.downloaded)
    }

    @Test
    fun sameNameAcrossHandlesKeepsBothPhotos() {
        val dir = newDir()
        val fake = FakeBridge()
        fake.pushPhoto("DSC_0001.JPG", 1)
        val s = TetherSession(fake, dir)
        s.syncOnce()

        fake.pushPhoto("DSC_0002.JPG", 2)
        assertEquals(1, s.syncOnce().size)
        // 双卡、文件夹或编号重置可能产生同名的另一张照片，不能按名字丢掉。
        fake.pushPhoto("DSC_0002.JPG", 77)
        assertEquals(listOf("DSC_0002_2.JPG"), s.syncOnce().map { it.name })
        assertTrue(s.syncOnce().isEmpty())
        assertEquals(2, s.downloaded)
        assertEquals(2, dir.listFiles()!!.size)
    }

    @Test
    fun reconnectPrimesAgainSoNothingRefetched() {
        val dir = newDir()
        val fake = FakeBridge()
        fake.pushPhoto("DSC_0001.JPG", 1)
        TetherSession(fake, dir).syncOnce()

        // 重连：新会话重新 prime（句柄快照），零重下载
        val s2 = TetherSession(fake, dir)
        assertTrue("重连首轮不应重拉已下载文件", s2.syncOnce().isEmpty())
        assertEquals(0, s2.downloaded)
    }

    @Test
    fun downloadFailureRetriesThenGivesUp() {
        val dir = newDir()
        val fake = FakeBridge()
        val li = RecordingListener()
        val s = TetherSession(fake, dir, li)
        s.syncOnce()   // prime（空卡）

        fake.pushPhoto("DSC_BAD.JPG", 1)
        fake.failNames.add("DSC_BAD.JPG")
        // 轮 1 失败、轮 2/3 重试失败（失败句柄移出已知集 → 会重取详情重试）
        assertEquals(0, s.syncOnce().size)
        assertEquals(0, s.syncOnce().size)
        assertEquals(0, s.syncOnce().size)
        assertEquals("连败 3 次都应回报失败", 3, li.failed.size)
        // 第 4 轮起放弃（不再重试也不再回报）
        assertEquals(0, s.syncOnce().size)
        assertEquals("放弃后不应继续报失败", 3, li.failed.size)
        assertFalse("失败文件不应残留在落地目录",
                    File(dir, "DSC_BAD.JPG").exists())
    }

    @Test
    fun emptyDownloadCountsAsFailure() {
        val dir = newDir()
        var added = false
        val fake = object : MtpBridge {
            override val displayName = "Empty"
            override fun listPhotoHandles(): IntArray = if (added) intArrayOf(1) else intArrayOf()
            override fun photoInfo(handle: Int) = MtpPhoto(1, "DSC_0001.JPG", 8L)
            override fun download(photo: MtpPhoto, dest: File): Boolean {
                dest.createNewFile()   // 0 字节 = importFile 未产出数据
                return true
            }
            override fun nextEvent(): Int? = null
            override fun close() {}
        }
        val s = TetherSession(fake, dir)
        s.syncOnce()
        added = true
        assertTrue(s.syncOnce().isEmpty())
        assertEquals("0 字节产物应按失败处理", 0, s.downloaded)
        assertFalse(File(dir, "DSC_0001.JPG").exists())
    }

    @Test
    fun existingFileFromAnotherCameraIsNeverReusedOrDeleted() {
        val dir = newDir()
        val old = File(dir, "DSC_0001.JPG").apply { writeText("previous camera") }
        val fake = FakeBridge()
        val s = TetherSession(fake, dir)
        s.syncOnce()
        fake.pushPhoto(old.name, 1)
        val got = s.syncOnce().single()
        assertEquals("DSC_0001_2.JPG", got.name)
        assertEquals("previous camera", old.readText())
        assertEquals(8L, got.length())
    }

    @Test
    fun incompleteTransferIsRetriedAndNeverPublished() {
        val dir = newDir()
        val fake = FakeBridge()
        val s = TetherSession(fake, dir)
        s.syncOnce()
        fake.info[1] = MtpPhoto(1, "DSC_SHORT.JPG", 100L)
        repeat(3) { assertTrue(s.syncOnce().isEmpty()) }
        assertEquals(0, s.downloaded)
        assertTrue(dir.listFiles().isNullOrEmpty())
    }

    @Test
    fun transientObjectInfoFailureDoesNotLoseNewPhoto() {
        val dir = newDir()
        var added = false
        var first = true
        val fake = object : MtpBridge {
            override val displayName = "Delayed metadata"
            override fun listPhotoHandles() = if (added) intArrayOf(1) else intArrayOf()
            override fun photoInfo(handle: Int): MtpPhoto {
                if (first) { first = false; throw java.io.IOException("busy") }
                return MtpPhoto(handle, "LATE.JPG", 3)
            }
            override fun download(photo: MtpPhoto, dest: File): Boolean {
                dest.writeBytes(byteArrayOf(1, 2, 3)); return true
            }
            override fun nextEvent(): Int? = null
            override fun close() {}
        }
        val s = TetherSession(fake, dir)
        s.syncOnce()
        added = true
        assertTrue(s.syncOnce().isEmpty())
        assertEquals("LATE.JPG", s.syncOnce().single().name)
        assertEquals(1, s.downloaded)
    }

    @Test
    fun invalidCameraFilenameCannotEscapeDownloadDirectory() {
        val dir = newDir()
        val fake = FakeBridge()
        val s = TetherSession(fake, dir)
        s.syncOnce()
        fake.pushPhoto("../ESCAPE.JPG", 1)
        assertTrue(s.syncOnce().isEmpty())
        assertTrue(dir.listFiles().isNullOrEmpty())
    }

    @Test
    fun nonPhotoHandlesAreSkippedSilently() {
        val dir = newDir()
        val fake = FakeBridge()
        val li = RecordingListener()
        val s = TetherSession(fake, dir, li)
        s.syncOnce()   // prime（空卡）

        // 兜底全量句柄列表里的视频/RAW：photoInfo 返回 null → 静默跳过
        fake.info[9] = MtpPhoto(9, "DSC_0009.NEF", 8L)
        fake.pushPhoto("DSC_0010.JPG", 10)
        val got = s.syncOnce()
        assertEquals("只应下载照片", listOf("DSC_0010.JPG"), got.map { it.name })
        assertTrue(li.failed.isEmpty())
    }

    @Test
    fun photoExtensionFilter() {
        for (ok in listOf("DSC_0001.JPG", "DSC_0002.jpeg", "DSC_0003.HEIF",
                          "DSC_0004.hif"))
            assertTrue("$ok 应识别为照片", AndroidMtpBridge.isPhoto(ok))
        for (no in listOf("DSC_0005.NEF", "DSC_0006.MOV", "DSC_0007", ""))
            assertFalse("$no 不应识别为照片", AndroidMtpBridge.isPhoto(no))
    }
}
