package tw.kevinzhang.moneylook.server

import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tw.kevinzhang.moneylook.server.net.AddressPolicy
import tw.kevinzhang.moneylook.server.net.LocalNetwork

class AddressPolicyTest {
    private fun allows(literal: String) = AddressPolicy.PUBLIC_ONLY.allows(InetAddress.getByName(literal))

    @Test
    fun localHomeAndTailnetAddressesAreRefused() {
        listOf(
            "127.0.0.1", "0.0.0.0", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254",
            "100.64.0.1", "100.127.255.254", "224.0.0.1", "255.255.255.255",
            "::1", "::", "fe80::1", "fd7a:115c:a1e0::1", "fc00::1", "::ffff:192.168.1.1", "64:ff9b::7f00:1",
        ).forEach { assertFalse(it, allows(it)) }
    }

    @Test
    fun globalAddressesOnAnAttachedNetworkAreRefused() {
        val policy = AddressPolicy.publicOnly {
            listOf(LocalNetwork(InetAddress.getByName("2001:db8:1:2::10"), 64), LocalNetwork(InetAddress.getByName("1.2.3.4"), 32))
        }
        listOf("2001:db8:1:2::10", "2001:db8:1:2:ffff::1", "1.2.3.4").forEach {
            assertFalse(it, policy.allows(InetAddress.getByName(it)))
        }
        listOf("2001:db8:1:3::1", "1.2.3.5").forEach { assertTrue(it, policy.allows(InetAddress.getByName(it))) }
    }

    @Test
    fun publicAddressesAreAllowed() {
        listOf("1.1.1.1", "100.128.0.1", "172.32.0.1", "2606:4700:4700::1111").forEach { assertTrue(it, allows(it)) }
    }
}
