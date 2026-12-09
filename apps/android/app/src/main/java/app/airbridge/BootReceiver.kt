package app.airbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val preferences = context.getSharedPreferences("airbridge", Context.MODE_PRIVATE)
        if (intent.action != Intent.ACTION_BOOT_COMPLETED ||
            !preferences.getBoolean("background_enabled", false) ||
            !preferences.getBoolean("start_after_reboot", true)) return
        val service = Intent(context, AirBridgeService::class.java)
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(service) else context.startService(service)
    }
}
