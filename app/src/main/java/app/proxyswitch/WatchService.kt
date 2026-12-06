package app.proxyswitch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** Runs for as long as switching is on: looks every few seconds and at once when a VPN comes or goes. */
class WatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val nudge = Channel<Unit>(Channel.CONFLATED)
    private var shown: Kind? = null

    private val vpns = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { nudge.trySend(Unit) }
        override fun onLost(network: Network) { nudge.trySend(Unit) }
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) { nudge.trySend(Unit) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, tr("Stanje", "状态", "State"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        val first = notice(Watch.state.value.kind)
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTICE, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(NOTICE, first)
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        runCatching { getSystemService(ConnectivityManager::class.java).registerNetworkCallback(request, vpns) }
        scope.launch {
            while (isActive) {
                val state = runCatching { Watch.tick(this@WatchService, apply = true) }.getOrNull()
                if (state != null && state.kind != shown) {
                    shown = state.kind
                    getSystemService(NotificationManager::class.java).notify(NOTICE, notice(state.kind))
                    runCatching { TileService.requestListeningState(this@WatchService, android.content.ComponentName(this@WatchService, SwitchTile::class.java)) }
                }
                withTimeoutOrNull(EVERY) { nudge.receive() }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            Watch.stop(this)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    /** The app was swiped away, and some phones stop it right after that without telling it. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        runBlocking { withTimeoutOrNull(1500) { Watch.fallBack(this@WatchService) } }
        // still here: the next look puts the relay back in front
        nudge.trySend(Unit)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(vpns) }
        scope.cancel()
        // switched off: nothing is left pointing at the local proxy
        if (!Watch.enabled(this)) runBlocking { withTimeoutOrNull(2000) { Watch.release(this@WatchService, "clear-off") } }
        runCatching { TileService.requestListeningState(this, android.content.ComponentName(this, SwitchTile::class.java)) }
        super.onDestroy()
    }

    private fun notice(kind: Kind): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, WatchService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(Texts.title(kind))
            .setContentText(tr("Proxy Switch prati lokalni proxy", "Proxy Switch 正在关注本机代理", "Proxy Switch is watching the local proxy"))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setColor(getColor(R.color.mark))
            .addAction(Notification.Action.Builder(null, tr("Isključi", "关闭", "Turn off"), stop).build())
            .build()
    }

    companion object {
        const val STOP = "app.proxyswitch.STOP"
        private const val CHANNEL = "state"
        private const val NOTICE = 1
        private const val EVERY = 5_000L
    }
}
