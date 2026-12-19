package app.pocketmind.device

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs

/** What the phone looks like right now: battery, heat, memory, storage, network. */
data class DeviceState(
    val batteryPct: Int,
    val charging: Boolean,
    /** PowerManager.THERMAL_STATUS_* (0 none … 6 shutdown); -1 when unknown (Android < 10). */
    val thermal: Int,
    val availRamBytes: Long,
    val freeStorageBytes: Long,
    val network: String,
) {
    val thermalName: String get() = when (thermal) {
        0 -> "none"; 1 -> "light"; 2 -> "moderate"; 3 -> "severe"; 4 -> "critical"; 5 -> "emergency"; 6 -> "shutdown"; else -> "unknown"
    }
    val hot: Boolean get() = thermal >= 3
    val lowBattery: Boolean get() = batteryPct in 0..19 && !charging

    /** The Device line CORE §17 expects each turn. */
    fun line(profile: DeviceProfile?): String = buildString {
        append("[Device: ")
        profile?.let { append("${it.manufacturer} ${it.model}, %.0f GB RAM, ".format(it.totalRamGb)) }
        append("%.1f GB free RAM, %.1f GB free storage, battery %d%%%s, thermal %s, network %s]".format(
            availRamBytes / 1e9, freeStorageBytes / 1e9, batteryPct, if (charging) " charging" else "", thermalName, network))
    }

    companion object {
        fun read(context: Context): DeviceState {
            val bi = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = bi?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val thermal = if (Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else -1
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val free = runCatching { StatFs(context.filesDir.absolutePath).availableBytes }.getOrDefault(0L)
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val net = when {
                caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> "none"
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> "unmetered"
                else -> "metered"
            }
            return DeviceState(if (level >= 0 && scale > 0) level * 100 / scale else -1, charging, thermal, mi.availMem, free, net)
        }
    }
}
