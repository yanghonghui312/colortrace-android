package com.colortrace.tether

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import android.mtp.MtpEvent
import java.io.IOException

/** 按接口能力识别系统 MtpDevice 可打开的设备，不按手机或相机型号放行。 */
internal object UsbCameraSupport {
    data class Endpoint(val type: Int, val direction: Int)

    data class Interface(
        val deviceClass: Int,
        val subclass: Int,
        val protocol: Int,
        val name: String?,
        val endpoints: List<Endpoint>,
    )

    fun supportsMtp(i: Interface): Boolean {
        // 对齐 AOSP MtpDevice::open：标准 Still Image/PTP，以及名为 MTP 的
        // FF/FF/00 接口。USB 复合设备的 deviceClass 可以是 0，必须逐接口查。
        val protocol = (i.deviceClass == UsbConstants.USB_CLASS_STILL_IMAGE &&
                i.subclass == 1 && i.protocol == 1) ||
                (i.deviceClass == 0xff && i.subclass == 0xff &&
                        i.protocol == 0 && i.name == "MTP")
        return protocol && i.endpoints.any {
            it.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                    it.direction == UsbConstants.USB_DIR_IN
        } && i.endpoints.any {
            it.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                    it.direction == UsbConstants.USB_DIR_OUT
        } && i.endpoints.any {
            // 框架的 native MTP 后端要求 interrupt IN；没有它的设备需要另一
            // 个 raw USB 后端，不能在这里宣称支持后交给框架碰运气。
            it.type == UsbConstants.USB_ENDPOINT_XFER_INT &&
                    it.direction == UsbConstants.USB_DIR_IN
        }
    }

    fun supportsMtp(device: UsbDevice): Boolean =
        (0 until device.interfaceCount).any { supportsMtp(describe(device.getInterface(it))) }

    private fun describe(i: UsbInterface): Interface = Interface(
        i.interfaceClass, i.interfaceSubclass, i.interfaceProtocol, i.name,
        (0 until i.endpointCount).map { n ->
            val e = i.getEndpoint(n)
            Endpoint(e.type, e.direction)
        },
    )

    /** 多设备时不任取第一台，也不把唯一的 Hub、读卡器或麦克风当作相机。 */
    fun candidates(devices: Collection<UsbDevice>): List<UsbDevice> =
        devices.filter { supportsMtp(it) }.sortedBy { it.deviceName }

    /** null 是通信失败；空数组才是成功的空结果。任一卡失败都不能交付半份快照。 */
    fun enumerate(
        storageIds: IntArray?,
        getHandles: (storage: Int, format: Int, parent: Int) -> IntArray?,
    ): IntArray {
        val ids = storageIds ?: throw IOException("读取相机存储失败，请检查连接或重新连接相机")
        if (ids.isEmpty()) throw IOException("相机没有可读取的存储卡，请确认已插卡并退出相机菜单后重试")
        val out = LinkedHashSet<Int>()
        for (sid in ids.distinct()) {
            var found: IntArray? = null
            var emptyAllObjects = false
            for ((format, parent) in listOf(
                PtpIp.FORMAT_JPEG to 0,
                PtpIp.FORMAT_JPEG to -1,
                0 to 0,
                0 to -1,
            )) {
                val handles = getHandles(sid, format, parent) ?: continue
                if (handles.isNotEmpty()) { found = handles; break }
                if (format == 0) emptyAllObjects = true
            }
            if (found == null && !emptyAllObjects) {
                throw IOException("无法读取相机照片列表，请检查相机 USB 模式、存储卡或其他应用占用后重连")
            }
            found?.forEach { out.add(it) }
        }
        return out.toIntArray()
    }

    // 事件只是刷新提示，无需读取带事件类型限制的 MtpEvent.objectHandle。
    // 旧代码把 0x4001/0x4006 当作对象事件，实际是 CancelTransaction/DevicePropChanged。
    private val refreshEvents = setOf(
        MtpEvent.EVENT_OBJECT_ADDED,
        MtpEvent.EVENT_OBJECT_REMOVED,
        MtpEvent.EVENT_OBJECT_INFO_CHANGED,
        MtpEvent.EVENT_REQUEST_OBJECT_TRANSFER,
        MtpEvent.EVENT_CAPTURE_COMPLETE,
        MtpEvent.EVENT_STORE_ADDED,
        MtpEvent.EVENT_STORE_REMOVED,
    )

    fun shouldRefresh(eventCode: Int): Boolean = eventCode in refreshEvents

    fun matchesDevice(expectedName: String?, actualName: String?): Boolean =
        expectedName != null && expectedName == actualName
}
