package app.smsmail

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process

/**
 * Small wrappers around APIs that differ between Android 4.1 (API 16) and
 * current versions, so the rest of the app can call one function everywhere.
 */
object Compat {

    /** Android 6+ asks for "dangerous" permissions at runtime; older versions grant them at install. */
    val hasRuntimePermissions: Boolean get() = Build.VERSION.SDK_INT >= 23

    /** Battery optimization (Doze) only exists on Android 6+. */
    val hasBatteryOptimization: Boolean get() = Build.VERSION.SDK_INT >= 23

    /** Works on every API level (Context.checkSelfPermission needs API 23). */
    fun hasPermission(ctx: Context, permission: String): Boolean =
        ctx.checkPermission(permission, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED

    /** True when the system won't put the app to sleep: always true before Android 6. */
    fun isIgnoringBatteryOptimizations(ctx: Context): Boolean {
        if (!hasBatteryOptimization) return true
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    /** Android 8+ needs startForegroundService for a service that will call startForeground. */
    fun startForegroundService(ctx: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent) else ctx.startService(intent)
    }

    /** FLAG_IMMUTABLE exists from Android 6; required from Android 12. */
    fun immutableFlag(): Int = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0

    /** Notification builder that uses a channel on Android 8+ and creates it if needed. */
    @Suppress("DEPRECATION")
    fun notificationBuilder(
        ctx: Context, channelId: String, channelName: String, description: String,
        important: Boolean = false, silent: Boolean = false
    ): Notification.Builder {
        if (Build.VERSION.SDK_INT < 26) {
            return Notification.Builder(ctx).apply {
                if (important) setPriority(Notification.PRIORITY_HIGH)
                if (important && !silent) setDefaults(Notification.DEFAULT_ALL)
            }
        }
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                channelId, channelName,
                if (important) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_LOW
            ).apply {
                this.description = description
                // Incoming calls play their own ringtone.
                if (silent) setSound(null, null)
            }
        )
        return Notification.Builder(ctx, channelId)
    }
}
