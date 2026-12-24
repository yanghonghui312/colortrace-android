package com.colortrace.tether

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NikonDiscoveryTest {
    @Test fun recognisesBothVivoHotspotInterfaces() {
        assertTrue(NikonDiscovery.isAp("ap0"))
        assertTrue(NikonDiscovery.isAp("ap_br_ap0"))
        assertFalse(NikonDiscovery.isAp("rmnet_data1"))
        assertFalse(NikonDiscovery.isAp("tun0"))
    }

    @Test fun leaseHintDoesNotTargetSelfOrBroadcast() {
        val local = "192.168.50.1"
        assertEquals("192.168.50.42", NikonDiscovery.previousLeaseHint(local, 24, "192.168.60.42"))
        assertNull(NikonDiscovery.previousLeaseHint(local, 24, "192.168.60.1"))
        assertNull(NikonDiscovery.previousLeaseHint(local, 24, "192.168.60.255"))
        assertNull(NikonDiscovery.previousLeaseHint(local, 16, "192.168.60.42"))
        assertNull(NikonDiscovery.previousLeaseHint(local, 24, ""))
    }
    // Actual Z30 announcement layout. Serial, hostname, GUID, sequence and IPv4 replaced.
    private val sample = (
        "000084000000000100000003045f707470045f746370056c6f63616c00000c00010000000a000f0c5a5f" +
        "33305f30303030303030c00c18616161616161616161616161616161616161616161616161c016000100" +
        "01000000780004c0000201c0270010000100001194005529677569643d30303030303030303030303030" +
        "3030303030303030303030303030303030303030303030057669643d41077069643d3435320c7365713d" +
        "3030303030303030057665723d3109617070733d50414952c02700210001000000780008000000003d7c" +
        "c036"
    ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun readsZ30CompressedRecords() {
        assertEquals(NikonDiscovery.Status("PAIR", 15740), NikonDiscovery.parse(sample))
        val other = sample.copyOf()
        "WT3T".toByteArray().copyInto(other, sample.size - 24)
        assertEquals(NikonDiscovery.Status("WT3T", 15740), NikonDiscovery.parse(other))
    }

    @Test fun rejectsTruncationsAndPointerLoops() {
        for (size in sample.indices) assertNull(NikonDiscovery.parse(sample.copyOf(size)))
        assertNull(NikonDiscovery.parse(sample.copyOf().apply { this[53] = 52 }))
    }

    @Test fun checkDoesNotConnectEvenWhenReady() = runBlocking {
        val msg = discoverBeforeHandshake(false, {}, { NikonDiscovery.parse(sample) }) {
            error("diagnostics must not open TCP")
        }
        assertTrue(msg.contains("PAIR"))
    }

    @Test fun waitsForPairAndAttemptsOnce() = runBlocking {
        var queries = 0
        var attempts = 0
        val msg = discoverBeforeHandshake(true, {}, {
            if (++queries == 1) NikonDiscovery.Status("WT3T", 15740) else NikonDiscovery.parse(sample)
        }) { attempts++; "InitFail 1" }
        assertEquals("InitFail 1", msg)
        assertEquals(2, queries)
        assertEquals(1, attempts)
    }

    @Test fun noReplyAndUnexpectedPortNeverOpenTcp() = runBlocking {
        val msg = discoverBeforeHandshake(false, {}, { null }) { error("no response") }
        assertTrue(msg.contains("未收到"))
        val wrong = discoverBeforeHandshake(true, {}, { NikonDiscovery.Status("PAIR", 80) }) {
            error("wrong port")
        }
        assertTrue(wrong.contains("端口"))
    }
}
