package app.proxyswitch

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.URI
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class State(
    val watching: Boolean = false,
    val allowed: Boolean = false,
    val port: Int = Rule.PORT,
    val seen: Seen? = null,
    val kind: Kind = Kind.UNKNOWN,
    /** "HH:mm|code", newest first. */
    val events: List<String> = emptyList(),
    /** Names on the direct list are to be connected directly, by this app's relay in front of the local proxy. */
    val direct: Boolean = false,
    /** That relay as it is now, null when it has never listened. */
    val front: Front? = null,
    /** The names the person added to the list, as they are kept. */
    val more: String = "",
    /** How many names the list holds, 0 until it has been read. */
    val listed: Int = 0,
    /** Tunnels the relay opened itself and connections it handed to the local proxy, since the app started. */
    val sentDirect: Long = 0,
    val handedOn: Long = 0,
)

/** What a request made from this app did: which way it went and whether it was answered. */
data class Probe(val via: String?, val code: Int?, val millis: Long)

object Watch {
    private const val TAG = "proxyswitch"
    const val PERMISSION = "android.permission.WRITE_SECURE_SETTINGS"
    const val GRANT = "adb shell pm grant app.proxyswitch $PERMISSION"

    private val lock = Mutex()
    private val later = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val flow = MutableStateFlow(State())
    val state: StateFlow<State> = flow

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("watch", Context.MODE_PRIVATE)

    fun enabled(ctx: Context) = prefs(ctx).getBoolean("enabled", false)

    fun port(ctx: Context) = prefs(ctx).getInt("port", Rule.PORT)

    fun allowed(ctx: Context) = ctx.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    fun direct(ctx: Context) = prefs(ctx).getBoolean("direct", false)

    fun more(ctx: Context) = prefs(ctx).getString("more", "").orEmpty()

    // The relay and what it reads. Changed only under the lock; read by the relay's own threads.
    @Volatile private var upstreamPort = Rule.PORT
    @Volatile private var names = DirectList.EMPTY
    private var builtIn: DirectList? = null
    private val relay = Relay(upstream = { InetSocketAddress("127.0.0.1", upstreamPort) }, direct = { names.holds(it) }, log = { Log.w(TAG, it) })
    private var relayPort: Int? = null
    private var noPort = false

    private fun readNames(ctx: Context) {
        val list = builtIn ?: ctx.assets.open("direct-cn.txt").bufferedReader().useLines { DirectList.parse(it) }.also { builtIn = it }
        names = list + DirectList.typed(more(ctx))
    }

    /** The relay as the rule sees it: where it listens, or where it last did. */
    private fun front(ctx: Context, port: Int): Front? {
        val at = relayPort ?: prefs(ctx).getInt("relay", 0).takeIf { it > 0 && it != port } ?: return null
        return Front(at, relayPort != null, direct(ctx))
    }

    /** Starts the relay where it is not listening yet: on the port it had before where that is free, so a system proxy that points at it stays good. */
    private fun listen(ctx: Context, port: Int) {
        if (relayPort != null && relayPort != port && relay.listening) return
        quiet()
        runCatching { readNames(ctx) }.onFailure { Log.w(TAG, "names: $it") }
        val had = prefs(ctx).getInt("relay", 0)
        // the port it had, the usual one, then any free one
        val got = listOfNotNull(had.takeIf { it > 0 }, Rule.RELAY, 0).filter { it != port }.distinct().firstNotNullOfOrNull { want -> runCatching { relay.start(want) }.getOrNull() }
        if (got == null || got == port) {
            relay.stop()
            if (!noPort) note(ctx, "direct-failed")
            noPort = true
            return
        }
        noPort = false
        if (got != had) {
            // it had to move: a system proxy left on its old port leads nowhere now
            if (had > 0 && had != port && proxyNow(ctx) == Rule.ours(had)) write(ctx, Rule.NONE)
            prefs(ctx).edit().putInt("relay", got).apply()
        }
        relayPort = got
    }

    private fun quiet() {
        if (relayPort == null) return
        relay.stop()
        relayPort = null
    }

    private fun events(ctx: Context): List<String> = prefs(ctx).getString("events", "").orEmpty().split('\n').filter { it.isNotBlank() }

    private fun note(ctx: Context, code: String) {
        val line = SimpleDateFormat("HH:mm", Locale.US).format(Date()) + "|" + code
        prefs(ctx).edit().putString("events", Rule.kept(events(ctx), line).joinToString("\n")).apply()
        Log.i(TAG, code)
    }

    /** The system proxy as the phone has it; what this app wrote last where the phone will not say. */
    private fun proxyNow(ctx: Context): String = try {
        Settings.Global.getString(ctx.contentResolver, Settings.Global.HTTP_PROXY).takeUnless { Rule.none(it) }.orEmpty()
    } catch (e: SecurityException) {
        prefs(ctx).getString("wrote", "").orEmpty()
    }

    private fun write(ctx: Context, value: String): Boolean = runCatching {
        Settings.Global.putString(ctx.contentResolver, Settings.Global.HTTP_PROXY, value)
    }.getOrDefault(false).also { ok ->
        if (ok) prefs(ctx).edit().putString("wrote", if (Rule.none(value)) "" else value).apply() else note(ctx, "refused")
    }

    private fun answers(port: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 400) }
        true
    }.getOrDefault(false)

    private fun look(ctx: Context, port: Int): Seen {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        var full = false
        var address: String? = null
        @Suppress("DEPRECATION")
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val link = cm.getLinkProperties(network) ?: continue
            val all = link.routes.any { r ->
                Rule.carriesAll(r.destination.prefixLength, r.destination.address is Inet4Address, Build.VERSION.SDK_INT < 33 || r.type == RouteInfo.RTN_UNICAST)
            }
            if (all) full = true
            if (address == null || all) address = link.linkAddresses.firstOrNull { it.address is Inet4Address }?.toString() ?: link.interfaceName
        }
        return Seen(answers(port), full, address, proxyNow(ctx))
    }

    /** Looks at the phone and, when asked to, makes the one change the rule calls for. */
    suspend fun tick(ctx: Context, apply: Boolean): State = lock.withLock {
        val app = ctx.applicationContext
        val port = port(app)
        upstreamPort = port
        val allowed = allowed(app)
        var seen = withContext(Dispatchers.IO) { look(app, port) }
        val change = apply && allowed
        // the relay listens before the system proxy is pointed at it
        if (change && direct(app) && Rule.wanted(seen)) withContext(Dispatchers.IO) {
            listen(app, port)
            seen = seen.copy(proxy = proxyNow(app))
        }
        val front = front(app, port)
        if (change) when (Rule.step(seen, port, front)) {
            Step.SET -> Rule.target(port, front).let { target ->
                if (write(app, target)) {
                    note(app, if (target == Rule.ours(port)) "set" else "set-direct")
                    seen = seen.copy(proxy = target)
                }
            }
            Step.CLEAR -> if (write(app, Rule.NONE)) {
                note(app, if (seen.fullVpn) "clear-vpn" else "clear-stopped")
                seen = seen.copy(proxy = "")
            }
            Step.KEEP -> Unit
        }
        // and it stops only once the system proxy no longer points at it
        if (change && relayPort?.let { (!direct(app) || !Rule.wanted(seen)) && seen.proxy != Rule.ours(it) } == true) withContext(Dispatchers.IO) { quiet() }
        report(app, seen, port, allowed)
    }

    private fun report(app: Context, seen: Seen, port: Int, allowed: Boolean): State {
        val front = front(app, port)
        return State(
            enabled(app), allowed, port, seen, Rule.kind(seen, port, allowed, front), events(app),
            direct(app), front, more(app), names.size, relay.sentDirect.get(), relay.handedOn.get(),
        ).also { flow.value = it }
    }

    /** Takes the system proxy away where it is this app's, whatever else is seen. */
    suspend fun release(ctx: Context, why: String) = lock.withLock {
        val app = ctx.applicationContext
        val port = port(app)
        if (Rule.mine(proxyNow(app), port, front(app, port)) && allowed(app) && write(app, Rule.NONE)) note(app, why)
        if (relayPort?.let { proxyNow(app) != Rule.ours(it) } == true) withContext(Dispatchers.IO) { quiet() }
    }

    /** Switches sending the names on the direct list direct. It takes effect while switching is on. */
    suspend fun setDirect(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        if (on == direct(app)) return
        prefs(app).edit().putBoolean("direct", on).apply()
        note(app, if (on) "direct-on" else "direct-off")
        tick(app, enabled(app))
    }

    /** Keeps the names the person added, as the entries they were understood as. */
    suspend fun setMore(ctx: Context, text: String) {
        val app = ctx.applicationContext
        val kept = DirectList.entries(text).joinToString(" ")
        lock.withLock {
            prefs(app).edit().putString("more", kept).apply()
            if (builtIn != null) names = builtIn!! + DirectList.typed(kept)
        }
        tick(app, false)
    }

    suspend fun setPort(ctx: Context, port: Int) {
        val app = ctx.applicationContext
        if (port == port(app)) return
        release(app, "clear-port")
        prefs(app).edit().putInt("port", port).apply()
        tick(app, enabled(app))
    }

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (!enabled(app)) {
            prefs(app).edit().putBoolean("enabled", true).apply()
            note(app, "on")
        }
        app.startForegroundService(Intent(app, WatchService::class.java))
    }

    fun stop(ctx: Context) {
        val app = ctx.applicationContext
        prefs(app).edit().putBoolean("enabled", false).apply()
        app.stopService(Intent(app, WatchService::class.java))
        // where the service was not running, nobody else takes the system proxy away
        later.launch { release(app, "clear-off") }
    }

    /**
     * Puts the system proxy back on the local proxy itself where it points at the relay. For the moments after
     * which the phone may stop this app without a word: what is left behind then still leads somewhere.
     */
    suspend fun fallBack(ctx: Context) = lock.withLock {
        val app = ctx.applicationContext
        val at = relayPort ?: return@withLock
        if (proxyNow(app) == Rule.ours(at) && allowed(app)) write(app, Rule.ours(port(app)))
    }

    /** One small request the way any app that respects the system proxy would make it. */
    suspend fun probe(): Probe = withContext(Dispatchers.IO) {
        val address = "https://www.gstatic.com/generate_204"
        val picked = runCatching { ProxySelector.getDefault().select(URI(address)).firstOrNull() }.getOrNull()
        val via = (picked?.takeIf { it.type() != Proxy.Type.DIRECT }?.address() as? InetSocketAddress)?.let { it.hostString + ":" + it.port }
        val started = SystemClock.elapsedRealtime()
        val code = runCatching {
            val c = URL(address).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 7000
                c.readTimeout = 7000
                c.instanceFollowRedirects = false
                c.useCaches = false
                c.responseCode
            } finally {
                c.disconnect()
            }
        }.getOrNull()
        Probe(via, code, SystemClock.elapsedRealtime() - started).also { Log.i(TAG, "probe via=" + (via ?: "direct") + " code=" + code + " ms=" + it.millis) }
    }
}
