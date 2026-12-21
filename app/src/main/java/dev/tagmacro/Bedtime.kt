package dev.tagmacro

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.pm.PackageManager
import android.content.Context
import android.content.Intent
import android.view.inputmethod.InputMethodManager

/**
 * Bedtime mode: a dark, minimal screen that stays in front until you tap a tag that ends it,
 * hold the emergency exit, or the time limit passes. State lives in SharedPreferences so the
 * accessibility service and the activity agree on it.
 */
object Bedtime {
    private const val PREFS = "bedtime"
    private const val NOTE_ID = 7301
    private const val CHANNEL = "bedtime"

    /** A quiet, ongoing notification: the way back to the Bedtime screen from anywhere. */
    fun showReturn(ctx: Context) {
        runCatching {
            if (ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Bedtime", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, BedtimeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Bedtime is on")
                .setContentText("Tap to go back to the Bedtime screen")
                .setOngoing(true)
                .setContentIntent(open)
                .build()
            nm.notify(NOTE_ID, n)
        }
    }

    /** Apps opened from the Bedtime screen itself (for example the clock app) until it ends. */
    private val extraAllowed = mutableSetOf<String>()

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isActive(ctx: Context): Boolean {
        val p = prefs(ctx)
        if (!p.getBoolean("active", false)) return false
        val now = System.currentTimeMillis()
        val end = p.getLong("endAt", 0L)
        if (end > 0L && now > end) {
            end(ctx)
            return false
        }
        // The alarm time is also the end of the lock, so the alarm screen is never blocked.
        val alarm = p.getLong("alarmAt", 0L)
        if (alarm > 0L && now >= alarm) {
            end(ctx)
            p.edit().putBoolean("morningPending", true).apply()
            return false
        }
        return true
    }

    /** True once the alarm has gone off and the Morning screen should take over. */
    fun morningPending(ctx: Context): Boolean = prefs(ctx).getBoolean("morningPending", false)

    fun morningDone(ctx: Context) = prefs(ctx).edit().putBoolean("morningPending", false).apply()

    /** A few minutes after the alarm, show the Morning screen even if the alarm app never returned here. */
    fun morningOverdue(ctx: Context): Boolean {
        val p = prefs(ctx)
        return p.getBoolean("morningPending", false) &&
            System.currentTimeMillis() > p.getLong("alarmAt", 0L) + 180_000L
    }

    fun endsAt(ctx: Context): Long = prefs(ctx).getLong("endAt", 0L)

    fun start(ctx: Context, hours: Double) {
        val app = ctx.applicationContext
        val endAt = System.currentTimeMillis() + (hours.coerceIn(1.0, 16.0) * 3_600_000).toLong()
        val alarmAt = app.getSystemService(AlarmManager::class.java)?.nextAlarmClock?.triggerTime ?: 0L
        prefs(app).edit().putBoolean("active", true).putLong("endAt", endAt)
            .putLong("alarmAt", if (alarmAt > System.currentTimeMillis() && alarmAt < endAt) alarmAt else 0L)
            .putBoolean("morningPending", false).apply()
        synchronized(extraAllowed) { extraAllowed.clear() }
        SignalService.instance?.refreshPackageFilter()
        showReturn(app)
        app.startActivity(
            Intent(app, BedtimeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        )
    }

    fun end(ctx: Context) {
        val app = ctx.applicationContext
        prefs(app).edit().putBoolean("active", false).apply()
        runCatching { app.getSystemService(NotificationManager::class.java)?.cancel(NOTE_ID) }
        synchronized(extraAllowed) { extraAllowed.clear() }
        SignalService.instance?.refreshPackageFilter()
    }

    fun allowAlso(pkg: String?) {
        if (pkg != null) synchronized(extraAllowed) { extraAllowed.add(pkg) }
    }

    fun pinnedApps(): List<String> =
        Store.settings().bedtimeApps.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** Packages that may be on screen while Bedtime is active. Everything else is sent back. */
    fun allowedPackages(ctx: Context): Set<String> {
        val out = mutableSetOf(
            ctx.packageName, "android", "com.android.systemui",
            // Incoming calls and emergency dialling must always work.
            "com.google.android.dialer", "com.android.dialer", "com.android.incallui",
            "com.android.server.telecom", "com.android.phone", "com.samsung.android.incallui",
            // Alarm apps, so a ringing alarm can always be dismissed.
            "com.google.android.deskclock", "com.android.deskclock", "com.sec.android.app.clockpackage"
        )
        out.addAll(pinnedApps())
        synchronized(extraAllowed) { out.addAll(extraAllowed) }
        runCatching {
            val imm = ctx.getSystemService(InputMethodManager::class.java)
            imm?.enabledInputMethodList?.forEach { out.add(it.packageName) }
        }
        return out
    }
}
