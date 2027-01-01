package io.github.gcbond.openhc.wifi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** wpa_supplicant 的 P2P-GROUP-STARTED 事件解析。测试数据都是占位值：MAC 用本地管理位示例地址，SSID/口令/PSK 也不是车机实际值。 */
class SupplicantP2pEventTest {

    @Test
    fun parsesGroupStartedEvent() {
        val line = "<3>P2P-GROUP-STARTED p2p-p2p0-0 GO ssid=\"DIRECT-ab-OpenHC\" freq=5745 " +
            "passphrase=\"abcd1234efgh5678\" go_dev_addr=02:AA:BB:CC:DD:EE"
        val group = SupplicantP2pEvent.parseGroupStarted(line)!!
        assertEquals("p2p-p2p0-0", group.ifname)
        assertEquals("GO", group.role)
        assertEquals("DIRECT-ab-OpenHC", group.ssid)
        assertEquals(5745, group.frequencyMhz)
        assertEquals("abcd1234efgh5678", group.passphrase)
        assertEquals("02:AA:BB:CC:DD:EE", group.goDeviceAddress)
    }

    @Test
    fun parsesIfnamePrefixedEventAndQuotedSsidWithSpace() {
        val line = "IFNAME=p2p0 <3>P2P-GROUP-STARTED p2p-p2p0-0 GO " +
            "ssid=\"DIRECT-ab OpenHC\" freq=2437 psk=00112233445566778899aabbccddeeff" +
            "00112233445566778899aabbccddeeff go_dev_addr=02:AA:BB:CC:DD:EE"
        val group = SupplicantP2pEvent.parseGroupStarted(line)!!
        assertEquals("p2p-p2p0-0", group.ifname)
        assertEquals("DIRECT-ab OpenHC", group.ssid)
        assertEquals("00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff", group.psk)
        assertNull(group.passphrase)
        assertEquals("P2P-GROUP-STARTED p2p-p2p0-0 GO ssid=\"DIRECT-ab OpenHC\" freq=2437 " +
            "psk=00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff go_dev_addr=02:AA:BB:CC:DD:EE",
            SupplicantP2pEvent.stripPrefix(line))
    }

    @Test
    fun rejectsOtherLinesAndIncompleteEvents() {
        assertNull(SupplicantP2pEvent.parseGroupStarted("<3>CTRL-EVENT-SCAN-RESULTS"))
        assertNull(SupplicantP2pEvent.parseGroupStarted("P2P-GROUP-STARTED p2p-p2p0-0 GO ssid=\"x\" freq=0"))
        assertNull(SupplicantP2pEvent.parseGroupStarted("P2P-GROUP-STARTED p2p-p2p0-0 GO freq=5745"))
    }
}
