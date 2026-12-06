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
import kotlinx.coroutines.Dispatchers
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
)

/** What a request made from this app did: which way it went and whether it was answered. */
data class Probe(val via: String?, val code: Int?, val millis: Long)

object Watch {
    private const val TAG = "proxyswitch"
    const val PERMISSION = "android.permission.WRITE_SECURE_SETTINGS"
    const val GRANT = "adb shell pm grant app.proxyswitch $PERMISSION"

    private val lock = Mutex()
    private val flow = MutableStateFlow(State())
    val state: StateFlow<State> = flow

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("watch", Context.MODE_PRIVATE)

    fun enabled(ctx: Context) = prefs(ctx).getBoolean("enabled", false)

    fun port(ctx: Context) = prefs(ctx).getInt("port", Rule.PORT)

    fun allowed(ctx: Context) = ctx.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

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
        val allowed = allowed(app)
        var seen = withContext(Dispatchers.IO) { look(app, port) }
        if (apply && allowed) when (Rule.step(seen, port)) {
            Step.SET -> if (write(app, Rule.ours(port))) {
                note(app, "set")
                seen = seen.copy(proxy = Rule.ours(port))
            }
            Step.CLEAR -> if (write(app, Rule.NONE)) {
                note(app, if (seen.fullVpn) "clear-vpn" else "clear-stopped")
                seen = seen.copy(proxy = "")
            }
            Step.KEEP -> Unit
        }
        State(enabled(app), allowed, port, seen, Rule.kind(seen, port, allowed), events(app)).also { flow.value = it }
    }

    /** Takes the system proxy away where it is this app's, whatever else is seen. */
    suspend fun release(ctx: Context, why: String) = lock.withLock {
        val app = ctx.applicationContext
        if (proxyNow(app) == Rule.ours(port(app)) && allowed(app) && write(app, Rule.NONE)) note(app, why)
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
