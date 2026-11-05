package com.colortrace.tether

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/**
 * DeviceInfo 数据集解析测试（2026-10-20 真机日志驱动的修复）。
 *
 * 背景：Z30 真机日志里 `DeviceInfo 解析薄 di=null`——旧实现按"extid 后直接是
 * null 结尾字符串"读，而尼康实际多一个 u16 `VendorExtensionVersion`（0x006E）
 * 且字符串是 ISO count-byte 形态，于是把 `0x22`（count=34）当成了字符 "∀"。
 * 后果不是崩，而是**拿不到 Manufacturer/Model**：机型识别只能靠握手名，
 * 显示名也只能回退。
 *
 * 这里锁三件事：① 尼康/MTP 口径能解；② 老 ISO 口径不回归；③ 截断/垃圾数据
 * 一律返回 null，**绝不吐乱码**（脏数据被当成型号比解析失败更危险）。
 */
@RunWith(AndroidJUnit4::class)
class PtpDeviceInfoTest {

    @Test
    fun nikonMtpLayoutParses() {
        val data = build(
            extVersion = 110,
            desc = "Microsoft.com/DeviceServices: 1.0",
            countByteStrings = true,
            manufacturer = "NIKON CORPORATION",
            model = "Z 30",
            opCount = 95,
        )
        val di = PtpIp.parseDeviceInfo(data)
        assertEquals("Microsoft.com/DeviceServices: 1.0", di?.vendorExtDesc)
        assertEquals("NIKON CORPORATION", di?.manufacturer)
        assertEquals("Z 30", di?.model)

        // 端到端：DeviceInfo 的型号要能进机型表（Z 30 → Z30）
        val p = CameraProfiles.resolve("Z_30_99999999", di?.model, di?.manufacturer)
        assertEquals("nikon-z30", p.id)
    }

    @Test
    fun isoNullTermLayoutStillParses() {
        // 老口径：extid 后直接 null 结尾 UTF-16LE（无 count 字节）
        val data = build(
            extVersion = null,
            desc = "none",
            countByteStrings = false,
            manufacturer = "NIKON CORPORATION",
            model = "Z8",
            opCount = 7,
        )
        val di = PtpIp.parseDeviceInfo(data)
        assertEquals("none", di?.vendorExtDesc)
        assertEquals("NIKON CORPORATION", di?.manufacturer)
        assertEquals("Z8", di?.model)
    }

    @Test
    fun realZ30PrefixIsRejectedCleanly() {
        // 真机日志里的前 96 字节（数组被截断）——必须返回 null 而不是乱码型号
        val prefix = "6400ffffffff6e00224d006900630072006f0073006f00660074002e0063006f006d002f" +
                "00440065007600690063006500530065007200760069006300650073003a00200031002e" +
                "003000000000005f00000001100210031004100510061007"
        assertNull(PtpIp.parseDeviceInfo(hexToBytes(prefix)))
    }

    @Test
    fun garbageIsRejected() {
        assertNull(PtpIp.parseDeviceInfo(ByteArray(0)))
        assertNull(PtpIp.parseDeviceInfo(ByteArray(9)))
        // 全是 0xFF 的脏数据不能炸，也不能解出型号
        assertNull(PtpIp.parseDeviceInfo(ByteArray(64) { 0xFF.toByte() }))
        // 截断在字符串中间
        val ok = build(110, "Microsoft.com/DeviceServices: 1.0", true,
                       "NIKON CORPORATION", "Z 30", 95)
        assertNull(PtpIp.parseDeviceInfo(ok.copyOfRange(0, 20)))
    }

    // ---- 造数据集 ----

    /**
     * 按 ISO DeviceInfo 布局造一份：u16 标准版本 + u32 扩展 ID + [u16 扩展版本?]
     * + 扩展描述 + u16 功能模式 + 5×A16u + 厂商/型号/版本/序列号。
     */
    private fun build(
        extVersion: Int?,
        desc: String,
        countByteStrings: Boolean,
        manufacturer: String,
        model: String,
        opCount: Int,
    ): ByteArray = ByteArrayOutputStream().apply {
        write(le(2, 100))                       // StandardVersion = 1.00
        write(le(4, 0xFFFFFFFFL))               // VendorExtensionID
        if (extVersion != null) write(le(2, extVersion.toLong()))
        write(str(desc, countByteStrings))
        write(le(2, 0))                         // FunctionalMode
        write(a16((0 until opCount).map { 0x1001 + it }))
        write(a16(listOf(0x4002, 0x4003)))      // Events
        write(a16(listOf(0x5001, 0x5003)))      // DeviceProps
        write(a16(listOf(0x3801)))              // CaptureFormats
        write(a16(listOf(0x3801, 0x3808)))      // ImageFormats
        write(str(manufacturer, countByteStrings))
        write(str(model, countByteStrings))
        write(str("1.00", countByteStrings))
        write(str("0000000", countByteStrings))
    }.toByteArray()

    private fun str(s: String, countByte: Boolean): ByteArray =
        if (countByte) PtpIp.ptpString(s) else PtpIp.nullTermUtf16(s)

    private fun a16(values: List<Int>): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(le(4, values.size.toLong()))
        for (v in values) b.write(le(2, v.toLong()))
        return b.toByteArray()
    }

    private fun le(bytes: Int, v: Long): ByteArray = ByteArray(bytes).also {
        for (i in 0 until bytes) it[i] = ((v shr (8 * i)) and 0xFF).toByte()
    }

    private fun hexToBytes(h: String): ByteArray =
        h.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
