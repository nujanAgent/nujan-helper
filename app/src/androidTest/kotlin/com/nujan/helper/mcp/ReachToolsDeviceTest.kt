package com.nujan.helper.mcp

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nujan.helper.core.mcp.McpTool
import com.nujan.helper.core.mcp.ToolCaller
import com.nujan.helper.core.mcp.ToolResult
import com.nujan.helper.core.reach.AdbFinder
import com.nujan.helper.di.ServiceLocator
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * adb_find on this phone's real networks, as a connected app calls it. With `-e adbExpect <address>:<kind>` (kind
 * wireless_debugging, pairing or network_debugging) the device at that address must be found with a port of that kind,
 * by the network search and by its address alone.
 */
@RunWith(AndroidJUnit4::class)
class ReachToolsDeviceTest {
    private val tools: Map<String, McpTool> by lazy { ServiceLocator.helperTools(CALLER).associateBy { it.name } }
    private val expect: String? = InstrumentationRegistry.getArguments().getString("adbExpect")

    private fun call(arguments: String): ToolResult = runBlocking {
        withContext(ToolCaller(CALLER)) { tools.getValue("adb_find").call(Json.parseToJsonElement(arguments).jsonObject) }
    }

    @Test
    fun itSearchesThisPhonesNetworks() {
        val started = System.currentTimeMillis()
        val result = call("{}")
        Log.i(TAG, "search ${System.currentTimeMillis() - started} ms: ${result.text}")
        assertFalse(result.text, result.isError)
        val report = Json.parseToJsonElement(result.text).jsonObject
        val own = ownAddresses()
        val networks = report.getValue("networks").jsonArray.map { it.jsonPrimitive.content }
        assertTrue("the phone's own address leads each network: $networks vs $own", networks.all { it.substringBefore('/') in own })
        assertTrue("a single-address link is no network to search: $networks", networks.all { it.substringAfter('/').toInt() <= 30 })
        val searched = report.getValue("searched").jsonArray.map { it.jsonPrimitive.content }
        assertTrue("never this phone itself", searched.none { it in own })
        expect?.let { assertFound(result.text, it) }
    }

    @Test
    fun itLooksAtOneAddress() {
        val expected = expect
        assumeTrue("needs -e adbExpect <address>:<kind>", expected != null)
        val address = expected!!.substringBefore(':')
        val started = System.currentTimeMillis()
        val result = call("""{"address":"$address"}""")
        Log.i(TAG, "one address ${System.currentTimeMillis() - started} ms: ${result.text}")
        assertFalse(result.text, result.isError)
        assertFound(result.text, expected)
    }

    @Test
    fun anAddressNothingAnswersOnIsReportedWithoutLookingThroughItsPorts() {
        val silent = runBlocking { silentWifiNeighbour() }
        assumeTrue("needs an address on this phone's Wi-Fi that nothing answers on", silent != null)
        val started = System.currentTimeMillis()
        val result = call("""{"address":"$silent"}""")
        val took = System.currentTimeMillis() - started
        Log.i(TAG, "silent address $took ms: ${result.text}")
        assertFalse(result.text, result.isError)
        assertTrue(result.text, result.text.contains("did not answer"))
        assertTrue("answered in $took ms", took < 10_000)
    }

    @Test
    fun itRefusesAPublicAddressAndThisPhone() {
        val public = call("""{"address":"8.8.8.8"}""")
        assertTrue(public.text, public.isError && public.text.contains("not a private IPv4 address"))
        val own = ownAddresses().firstOrNull()
        assumeTrue("needs a private address on this phone", own != null)
        val self = call("""{"address":"$own"}""")
        assertTrue(self.text, self.isError && self.text.contains("is this phone"))
    }

    private fun assertFound(text: String, expected: String) {
        val address = expected.substringBefore(':')
        val kind = expected.substringAfter(':')
        val device = Json.parseToJsonElement(text).jsonObject.getValue("devices").jsonArray
            .map { it.jsonObject }.firstOrNull { it.getValue("address").jsonPrimitive.content == address }
        assertTrue("$address found: $text", device != null)
        val kinds = device!!.getValue("ports").jsonArray.map { it.jsonObject.getValue("kind").jsonPrimitive.content }
        assertTrue("$address has a $kind port: $kinds", kind in kinds)
    }

    /** An address near the top of this phone's Wi-Fi subnet that answers no connection, or null when every one answers. */
    private suspend fun silentWifiNeighbour(): String? {
        val entry = NetworkInterface.getNetworkInterfaces().toList().filter { it.name.startsWith("wlan") }
            .flatMap { it.interfaceAddresses }
            .firstOrNull { (it.address as? Inet4Address)?.isSiteLocalAddress == true && it.networkPrefixLength in 24..30 }
            ?: return null
        val neighbours = AdbFinder.neighbours(entry.address as Inet4Address, entry.networkPrefixLength.toInt()).takeLast(16)
        val answering = AdbFinder.answering(neighbours).toSet()
        return neighbours.firstOrNull { it !in answering }?.hostAddress
    }

    private fun ownAddresses(): Set<String> = NetworkInterface.getNetworkInterfaces().toList()
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.mapNotNull { it.hostAddress }.toSet()

    private companion object {
        const val CALLER = "com.example.caller"
        const val TAG = "AdbFind"
    }
}
