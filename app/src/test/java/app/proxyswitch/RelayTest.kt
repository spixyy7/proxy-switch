package app.proxyswitch

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The relay between real sockets on this machine: a client, a stand-in for the local proxy and a stand-in for a site. */
class RelayTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val open = ArrayList<AutoCloseable>()
    private val relays = ArrayList<Relay>()

    @After
    fun tidy() {
        relays.forEach { it.stop() }
        open.reversed().forEach { runCatching { it.close() } }
    }

    /** A server that gives every connection to [serve] on a thread of its own. */
    private fun server(serve: (Socket) -> Unit): Int {
        val listener = ServerSocket(0, 50, loopback).also { open += it }
        thread(isDaemon = true) {
            while (true) {
                val socket = try { listener.accept() } catch (e: IOException) { break }
                thread(isDaemon = true) { runCatching { socket.use(serve) } }
            }
        }
        return listener.localPort
    }

    /** A port on which nothing listens. */
    private fun deadPort(): Int = ServerSocket(0, 1, loopback).use { it.localPort }

    /** A relay in front of [upstream] that sends the names in [direct] straight to this machine. */
    private fun relay(upstream: Int, vararg direct: String): Pair<Relay, Int> {
        val list = DirectList.parse(direct.asSequence())
        val relay = Relay(upstream = { InetSocketAddress(loopback, upstream) }, direct = { list.holds(it) }, resolve = { listOf(loopback) }).also { relays += it }
        return relay to relay.start(0)
    }

    private fun client(port: Int): Socket = Socket().also {
        open += it
        it.connect(InetSocketAddress(loopback, port), 3000)
        it.soTimeout = 8000
    }

    private fun InputStream.line(): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = read()
            if (b < 0 || b == '\n'.code) break
            out.write(b)
        }
        return out.toString("ISO-8859-1").trimEnd('\r')
    }

    /** Everything up to and with the empty line that ends a request or an answer. */
    private fun InputStream.head(): String {
        val out = StringBuilder()
        while (true) {
            val line = line()
            out.append(line).append("\r\n")
            if (line.isEmpty()) return out.toString()
        }
    }

    private fun Socket.say(text: String) {
        getOutputStream().write(text.toByteArray(Charsets.ISO_8859_1))
        getOutputStream().flush()
    }

    /** A stand-in for the local proxy: it keeps the request it was given, answers 200 and then echoes lines with "proxy:" before them. */
    private fun fakeProxy(got: MutableList<String>): Int = server { socket ->
        val input = socket.getInputStream()
        got += input.head()
        socket.say("HTTP/1.1 200 OK\r\n\r\n")
        while (true) {
            val line = input.line()
            if (line.isEmpty()) break
            socket.say("proxy:$line\n")
        }
    }

    /** A stand-in for a site: it echoes lines with "site:" before them. */
    private fun fakeSite(): Int = server { socket ->
        val input = socket.getInputStream()
        while (true) {
            val line = input.line()
            if (line.isEmpty()) break
            socket.say("site:$line\n")
        }
    }

    @Test
    fun aTunnelToANameOnTheListIsOpenedFromHere() {
        val proxied = CopyOnWriteArrayList<String>()
        val site = fakeSite()
        val (relay, port) = relay(fakeProxy(proxied), "qq.com", "cn")
        for (name in listOf("mp.weixin.qq.com", "QQ.COM", "example.cn")) {
            val c = client(port)
            c.say("CONNECT $name:$site HTTP/1.1\r\nHost: $name:$site\r\nProxy-Connection: keep-alive\r\n\r\n")
            assertEquals("HTTP/1.1 200 Connection established\r\n\r\n", c.getInputStream().head())
            c.say("hello\n")
            assertEquals("site:hello", c.getInputStream().line())
        }
        assertTrue("the local proxy saw nothing of it", proxied.isEmpty())
        assertEquals(3, relay.sentDirect.get())
        assertEquals(0, relay.handedOn.get())
    }

    @Test
    fun everythingElseIsHandedToTheLocalProxyUntouched() {
        val proxied = CopyOnWriteArrayList<String>()
        val (relay, port) = relay(fakeProxy(proxied), "qq.com")
        val asked = "CONNECT www.example.com:443 HTTP/1.1\r\nHost: www.example.com:443\r\nProxy-Authorization: Basic abc\r\n\r\n"
        val c = client(port)
        c.say(asked)
        assertEquals("HTTP/1.1 200 OK\r\n\r\n", c.getInputStream().head())
        c.say("hello\n")
        assertEquals("proxy:hello", c.getInputStream().line())
        assertEquals(listOf(asked), proxied.toList())
        // a name that only looks like one on the list, and an address, are not on it
        for (target in listOf("notqq.com:443", "qq.com.example.net:443", "203.0.113.7:443", "[2001:db8::1]:443")) {
            val other = client(port)
            other.say("CONNECT $target HTTP/1.1\r\n\r\n")
            assertEquals("HTTP/1.1 200 OK\r\n\r\n", other.getInputStream().head())
        }
        assertEquals(5, proxied.size)
        assertEquals(0, relay.sentDirect.get())
        assertEquals(5, relay.handedOn.get())
    }

    @Test
    fun aPlainRequestIsHandedOnEvenForANameOnTheList() {
        val proxied = CopyOnWriteArrayList<String>()
        val (relay, port) = relay(fakeProxy(proxied), "qq.com")
        val asked = "GET http://www.qq.com/ HTTP/1.1\r\nHost: www.qq.com\r\n\r\n"
        val c = client(port)
        c.say(asked)
        assertEquals("HTTP/1.1 200 OK\r\n\r\n", c.getInputStream().head())
        assertEquals(listOf(asked), proxied.toList())
        assertEquals(0, relay.sentDirect.get())
    }

    @Test
    fun aRequestMayArriveInPiecesAndWithBytesRightBehindIt() {
        val site = fakeSite()
        val (_, port) = relay(deadPort(), "qq.com")
        val c = client(port)
        c.say("CONN")
        Thread.sleep(150)
        c.say("ECT qq.com:$site HTTP/1.1\r\nHost: qq")
        Thread.sleep(150)
        // what a client sends without waiting for the answer belongs to the site, not to the request
        c.say(".com\r\n\r\nearly\n")
        assertEquals("HTTP/1.1 200 Connection established\r\n\r\n", c.getInputStream().head())
        assertEquals("site:early", c.getInputStream().line())
    }

    @Test
    fun aNameThatCannotBeReachedFromHereIsLeftToTheLocalProxy() {
        val proxied = CopyOnWriteArrayList<String>()
        val (relay, port) = relay(fakeProxy(proxied), "qq.com")
        val asked = "CONNECT qq.com:${deadPort()} HTTP/1.1\r\n\r\n"
        val c = client(port)
        c.say(asked)
        assertEquals("HTTP/1.1 200 OK\r\n\r\n", c.getInputStream().head())
        assertEquals(listOf(asked), proxied.toList())
        assertEquals(0, relay.sentDirect.get())
        assertEquals(1, relay.handedOn.get())
    }

    @Test
    fun aSilentAddressOfANameDoesNotHoldUpItsLiveOne() {
        val site = fakeSite()
        // the first address of the name never answers, the way an address that drops everything does
        val silent = InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 1))
        val relay = Relay(
            upstream = { InetSocketAddress(loopback, 1) }, direct = { true }, resolve = { listOf(silent, loopback) },
            dial = { ch, address -> address.address != silent && ch.connect(address) },
        ).also { relays += it }
        val c = client(relay.start(0))
        val started = System.nanoTime()
        c.say("CONNECT qq.com:$site HTTP/1.1\r\n\r\n")
        assertEquals("HTTP/1.1 200 Connection established\r\n\r\n", c.getInputStream().head())
        val waited = (System.nanoTime() - started) / 1_000_000
        // the live address is tried beside it after a moment, not after the whole wait for the silent one
        assertTrue("waited $waited ms", waited in 200..2000)
        c.say("hello\n")
        assertEquals("site:hello", c.getInputStream().line())
        assertEquals(1, relay.sentDirect.get())
    }

    @Test
    fun anAddressThatRefusesIsFollowedByTheNextAtOnce() {
        val site = fakeSite()
        // the site listens on 127.0.0.1 only, so the same port on another address of this machine refuses
        val refusing = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 2))
        val relay = Relay(upstream = { InetSocketAddress(loopback, 1) }, direct = { true }, resolve = { listOf(refusing, loopback) }).also { relays += it }
        val c = client(relay.start(0))
        c.say("CONNECT qq.com:$site HTTP/1.1\r\n\r\n")
        assertEquals("HTTP/1.1 200 Connection established\r\n\r\n", c.getInputStream().head())
        c.say("hello\n")
        assertEquals("site:hello", c.getInputStream().line())
        assertEquals(1, relay.sentDirect.get())
        assertEquals(0, relay.handedOn.get())
    }

    @Test
    fun whenNothingAnswersTheClientIsToldSo() {
        val (_, port) = relay(deadPort(), "qq.com")
        for (target in listOf("qq.com:${deadPort()}", "www.example.com:443")) {
            val c = client(port)
            c.say("CONNECT $target HTTP/1.1\r\n\r\n")
            assertEquals("HTTP/1.1 502 Bad Gateway", c.getInputStream().line())
        }
    }

    @Test
    fun muchDataArrivesWholeBothWaysEvenWhenOneSideIsSlow() {
        val down = ByteArray(6 * 1024 * 1024).also { Random(1).nextBytes(it) }
        val up = ByteArray(3 * 1024 * 1024).also { Random(2).nextBytes(it) }
        val uploaded = arrayOfNulls<ByteArray>(1)
        val done = CountDownLatch(1)
        // the site sends and receives at the same time, as fast as it can
        val site = server { socket ->
            val sender = thread { socket.getOutputStream().write(down); socket.shutdownOutput() }
            uploaded[0] = MessageDigest.getInstance("SHA-256").digest(socket.getInputStream().readBytes())
            sender.join()
            done.countDown()
        }
        val (_, port) = relay(deadPort(), "qq.com")
        val c = client(port)
        c.say("CONNECT qq.com:$site HTTP/1.1\r\n\r\n")
        assertEquals("HTTP/1.1 200 Connection established\r\n\r\n", c.getInputStream().head())
        val sender = thread { c.getOutputStream().write(up); c.shutdownOutput() }
        // the client does not read at first, so what the site sends has to wait in the relay without being lost
        Thread.sleep(400)
        val received = ByteArrayOutputStream()
        val buffer = ByteArray(7919)
        while (true) {
            val n = c.getInputStream().read(buffer)
            if (n < 0) break
            received.write(buffer, 0, n)
            if (received.size() < 200_000) Thread.sleep(2)
        }
        sender.join(10_000)
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(down), MessageDigest.getInstance("SHA-256").digest(received.toByteArray()))
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(up), uploaded[0])
    }

    @Test
    fun aSideThatHasSaidEverythingStillHearsTheAnswer() {
        // the site answers only after the client has closed its half
        val site = server { socket ->
            val all = socket.getInputStream().readBytes()
            socket.say("got ${all.size}\n")
        }
        val (_, port) = relay(deadPort(), "qq.com")
        val c = client(port)
        c.say("CONNECT qq.com:$site HTTP/1.1\r\n\r\n")
        assertEquals("HTTP/1.1 200 Connection established\r\n\r\n", c.getInputStream().head())
        c.say("twelve bytes")
        c.shutdownOutput()
        assertEquals("got 12", c.getInputStream().line())
        assertEquals(-1, c.getInputStream().read())
    }

    @Test
    fun stoppingClosesThePortAndWhatWentThroughIt() {
        val site = fakeSite()
        val (relay, port) = relay(deadPort(), "qq.com")
        val c = client(port)
        c.say("CONNECT qq.com:$site HTTP/1.1\r\n\r\n")
        assertEquals("HTTP/1.1 200 Connection established\r\n\r\n", c.getInputStream().head())
        assertTrue(relay.listening)
        relay.stop()
        assertFalse(relay.listening)
        assertEquals(-1, runCatching { c.getInputStream().read() }.getOrDefault(-1))
        assertTrue(runCatching { Socket().use { it.connect(InetSocketAddress(loopback, port), 1000) } }.isFailure)
        // and it can listen again, on the same port
        assertEquals(port, relay.start(port))
        val again = client(port)
        again.say("CONNECT qq.com:$site HTTP/1.1\r\n\r\n")
        assertEquals("HTTP/1.1 200 Connection established\r\n\r\n", again.getInputStream().head())
    }

    @Test
    fun aPortThatIsTakenIsNotTaken() {
        val taken = ServerSocket(0, 1, loopback).also { open += it }
        val relay = Relay(upstream = { InetSocketAddress(loopback, 1) }, direct = { false }).also { relays += it }
        assertTrue(runCatching { relay.start(taken.localPort) }.isFailure)
        assertFalse(relay.listening)
        assertTrue(relay.start(0) > 0)
    }

    @Test
    fun whichRequestsAskForATunnel() {
        assertEquals("a.cn" to 443, Relay.tunnelTarget("CONNECT a.cn:443 HTTP/1.1"))
        assertEquals("A.CN" to 8443, Relay.tunnelTarget("connect A.CN:8443 HTTP/1.1\r\n"))
        assertEquals("2001:db8::1" to 443, Relay.tunnelTarget("CONNECT [2001:db8::1]:443 HTTP/1.1"))
        assertNull(Relay.tunnelTarget("GET http://a.cn/ HTTP/1.1"))
        assertNull(Relay.tunnelTarget("CONNECT a.cn HTTP/1.1"))
        assertNull(Relay.tunnelTarget("CONNECT a.cn:0 HTTP/1.1"))
        assertNull(Relay.tunnelTarget("CONNECT :443 HTTP/1.1"))
        assertNull(Relay.tunnelTarget("CONNECT"))
        assertNull(Relay.tunnelTarget(""))
    }
}
