package dev.tagmacro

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

    /** Apps opened from the Bedtime screen itself (for example the clock app) until it ends. */
    private val extraAllowed = mutableSetOf<String>()

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isActive(ctx: Context): Boolean {
        val p = prefs(ctx)
        if (!p.getBoolean("active", false)) return false
        val end = p.getLong("endAt", 0L)
        if (end > 0L && System.currentTimeMillis() > end) {
            end(ctx)
            return false
        }
        return true
    }

    fun endsAt(ctx: Context): Long = prefs(ctx).getLong("endAt", 0L)

    fun start(ctx: Context, hours: Double) {
        val app = ctx.applicationContext
        val endAt = System.currentTimeMillis() + (hours.coerceIn(1.0, 16.0) * 3_600_000).toLong()
        prefs(app).edit().putBoolean("active", true).putLong("endAt", endAt).apply()
        synchronized(extraAllowed) { extraAllowed.clear() }
        SignalService.instance?.refreshPackageFilter()
        app.startActivity(
            Intent(app, BedtimeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        )
    }

    fun end(ctx: Context) {
        val app = ctx.applicationContext
        prefs(app).edit().putBoolean("active", false).apply()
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
            "com.android.server.telecom", "com.android.phone", "com.samsung.android.incallui"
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
