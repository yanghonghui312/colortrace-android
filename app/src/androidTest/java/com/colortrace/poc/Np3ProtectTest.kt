package com.colortrace.poc

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.colortrace.engine.ContentModel
import com.colortrace.engine.np3.Np3Codec
import com.colortrace.engine.np3.Np3Recipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.dnn.Dnn
import org.opencv.dnn.Net

/**
 * M12f 分区保护 × 云创（NP3）管线锚：保护 = NP3 六阶段照跑、渲染后按
 * 权重图逐像素衰减风格（keepMap/keepGain）。
 *
 * 关卡：①恒等迁移 REGION 档产出 skinMask（跨段大图、尺寸/值域/检出皮肤）；
 * ②protectionMask 与实际保护同源（× protect）；③protect=0 ≡ 无保护档
 * （u8 逐位）；④protect=1 确实改变输出（皮肤椭圆测试图）；⑤CHROMA mask
 * 不需要分割网、REGION 缺网诚实回退；⑥导出链（processToJpeg 的 takeSkinMask
 * 接线）与预览链同走保护。
 */
@RunWith(AndroidJUnit4::class)
class Np3ProtectTest {

    private lateinit var selfie: Net
    private val model = ContentModel.None()

    @Before
    fun setUp() {
        assertTrue("OpenCV native 加载失败", OpenCVLoader.initLocal())
        val bytes = TestIO.assetBytes("selfie_multiclass.onnx")
        val m = Mat(1, bytes.size, CvType.CV_8U)
        m.put(0, 0, bytes)
        selfie = Dnn.readNetFromONNX(MatOfByte(m))
        m.release()
    }

    /** 与 TiledTest 同款确定性测试图：渐变天 + 肤色椭圆 + 暗前景。 */
    private fun makeBitmap(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val fy = y.toFloat() / h
                val fx = x.toFloat() / w
                val r = (40 + 160 * fx * (1 - fy)).toInt().coerceIn(0, 255)
                val g = (90 + 60 * fy).toInt().coerceIn(0, 255)
                val b = (200 - 80 * fy).toInt().coerceIn(0, 255)
                px[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            for (x in 0 until w) {
                val dx = (x - w * 0.5f) / (w * 0.3f)
                val dy = (y - h * 0.45f) / (h * 0.25f)
                if (dx * dx + dy * dy < 1f) {
                    px[y * w + x] = (0xFF shl 24) or (226 shl 16) or (172 shl 8) or 148
                }
            }
            if (y > h * 0.85f) {
                for (x in 0 until w) {
                    val p = px[y * w + x]
                    px[y * w + x] = (p and 0x00FFFFFF) shr 1 or (0xFF shl 24)
                }
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun np3Recipe(): Np3Recipe =
        Np3Codec.parse(TestIO.assetBytes("np3/tonecurve-black.NP3"))

    private fun bitmapPixels(bmp: Bitmap): IntArray {
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return px
    }

    // ---- ① 恒等迁移 REGION：skinMask 产出（跨段大图覆盖 bb 全段/末段路径） ----

    @Test
    fun identityMigrationRegionProducesSkinMask() {
        // 1200×520 = 624K 像素 > 512K/段 ⇒ 2 段（OOM 教训：测试图必须覆盖跨段）
        val w = 1200; val h = 520
        val bmp = makeBitmap(w, h)
        val p = TiledPipeline(model, selfie)
        val mig = p.identityMigration(bmp, ProtectMode.REGION)
        try {
            val mask = mig.skinMask
            assertNotNull("REGION 恒等迁移必须产出 skinMask", mask)
            assertEquals(w, mask!!.cols()); assertEquals(h, mask.rows())
            val f = FloatArray(w * h)
            mask.get(0, 0, f)
            for (v in f) assertTrue("mask 值域 [0,1]（实测 $v）",
                                    v in -1e-3f..1f + 1e-3f)
            assertTrue("肤色椭圆应被检出（peak=${p.regionSkinPeak(mig)}）",
                       p.regionSkinPeak(mig) > 0.1f)
        } finally {
            mig.release()
            bmp.recycle()
        }
    }

    // ---- ② protectionMask 与实际保护同源 ----

    @Test
    fun protectionMaskMatchesSkinMaskTimesProtect() {
        val bmp = makeBitmap(256, 192)
        val p = TiledPipeline(model, selfie)
        val mig = p.identityMigration(bmp, ProtectMode.REGION)
        try {
            val m1 = p.protectionMask(mig, 1f)
            val mHalf = p.protectionMask(mig, 0.5f)
            assertEquals(bmp.width * bmp.height, m1.size)
            for (i in m1.indices) {
                assertEquals("mask×0.5 与 protectionMask(0.5) 应一致（#$i）",
                             m1[i] * 0.5f, mHalf[i], 1e-6f)
            }
            // OFF 档：诚实给全零（UI 口径）
            val migOff = TiledPipeline(model, selfie)
                .identityMigration(bmp, ProtectMode.OFF)
            val offMask = p.protectionMask(migOff, 1f)
            for (v in offMask) assertEquals("OFF 档保护蒙版应全零", 0f, v, 0f)
            migOff.release()
        } finally {
            mig.release()
            bmp.recycle()
        }
    }

    // ---- ③ protect=0 ≡ 无保护档（u8 逐位） ----

    @Test
    fun protectZeroEqualsNoProtection() {
        val r = np3Recipe()
        val bmp = makeBitmap(256, 192)
        val p = TiledPipeline(model, selfie)
        val mR = p.identityMigration(bmp, ProtectMode.REGION)
        val outR = p.renderResult(mR, strength = 1f, protect = 0f,
                                  np3 = r, np3Strength = 1f).bitmap
        mR.release()
        val mO = p.identityMigration(bmp, ProtectMode.OFF)
        val outO = p.renderResult(mO, strength = 1f, protect = 1f,
                                  np3 = r, np3Strength = 1f).bitmap
        mO.release()
        org.junit.Assert.assertArrayEquals("protect=0 必须与无保护档逐位一致",
                                           bitmapPixels(outO), bitmapPixels(outR))
        outR.recycle(); outO.recycle()
        bmp.recycle()
    }

    // ---- ④ protect=1 确实改变输出（mask>0 处风格被衰减） ----

    @Test
    fun protectFullChangesOutput() {
        val r = np3Recipe()
        val bmp = makeBitmap(256, 192)
        val p = TiledPipeline(model, selfie)
        val mR = p.identityMigration(bmp, ProtectMode.REGION)
        val outP = p.renderResult(mR, strength = 1f, protect = 1f,
                                  np3 = r, np3Strength = 1f).bitmap
        mR.release()
        val mO = p.identityMigration(bmp, ProtectMode.OFF)
        val outF = p.renderResult(mO, strength = 1f, protect = 1f,
                                  np3 = r, np3Strength = 1f).bitmap
        mO.release()
        val a = bitmapPixels(outP); val b = bitmapPixels(outF)
        var diffs = 0; var mx = 0
        for (i in a.indices) {
            val d = maxOf(kotlin.math.abs((a[i] shr 16 and 0xFF) - (b[i] shr 16 and 0xFF)),
                          kotlin.math.abs((a[i] shr 8 and 0xFF) - (b[i] shr 8 and 0xFF)),
                          kotlin.math.abs((a[i] and 0xFF) - (b[i] and 0xFF)))
            if (d > 0) diffs++
            mx = maxOf(mx, d)
        }
        assertTrue("分区保护应改变输出（diffs=$diffs maxΔ=$mx）", diffs > 0)
        assertTrue("保护改幅应可感知（maxΔ=$mx）", mx >= 2)
        outP.recycle(); outF.recycle()
        bmp.recycle()
    }

    // ---- ⑤ CHROMA 无需分割网；REGION 缺网诚实回退（mask=null） ----

    @Test
    fun chromaMaskWorksWithoutNetAndRegionFallsBackHonest() {
        val bmp = makeBitmap(96, 64)
        val pNoNet = TiledPipeline(model, selfieNet = null)
        val migC = pNoNet.identityMigration(bmp, ProtectMode.CHROMA)
        try {
            assertNotNull("CHROMA mask 不需要分割网", migC.skinMask)
            val f = FloatArray(96 * 64)
            migC.skinMask!!.get(0, 0, f)
            assertTrue("肤色隶属度应在 [0,1]", f.all { it in 0f..1f })
        } finally {
            migC.release()
        }
        val migR = pNoNet.identityMigration(bmp, ProtectMode.REGION)
        try {
            assertNull("REGION 缺分割网应回退（mask=null，日志有因）", migR.skinMask)
        } finally {
            migR.release()
        }
        bmp.recycle()
    }

    // ---- ⑥ 导出链同走保护（takeSkinMask 接线 + 产物差异） ----

    @Test
    fun exportPathHonorsProtection() {
        val r = np3Recipe()
        val p = TiledPipeline(model, selfie)
        val b0 = makeBitmap(96, 64)
        val j0 = p.processToJpeg(b0, ProtectMode.REGION, strength = 1f,
                                 protect = 0f, np3 = r, np3Strength = 1f)
        val b1 = makeBitmap(96, 64)
        val j1 = p.processToJpeg(b1, ProtectMode.REGION, strength = 1f,
                                 protect = 1f, np3 = r, np3Strength = 1f)
        assertNotEquals("导出产物应随保护档不同（JPEG 字节级）",
                        j0.bytes.contentHashCode(), j1.bytes.contentHashCode())
    }
}
