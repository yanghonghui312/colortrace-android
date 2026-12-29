package com.colortrace.tether

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/**
 * 联机拍摄状态总线（镜像 BatchBus 惯例：Service 写、UI 订阅，同进程共享）。
 */
object TetherBus {

    sealed interface State {
        /** 服务没在跑（或已断开）。 */
        data object Idle : State

        /** 没找到 USB 相机——UI 走插线指引；插上后 ATTACH 接收器自动续连。 */
        data object NoDevice : State

        /** 正在建立连接（WiFi 握手中，M13a）。 */
        data class Connecting(val deviceName: String, val hint: String? = null,
                              val recovering: Boolean = false) : State

        /** 已找到相机，等用户在系统弹窗里授权。 */
        data class NeedPermission(val deviceName: String) : State

        /** 已连接，监听新片。 */
        data class Connected(
            val deviceName: String,
            val cardCount: Int,
            val downloaded: Int,
        ) : State

        /** 正在下载某张。 */
        data class Downloading(
            val deviceName: String,
            val name: String,
            val cardCount: Int,
            val downloaded: Int,
        ) : State

        /** 连接失败（授权被拒/PTP 会话打不开等），可重试。 */
        data class Failed(val message: String, val phoneHost: String? = null) : State
    }

    val state = MutableStateFlow<State>(State.Idle)

    /**
     * 当前识别出的机型（多机型适配）。Service 在桥就绪后写入、断开时复位为
     * [CameraProfiles.UNKNOWN]——UI 的菜单路径/文案按它分派，未知机型自动
     * 回退到尼康通用口径（行为与改造前一致）。
     */
    val profile = MutableStateFlow(CameraProfiles.UNKNOWN)

    /** 一张落地照片 + 连拍排队余量（[pending] > 0 = 还有待传，UI 提示用）。 */
    data class Downloaded(
        val file: File, val pending: Int, val autoOpen: Boolean,
        val snapshot: com.colortrace.poc.SessionSnapshotStore.Snapshot?,
    )

    // 冷启动从磁盘恢复。重放旧事件会覆盖用户手动选中的照片，甚至重新打开已删除的照片。
    val downloads = MutableSharedFlow<Downloaded>(extraBufferCapacity = 16)

    const val GALLERY_FAILURE_MESSAGE = "联机原图未能保存到相册，请检查存储空间或存储权限。"

    /** 未确认的相册保存失败；页面切换或 Activity 重建后仍提示，不包含照片信息。 */
    val gallerySaveFailure = MutableStateFlow<Long?>(null)

    /** 「拍完自动打开新照片」开关（TetherScreen 写、MainActivity 读）。 */
    val autoOpen = MutableStateFlow(true)
}
