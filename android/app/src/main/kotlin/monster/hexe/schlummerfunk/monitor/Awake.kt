package monster.hexe.schlummerfunk.monitor

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import kotlin.concurrent.thread

/** Keeps processor and Wi-Fi running while monitoring. */
class Awake(private val context: Context) {
    private val wake = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "schlummerfunk:monitor").apply { setReferenceCounted(false) }

    /**
     * Since Android 14 there is only the lock for low latency, and it works only while this app is on the screen. That is one more
     * reason for the night screen. With the screen off, the packets that arrive all the time keep the Wi-Fi from sleeping for long.
     */
    @Suppress("DEPRECATION")
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        .createWifiLock(if (Build.VERSION.SDK_INT >= 34) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "schlummerfunk:monitor")
        .apply { setReferenceCounted(false) }

    @SuppressLint("WakelockTimeout") // the whole night is the purpose; released in off()
    fun on() {
        wake.acquire()
        wifi.acquire()
    }

    fun off() {
        if (wake.isHeld) wake.release()
        if (wifi.isHeld) wifi.release()
    }
}

data class Power(val percent: Int?, val charging: Boolean, val hot: Boolean)

/** [wasHot]: it must become clearly cooler before it counts as normal again. */
fun readPower(context: Context, wasHot: Boolean = false): Power {
    val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return Power(null, false, false)
    val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
    val temperature = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) // 0.1 °C
    val thermal = context.getSystemService(PowerManager::class.java).currentThermalStatus
    return Power(
        if (level >= 0 && scale > 0) level * 100 / scale else null,
        i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0,
        temperature >= (if (wasHot) 420 else 450) || thermal >= PowerManager.THERMAL_STATUS_SEVERE,
    )
}

/**
 * An alarm in the system's alarm manager that is moved into the future again and again.
 * It only goes off if this app is no longer there to do that. ("Force stop" also removes the alarm.)
 */
class Watchdog(private val context: Context) {
    private val manager = context.getSystemService(AlarmManager::class.java)
    private val intent = PendingIntent.getBroadcast(context, 1, Intent(context, WatchdogReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private var lastFed = 0L

    fun feed() {
        val now = SystemClock.elapsedRealtime()
        if (lastFed != 0L && now - lastFed < FEED_MS) return
        lastFed = now
        fireAt(now + LIMIT_MS)
    }

    /** Goes off in a moment, to start the app again. */
    fun soon() = fireAt(SystemClock.elapsedRealtime() + 2_000)

    private fun fireAt(at: Long) {
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()
        try {
            if (exact) manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, intent)
            else manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, intent)
        } catch (_: SecurityException) { // permission withdrawn in between
            manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, intent)
        }
    }

    fun off() {
        lastFed = 0
        manager.cancel(intent)
    }

    companion object {
        const val FEED_MS = 30_000L
        const val LIMIT_MS = 90_000L
    }
}

class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Diag.init(context)
        Diag.log("watchdog fired")
        if (!MonitorService.hangs()) return MonitorService.resume(context, MonitorService.Cause.WATCHDOG)
        // The process lives, but does not work. Perhaps the phone has only just woken up: look again.
        val pending = goAsync()
        thread(name = "watchdog") {
            Thread.sleep(4000)
            if (MonitorService.hangs()) {
                Diag.log("the monitor hangs, starting again")
                Watchdog(context).soon()
                Process.killProcess(Process.myPid())
            }
            pending.finish()
        }
    }
}

/** After an update of the app or a reboot of the phone. */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            // Without a screen lock the other message follows at once.
            if (!context.getSystemService(android.os.UserManager::class.java).isUserUnlocked) MonitorService.remindLocked(context)
            return
        }
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Diag.init(context)
        Diag.log("restart after ${intent.action}")
        MonitorService.resume(context,
            if (intent.action == Intent.ACTION_BOOT_COMPLETED) MonitorService.Cause.BOOT else MonitorService.Cause.UPDATE)
    }
}
