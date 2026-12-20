package dev.tagmacro

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import java.util.Calendar
import java.util.Date

/**
 * The Morning screen: today's calendar, what is playing, a few pinned apps, and no social media.
 * It opens after the Bedtime alarm, or from the "Start the Morning screen" step.
 */
class MorningActivity : Activity() {

    companion object {
        /** Apps that can't be pinned to the Morning screen. */
        val SOCIAL = setOf(
            "com.instagram.android", "com.facebook.katana", "com.facebook.orca", "com.twitter.android",
            "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.snapchat.android",
            "com.reddit.frontpage", "com.pinterest", "com.linkedin.android", "com.discord",
            "tv.twitch.android.app", "com.tumblr", "com.bereal.ft", "com.threads.android", "com.instagram.barcelona"
        )
        const val SPOTIFY = "com.spotify.music"
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var mediaBox: LinearLayout
    private lateinit var mediaTitle: TextView
    private lateinit var playBtn: TextView
    private val ink = Color.rgb(0xE6, 0xDF, 0xD2)
    private val soft = Color.rgb(0x9C, 0x95, 0x88)
    private val tick = object : Runnable {
        override fun run() {
            refreshMedia()
            handler.postDelayed(this, 2000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, sp: Float, color: Int, bold: Boolean = false): TextView = TextView(this).apply {
        text = s
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.create("serif", Typeface.BOLD)
    }

    private fun pill(label: String, onClick: () -> Unit): TextView = text(label, 14f, ink).apply {
        gravity = Gravity.CENTER
        setPadding(dp(18), dp(12), dp(18), dp(12))
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION") overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.rgb(0x10, 0x0F, 0x0D)
        window.navigationBarColor = Color.rgb(0x10, 0x0F, 0x0D)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.rgb(0x10, 0x0F, 0x0D)) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(64), dp(24), dp(40))
        }
        scroll.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(text("Good morning", 28f, ink, bold = true))
        col.addView(TextClock(this).apply {
            format12Hour = "EEEE, MMMM d"
            format24Hour = "EEEE, MMMM d"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(soft)
            setPadding(0, dp(4), 0, dp(28))
        })

        col.addView(text("TODAY", 12f, soft))
        val events = loadEvents()
        if (events.isEmpty()) {
            col.addView(text("Nothing on your calendar.", 17f, ink).apply { setPadding(0, dp(8), 0, 0) })
        } else {
            for (e in events) {
                col.addView(text(e, 17f, ink).apply { setPadding(0, dp(8), 0, 0) })
            }
        }

        // Music
        mediaBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(32), 0, 0)
        }
        mediaBox.addView(text("MUSIC", 12f, soft))
        mediaTitle = text("", 16f, ink).apply { setPadding(0, dp(8), 0, 0) }
        mediaBox.addView(mediaTitle)
        val controls = LinearLayout(this)
        controls.addView(pill("Back") { NowPlaying.controller(this)?.transportControls?.skipToPrevious() })
        playBtn = pill("Play") {
            NowPlaying.controller(this)?.let { c ->
                if (NowPlaying.isPlaying(c)) c.transportControls.pause() else c.transportControls.play()
            }
        }
        controls.addView(playBtn)
        controls.addView(pill("Next") { NowPlaying.controller(this)?.transportControls?.skipToNext() })
        mediaBox.addView(controls)
        if (packageManager.getLaunchIntentForPackage(SPOTIFY) != null) {
            mediaBox.addView(pill("Open Spotify") { launch(SPOTIFY) })
        }
        col.addView(mediaBox)

        // Pinned apps
        val apps = Store.settings().morningApps.split(',').map { it.trim() }
            .filter { it.isNotEmpty() && it !in SOCIAL }
        if (apps.isNotEmpty()) {
            col.addView(text("APPS", 12f, soft).apply { setPadding(0, dp(32), 0, 0) })
            val row = LinearLayout(this).apply { setPadding(0, dp(8), 0, 0) }
            val pm = packageManager
            for (pkg in apps.take(6)) {
                if (pm.getLaunchIntentForPackage(pkg) == null) continue
                val icon = runCatching { pm.getApplicationIcon(pkg) }.getOrNull() ?: continue
                val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(0, 0, dp(18), 0)
                    setOnClickListener { launch(pkg) }
                }
                cell.addView(ImageView(this).apply { setImageDrawable(icon) }, LinearLayout.LayoutParams(dp(52), dp(52)))
                cell.addView(text(label, 11f, soft).apply { gravity = Gravity.CENTER; maxLines = 1 })
                row.addView(cell)
            }
            col.addView(row)
        }

        col.addView(pill("Done") { finish() }.apply { setPadding(0, dp(40), 0, dp(12)); gravity = Gravity.START })
        return scroll
    }

    private fun launch(pkg: String) {
        packageManager.getLaunchIntentForPackage(pkg)?.let {
            runCatching { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    private fun refreshMedia() {
        val c = NowPlaying.controller(this)
        if (c == null) {
            mediaTitle.text = if (NotifService.isEnabled(this)) "Nothing playing." else "Turn on notification access in Tapkit Settings to control music here."
        } else {
            mediaTitle.text = NowPlaying.title(c).ifEmpty { "Playing" }
            playBtn.text = if (NowPlaying.isPlaying(c)) "Pause" else "Play"
        }
    }

    private fun loadEvents(): List<String> {
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            return listOf("Allow Calendar in Tapkit Settings to see today's events.")
        }
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val start = cal.timeInMillis
        val end = start + 24L * 3600_000L
        val now = System.currentTimeMillis()
        val out = mutableListOf<String>()
        try {
            val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
                .also { ContentUris.appendId(it, start); ContentUris.appendId(it, end) }.build()
            val cols = arrayOf(
                CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY
            )
            contentResolver.query(uri, cols, null, null, CalendarContract.Instances.BEGIN + " ASC")?.use {
                val fmt = DateFormat.getTimeFormat(this)
                while (it.moveToNext()) {
                    val title = it.getString(0).orEmpty().ifBlank { "(no title)" }
                    val allDay = it.getInt(3) == 1
                    if (!allDay && it.getLong(2) < now) continue
                    out.add((if (allDay) "All day" else fmt.format(Date(it.getLong(1)))) + "   " + title)
                }
            }
        } catch (e: Exception) {
            return listOf("Couldn't read the calendar.")
        }
        return out
    }
}
