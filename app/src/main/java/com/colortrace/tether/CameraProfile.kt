package com.colortrace.tether

/**
 * 多机型联机 · 机型能力表（A 层：尼康系）。
 *
 * 联机链路（[PtpIp] / [PtpIpBridge] / [TetherSession]）本身协议无关，机型差异只有
 * 四类：通道能力、菜单路径、方言（DataPhase / ObjectInfo 偏移）、默认相机 IP。
 * 抽成数据后，新增机型 = 加一行表项。
 *
 * 事实分级（别把"文档写了"当成"我们实测过"）：
 *  - [Confidence.VERIFIED] 本项目真机验收（目前只有 Z30）；
 *  - [Confidence.DOCUMENTED] 尼康官方文档明确；
 *  - [Confidence.INFERRED] 同族推断——查不到机型时一律回退保守档。
 *
 * 三条关键依据：①「连接到计算机」只有「照相机控制」是 PTP/IP:15740，「照片传送」
 * 是 WTU 私有协议（第三方握手被拒，InitFail reason=1）；② NX Tether 无线名单 =
 * Z9/Z8/Z6III/Z5II/Zf/Z50II/ZR，其余只能走「连接到智能设备 → Wi-Fi 连接」热点；
 * ③ Z30 实测该 AP 通道全通（握手/枚举/下载/事件）。
 * 详见 `docs/tether-phone-ap-research-2026-10-14.md` §8/§10、`tether-m13b-route-2026-10-15.md`。
 */
enum class Brand(val label: String) {
    NIKON("尼康"),
    CANON("佳能"),
    SONY("索尼"),
    PANASONIC("松下"),

    /** 厂商未识别（DeviceInfo 缺失 / 非尼康）。 */
    UNKNOWN("相机"),
}

/**
 * 联机通道。区分「相机支持」与「App 已实现」两件事——
 * 目前 App 只实现 [USB] 与 [WIFI_AP]（M11 / M13a），[WIFI_CONTROL] 是
 * 机型能力标记（Z8/Z9 一类的反向联机储备，M13b 在 Z30 上判死，代码保留）。
 */
enum class Channel(val label: String) {
    /** USB OTG + 系统 MtpDevice（M11，Z30 真机验收）。 */
    USB("USB 线缆"),

    /** 相机开热点，手机连它（M13a，"连接到智能设备 → Wi-Fi 连接"）。 */
    WIFI_AP("相机热点 Wi-Fi"),

    /** 「连接到计算机 → 连接类型 → 照相机控制」的 PTP/IP（配对窗口，M13b 储备）。 */
    WIFI_CONTROL("照相机控制（PTP/IP）"),
}

/** 事实分级，见类头注释。 */
enum class Confidence(val label: String) {
    VERIFIED("真机验证"),
    DOCUMENTED("官方文档"),
    INFERRED("推断未验证"),
}

/**
 * PTP/IP 方言（机型级参数）。默认值 = 尼康 Z30 真机实证口径，现有机型都吃这一档；
 * 留参数是因为标准实现与尼康方言在这两处分叉：
 *
 * @param dataPhase OperationRequest 的 `[u32 DataPhase]`：1 = 无数据阶段，2 = 有。
 *   ★ Z30 实证要数据必须发 2，发 1 相机回 OK-空（真机"存储=[] 刷屏"的根因）。
 * @param objectInfoNameOffsets ObjectInfo 里文件名 count 字节的候选偏移：ISO 标准
 *   固定段 42，尼康 Z30 实测 52（多 10 字节私有尾段）。按序试，解出"像文件名"才收。
 */
data class PtpDialect(
    val dataPhase: Int = PtpIp.DATA_PHASE_HAS_DATA,
    val objectInfoNameOffsets: List<Int> = PtpIp.DEFAULT_OBJECT_INFO_OFFSETS,
) {

    companion object {
        /** 尼康口径（Z30 真机实证）。 */
        val NIKON = PtpDialect()
    }
}

/**
 * 一个机型的全部差异项。新增机型 = 往 [CameraProfiles] 表里加一项，协议层零改动。
 *
 * @param menuPath 相机菜单层级（逐级分开存，UI 渲染时每级加「」——这样文案
 *   与既有 Z30 版本逐字一致，不会因为参数化把「」位置改错）。
 * @param pcMenuPath 「连接到计算机 / 连接到PC」路径（**仅**给带「照相机控制」
 *   连接类型的机型填）——App 未实现该通道，只用于帮助页与失败提示，别拿它
 *   当"已支持"。null = 该机型没有可用的内置 PC 直连（或只能走 WTU 照片传送）。
 * @param apHost 相机热点模式的默认 IP。尼康固定 `192.168.1.1`（协议标准值）。
 * @param aliases 握手名/DeviceInfo 型号的匹配键（已归一化：只留字母数字、大写）。
 *   匹配按**最长键命中**，所以 "Z50II" 不会被 "Z50" 抢走（见 [CameraProfiles.resolve]）。
 * @param note 给后来人的事实备注（为什么这么填、哪里没验证）。
 */
data class CameraProfile(
    val id: String,
    val displayName: String,
    val brand: Brand,
    val channels: Set<Channel>,
    val menuPath: List<String>,
    val pcMenuPath: List<String>? = null,
    val aliases: List<String> = emptyList(),
    val apHost: String = DEFAULT_NIKON_AP_HOST,
    val apPort: Int = DEFAULT_PTP_PORT,
    val dialect: PtpDialect = PtpDialect.NIKON,
    val confidence: Confidence = Confidence.DOCUMENTED,
    val note: String = "",
) {
    /** 完整显示名（"尼康 Z8"）。 */
    val fullName: String get() = if (displayName.startsWith(brand.label)) displayName
                                 else "${brand.label} $displayName"

    val supportsWifiAp: Boolean get() = Channel.WIFI_AP in channels
    val supportsUsb: Boolean get() = Channel.USB in channels

    /** 有「照相机控制」能力（反向联机储备，App 尚未开放）。 */
    val supportsWifiControl: Boolean get() = Channel.WIFI_CONTROL in channels

    /** 是否回退档（未识别机型）。 */
    val isFallback: Boolean
        get() = confidence == Confidence.INFERRED &&
                (id == "unknown" || id.endsWith("-unknown"))

    /**
     * 相机热点模式的指引步骤（文案参数化的唯一入口）。
     * @param disconnectHint 断线提示（2026-10-20 用户定稿的那句）。
     */
    fun wifiSteps(disconnectHint: String = DEFAULT_DISCONNECT_HINT): List<String> = listOf(
        "相机菜单：$menuPathText，屏显 SSID 与密码",
        "手机系统设置连入该热点（联机期间手机无互联网）",
        "「相机 IP」保持默认 $apHost 即可（相机热点是固定地址）",
        disconnectHint,
    )

    /** 菜单路径的可读形态（逐级加「」）：`「连接到智能设备」→「Wi-Fi 连接」`。 */
    val menuPathText: String get() = menuPath.joinToString("→") { "「$it」" }

    /**
     * 菜单路径的整段形态（一对「」包住整条路径）：`「连接到智能设备 → Wi-Fi 连接」`。
     * ⚠️ 与 [menuPathText] 是两种**既有文案形态**（Connecting 提示用整段、引导步骤
     * 用逐级），都保留——参数化不能顺手改掉已定稿的措辞。
     */
    val menuPathInline: String get() = "「${menuPath.joinToString(" → ")}」"

    /** PC 通道菜单路径的可读形态（仅 [pcMenuPath] 非空时有意义）。 */
    val pcMenuPathText: String
        get() = pcMenuPath?.joinToString("→") { "「$it」" } ?: ""

    companion object {
        /** 尼康相机热点的固定地址（协议标准值，可写进文档/日志）。 */
        const val DEFAULT_NIKON_AP_HOST = "192.168.1.1"

        /** PTP/IP 标准端口。 */
        const val DEFAULT_PTP_PORT = 15740

        /** 断线提示定稿（用户原话，四处统一，见 dev-log §十五）。 */
        const val DEFAULT_DISCONNECT_HINT = "若连接断开，请重新打开相机 Wi-Fi"
    }
}

/**
 * 尼康机型表（数据）。表项依据（2026-10-20 联网复核官方文档后校正）：
 *  - **通道能力**：官方「远程相机控制软件与连接」兼容表（NX Tether 无线只列
 *    Z9/Z8/Z6III/Z5II/Zf/Z50II/ZR）+ Z8 参考指南「连接类型」章；
 *  - **菜单用词**（官方中文手册）：网络菜单机型 = 「连接至智能设备」→「Wi-Fi
 *    连接（AP mode）」；老 Z 系与单反 = 「连接至智能设备」→「Wi-Fi 连接」，
 *    PC 直连走设定菜单「连接到PC」（WTU 照片传送，无照相机控制）。Z30 早期文案
 *    写作「连接到」，已统一为「连接至」，同一菜单项，个别固件以真机为准；
 *  - **握手名/方言**：只有 Z30 实证（`Z_30_<serial>` / DataPhase 2 / 偏移 52），
 *    其余按同族推断。
 *
 * ⚠️ 别当"已支持清单"：真机验证过的只有 Z30，其余是**适配目标**。
 */
object CameraProfiles {

    /** 网络菜单机型（Z9/Z8/Z6III/Z5II/Zf/Z50II/ZR）：智能设备页有 AP/STA 两项。 */
    private val Z_NET_MENU = listOf("连接至智能设备", "Wi-Fi 连接（AP mode）")

    /** 老 Z 系与单反：智能设备页只有一项 Wi-Fi 连接（官方手册用词「连接至」）。 */
    private val Z_LEGACY_MENU = listOf("连接至智能设备", "Wi-Fi 连接")
    private val D_MENU = listOf("连接至智能设备", "Wi-Fi 连接")

    /** 有「照相机控制」连接类型的机型，PC 通道菜单路径（官方 Z8 参考指南）。 */
    private val PC_CONTROL_PATH = listOf("连接到计算机", "连接类型", "照相机控制")

    private val USB_AND_AP = setOf(Channel.USB, Channel.WIFI_AP)
    private val USB_AP_CONTROL = setOf(Channel.USB, Channel.WIFI_AP, Channel.WIFI_CONTROL)

    private fun nikon(
        id: String,
        name: String,
        aliases: List<String>,
        channels: Set<Channel> = USB_AND_AP,
        menuPath: List<String> = Z_LEGACY_MENU,
        pcMenuPath: List<String>? = null,
        confidence: Confidence = Confidence.DOCUMENTED,
        note: String = "",
    ) = CameraProfile(
        id = id, displayName = name, brand = Brand.NIKON, channels = channels,
        menuPath = menuPath, pcMenuPath = pcMenuPath, aliases = aliases,
        confidence = confidence, note = note,
    )

    // ---- 带「连接类型 → 照相机控制」的机型（NX Tether 无线兼容名单） ----
    val Z9 = nikon("nikon-z9", "Z9", listOf("Z9"), USB_AP_CONTROL, Z_NET_MENU,
        PC_CONTROL_PATH,
        note = "双卡槽；有「照相机控制」，官方便携性最好的一台")
    val Z8 = nikon("nikon-z8", "Z8", listOf("Z8"), USB_AP_CONTROL, Z_NET_MENU,
        PC_CONTROL_PATH,
        note = "双卡槽；「连接类型」默认是照片传送，必须手动改成照相机控制（官方手册）")
    val Z6III = nikon("nikon-z6iii", "Z6III", listOf("Z6III", "Z63"), USB_AP_CONTROL,
        Z_NET_MENU, PC_CONTROL_PATH,
        note = "握手名模式未实证（推测 Z_6_3_<serial>）")
    val Z5II = nikon("nikon-z5ii", "Z5II", listOf("Z5II", "Z52"), USB_AP_CONTROL,
        Z_NET_MENU, PC_CONTROL_PATH,
        note = "握手名模式未实证")
    val ZF = nikon("nikon-zf", "Zf", listOf("ZF"), USB_AP_CONTROL, Z_NET_MENU,
        PC_CONTROL_PATH,
        note = "固件 2.00 起有「非使用中连接逾时」开关（可关掉省电断连）")
    val Z50II = nikon("nikon-z50ii", "Z50II", listOf("Z50II", "Z502"), USB_AP_CONTROL,
        Z_NET_MENU, PC_CONTROL_PATH,
        note = "DX 机身但带网络菜单；握手名模式未实证")
    val ZR = nikon("nikon-zr", "ZR", listOf("ZR"), USB_AP_CONTROL, Z_NET_MENU,
        PC_CONTROL_PATH,
        note = "视频向机身，静态联机未验证")

    // ---- 只有 AP 通道的机型（无「照相机控制」，NX Tether 无线名单不含） ----
    // 这一批的 PC 直连只有 WTU「照片传送」（无连接类型），对本站无用，故不填 pcMenuPath
    val Z7II = nikon("nikon-z7ii", "Z7II", listOf("Z7II", "Z72"),
        note = "双卡槽；PC 直连只有 WTU 照片传送")
    val Z7 = nikon("nikon-z7", "Z7", listOf("Z7"))
    val Z6II = nikon("nikon-z6ii", "Z6II", listOf("Z6II", "Z62"),
        note = "双卡槽")
    val Z6 = nikon("nikon-z6", "Z6", listOf("Z6"))
    val Z5 = nikon("nikon-z5", "Z5", listOf("Z5"),
        note = "双卡槽")
    val Z50 = nikon("nikon-z50", "Z50", listOf("Z50"))
    val ZFC = nikon("nikon-zfc", "Zfc", listOf("ZFC"))
    val Z30 = nikon("nikon-z30", "Z30", listOf("Z30"), USB_AND_AP, Z_LEGACY_MENU,
        confidence = Confidence.VERIFIED,
        note = "本项目唯一真机全链验收机型（握手/枚举/下载 8MB≈7s/事件/自动进编辑页）；" +
                "菜单文案按官方手册统一为「连接至智能设备」（旧版写「连接到」，同一项）")

    // ---- 单反（D 系只有 AP，无照相机控制） ----
    val D6 = nikon("nikon-d6", "D6", listOf("D6", "D6B"), USB_AND_AP, D_MENU,
        note = "单反；PC 直连走 设定菜单「连接到PC(内置Wi-Fi)」，仅 WTU 照片传送")
    val D780 = nikon("nikon-d780", "D780", listOf("D780"), USB_AND_AP, D_MENU,
        note = "单反，SnapBridge Wi-Fi 走 AP 模式；PC 直连仅 WTU 照片传送")
    val D850 = nikon("nikon-d850", "D850", listOf("D850"), USB_AND_AP, D_MENU,
        note = "单反；官方面向计算机的无线配对需 WT-7，内置 Wi-Fi 只服务 SnapBridge")

    /** 已知机型表（顺序无关，匹配按别名长度）。 */
    val NIKON: List<CameraProfile> = listOf(
        Z9, Z8, Z6III, Z5II, ZF, Z50II, ZR,
        Z7II, Z7, Z6II, Z6, Z5, Z50, ZFC, Z30,
        D6, D780, D850,
    )

    /**
     * 未识别的尼康机身——**保守档**：只声明 USB + 相机热点（Z30 走通的这两条），
     * 不声明「照相机控制」（未经实证，声明了只会让用户白试），文案回退到
     * "连接至智能设备 → Wi-Fi 连接"这条尼康通用路径。
     */
    val UNKNOWN_NIKON = CameraProfile(
        id = "nikon-unknown", displayName = "尼康相机", brand = Brand.NIKON,
        channels = USB_AND_AP, menuPath = Z_LEGACY_MENU, aliases = emptyList(),
        confidence = Confidence.INFERRED,
        note = "未识别机型：按尼康通用口径工作（AP + USB）；不声明照相机控制",
    )

    /** 未知品牌（非尼康）——最保守档，文案仍给尼康通用路径（当前只做了尼康）。 */
    val UNKNOWN = CameraProfile(
        id = "unknown", displayName = "相机", brand = Brand.UNKNOWN,
        channels = setOf(Channel.USB), menuPath = Z_LEGACY_MENU, aliases = emptyList(),
        confidence = Confidence.INFERRED,
        note = "未知品牌：跨品牌 B 层未做，只有 USB 通用通道有把握",
    )

    /** 全部表项（含回退档），供测试/帮助页枚举。 */
    val ALL: List<CameraProfile> = NIKON + listOf(UNKNOWN_NIKON, UNKNOWN)

    /**
     * 归一化：只留字母数字并转大写——`"Z_30_0639"` → `"Z300639"`，
     * `"Z 6III"` → `"Z6III"`。分隔符差异（`_`/空格）不咬人。
     */
    fun normalize(raw: String?): String = nameIndexOf(raw).norm

    /**
     * 名字索引：归一化串 + **段首标记**（原始串里该字符是否是一段的第一个字符）。
     *
     * ★ 为什么需要段首标记（插桩抓到的真 bug）：只做前缀匹配时，未知机型
     * `Z_99_12345678` 会被 `Z9` 截胡（`"Z9912345678".startsWith("Z9")` 成立）。
     * 所以前缀命中还要求**别名结束位置正好是段首**——即原始串在那里有分隔符，
     * 而不是数字连着数字。这样：
     *  - `Z_30_0639` 的 `Z30` 结束在第 3 位（序列号段首）→ 命中 ✅
     *  - `Z_99_…` 的 `Z9` 结束在第 2 位（还在 "99" 里面）→ 不算命中 ✅
     *  - `Z_50_2_…` 的 `Z502` 命中段首、`Z50` 也命中段首 → **长的赢** → Z50II ✅
     */
    private class NameIndex(val norm: String, private val segStart: BooleanArray) {
        /** 别名 [alias] 是否为前缀且恰好落在段首（段首判断越界 = 整串已结束）。 */
        fun prefixEndsAtSegment(alias: String): Boolean =
            norm.startsWith(alias) && segStart.getOrElse(alias.length) { true }
    }

    private fun nameIndexOf(raw: String?): NameIndex {
        val sb = StringBuilder()
        val starts = ArrayList<Boolean>(raw?.length ?: 0)
        var prevAlnum = false
        for (ch in raw.orEmpty()) {
            if (!ch.isLetterOrDigit()) { prevAlnum = false; continue }
            starts += !prevAlnum
            sb.append(ch.uppercaseChar())
            prevAlnum = true
        }
        return NameIndex(sb.toString(), starts.toBooleanArray())
    }

    /**
     * 机型识别。**输入来源优先级**：
     *  - `cameraName` = 握手 InitCommandAck 的友好名（Z30 实测 `Z_30_<serial>`）；
     *  - `model` = GetDeviceInfo 的 Model（"Z30" / 可能带空格）；
     *  - `manufacturer` = GetDeviceInfo 的 Manufacturer（品牌判定）。
     *
     * 匹配规则 = **最长别名命中**（`"Z50II"` 胜 `"Z50"`，`"Z62"` 胜 `"Z6"`），
     * 前缀必须落在段首（见 [NameIndex]）；等长但命中不同机型 → 视为歧义，
     * 回退保守档（宁可给通用文案，也不猜错机型）。
     */
    fun resolve(
        cameraName: String?,
        model: String?,
        manufacturer: String? = null,
    ): CameraProfile {
        val names = listOf(nameIndexOf(cameraName), nameIndexOf(model))
            .filter { it.norm.isNotEmpty() }
        if (names.isEmpty()) return UNKNOWN
        val brand = brandOf(manufacturer, names)
        val pool = when (brand) {
            Brand.UNKNOWN -> ALL.filter { it.aliases.isNotEmpty() }
            else -> ALL.filter { it.brand == brand && it.aliases.isNotEmpty() }
        }
        var best: CameraProfile? = null
        var bestScore = 0
        var ambiguous = false
        for (p in pool) {
            val s = score(p, names)
            if (s > bestScore) {
                best = p; bestScore = s; ambiguous = false
            } else if (s == bestScore && s > 0 && best != null && best.id != p.id) {
                ambiguous = true
            }
        }
        if (best == null || ambiguous) {
            return when (brand) {
                Brand.NIKON -> UNKNOWN_NIKON
                Brand.UNKNOWN -> UNKNOWN
                // 已知品牌但表里没有该机型（例如未来的佳能）→ 该品牌保守档
                else -> CameraProfile(
                    id = "${brand.name.lowercase()}-unknown",
                    displayName = brand.label, brand = brand,
                    channels = setOf(Channel.USB), menuPath = Z_LEGACY_MENU,
                    confidence = Confidence.INFERRED,
                    note = "该品牌仅 USB 通用通道可用",
                )
            }
        }
        return best
    }

    /**
     * 匹配打分：完全相等 = 100 + 长度（精确命中优先），前缀命中 = 长度
     * （且必须落在段首，见 [NameIndex]）。用长度做次级权重 → 最长别名赢，
     * `Z50II` 不会被 `Z50` 截胡，`Z9` 也不会截胡 `Z_99_…`。
     */
    private fun score(p: CameraProfile, names: List<NameIndex>): Int {
        var best = 0
        for (a in p.aliases) {
            for (n in names) {
                val s = when {
                    n.norm == a -> 100 + a.length
                    n.prefixEndsAtSegment(a) -> a.length
                    else -> 0
                }
                if (s > best) best = s
            }
        }
        return best
    }

    private fun brandOf(manufacturer: String?, names: List<NameIndex>): Brand {
        val raw = manufacturer.orEmpty()
        val m = normalize(raw)
        if (m.contains("NIKON") || raw.contains("尼康")) return Brand.NIKON
        if (m.contains("CANON") || raw.contains("佳能")) return Brand.CANON
        if (m.contains("SONY")) return Brand.SONY
        if (m.contains("PANASONIC")) return Brand.PANASONIC
        // 厂商缺失/异常时靠名字反推（"Z_30_<serial>" / "Z 6III" 都算命中，
        // 用的是同一套段首规则，避免 Z_99_… 被误判成尼康）
        val hit = NIKON.any { p -> score(p, names) > 0 }
        return if (hit) Brand.NIKON else Brand.UNKNOWN
    }
}
