package app.proxyswitch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Switching that was on stays on after the phone restarts and after the app is updated. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (Watch.enabled(ctx)) runCatching { Watch.start(ctx) }
    }
}
