package tw.kevinzhang.moneylook.server.net

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Which resolved addresses extensions and bank pages may reach (AD-6). */
fun interface AddressPolicy {
    fun allows(address: InetAddress): Boolean

    companion object {
        /** Public unicast only: never this host, the home network, or the tailnet. */
        val PUBLIC_ONLY = publicOnly(::localNetworks)

        /**
         * A home IPv6 network (and some IPv4 ones) uses global addresses, so being public is not
         * enough: anything on a network this machine is attached to is refused as well.
         */
        fun publicOnly(attached: () -> List<LocalNetwork>) = AddressPolicy { address ->
            isPublicUnicast(address) && attached().none { it.contains(address) }
        }

        private fun isPublicUnicast(address: InetAddress): Boolean {
            if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress
            ) {
                return false
            }
            val bytes = address.address.map { it.toInt() and 0xff }
            return when (address) {
                is Inet4Address -> !(
                    bytes[0] == 0 || bytes[0] >= 240 ||
                        // 100.64.0.0/10, shared address space used by Tailscale
                        (bytes[0] == 100 && bytes[1] in 64..127)
                    )
                // Global unicast is 2000::/3; this excludes unique-local fc00::/7 and translation prefixes.
                is Inet6Address -> bytes[0] and 0xe0 == 0x20
                else -> false
            }
        }

        private fun localNetworks(): List<LocalNetwork> = NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { it.interfaceAddresses.asSequence() }
            .map { LocalNetwork(it.address, it.networkPrefixLength.toInt()) }
            .toList()
    }
}

/** One address of this machine and the length of its network prefix. */
class LocalNetwork(private val address: InetAddress, private val prefixLength: Int) {
    fun contains(other: InetAddress): Boolean {
        val own = address.address
        val bytes = other.address
        if (own.size != bytes.size) return false
        // A very short prefix is a tunnel's catch-all route, not a neighbourhood.
        val shortest = if (own.size == 4) 16 else 48
        val bits = if (prefixLength in shortest..own.size * 8) prefixLength else own.size * 8
        return (0 until bits).all { bit ->
            val mask = 0x80 shr (bit % 8)
            own[bit / 8].toInt() and mask == bytes[bit / 8].toInt() and mask
        }
    }
}
