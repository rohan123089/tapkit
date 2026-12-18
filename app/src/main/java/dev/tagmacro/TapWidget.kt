package dev.tagmacro

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.RemoteViews

/**
 * Home-screen widget: up to four one-tap buttons. Macros marked "Show on widget" appear; if none
 * are marked, the first four turned-on macros do, so the widget is useful straight away. Toggle
 * macros light up while ON. Tapping a button runs the macro exactly like its tag or shortcut
 * (through the invisible TriggerActivity, so opening apps works).
 */
class TapWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        Store.init(context)
        appWidgetIds.forEach { manager.updateAppWidget(it, build(context)) }
    }

    companion object {
        private val SLOTS = intArrayOf(R.id.slot0, R.id.slot1, R.id.slot2, R.id.slot3)
        private val NAMES = intArrayOf(R.id.name0, R.id.name1, R.id.name2, R.id.name3)
        private val STATES = intArrayOf(R.id.state0, R.id.state1, R.id.state2, R.id.state3)

        /** Call after anything the widget shows changes: macros saved or deleted, a toggle flipped. */
        fun refresh(ctx: Context) {
            val app = ctx.applicationContext
            runCatching {
                val mgr = AppWidgetManager.getInstance(app)
                val ids = mgr.getAppWidgetIds(ComponentName(app, TapWidget::class.java))
                if (ids.isEmpty()) return
                val views = build(app)
                ids.forEach { mgr.updateAppWidget(it, views) }
            }
        }

        private fun build(ctx: Context): RemoteViews {
            val rv = RemoteViews(ctx.packageName, R.layout.widget_tap)
            val all = Store.macros().filter { it.enabled }
            val marked = all.filter { it.widget }
            val shown = (if (marked.isNotEmpty()) marked else all).take(SLOTS.size)
            rv.setViewVisibility(R.id.widgetEmpty, if (shown.isEmpty()) View.VISIBLE else View.GONE)
            for (i in SLOTS.indices) {
                val m = shown.getOrNull(i)
                if (m == null) {
                    rv.setViewVisibility(SLOTS[i], View.INVISIBLE)
                    continue
                }
                val on = m.toggle && Store.isOn(m)
                rv.setViewVisibility(SLOTS[i], View.VISIBLE)
                rv.setInt(SLOTS[i], "setBackgroundResource", if (on) R.drawable.widget_slot_on else R.drawable.widget_slot_off)
                rv.setTextViewText(NAMES[i], m.name)
                rv.setTextViewText(STATES[i], if (m.toggle) (if (on) "● on · tap to stop" else "○ off · tap to start") else "tap to run")
                // The "on" tile is always light, so keep its text dark in night mode too.
                rv.setTextColor(NAMES[i], if (on) 0xFF1C1A16.toInt() else ctx.getColor(R.color.widget_ink))
                rv.setTextColor(STATES[i], if (on) 0xFF3B4A12.toInt() else ctx.getColor(R.color.widget_subtle))
                val intent = Intent(ctx, TriggerActivity::class.java)
                    .setAction(TriggerActivity.ACTION_RUN)
                    .setData(Uri.parse("tapkit://widget/${m.id}"))
                    .putExtra(TriggerActivity.EXTRA_MACRO, m.id)
                    .putExtra(TriggerActivity.EXTRA_TOKEN, m.token)
                rv.setOnClickPendingIntent(
                    SLOTS[i],
                    PendingIntent.getActivity(ctx, m.id.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                )
            }
            return rv
        }
    }
}
