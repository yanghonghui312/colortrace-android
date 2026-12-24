package com.colortrace.tether

import android.hardware.usb.UsbConstants
import android.mtp.MtpEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class UsbCameraSupportTest {
    private val endpoints = listOf(
        UsbCameraSupport.Endpoint(UsbConstants.USB_ENDPOINT_XFER_BULK, UsbConstants.USB_DIR_OUT),
        UsbCameraSupport.Endpoint(UsbConstants.USB_ENDPOINT_XFER_INT, UsbConstants.USB_DIR_IN),
        UsbCameraSupport.Endpoint(UsbConstants.USB_ENDPOINT_XFER_BULK, UsbConstants.USB_DIR_IN),
    )
    private val ptp = UsbCameraSupport.Interface(6, 1, 1, null, endpoints)

    @Test fun recognizesPtpByInterfaceAndEndpointDirection() {
        assertTrue(UsbCameraSupport.supportsMtp(ptp))
        assertTrue(UsbCameraSupport.supportsMtp(ptp.copy(endpoints = endpoints.reversed())))
    }

    @Test fun rejectsVideoStorageAndIncompletePtpInterfaces() {
        for (deviceClass in listOf(8, 9, 14, 255)) {
            assertFalse(UsbCameraSupport.supportsMtp(ptp.copy(deviceClass = deviceClass)))
        }
        assertFalse(UsbCameraSupport.supportsMtp(ptp.copy(subclass = 2)))
        assertFalse(UsbCameraSupport.supportsMtp(ptp.copy(protocol = 0)))
        for (missing in endpoints) {
            assertFalse(UsbCameraSupport.supportsMtp(ptp.copy(endpoints = endpoints - missing)))
        }
    }

    @Test fun acceptsOnlyNamedVendorMtpInterface() {
        val vendor = ptp.copy(deviceClass = 255, subclass = 255, protocol = 0, name = "MTP")
        assertTrue(UsbCameraSupport.supportsMtp(vendor))
        assertFalse(UsbCameraSupport.supportsMtp(vendor.copy(name = null)))
        assertFalse(UsbCameraSupport.supportsMtp(vendor.copy(name = "PC Remote")))
    }

    @Test fun unrelatedOrMissingDeviceDoesNotMatchActiveCamera() {
        assertTrue(UsbCameraSupport.matchesDevice("/usb/camera", "/usb/camera"))
        assertFalse(UsbCameraSupport.matchesDevice("/usb/camera", "/usb/hub"))
        assertFalse(UsbCameraSupport.matchesDevice(null, null))
        assertFalse(UsbCameraSupport.matchesDevice("/usb/camera", null))
    }

    @Test fun failedStorageQueryIsNotAnEmptyCard() {
        assertThrows(IOException::class.java) { UsbCameraSupport.enumerate(null) { _, _, _ -> intArrayOf() } }
        assertThrows(IOException::class.java) { UsbCameraSupport.enumerate(intArrayOf()) { _, _, _ -> intArrayOf() } }
    }

    @Test fun emptyCardRequiresSuccessfulEnumeration() {
        assertArrayEquals(intArrayOf(), UsbCameraSupport.enumerate(intArrayOf(1)) { _, _, _ -> intArrayOf() })
        assertThrows(IOException::class.java) { UsbCameraSupport.enumerate(intArrayOf(1)) { _, _, _ -> null } }
    }

    @Test fun fallsBackAcrossParentAndFormatWithoutLosingSecondCard() {
        val got = UsbCameraSupport.enumerate(intArrayOf(1, 2)) { sid, format, parent ->
            when {
                sid == 1 && format == PtpIp.FORMAT_JPEG && parent == -1 -> intArrayOf(5, 6)
                sid == 2 && format == 0 && parent == 0 -> intArrayOf(6, 9)
                else -> null
            }
        }
        assertArrayEquals(intArrayOf(5, 6, 9), got)
    }

    @Test fun failedSecondCardDoesNotPublishPartialSnapshot() {
        assertThrows(IOException::class.java) {
            UsbCameraSupport.enumerate(intArrayOf(1, 2)) { sid, _, _ ->
                if (sid == 1) intArrayOf(5) else null
            }
        }
    }

    @Test fun emptyJpegFilterDoesNotHideFailedUnfilteredQuery() {
        assertThrows(IOException::class.java) {
            UsbCameraSupport.enumerate(intArrayOf(1)) { _, format, _ ->
                if (format == PtpIp.FORMAT_JPEG) intArrayOf() else null
            }
        }
    }

    @Test fun standardObjectEventsRefreshWithoutReadingHandle() {
        for (code in listOf(MtpEvent.EVENT_OBJECT_ADDED, MtpEvent.EVENT_OBJECT_REMOVED,
            MtpEvent.EVENT_OBJECT_INFO_CHANGED, MtpEvent.EVENT_REQUEST_OBJECT_TRANSFER,
            MtpEvent.EVENT_CAPTURE_COMPLETE, MtpEvent.EVENT_STORE_ADDED, MtpEvent.EVENT_STORE_REMOVED)) {
            assertTrue(UsbCameraSupport.shouldRefresh(code))
        }
        assertFalse(UsbCameraSupport.shouldRefresh(MtpEvent.EVENT_DEVICE_PROP_CHANGED))
        assertFalse(UsbCameraSupport.shouldRefresh(MtpEvent.EVENT_DEVICE_INFO_CHANGED))
        assertFalse(UsbCameraSupport.shouldRefresh(MtpEvent.EVENT_CANCEL_TRANSACTION))
    }
}
