package com.nujan.helper.core.reach

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * The finder's rules, against services on this computer's loopback that answer as Android's debugging service does:
 * the connect port of wireless debugging answers the opening packet with STLS, network debugging with AUTH or CNXN, and
 * a pairing dialog's port answers plain bytes with a TLS alert and a TLS handshake with a "CN=Adb" certificate.
 */
class AdbFinderTest {
    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")
    private val services = mutableListOf<ServerSocket>()

    @After
    fun closeServices() = services.forEach { it.close() }

    @Test
    fun `a private address's neighbours are the other addresses of its subnet`() {
        val own = InetAddress.getByName("192.168.1.8") as Inet4Address
        val hosts = AdbFinder.neighbours(own, 24).map { it.hostAddress }
        assertEquals(253, hosts.size)
        assertEquals("192.168.1.1", hosts.first())
        assertEquals("192.168.1.254", hosts.last())
        assertFalse(hosts.contains("192.168.1.8"))
        assertFalse(hosts.contains("192.168.1.0"))
        assertFalse(hosts.contains("192.168.1.255"))
    }

    @Test
    fun `a wide subnet is looked through only as far as its 256 addresses around the phone`() {
        val own = InetAddress.getByName("10.20.30.40") as Inet4Address
        val hosts = AdbFinder.neighbours(own, 16).map { it.hostAddress }
        assertEquals(253, hosts.size)
        assertTrue(hosts.all { it.startsWith("10.20.30.") })
        assertEquals(listOf("10.0.0.6"), AdbFinder.neighbours(InetAddress.getByName("10.0.0.5") as Inet4Address, 30).map { it.hostAddress })
    }

    @Test
    fun `a single-address network has no neighbours to look at`() {
        val own = InetAddress.getByName("172.30.204.203") as Inet4Address
        assertEquals(emptyList<Inet4Address>(), AdbFinder.neighbours(own, 32))
        assertEquals(emptyList<Inet4Address>(), AdbFinder.neighbours(own, 31))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a public address is never looked through`() {
        AdbFinder.neighbours(InetAddress.getByName("8.8.8.8") as Inet4Address, 24)
    }

    @Test
    fun `STLS in answer to the opening packet is wireless debugging`() {
        val port = adbService(STLS)
        assertEquals(AdbPortKind.WIRELESS_DEBUGGING, AdbFinder.identify(loopback, port))
    }

    @Test
    fun `AUTH or CNXN in answer to the opening packet is network debugging`() {
        assertEquals(AdbPortKind.NETWORK_DEBUGGING, AdbFinder.identify(loopback, adbService(AUTH)))
        assertEquals(AdbPortKind.NETWORK_DEBUGGING, AdbFinder.identify(loopback, adbService(CNXN)))
    }

    @Test
    fun `a TLS service with the debugging service's certificate is a pairing dialog`() {
        assertEquals(AdbPortKind.PAIRING, AdbFinder.identify(loopback, tlsService("pairing-service.p12")))
    }

    @Test
    fun `a TLS service with another certificate is not Android's debugging service`() {
        assertNull(AdbFinder.identify(loopback, tlsService("other-service.p12")))
    }

    @Test
    fun `a service that answers otherwise, or not at all, is not Android's debugging service`() {
        assertNull(AdbFinder.identify(loopback, service { it.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray()) }))
        assertNull(AdbFinder.identify(loopback, service { }, timeoutMs = 500))
        assertNull(AdbFinder.identify(loopback, closedPort(), timeoutMs = 500))
    }

    @Test
    fun `the pairing certificate is known by its exact common name`() {
        assertTrue(AdbFinder.isPairingSubject("CN=Adb,O=Android,C=US"))
        assertTrue(AdbFinder.isPairingSubject("CN=Adb"))
        assertFalse(AdbFinder.isPairingSubject("CN=Adbx,O=Android"))
        assertFalse(AdbFinder.isPairingSubject("CN=Other,O=Adb"))
        assertFalse(AdbFinder.isPairingSubject(null))
    }

    @Test
    fun `find reports each open debugging port by kind and leaves other services out`() = runBlocking {
        val wireless = adbService(STLS)
        val pairing = tlsService("pairing-service.p12")
        val web = service { it.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray()) }
        val closed = closedPort()
        val device = AdbFinder.find(loopback, listOf(wireless, pairing, web, closed))
        assertEquals("127.0.0.1", device.address)
        assertEquals(
            setOf(AdbPort(wireless, AdbPortKind.WIRELESS_DEBUGGING), AdbPort(pairing, AdbPortKind.PAIRING)),
            device.ports.toSet(),
        )
    }

    @Test
    fun `an address that accepts or refuses a connection is there`() = runBlocking {
        val loopback4 = loopback as Inet4Address
        assertEquals(listOf(loopback4), AdbFinder.answering(listOf(loopback4), port = service { }, timeoutMs = 3000))
        assertEquals(listOf(loopback4), AdbFinder.answering(listOf(loopback4), port = closedPort(), timeoutMs = 5000))
    }

    private fun service(answer: (Socket) -> Unit): Int {
        val server = ServerSocket(0, 50, loopback).also { services += it }
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { socket.use { runCatching { answer(it); Thread.sleep(300) } } }
            }
        }
        return server.localPort
    }

    /** A service that reads the opening packet and answers with a packet whose command is [command]. */
    private fun adbService(command: Int): Int = service { socket ->
        socket.getInputStream().read(ByteArray(64))
        socket.getOutputStream().write(packet(command))
    }

    /**
     * A TLS 1.3 service with the key and certificate in [keystore], which answers bytes that are not TLS with an alert
     * as the debugging service's TLS library does.
     */
    private fun tlsService(keystore: String): Int {
        val keys = KeyStore.getInstance("PKCS12").apply {
            AdbFinderTest::class.java.getResourceAsStream("/reach/$keystore")!!.use { load(it, PASSWORD) }
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, PASSWORD) }
        val context = SSLContext.getInstance("TLSv1.3").apply { init(managers.keyManagers, null, null) }
        return service { socket ->
            val first = socket.getInputStream().read()
            if (first != TLS_HANDSHAKE) {
                socket.getOutputStream().write(byteArrayOf(0x15, 0x03, 0x03, 0x00, 0x02, 0x02, 0x32))
                return@service
            }
            val tls = context.socketFactory.createSocket(socket, ByteArrayInputStream(byteArrayOf(first.toByte())), true) as SSLSocket
            tls.enabledProtocols = arrayOf("TLSv1.3")
            runCatching { tls.startHandshake() }
        }
    }

    private fun closedPort(): Int = ServerSocket(0, 1, loopback).use { it.localPort }

    private fun packet(command: Int): ByteArray = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(command).putInt(0x01000001).putInt(256 * 1024).putInt(0).putInt(0).putInt(command.inv()).array()

    private companion object {
        const val CNXN = 0x4e584e43
        const val AUTH = 0x48545541
        const val STLS = 0x534c5453
        const val TLS_HANDSHAKE = 0x16
        val PASSWORD = "reachtest".toCharArray()
    }
}
