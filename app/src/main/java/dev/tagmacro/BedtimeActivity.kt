package dev.tagmacro

import android.app.Activity
import android.app.AlarmManager
import android.content.Intent
import android.content.res.ColorStateList
import android.text.InputType
import android.widget.EditText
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
    private var msgsView: TextView? = null
    private var replyBox: EditText? = null
    private var msgStatus: TextView? = null
    private lateinit var mediaBox: LinearLayout
    private lateinit var mediaTitle: TextView
    private lateinit var playBtn: TextView
    private val dim = Color.rgb(0xB4, 0xAE, 0xA3)
    private val faint = Color.rgb(0x6F, 0x6A, 0x61)

    private val leaveNow = Runnable {
        Bedtime.end(this)
        finish()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!Bedtime.isActive(this@BedtimeActivity)) {
                when {
                    !Bedtime.morningPending(this@BedtimeActivity) -> finish()
                    Bedtime.morningOverdue(this@BedtimeActivity) -> goMorning()
                    else -> handler.postDelayed(this, 1000)
                }
                return
            }
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION") overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        if (!Bedtime.isActive(this)) {
            if (Bedtime.morningPending(this)) goMorning() else finish()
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
            // Back here after the alarm was dismissed: hand over to the Morning screen.
            if (Bedtime.morningPending(this)) goMorning() else finish()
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

    private fun findAppByLabel(label: String): String? {
        val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(q, 0)
            .firstOrNull { it.loadLabel(packageManager).toString().lowercase().startsWith(label) }
            ?.activityInfo?.packageName
    }

    private fun goMorning() {
        Bedtime.morningDone(this)
        startActivity(Intent(this, MorningActivity::class.java))
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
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
        // Avrora: start the sleep ritual without having to open and tap through the app
        val avrora = findAppByLabel("avrora")
        if (avrora != null) {
            tools.addView(pill("Start ritual") {
                val err = SignalService.instance?.tapInApp(
                    avrora, listOf("Start my sleep ritual", "sleep ritual", "Play"), 0.5f, 0.385f, true
                ) ?: "Turn on Tapkit's accessibility service first"
                if (err != null) lockLine.text = err
            })
        }
        tools.addView(pill("Customize") {
            MainActivity.requestedTab = "MODES"
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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

        // Messages from the few people you chose
        val people = MiniInbox.people()
        if (people.isNotEmpty()) {
            msgsView = text("", 15f, dim).apply {
                gravity = Gravity.START
                setPadding(dp(8), dp(28), dp(8), dp(8))
            }
            col.addView(msgsView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            replyBox = EditText(this).apply {
                hint = "Reply"
                setHintTextColor(faint)
                setTextColor(dim)
                backgroundTintList = ColorStateList.valueOf(faint)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                maxLines = 3
            }
            val replyRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            replyRow.addView(replyBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            replyRow.addView(pill("Send") { sendReply() })
            col.addView(replyRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            msgStatus = text("", 12f, faint)
            col.addView(msgStatus)
        }

        // What is playing, with controls
        mediaBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(28), 0, 0)
            visibility = View.GONE
        }
        mediaTitle = text("", 14f, dim).apply { maxLines = 2 }
        mediaBox.addView(mediaTitle)
        val mediaRow = LinearLayout(this).apply { gravity = Gravity.CENTER }
        mediaRow.addView(pill("Back") { NowPlaying.controller(this)?.transportControls?.skipToPrevious() })
        playBtn = pill("Play") {
            NowPlaying.controller(this)?.let { c ->
                if (NowPlaying.isPlaying(c)) c.transportControls.pause() else c.transportControls.play()
            }
        }
        mediaRow.addView(playBtn)
        mediaRow.addView(pill("Next") { NowPlaying.controller(this)?.transportControls?.skipToNext() })
        mediaBox.addView(mediaRow)
        col.addView(mediaBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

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
        NotifService.instance?.rescan()
        refreshMessages()
        refreshMedia()
        lockLine.text = when {
            !SignalService.isEnabled(this) -> "Not locked: turn on Tapkit's accessibility service in Settings"
            else -> "Tap your Goodnight tag again to leave"
        }
    }

    private fun refreshMessages() {
        val view = msgsView ?: return
        if (!NotifService.isEnabled(this)) {
            view.text = "Turn on notification access in Tapkit Settings to see messages here."
            return
        }
        val lines = MiniInbox.people().mapNotNull { MiniInbox.chat(it) }.flatMap { c ->
            c.msgs.takeLast(3).map { m -> (if (m.mine) "You" else c.person) + ":  " + m.text }
        }
        view.text = if (lines.isEmpty()) "No unread messages from your people. Only unread WhatsApp messages can show here." else lines.joinToString("\n")
    }

    private fun sendReply() {
        val box = replyBox ?: return
        val txt = box.text.toString().trim()
        if (txt.isEmpty()) return
        val person = MiniInbox.last ?: MiniInbox.people().firstOrNull() ?: return
        val err = MiniInbox.reply(this, person, txt)
        if (err == null) {
            box.setText("")
            msgStatus?.text = "Sent to $person"
        } else {
            msgStatus?.text = err
        }
    }

    private fun refreshMedia() {
        val c = NowPlaying.controller(this)
        if (c == null) {
            mediaBox.visibility = View.GONE
        } else {
            mediaBox.visibility = View.VISIBLE
            mediaTitle.text = NowPlaying.title(c).ifEmpty { "Playing" }
            playBtn.text = if (NowPlaying.isPlaying(c)) "Pause" else "Play"
        }
    }
}
