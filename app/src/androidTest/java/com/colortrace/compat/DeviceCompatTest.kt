package com.colortrace.compat

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 跨机型/跨 ROM 兼容层（`compat/DeviceCompat.kt`）的插桩测试。
 *
 * 这层的输入全是 `Build.*` 字符串与 API 级别，所以**可以脱机验证**——不需要
 * 真的借到小米/OPPO/华为的机器，也能锁住"品牌认对没、指引给全没"。
 * 真机只有 vivo X100 Pro 的情况下，这是唯一能保证别家不出洋相的手段。
 */
@RunWith(AndroidJUnit4::class)
class DeviceCompatTest {

    // ---- 品牌识别：照着各家真实 Build 值填（见类注释的实测口径） ----

    @Test
    fun oemRecognisesRealBuildValues() {
        // iQOO 报 vivo；Redmi/POCO 报 Xiaomi；一加/realme 报自己名字
        assertEquals(Oem.VIVO, DeviceCompat.oemOf("vivo", "vivo"))
        assertEquals(Oem.VIVO, DeviceCompat.oemOf("vivo", "iQOO"))
        assertEquals(Oem.OPPO, DeviceCompat.oemOf("OPPO", "OPPO"))
        assertEquals(Oem.OPPO, DeviceCompat.oemOf("OnePlus", "OnePlus"))
        assertEquals(Oem.OPPO, DeviceCompat.oemOf("realme", "realme"))
        assertEquals(Oem.XIAOMI, DeviceCompat.oemOf("Xiaomi", "Redmi"))
        assertEquals(Oem.XIAOMI, DeviceCompat.oemOf("Xiaomi", "POCO"))
        assertEquals(Oem.SAMSUNG, DeviceCompat.oemOf("samsung", "samsung"))
        assertEquals(Oem.MEIZU, DeviceCompat.oemOf("Meizu", "meizu"))
    }

    @Test
    fun honorIsCheckedBeforeHuawei() {
        // 荣耀独立后报 HONOR；但老机型仍报 HUAWEI——两者都必须落在"有 OTG 开关"的档，
        // 且 HONOR 不能被 HUAWEI 分支吃掉（文案里品牌名不一样）
        assertEquals(Oem.HONOR, DeviceCompat.oemOf("HONOR", "HONOR"))
        assertEquals(Oem.HUAWEI, DeviceCompat.oemOf("HUAWEI", "HUAWEI"))
        assertTrue(Oem.HONOR.otgSwitchMatters)
        assertTrue(Oem.HUAWEI.otgSwitchMatters)
    }

    @Test
    fun unknownManufacturerFallsBackToOther() {
        assertEquals(Oem.OTHER, DeviceCompat.oemOf(null, null))
        assertEquals(Oem.OTHER, DeviceCompat.oemOf("", ""))
        assertEquals(Oem.OTHER, DeviceCompat.oemOf("Google", "Pixel"))
    }

    // ---- 前台服务类型：dataSync 的 6 小时上限是这次改动的起因 ----

    @Test
    fun foregroundTypeIsConnectedDeviceOnQAndAbove() {
        // API 28 没有 connectedDevice 类型值 → 传 0（不声明类型）
        assertEquals(0, DeviceCompat.foregroundTypeFor(26))
        assertEquals(0, DeviceCompat.foregroundTypeFor(28))
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            DeviceCompat.foregroundTypeFor(29))
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            DeviceCompat.foregroundTypeFor(34))
    }

    // ---- 指引文案：每个品牌都必须有话说（漏一个分支 = 那个品牌的用户看到空白） ----

    @Test
    fun everyOemHasNonEmptyGuidance() {
        for (oem in Oem.entries) {
            assertTrue("${oem.label} 缺 OTG 指引", DeviceCompat.otgHint(oem).isNotBlank())
            assertTrue("${oem.label} 缺 WLAN 指引", DeviceCompat.wifiKeepHint(oem).isNotBlank())
            assertTrue("${oem.label} 的 OTG 指引没提 OTG",
                DeviceCompat.otgHint(oem).contains("OTG"))
        }
    }

    @Test
    fun otgGuidanceCarriesTheRightMenuPath() {
        // 路径写错等于没写：vivo 在「其他网络与连接」，OPPO 在「其他设置」，小米在「连接与共享」
        assertTrue(DeviceCompat.otgHint(Oem.VIVO).contains("其他网络与连接"))
        assertTrue(DeviceCompat.otgHint(Oem.OPPO).contains("其他设置"))
        assertTrue(DeviceCompat.otgHint(Oem.XIAOMI).contains("连接与共享"))
        assertTrue(DeviceCompat.otgHint(Oem.HUAWEI).contains("更多连接"))
        // vivo 的"闲置自动关"是真坑，必须写出来（官方支持文档原文）
        assertTrue(DeviceCompat.otgHint(Oem.VIVO).contains("自动关"))
        // OPPO 插着线时开关置灰，也是官方文档明写的
        assertTrue(DeviceCompat.otgHint(Oem.OPPO).contains("灰"))
    }

    @Test
    fun wifiHintNamesTheOemSettingNotGenericAdvice() {
        assertTrue(DeviceCompat.wifiKeepHint(Oem.XIAOMI).contains("WLAN 助理"))
        assertTrue(DeviceCompat.wifiKeepHint(Oem.OPPO).contains("网络助理"))
        assertTrue(DeviceCompat.wifiKeepHint(Oem.HUAWEI).contains("WLAN+"))
    }

    // ---- USB 页签指引：前三步必须逐字不变，第四步只给需要的品牌 ----

    @Test
    fun usbStepsKeepBaseStepsAndAddOtgOnlyWhenNeeded() {
        val base = DeviceCompat.usbSteps(Oem.SAMSUNG)
        assertEquals(3, base.size)
        assertTrue(base[0].contains("PTP/MTP"))
        assertTrue(base[1].contains("OTG"))
        assertTrue(base[2].contains("相机无法拍摄"))
        // 三星/其他品牌不加第四条（它们没有需要用户去开的 OTG 开关）
        assertEquals(base, DeviceCompat.usbSteps(Oem.SAMSUNG))
        assertEquals(base, DeviceCompat.usbSteps(Oem.OTHER))

        for (oem in listOf(Oem.VIVO, Oem.OPPO, Oem.XIAOMI, Oem.HONOR, Oem.HUAWEI, Oem.MEIZU)) {
            val steps = DeviceCompat.usbSteps(oem)
            assertEquals("${oem.label} 应是四步", 4, steps.size)
            assertEquals(base, steps.take(3))
            assertTrue("${oem.label} 第四步没带 OTG", steps[3].startsWith("④"))
        }
    }

    // ---- 设备事实采集：不能因为某一项读不到就整页崩 ----

    @Test
    fun hintsDoNotLeakBrandNames() {
        // 2026-10-21 用户点单的细节：文案里不许出现品牌名——每台机只看自己那条路径，
        // 前面挂个"vivo/iQOO："会让别的机型看着像没适配。品牌只用来选分支，不上文案。
        val brands = listOf("vivo", "iQOO", "OPPO", "一加", "realme", "小米", "Redmi",
                            "红米", "荣耀", "华为", "三星", "魅族")
        for (oem in Oem.entries) {
            val text = DeviceCompat.otgHint(oem) + DeviceCompat.wifiKeepHint(oem)
            for (b in brands) {
                assertFalse("${oem.label} 的文案里出现了品牌名「$b」", text.contains(b))
            }
        }
    }

    @Test
    fun summaryCarriesNoHardwareSpecSheet() {
        // 用户嫌界面把配置摊得太细：摘要只留"机型·系统·架构·USB Host"，
        // 内存与堆改为只进日志（diagnostics），不再上界面
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val f = DeviceCompat.facts(ctx)
        val s = f.summary()
        assertFalse("摘要不该出现内存", s.contains("内存"))
        assertFalse("摘要不该出现堆", s.contains("堆"))
        assertFalse("摘要不该带品牌标签", s.contains("vivo / iQOO"))
        assertTrue("日志明细要保留内存与堆", f.diagnostics().contains("内存"))
        assertTrue(f.diagnostics().contains("堆"))
    }

    @Test
    fun factsAndChecksAreSafeOnThisDevice() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val f = DeviceCompat.facts(ctx)
        assertTrue("机型名不能为空", f.label.isNotBlank())
        assertTrue("系统版本要带 API 级别", f.android.contains("API"))
        assertTrue("ABI 不能为空", f.abi.isNotBlank())
        assertTrue("Android 版本不可能低于 8.0（minSdk 26）",
            android.os.Build.VERSION.SDK_INT >= 26)
        assertNotNull(f.oem)
        assertTrue("摘要要含机型名", f.summary().contains(f.label))

        val checks = DeviceCompat.checks(ctx)
        assertEquals(3, checks.size)          // USB Host / 通知 / 后台
        assertTrue("检查项名字不能为空", checks.all { it.name.isNotBlank() })
        assertTrue("不通过时要给出去处", checks.all { it.ok || it.hint.isNotBlank() })
    }

    @Test
    fun emulatorHasNoOtgSwitchExpectation() {
        // 模拟器走 OTHER 分支（Build.MANUFACTURER=Google）——不该被当成需要开 OTG 的品牌
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val f = DeviceCompat.facts(ctx)
        if (f.oem == Oem.OTHER) assertFalse(f.oem.otgSwitchMatters)
    }
}
