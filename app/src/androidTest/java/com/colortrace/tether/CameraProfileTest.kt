package com.colortrace.tether

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 机型能力表测试（多机型 A 层，纯逻辑、无 socket）。
 *
 * 锁三件事——任何一条破了都会变成"用户在真机上看到错的菜单路径/用错方言"：
 *  1. **识别**：握手名（`Z_30_<serial>` 形态）与 DeviceInfo 型号都能查表，
 *     长别名不被短别名截胡（Z50II 不能落成 Z50），查不到 → 保守回退；
 *  2. **能力**：有「照相机控制」的机型（NX Tether 无线名单）与只有 AP 的机型
 *     不能混；回退档**不许**声明照相机控制（会教用户白试）；
 *  3. **方言**：尼康全系 = DataPhase 2 + 文件名偏移 [42,52]；而 [PtpIp.parseObjectInfo]
 *     真的按传入偏移解析（换方言必须真生效，否则参数化等于没做）。
 */
@RunWith(AndroidJUnit4::class)
class CameraProfileTest {

    // ---- 识别：握手名 ----

    @Test
    fun resolveZ30FromHandshakeName() {
        // Z30 真机握手名形态（序列号不入文档，这里用假序列）
        val p = CameraProfiles.resolve("Z_30_00000000", null)
        assertEquals("nikon-z30", p.id)
        assertEquals(Confidence.VERIFIED, p.confidence)
        assertTrue(p.supportsWifiAp)
        assertTrue(p.supportsUsb)
        assertFalse("Z30 无「照相机控制」", p.supportsWifiControl)
    }

    @Test
    fun resolveProBodiesFromHandshakeName() {
        assertEquals("nikon-z8", CameraProfiles.resolve("Z_8_12345678", null).id)
        assertEquals("nikon-z9", CameraProfiles.resolve("Z_9_12345678", null).id)
        // Z6III 握手名未实证：两种可能形态都要能命中（"Z_6_3_" / "Z6III"）
        assertEquals("nikon-z6iii", CameraProfiles.resolve("Z_6_3_12345678", null).id)
        assertEquals("nikon-z6iii", CameraProfiles.resolve("Z6III", null).id)
        // 有「照相机控制」的机型必须带上这个能力位
        assertTrue(CameraProfiles.resolve("Z_8_12345678", null).supportsWifiControl)
    }

    @Test
    fun longestAliasWinsSoIinotSwallowedByBase() {
        // 归一化后 "Z_50_2_xxx" → "Z502XXX"：必须落 Z50II 而不是 Z50
        assertEquals("nikon-z50ii", CameraProfiles.resolve("Z_50_2_12345678", null).id)
        assertEquals("nikon-z50", CameraProfiles.resolve("Z_50_12345678", null).id)
        assertEquals("nikon-z5ii", CameraProfiles.resolve("Z_5_2_12345678", null).id)
        assertEquals("nikon-z5", CameraProfiles.resolve("Z_5_12345678", null).id)
        assertEquals("nikon-z6ii", CameraProfiles.resolve("Z_6_2_12345678", null).id)
        assertEquals("nikon-z6", CameraProfiles.resolve("Z_6_12345678", null).id)
    }

    // ---- 识别：DeviceInfo 型号 ----

    @Test
    fun resolveFromDeviceInfoModelAndManufacturer() {
        val p = CameraProfiles.resolve(null, "Z 8", "NIKON CORPORATION")
        assertEquals("nikon-z8", p.id)
        assertEquals("尼康 Z8", p.fullName)
        // 单反菜单用词是「连接至智能设备」（不是「连接到」）
        val d = CameraProfiles.resolve(null, "D850", "Nikon Corporation")
        assertEquals("nikon-d850", d.id)
        assertEquals("「连接至智能设备」→「Wi-Fi 连接」", d.menuPathText)
    }

    @Test
    fun unknownModelFallsBackConservatively() {
        // 未识别尼康机身：只声明 USB + AP，不许声明照相机控制
        val p = CameraProfiles.resolve("Z_99_12345678", "Z99", "NIKON CORPORATION")
        assertEquals("nikon-unknown", p.id)
        assertTrue(p.isFallback)
        assertTrue(p.supportsWifiAp)
        assertFalse(p.supportsWifiControl)
        // 文案回退尼康通用路径（与改造前 Z30 的引导一致）
        assertEquals("「连接至智能设备」→「Wi-Fi 连接」", p.menuPathText)
    }

    @Test
    fun unknownBrandFallsBackToUsbOnly() {
        val p = CameraProfiles.resolve("EOS R5", "EOS R5", "Canon Inc.")
        assertEquals(Brand.CANON, p.brand)
        assertTrue("品牌已知但表里没机型 → 该品牌回退档", p.id.endsWith("-unknown"))
        assertTrue(p.isFallback)
        assertTrue(p.supportsUsb)
        assertFalse("跨品牌 B 层未做，不能声明 AP 通道有把握", p.supportsWifiAp)
    }

    @Test
    fun blankInputsNeverThrow() {
        assertEquals("unknown", CameraProfiles.resolve(null, null, null).id)
        assertEquals("unknown", CameraProfiles.resolve("", "", "").id)
        // 纯符号/空白不炸，也不误判
        assertNotEquals("nikon-z8", CameraProfiles.resolve("___", "  ", null).id)
    }

    @Test
    fun prefixMustEndAtSegmentBoundary() {
        // ★ 插桩抓到的真 bug：只按前缀匹配时 "Z_99_…" 会被 Z9 截胡。
        // 规则修正 = 前缀必须落在段首（原始串那里要有分隔符）。
        assertNotEquals("nikon-z9",
                        CameraProfiles.resolve("Z_99_12345678", "Z99", "NIKON").id)
        // 分隔符形态正常识别（Z30 真机握手名形态）
        assertEquals("nikon-z30", CameraProfiles.resolve("Z_30_0639", null).id)
        // 无分隔符的连写名（未实证形态）→ 保守回退，不猜
        assertTrue(CameraProfiles.resolve("Z300639", null).isFallback)
    }

    // ---- 能力：官方文档口径 ----

    @Test
    fun cameraControlCapabilityMatchesNikonWirelessList() {
        // NX Tether 无线兼容名单：Z9/Z8/Z6III/Z5II/Zf/Z50II/ZR
        val control = listOf("Z9", "Z8", "Z6III", "Z5II", "Zf", "Z50II", "ZR")
        for (name in control) {
            val p = CameraProfiles.resolve(null, name, "Nikon")
            assertTrue("$name 应有照相机控制", p.supportsWifiControl)
        }
        // 名单外（Z30/Z50/Zfc/Z5/Z6II…）只有 AP
        val apOnly = listOf("Z30", "Z50", "Zfc", "Z5", "Z6II", "Z7II", "D780", "D850")
        for (name in apOnly) {
            val p = CameraProfiles.resolve(null, name, "Nikon")
            assertFalse("$name 不该有照相机控制", p.supportsWifiControl)
            assertTrue("$name 应支持相机热点", p.supportsWifiAp)
        }
    }

    // ---- 文案参数化 ----

    @Test
    fun wifiStepsComeFromProfileMenuPath() {
        val z8 = CameraProfiles.Z8
        val steps = z8.wifiSteps()
        assertEquals(4, steps.size)
        assertTrue(steps[0].startsWith(
            "相机菜单：「连接至智能设备」→「Wi-Fi 连接（AP mode）」，屏显 SSID 与密码"))
        assertTrue(steps[2].contains("192.168.1.1"))
        // 断线提示是用户定稿原话，参数化不许改字
        assertEquals(CameraProfile.DEFAULT_DISCONNECT_HINT, steps[3])
        // 单反路径走「连接至」
        assertTrue(CameraProfiles.D780.wifiSteps()[0].contains("「连接至智能设备」"))
        // 未知档 = 尼康通用（与改造前 WIFI_STEPS 逐字一致）
        val fallback = CameraProfiles.UNKNOWN_NIKON.wifiSteps()
        assertEquals(
            "相机菜单：「连接至智能设备」→「Wi-Fi 连接」，屏显 SSID 与密码",
            fallback[0])
        assertEquals("「相机 IP」保持默认 192.168.1.1 即可（相机热点是固定地址）",
                     fallback[2])
    }

    // ---- 方言 ----

    @Test
    fun allNikonProfilesShareVerifiedDialect() {
        for (p in CameraProfiles.NIKON) {
            assertEquals("${p.id} DataPhase", PtpIp.DATA_PHASE_HAS_DATA,
                         p.dialect.dataPhase)
            assertEquals("${p.id} 偏移", listOf(42, 52),
                         p.dialect.objectInfoNameOffsets)
        }
        // 回退档同样吃尼康口径（否则未知机型会全空）
        assertEquals(PtpDialect.NIKON, CameraProfiles.UNKNOWN_NIKON.dialect)
    }

    @Test
    fun parseObjectInfoHonorsDialectOffsets() {
        // ISO 标准布局（固定段 42 后直接是文件名）
        val iso = objectInfoBytes(tail = 0, name = "DSC_0100.JPG")
        assertEquals("DSC_0100.JPG", PtpIp.parseObjectInfo(iso, listOf(42))?.name)
        // 只给 52 档 → 解不出（证明参数真的在起作用，不是永远双档兜底）
        assertEquals(null, PtpIp.parseObjectInfo(iso, listOf(52)))

        // 尼康布局（多 10 字节私有尾段）
        val nikon = objectInfoBytes(tail = 10, name = "Z30_0639.JPG")
        assertEquals("Z30_0639.JPG", PtpIp.parseObjectInfo(nikon, listOf(52))?.name)
        assertEquals("Z30_0639.JPG",
                     PtpIp.parseObjectInfo(nikon, listOf(42, 52))?.name)
        assertEquals(null, PtpIp.parseObjectInfo(nikon, listOf(42)))
    }

    // ---- 官方文档复核后的收敛项：PC 通道路径 / 未知机型偏移扫描 ----

    @Test
    fun pcChannelPathOnlyForControlCapableBodies() {
        // 「连接到计算机 → 连接类型 → 照相机控制」只给官方 NX Tether 无线名单机型填
        assertEquals("「连接到计算机」→「连接类型」→「照相机控制」",
                     CameraProfiles.Z8.pcMenuPathText)
        assertEquals("「连接到计算机」→「连接类型」→「照相机控制」",
                     CameraProfiles.Z50II.pcMenuPathText)
        // 没有照相机控制的机型不填，避免 UI/文档暗示"这条路能用"
        assertNull(CameraProfiles.Z30.pcMenuPath)
        assertNull(CameraProfiles.Z6II.pcMenuPath)
        assertNull(CameraProfiles.D780.pcMenuPath)
    }

    @Test
    fun scanFindsUnknownObjectInfoOffset() {
        // 未入表机型的文件名偏移（假设 60）：表内候选 [42,52] 解不出 → 扫描自愈
        val unknown = objectInfoBytes(tail = 18, name = "NIKON_0001.JPG")
        assertNull(PtpIp.parseObjectInfo(unknown, listOf(42, 52)))
        val hit = PtpIp.scanObjectInfoNameOffset(unknown)
        assertEquals(60, hit?.second)
        assertEquals("NIKON_0001.JPG", hit?.first?.name)

        // 已知机型（Z30 = 52）扫描也应命中正确位置
        val z30 = objectInfoBytes(tail = 10, name = "Z30_0679.JPG")
        assertEquals(52, PtpIp.scanObjectInfoNameOffset(z30)?.second)

        // 正文里偶然的字符流不该被当成文件名（扩展名强校验）
        val noName = ByteArray(80) { (it % 7 + 0x30).toByte() }
        assertNull(PtpIp.scanObjectInfoNameOffset(noName))
    }

    /** 造一份 ObjectInfo 数据集：42 字节 ISO 固定段 + tail 私有尾段 + 文件名。 */
    private fun objectInfoBytes(tail: Int, name: String, size: Int = 2048): ByteArray {
        val b = java.io.ByteArrayOutputStream()
        fun u16(v: Int) = b.write(byteArrayOf((v and 0xFF).toByte(),
                                             ((v shr 8) and 0xFF).toByte()))
        fun u32(v: Int) = b.write(byteArrayOf((v and 0xFF).toByte(),
                                             ((v shr 8) and 0xFF).toByte(),
                                             ((v shr 16) and 0xFF).toByte(),
                                             ((v shr 24) and 0xFF).toByte()))
        u32(0x00010001)                 // StorageID
        u16(PtpIp.FORMAT_JPEG)          // ObjectFormat
        u16(0)                          // Protection
        u32(size)                       // CompressedSize
        u16(0); u32(0)                  // ThumbFormat / ThumbSize
        u16(160); u16(120)              // Thumb 宽高
        u16(6000); u16(4000); u16(24)   // 图像宽高/位深
        u32(0)                          // Parent
        u16(0); u32(0); u32(0)          // Assoc / Desc / Sequence（至此 42B）
        repeat(tail) { b.write(0) }
        b.write(PtpIp.ptpString(name))
        b.write(PtpIp.ptpString(""))
        return b.toByteArray()
    }
}
