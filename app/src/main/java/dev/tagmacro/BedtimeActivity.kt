package dev.tagmacro

import android.app.Activity
import android.app.AlarmManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.text.format.DateFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import java.util.Date

/** The Bedtime screen: dark, almost nothing on it. See [Bedtime]. */
class BedtimeActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var clock: TextClock
    private lateinit var alarmLine: TextView
    private lateinit var lockLine: TextView
    private lateinit var leaveBtn: TextView
    private var clockShown = true
    private val dim = Color.rgb(0xB4, 0xAE, 0xA3)
    private val faint = Color.rgb(0x6F, 0x6A, 0x61)

    private val leaveNow = Runnable {
        Bedtime.end(this)
        finish()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!Bedtime.isActive(this@BedtimeActivity)) {
                finish()
                return
            }
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Bedtime.isActive(this)) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setShowWhenLocked(true)
        window.attributes = window.attributes.apply { screenBrightness = 0.05f }
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        setContentView(buildUi())
        hideBars()
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(0) { /* Back is off while Bedtime is on. */ }
        }
    }

    @Deprecated("Back is off while Bedtime is on.")
    override fun onBackPressed() {}

    override fun onResume() {
        super.onResume()
        if (!Bedtime.isActive(this)) {
            finish()
            return
        }
        hideBars()
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        handler.removeCallbacks(leaveNow)
        super.onPause()
    }

    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.hide(WindowInsets.Type.systemBars())
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    private fun text(s: String, sp: Float, color: Int): TextView = TextView(this).apply {
        text = s
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        gravity = Gravity.CENTER
    }

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(72), dp(24), dp(24))
        }

        clock = TextClock(this).apply {
            format12Hour = "h:mm"
            format24Hour = "HH:mm"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 92f)
            setTextColor(dim)
            typeface = Typeface.create("sans-serif-thin", Typeface.NORMAL)
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        col.addView(clock, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val date = TextClock(this).apply {
            format12Hour = "EEEE, MMMM d"
            format24Hour = "EEEE, MMMM d"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(faint)
            gravity = Gravity.CENTER
        }
        col.addView(date, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        alarmLine = text("", 18f, dim).apply {
            setPadding(dp(16), dp(28), dp(16), dp(8))
            setOnClickListener { openAlarms() }
        }
        col.addView(alarmLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val tools = LinearLayout(this).apply { gravity = Gravity.CENTER }
        tools.addView(pill("Hide clock") { v ->
            clockShown = !clockShown
            clock.visibility = if (clockShown) View.VISIBLE else View.INVISIBLE
            (v as TextView).text = if (clockShown) "Hide clock" else "Show clock"
        })
        var h24 = false
        tools.addView(pill("12 / 24 hour") {
            h24 = !h24
            clock.format12Hour = if (h24) "HH:mm" else "h:mm"
            clock.format24Hour = if (h24) "HH:mm" else "h:mm"
        })
        col.addView(tools, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Pinned apps
        val apps = Bedtime.pinnedApps()
        val appRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(40), 0, 0)
        }
        val pm = packageManager
        for (pkg in apps.take(5)) {
            val launch = pm.getLaunchIntentForPackage(pkg) ?: continue
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
            val icon = runCatching { pm.getApplicationIcon(pkg) }.getOrNull() ?: continue
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    Bedtime.allowAlso(pkg)
                    startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            cell.addView(ImageView(this).apply {
                setImageDrawable(icon)
                alpha = 0.55f
            }, LinearLayout.LayoutParams(dp(52), dp(52)))
            cell.addView(text(label, 11f, faint).apply { maxLines = 1 })
            appRow.addView(cell)
        }
        if (appRow.childCount > 0) {
            col.addView(appRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        root.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Bottom: lock state and the emergency exit
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(16), dp(24), dp(40))
        }
        lockLine = text("", 12f, faint)
        bottom.addView(lockLine)
        leaveBtn = text("Hold here for 5 seconds to leave", 12f, faint).apply {
            setPadding(dp(24), dp(16), dp(24), dp(16))
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        text = "Keep holding…"
                        handler.postDelayed(leaveNow, 5000)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        text = "Hold here for 5 seconds to leave"
                        handler.removeCallbacks(leaveNow)
                    }
                }
                true
            }
        }
        bottom.addView(leaveBtn)
        root.addView(bottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        return root
    }

    private fun pill(label: String, onClick: (View) -> Unit): TextView = text(label, 13f, faint).apply {
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { onClick(it) }
    }

    private fun openAlarms() {
        val intent = Intent(AlarmClock.ACTION_SHOW_ALARMS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pkg = packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
        Bedtime.allowAlso(pkg)
        runCatching { startActivity(intent) }
    }

    private fun refresh() {
        val am = getSystemService(AlarmManager::class.java)
        val next = am?.nextAlarmClock
        alarmLine.text = if (next != null) {
            "Alarm  " + DateFormat.getTimeFormat(this).format(Date(next.triggerTime))
        } else {
            "No alarm set. Tap to set one"
        }
        lockLine.text = when {
            !SignalService.isEnabled(this) -> "Not locked: turn on Tapkit's accessibility service in Settings"
            else -> "Tap your Goodnight tag again to leave"
        }
    }
}
