package app.proxyswitch

import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.CancelledKeyException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * A small HTTP proxy that stands in front of the local proxy and decides one thing: a tunnel to a name on the
 * direct list is opened from here, straight to that name, and everything else is handed to the local proxy
 * untouched, byte for byte.
 *
 * Only a tunnel (`CONNECT name:port`, which is how every HTTPS request goes through a proxy) can be taken out,
 * because only there is the name known before anything else is sent. A plain HTTP request is passed on as it is:
 * one connection may carry requests for several hosts, and the local proxy already knows how to split those.
 * A name on the list that cannot be reached from here is handed to the local proxy as well, so nothing that
 * worked without the relay stops working with it.
 *
 * One thread moves all bytes; connecting, which may wait, is done on other threads and handed back to it.
 */
class Relay(
    private val upstream: () -> InetSocketAddress,
    private val direct: (String) -> Boolean,
    private val resolve: (String) -> List<InetAddress> = { name -> InetAddress.getAllByName(name).sortedBy { it !is Inet4Address } },
    private val log: (String) -> Unit = {},
    /** Starts connecting a channel that does not block; true when it is connected at once. Tests stand in for it. */
    private val dial: (SocketChannel, InetSocketAddress) -> Boolean = { ch, address -> ch.connect(address) },
) {
    /** Tunnels opened from here, and connections handed to the local proxy, since this relay was made. */
    val sentDirect = AtomicLong()
    val handedOn = AtomicLong()

    private var selector: Selector? = null
    private var loop: Thread? = null
    private var connectors: ExecutorService? = null
    private val tasks = ConcurrentLinkedQueue<Task>()
    @Volatile private var running = false

    /** It accepts connections now. */
    val listening: Boolean get() = running

    /** Work for the relay's own thread; [discard] lets go of what it holds when that thread is gone. */
    private class Task(val run: () -> Unit, val discard: () -> Unit)

    /** One side of a connection that is being relayed; [pending] is what still has to be written to it. */
    private class End(val ch: SocketChannel) {
        lateinit var peer: End
        var key: SelectionKey? = null
        var pending: ByteBuffer? = null
        var inputDone = false
        var closed = false
    }

    /** A client that has connected and has not finished saying what it wants. */
    private class Head(val ch: SocketChannel, val since: Long) {
        val bytes: ByteBuffer = ByteBuffer.allocate(MAX_HEAD)
        /** Set once the first line is in: the name and port of a tunnel that is opened from here, null for the rest. */
        var straight: Pair<String, Int>? = null
        var decided = false
    }

    /** Listens on this phone only. [port] 0 takes any free port. Returns the port, or throws when it is taken. */
    @Synchronized
    fun start(port: Int): Int {
        check(!running) { "already running" }
        val sel = Selector.open()
        val srv = ServerSocketChannel.open()
        try {
            srv.configureBlocking(false)
            srv.setOption(StandardSocketOptions.SO_REUSEADDR, true)
            srv.bind(InetSocketAddress(LOOPBACK, port), 128)
            srv.register(sel, SelectionKey.OP_ACCEPT)
        } catch (e: IOException) {
            runCatching { srv.close() }
            runCatching { sel.close() }
            throw e
        }
        drain()
        selector = sel
        connectors = Executors.newCachedThreadPool { r -> Thread(r, "relay-connect").apply { isDaemon = true } }
        running = true
        loop = Thread({ run(sel, srv) }, "relay").apply { isDaemon = true; start() }
        return (srv.localAddress as InetSocketAddress).port
    }

    /** Stops listening and closes every connection that is being relayed. */
    @Synchronized
    fun stop() {
        running = false
        selector?.wakeup()
        runCatching { loop?.join(2000) }
        connectors?.shutdownNow()
        loop = null
        selector = null
        connectors = null
    }

    private fun run(sel: Selector, srv: ServerSocketChannel) {
        val scratch = ByteBuffer.allocateDirect(CHUNK)
        val heads = HashSet<Head>()
        try {
            while (running) {
                sel.select(1000)
                while (true) (tasks.poll() ?: break).run()
                val keys = sel.selectedKeys().iterator()
                while (keys.hasNext()) {
                    val key = keys.next()
                    keys.remove()
                    if (!key.isValid) continue
                    try {
                        when (val at = key.attachment()) {
                            null -> accept(sel, srv, heads)
                            is Head -> readHead(key, at, heads)
                            is End -> {
                                if (key.isValid && key.isWritable) flush(at)
                                if (key.isValid && key.isReadable) pump(at, scratch)
                            }
                        }
                    } catch (e: IOException) {
                        drop(key.attachment(), heads)
                    } catch (e: CancelledKeyException) {
                        drop(key.attachment(), heads)
                    }
                }
                if (heads.isNotEmpty()) {
                    val now = System.nanoTime()
                    heads.filter { now - it.since > HEAD_NANOS }.forEach { heads -= it; close(it.ch) }
                }
            }
        } catch (e: Throwable) {
            if (running) log("relay stopped: $e")
        } finally {
            running = false
            drain()
            for (key in runCatching { sel.keys().toList() }.getOrDefault(emptyList())) runCatching { key.channel().close() }
            runCatching { sel.close() }
        }
    }

    private fun drain() {
        while (true) (tasks.poll() ?: break).discard()
    }

    private fun drop(at: Any?, heads: MutableSet<Head>) {
        when (at) {
            is Head -> { heads -= at; close(at.ch) }
            is End -> shut(at)
        }
    }

    private fun accept(sel: Selector, srv: ServerSocketChannel, heads: MutableSet<Head>) {
        while (true) {
            val ch = srv.accept() ?: return
            try {
                ch.configureBlocking(false)
                ch.setOption(StandardSocketOptions.TCP_NODELAY, true)
                val head = Head(ch, System.nanoTime())
                ch.register(sel, SelectionKey.OP_READ, head)
                heads += head
            } catch (e: IOException) {
                close(ch)
            }
        }
    }

    private fun readHead(key: SelectionKey, head: Head, heads: MutableSet<Head>) {
        val n = head.ch.read(head.bytes)
        val full = !head.bytes.hasRemaining()
        if (!head.decided) {
            val line = endOfLine(head.bytes)
            if (line < 0) {
                if (n < 0) { heads -= head; close(head.ch); return }
                // a first line longer than any tunnel request: not for here, and passed on as it is
                if (!full) return
            } else {
                head.straight = tunnelTarget(String(head.bytes.array(), 0, line, Charsets.ISO_8859_1))?.takeIf { direct(it.first) }
            }
            head.decided = true
        }
        val target = head.straight
        // a tunnel opened from here answers the request itself, so all of the request has to be in first
        val end = if (target == null) 0 else endOfHead(head.bytes)
        if (end < 0) {
            if (n < 0 || full) { heads -= head; close(head.ch) }
            return
        }
        heads -= head
        key.interestOps(0)
        val all = head.bytes.array().copyOf(head.bytes.position())
        val sel = key.selector()
        val work = Runnable {
            val own = if (target == null) null else runCatching { open(resolve(target.first).take(4).map { InetSocketAddress(it, target.second) }, DIRECT_MS) }.getOrNull()
            // what cannot be reached from here is still the local proxy's to try
            val remote = own ?: runCatching { open(listOf(upstream()), UPSTREAM_MS) }.getOrNull()
            post(sel, Task(
                run = {
                    when {
                        remote == null -> refuse(head.ch)
                        own != null -> {
                            sentDirect.incrementAndGet()
                            join(sel, head.ch, remote, toClient = ESTABLISHED, toRemote = all.copyOfRange(end, all.size))
                        }
                        else -> {
                            handedOn.incrementAndGet()
                            join(sel, head.ch, remote, toClient = null, toRemote = all)
                        }
                    }
                },
                discard = { remote?.let { close(it) } },
            ))
        }
        try {
            connectors!!.execute(work)
        } catch (e: RuntimeException) {
            close(head.ch)
        }
    }

    /** Hands [task] to the relay's own thread, or lets go of it when that thread is gone. */
    private fun post(sel: Selector, task: Task) {
        tasks += task
        if (running) runCatching { sel.wakeup() } else drain()
    }

    /**
     * Connects to the first of [addresses] that answers. One that has not answered after a moment is not waited for
     * alone: the next is tried beside it, so a name with one dead address costs that moment and not the whole wait.
     * Blocks, so it runs off the relay's own thread.
     */
    private fun open(addresses: List<InetSocketAddress>, millis: Int): SocketChannel? {
        if (addresses.isEmpty()) return null
        val sel = Selector.open()
        val trying = ArrayList<SocketChannel>()
        var won: SocketChannel? = null
        try {
            val deadline = System.nanoTime() + millis * 1_000_000L
            var next = 0
            var nextAt = 0L
            while (won == null && !Thread.currentThread().isInterrupted) {
                val now = System.nanoTime()
                if (now >= deadline) break
                if (next < addresses.size && (trying.isEmpty() || now >= nextAt)) {
                    val ch = SocketChannel.open()
                    try {
                        ch.configureBlocking(false)
                        if (dial(ch, addresses[next])) won = ch else {
                            ch.register(sel, SelectionKey.OP_CONNECT)
                            trying += ch
                        }
                    } catch (e: Exception) {
                        close(ch)
                    }
                    next++
                    nextAt = now + STAGGER_NANOS
                    continue
                }
                if (trying.isEmpty()) break
                val until = if (next < addresses.size) minOf(deadline, nextAt) else deadline
                sel.select(maxOf(1L, (until - now) / 1_000_000L))
                val keys = sel.selectedKeys().iterator()
                while (keys.hasNext()) {
                    val ch = keys.next().channel() as SocketChannel
                    keys.remove()
                    val connected = try { ch.finishConnect() } catch (e: IOException) { null }
                    if (connected == true && won == null) won = ch
                    else if (connected == null) { trying -= ch; close(ch) }
                }
            }
            won?.let {
                it.keyFor(sel)?.cancel()
                it.setOption(StandardSocketOptions.TCP_NODELAY, true)
                it.setOption(StandardSocketOptions.SO_KEEPALIVE, true)
            }
        } catch (e: Exception) {
            won?.let { close(it) }
            won = null
        } finally {
            for (ch in trying) if (ch !== won) close(ch)
            runCatching { sel.close() }
        }
        return won
    }

    private fun join(sel: Selector, client: SocketChannel, remote: SocketChannel, toClient: ByteArray?, toRemote: ByteArray) {
        val a = End(client)
        val b = End(remote)
        a.peer = b
        b.peer = a
        try {
            a.key = client.keyFor(sel)?.also { it.attach(a) } ?: client.register(sel, 0, a)
            b.key = remote.register(sel, 0, b)
            if (toClient != null) a.pending = ByteBuffer.wrap(toClient)
            if (toRemote.isNotEmpty()) b.pending = ByteBuffer.wrap(toRemote)
            if (a.pending != null) flush(a)
            if (!b.closed && b.pending != null) flush(b)
            if (!a.closed) { want(a); want(b) }
        } catch (e: IOException) {
            shut(a)
        } catch (e: CancelledKeyException) {
            shut(a)
        }
    }

    /** Reads what [from] has and writes it to the other side; what does not fit waits there, and reading waits with it. */
    private fun pump(from: End, scratch: ByteBuffer) {
        val to = from.peer
        if (to.pending != null) return
        scratch.clear()
        val n = from.ch.read(scratch)
        if (n < 0) {
            // no more will come from this side: the other side is told, and may still send what it has
            from.inputDone = true
            runCatching { to.ch.shutdownOutput() }
            if (to.inputDone) shut(from) else want(from)
            return
        }
        if (n == 0) return
        scratch.flip()
        to.ch.write(scratch)
        if (scratch.hasRemaining()) {
            to.pending = ByteBuffer.allocate(scratch.remaining()).put(scratch).apply { flip() }
            want(from)
            want(to)
        }
    }

    /** Writes what waits for [to]; once it is out, the other side is read again. */
    private fun flush(to: End) {
        val waiting = to.pending ?: return
        to.ch.write(waiting)
        if (!waiting.hasRemaining()) to.pending = null
        want(to)
        want(to.peer)
    }

    private fun want(end: End) {
        val key = end.key ?: return
        if (end.closed || !key.isValid) return
        var ops = 0
        if (!end.inputDone && end.peer.pending == null) ops = ops or SelectionKey.OP_READ
        if (end.pending != null) ops = ops or SelectionKey.OP_WRITE
        key.interestOps(ops)
    }

    private fun shut(end: End) {
        for (e in listOf(end, end.peer)) {
            if (e.closed) continue
            e.closed = true
            e.pending = null
            close(e.ch)
        }
    }

    /** Nothing answered where the request was to go. */
    private fun refuse(ch: SocketChannel) {
        runCatching { ch.write(ByteBuffer.wrap("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))) }
        close(ch)
    }

    private fun close(ch: SocketChannel) {
        runCatching { ch.close() }
    }

    companion object {
        private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private const val MAX_HEAD = 16 * 1024
        private const val CHUNK = 64 * 1024
        private const val HEAD_NANOS = 30_000_000_000L
        private const val DIRECT_MS = 5000
        private const val STAGGER_NANOS = 300_000_000L
        private const val UPSTREAM_MS = 3000
        private val ESTABLISHED = "HTTP/1.1 200 Connection established\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        private const val CR = '\r'.code.toByte()
        private const val LF = '\n'.code.toByte()

        /** Where the first line ends (just past it), or -1 while it has not all arrived. */
        internal fun endOfLine(bytes: ByteBuffer): Int {
            for (i in 1 until bytes.position()) if (bytes.get(i) == LF && bytes.get(i - 1) == CR) return i + 1
            return -1
        }

        /** Where the request's first lines end (just past the empty line), or -1 while they have not all arrived. */
        internal fun endOfHead(bytes: ByteBuffer): Int {
            for (i in 3 until bytes.position()) if (bytes.get(i) == LF && bytes.get(i - 1) == CR && bytes.get(i - 2) == LF && bytes.get(i - 3) == CR) return i + 1
            return -1
        }

        /** The name and port a `CONNECT` line asks a tunnel to; null for every other request. */
        internal fun tunnelTarget(line: String): Pair<String, Int>? {
            val parts = line.trim().split(' ').filter { it.isNotEmpty() }
            if (parts.size < 2 || !parts[0].equals("CONNECT", ignoreCase = true)) return null
            val target = parts[1]
            val colon = target.lastIndexOf(':')
            if (colon <= 0) return null
            val port = target.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val host = target.substring(0, colon).removePrefix("[").removeSuffix("]")
            return if (host.isEmpty()) null else host to port
        }
    }
}
