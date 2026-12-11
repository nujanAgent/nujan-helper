package com.nujan.helper.core.reach

import java.io.DataInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** What answers at an address and port as Android's debugging service does. */
enum class AdbPortKind(val label: String) {
    WIRELESS_DEBUGGING("wireless debugging, ready to connect (pair first if it has not been)"),
    PAIRING("a pairing dialog, open now, waiting for its code"),
    NETWORK_DEBUGGING("network debugging, no pairing needed"),
}

data class AdbPort(val port: Int, val kind: AdbPortKind)

/** A device on the phone's own network and the debugging ports found open on it. */
data class AdbDevice(val address: String, val ports: List<AdbPort>)

/**
 * Finds Android devices with debugging on, on the phone's own private network, the way a computer's tools do when the
 * network does not carry their announcements: which addresses answer at all, which ports are open in the range Android
 * gives the debugging service, and which of those answer as that service. Only private IPv4 addresses are touched.
 */
object AdbFinder {
    /** Where Android's debugging service takes its ports: Linux's ephemeral range, which some phones narrow. */
    val SERVICE_PORTS: IntRange = 32768..60999
    const val NETWORK_DEBUGGING_PORT = 5555

    private const val CNXN = 0x4e584e43
    private const val AUTH = 0x48545541
    private const val STLS = 0x534c5453
    private const val TLS_ALERT = 0x15

    /**
     * The other addresses of [own]'s subnet of [prefix] bits, never wider than 256 addresses, without [own] itself. A /31 or
     * /32 address is a link to one other end, such as a phone maker's virtual interface, and has none.
     */
    fun neighbours(own: Inet4Address, prefix: Int): List<Inet4Address> {
        require(own.isSiteLocalAddress) { "only a private network is looked through" }
        if (prefix > 30) return emptyList()
        val bits = prefix.coerceAtLeast(24)
        val value = ByteBuffer.wrap(own.address).int
        val mask = -1 shl (32 - bits)
        val network = value and mask
        val size = 1 shl (32 - bits)
        return (1 until size - 1).map { network + it }.filter { it != value }.map { addressOf(it) }
    }

    private fun addressOf(value: Int): Inet4Address =
        InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(value).array()) as Inet4Address

    /**
     * The [hosts] that answer a connection to [port], by accepting it or refusing it at once, within [timeoutMs]: a device
     * that is there answers either way, while an empty address only times out.
     */
    suspend fun answering(hosts: List<Inet4Address>, port: Int = 9, timeoutMs: Int = 1200, parallel: Int = 64): List<Inet4Address> =
        withContext(Dispatchers.IO.limitedParallelism(parallel)) {
            coroutineScope {
                hosts.map { host -> async { if (answers(host, port, timeoutMs)) host else null } }.awaitAll().filterNotNull()
            }
        }

    private fun answers(host: InetAddress, port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
        true
    } catch (refused: ConnectException) {
        refused.message.orEmpty().contains("refused", ignoreCase = true)
    } catch (_: IOException) {
        false
    }

    /**
     * The ports of [ports] that accept a connection on [host], each tried for up to [timeoutMs], [parallel] at a time. The
     * connects block, so they run on a view of the IO pool that is [parallel] threads wide rather than its default 64.
     */
    suspend fun openPorts(host: InetAddress, ports: Iterable<Int>, timeoutMs: Int = 400, parallel: Int = 256): List<Int> =
        withContext(Dispatchers.IO.limitedParallelism(parallel)) {
            coroutineScope {
                ports.map { port -> async { if (accepts(host, port, timeoutMs)) port else null } }.awaitAll().filterNotNull().sorted()
            }
        }

    private fun accepts(host: InetAddress, port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
        true
    } catch (_: IOException) {
        false
    }

    /**
     * What the service at [host]:[port] is, or null when it is not Android's debugging service: one that answers the
     * opening packet with STLS is wireless debugging, with AUTH or CNXN network debugging; one that answers it as TLS and
     * then presents the certificate a pairing dialog makes is that dialog. Neither probe closes a pairing dialog.
     */
    fun identify(host: InetAddress, port: Int, timeoutMs: Int = 1500): AdbPortKind? {
        val first = try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                socket.getOutputStream().apply { write(openingPacket()); flush() }
                val head = ByteArray(24)
                val input = DataInputStream(socket.getInputStream())
                val got = input.read(head)
                if (got <= 0) return null
                head.copyOf(got)
            }
        } catch (_: IOException) {
            return null
        }
        if (first.size >= 4) {
            when (ByteBuffer.wrap(first, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int) {
                STLS -> return AdbPortKind.WIRELESS_DEBUGGING
                AUTH, CNXN -> return AdbPortKind.NETWORK_DEBUGGING
            }
        }
        return if (first[0].toInt() == TLS_ALERT && presentsPairingCertificate(host, port, timeoutMs)) AdbPortKind.PAIRING else null
    }

    private fun openingPacket(): ByteArray {
        val payload = "host::\u0000".toByteArray()
        return ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(CNXN).putInt(0x01000001).putInt(256 * 1024).putInt(payload.size)
            .putInt(payload.sumOf { it.toInt() and 0xff }).putInt(CNXN.inv()).put(payload).array()
    }

    /** Whether the TLS service at [host]:[port] presents the self-signed "CN=Adb" certificate a pairing dialog makes. */
    private fun presentsPairingCertificate(host: InetAddress, port: Int, timeoutMs: Int): Boolean = try {
        val seen = CertificateReader()
        val context = SSLContext.getInstance("TLSv1.3").apply { init(null, arrayOf(seen), null) }
        Socket().use { raw ->
            raw.connect(InetSocketAddress(host, port), timeoutMs)
            raw.soTimeout = timeoutMs
            (context.socketFactory.createSocket(raw, host.hostAddress, port, true) as SSLSocket).use { tls ->
                tls.enabledProtocols = arrayOf("TLSv1.3")
                runCatching { tls.startHandshake() }
            }
        }
        isPairingSubject(seen.subject)
    } catch (_: Exception) {
        false
    }

    /** Whether [subject], an RFC 2253 name, has the common name "Adb" that Android's debugging service gives itself. */
    fun isPairingSubject(subject: String?): Boolean = subject?.split(',')?.any { it.trim() == "CN=Adb" } == true

    /** Records the certificate a server presents and accepts no connection with it; it only reads what is shown. */
    private class CertificateReader : X509TrustManager {
        @Volatile var subject: String? = null

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            subject = chain?.firstOrNull()?.subjectX500Principal?.name
            throw java.security.cert.CertificateException("read only")
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            throw java.security.cert.CertificateException("read only")

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /**
     * The debugging ports on [host]: the network-debugging port and the service range, each open port identified. Takes
     * a few seconds on a device that answers; one that drops connections instead of refusing them takes longer.
     */
    suspend fun find(host: InetAddress, ports: Iterable<Int> = listOf(NETWORK_DEBUGGING_PORT) + SERVICE_PORTS): AdbDevice {
        val open = openPorts(host, ports)
        val found = withContext(Dispatchers.IO) {
            coroutineScope { open.map { port -> async { identify(host, port)?.let { AdbPort(port, it) } } }.awaitAll().filterNotNull() }
        }
        return AdbDevice(host.hostAddress ?: host.toString(), found)
    }
}
