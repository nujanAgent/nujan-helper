package com.nujan.helper.mcp

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.nujan.helper.core.mcp.Args
import com.nujan.helper.core.mcp.Args.hints
import com.nujan.helper.core.mcp.Args.str
import com.nujan.helper.core.mcp.Capability
import com.nujan.helper.core.mcp.McpJson
import com.nujan.helper.core.mcp.McpTool
import com.nujan.helper.core.mcp.SimpleTool
import com.nujan.helper.core.mcp.ToolResult
import com.nujan.helper.core.reach.AdbDevice
import com.nujan.helper.core.reach.AdbFinder
import com.nujan.helper.core.reach.AdbPortKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Finds the devices another app's `adb` can reach: Android phones, tablets and TVs with debugging on, on the local
 * networks this phone is on (Wi-Fi, its own hotspot, Ethernet), never mobile data or a VPN, and only private addresses.
 */
class ReachTools(private val context: Context) {

    fun tools(): List<McpTool> = listOf(adbFind())

    private fun adbFind() = SimpleTool(
        "adb_find",
        "Find Android devices with debugging on, on this phone's own Wi-Fi, its hotspot or Ethernet, and the ports " +
            "their debugging service listens on: wireless debugging's connect port, a pairing dialog's port while the " +
            "device shows \"Pair device with pairing code\", and network debugging on 5555. Give 'address' to look at " +
            "one device (a private IPv4 address); without it, every device that answers on those networks is looked " +
            "at, the routers left out, which takes up to two and a half minutes. Then pair with the code the device " +
            "shows (adb pair address:port code) and connect to its connect port (adb connect address:port). Nothing " +
            "found usually means the device is on another Wi-Fi network, the router keeps its Wi-Fi devices apart, " +
            "or wireless debugging has switched itself off after the device's Wi-Fi dropped.",
        Args.schema(
            Args.string("address", "One device's private IPv4 address, such as 192.168.1.7. Leave out to search the networks."),
        ),
        networkAccess = true,
        requiredCapability = Capability.NETWORK,
        annotations = hints(readOnly = true, openWorld = true),
    ) { args ->
        val networks = localNetworks()
        val own = networks.map { it.address }.toSet()
        val address = args.str("address")?.trim()?.takeIf { it.isNotEmpty() }
        if (address != null) {
            val host = parsePrivate(address) ?: return@SimpleTool ToolResult.error(
                "'$address' is not a private IPv4 address. adb_find looks only at devices on this phone's own " +
                    "networks: 10.x.x.x, 172.16-31.x.x or 192.168.x.x.",
            )
            if (host in own) return@SimpleTool ToolResult.error("$address is this phone. adb_find looks for other devices.")
            if (AdbFinder.answering(listOf(host)).isEmpty()) {
                return@SimpleTool ToolResult.ok(
                    McpJson.objectText {
                        putNetworks(networks)
                        putJsonArray("searched") {}
                        putJsonArray("devices") {}
                        put(
                            "note",
                            "$address did not answer from this phone, so its ports were not looked at. It is usually on " +
                                "another Wi-Fi network (a router's second network name is another network), switched " +
                                "off, or behind a router that keeps its Wi-Fi devices apart. Join it to the same Wi-Fi " +
                                "as this phone, then call adb_find again.",
                        )
                    },
                )
            }
            val device = AdbFinder.find(host)
            return@SimpleTool ToolResult.ok(McpJson.objectText { report(listOf(device), searched = listOf(address)) })
        }
        if (networks.isEmpty()) {
            return@SimpleTool ToolResult.error(
                "This phone is on no local network: no Wi-Fi, hotspot or Ethernet with a private address. Join the " +
                    "same Wi-Fi as the device, or turn on this phone's hotspot and join it from the device.",
            )
        }
        val routers = gateways()
        val candidates = networks.flatMap { AdbFinder.neighbours(it.address, it.prefix) }.distinct()
            .filter { it !in own && it !in routers }
        val answering = AdbFinder.answering(candidates)
        val searched = mutableListOf<String>()
        val notSearched = mutableListOf<String>()
        val devices = mutableListOf<AdbDevice>()
        val deadline = System.currentTimeMillis() + SEARCH_MS
        for (host in answering) {
            if (searched.size >= MAX_HOSTS || System.currentTimeMillis() > deadline) {
                notSearched += host.hostAddress.orEmpty()
                continue
            }
            searched += host.hostAddress.orEmpty()
            AdbFinder.find(host).takeIf { it.ports.isNotEmpty() }?.let { devices += it }
        }
        ToolResult.ok(
            McpJson.objectText {
                putNetworks(networks)
                report(devices, searched)
                if (notSearched.isNotEmpty()) {
                    putJsonArray("answered_not_searched") { notSearched.forEach { add(it) } }
                    put("note_not_searched", "Out of time for these addresses; call adb_find with 'address' to look at one.")
                }
            },
        )
    }

    private fun JsonObjectBuilder.putNetworks(networks: List<LocalNetwork>) {
        putJsonArray("networks") { networks.forEach { add("${it.address.hostAddress}/${it.prefix}") } }
    }

    private fun JsonObjectBuilder.report(devices: List<AdbDevice>, searched: List<String>) {
        putJsonArray("searched") { searched.forEach { add(it) } }
        putJsonArray("devices") {
            devices.forEach { device ->
                addJsonObject {
                    put("address", device.address)
                    putJsonArray("ports") {
                        device.ports.forEach { port ->
                            addJsonObject {
                                put("port", port.port)
                                put("kind", port.kind.name.lowercase())
                                put("what", port.kind.label)
                                put("next", nextStep(device.address, port.port, port.kind))
                            }
                        }
                    }
                }
            }
        }
        if (devices.none { it.ports.isNotEmpty() }) {
            put(
                "note",
                "No debugging service answered. On the device: Developer options, Wireless debugging on (it needs the " +
                    "same Wi-Fi as this phone). Then call adb_find again, or read the address and port from its " +
                    "Wireless debugging screen.",
            )
        }
    }

    private fun nextStep(address: String, port: Int, kind: AdbPortKind): String = when (kind) {
        AdbPortKind.PAIRING -> "adb pair $address:$port <the six-digit code the device shows>"
        AdbPortKind.WIRELESS_DEBUGGING -> "adb connect $address:$port (pair first if this device has not allowed this app's key)"
        AdbPortKind.NETWORK_DEBUGGING -> "adb connect $address:$port (the device asks to allow the key the first time)"
    }

    private data class LocalNetwork(val address: Inet4Address, val prefix: Int)

    /**
     * The private IPv4 networks of this phone's interfaces that are up, other than mobile data, VPNs and single-address
     * links, which have no other devices on them.
     */
    private fun localNetworks(): List<LocalNetwork> {
        val skipped = skippedInterfaces()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
        return interfaces
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) && it.name !in skipped }
            .flatMap { iface ->
                iface.interfaceAddresses.mapNotNull { entry ->
                    (entry.address as? Inet4Address)?.takeIf { it.isSiteLocalAddress && entry.networkPrefixLength <= 30 }
                        ?.let { LocalNetwork(it, entry.networkPrefixLength.toInt()) }
                }
            }
            .distinctBy { it.address }
    }

    /** The interfaces of mobile data and VPN networks, whose addresses are not a local network the person's devices are on. */
    private fun skippedInterfaces(): Set<String> {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptySet()
        @Suppress("DEPRECATION")
        return cm.allNetworks.mapNotNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
            val away = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            if (away) cm.getLinkProperties(network)?.interfaceName else null
        }.toSet()
    }

    /** The routers of this phone's networks, which are left out of a search. */
    private fun gateways(): Set<InetAddress> {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptySet()
        @Suppress("DEPRECATION")
        return cm.allNetworks.flatMap { network ->
            cm.getLinkProperties(network)?.routes.orEmpty().filter { it.isDefaultRoute }.mapNotNull { it.gateway }
        }.filterIsInstance<Inet4Address>().toSet()
    }

    private suspend fun parsePrivate(text: String): Inet4Address? {
        if (!IPV4.matches(text)) return null
        val address = withContext(Dispatchers.IO) { runCatching { InetAddress.getByName(text) }.getOrNull() } as? Inet4Address
        return address?.takeIf { it.isSiteLocalAddress }
    }

    private companion object {
        /** At most this many devices are searched port by port in one call, and for at most this long. */
        const val MAX_HOSTS = 16
        const val SEARCH_MS = 150_000L
        val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
    }
}
