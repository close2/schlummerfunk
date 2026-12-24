package monster.hexe.schlummerfunk.connection

import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface

object LanAddress {
    /** Private IPv4 addresses of this phone: Wi-Fi, hotspot, Ethernet. Not the mobile network. */
    fun own(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.name.startsWith("rmnet") && !it.name.startsWith("ccmni") && !it.name.startsWith("tun") }
            .flatMap { it.inetAddresses.toList() }
            .filter { it is Inet4Address && it.isSiteLocalAddress }.mapNotNull { it.hostAddress }.sorted()
    } catch (_: IOException) {
        emptyList()
    }
}
