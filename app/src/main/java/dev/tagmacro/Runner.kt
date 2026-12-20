package dev.tagmacro

import android.telephony.SmsManager
import android.content.pm.PackageManager
import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.AlarmClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.KeyEvent
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object Runner {
    val main = Handler(Looper.getMainLooper())

    /** One macro at a time, in the order they were triggered. */
    private val executor = Executors.newSingleThreadExecutor()

    /** One triggered macro, from being queued until it finishes. */
    private class Run(val name: String, ids: Set<String>) {
        @Volatile var cancelled = false
        val macroIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { addAll(ids) }
    }

    /** Waits this long or longer use an alarm and free the queue. Shorter ones just pause. */
    private const val TIMED_WAIT_MIN_SEC = 60.0

    /** Thrown by a long Wait. Carries where to continue, collected on the way up the call chain. */
    private class ParkSignal(val seconds: Long) : Throwable(null, null, false, false) {
        val frames = mutableListOf<ParkedFrame>()
        var failed = false
    }

    private val runs = CopyOnWriteArrayList<Run>()
    private val runLock = Any()
    @Volatile private var current: Run? = null
    private var worker: Thread? = null

    /** Called on the main thread when a macro starts, finishes or is queued. */
    var onRunsChanged: (() -> Unit)? = null

    private const val MAX_DEPTH = 5

    /** Actions that work by opening another app's screen. */
    private val LAUNCH_ACTIONS = setOf("LAUNCH_APP", "OPEN_URL", "ALARM", "ENSURE_ALARM", "TIMER", "SETTINGS_PANEL", "CALL", "DIRECTIONS", "SMS", "BEDTIME_START", "MORNING_START")

    private const val NEED_WRITE_SETTINGS =
        "Needs \"Modify system settings\" permission (Settings tab)"

    fun run(
        ctx: Context, macro: Macro, source: String, tagUid: String?, checkConstraints: Boolean,
        onFinished: (() -> Unit)? = null
    ) {
        val app = ctx.applicationContext
        runCatching {
            val v = app.getSystemService(android.os.Vibrator::class.java)
            if (v != null && v.hasVibrator()) v.vibrate(android.os.VibrationEffect.createOneShot(45, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
        }
        val ahead = runs.firstOrNull()
        if (ahead != null) toast(app, "${macro.name} will run after ${ahead.name} finishes. You can stop that on the My tags tab.")
        enqueue(app, Run(macro.name, setOf(macro.id)), source, tagUid, mutableListOf(), false, onFinished) { lines ->
            execute(app, macro, source, tagUid, checkConstraints, 0, lines)
        }
    }

    /** Continues a macro whose timed wait has ended. Each wait resumes once, however often it's asked. */
    fun resume(ctx: Context, id: String, onFinished: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        val r = Store.takeParked(id)
        if (r == null) {
            if (onFinished != null) main.post(onFinished)
            return
        }
        Waits.clear(app, id)
        val lines = r.lines.toMutableList()
        val lateSec = (System.currentTimeMillis() - r.wakeAt) / 1000
        if (lateSec >= 120) lines.add("Continued ${Waits.formatDuration(lateSec)} late (the phone was off, or Android delayed it)")
        val launching = r.frames.sumOf { f -> f.macro.actions.drop(f.next).count { it.enabled && it.type in LAUNCH_ACTIONS } }
        if (launching > 0 && !canLaunchFromBackground(app)) {
            lines.add("Warning: Android usually blocks opening other apps after a long wait unless TagTag has \"Display over other apps\" (see the Settings tab). Blocked launches are silent, so the steps below may still say OK.")
        }
        enqueue(app, Run(r.name, r.macroIds), r.source, r.tagUid, lines, r.failed, onFinished) { l ->
            runFrames(app, r.frames, r.source, r.tagUid, l)
        }
    }

    private fun runFrames(
        ctx: Context, frames: List<ParkedFrame>, source: String, tagUid: String?, lines: MutableList<String>
    ): Boolean {
        var allOk = true
        for ((i, f) in frames.withIndex()) {
            try {
                if (!execute(ctx, f.macro, source, tagUid, false, f.depth, lines, f.next)) {
                    allOk = false
                    if (frames.getOrNull(i + 1)?.macro?.stopOnError == true) {
                        lines.add("Stopped because \"Stop at the first failed action\" is on")
                        break
                    }
                }
            } catch (p: ParkSignal) {
                p.frames.addAll(frames.drop(i + 1))
                p.failed = p.failed || !allOk
                throw p
            }
        }
        return allOk
    }

    private fun enqueue(
        app: Context, run: Run, source: String, tagUid: String?, lines: MutableList<String>, failedEarlier: Boolean,
        onFinished: (() -> Unit)?, work: (MutableList<String>) -> Boolean
    ) {
        runs.add(run)
        changed()
        executor.execute {
            synchronized(runLock) {
                current = run
                worker = Thread.currentThread()
            }
            changed()
            var parked = false
            val ok = try {
                if (run.cancelled) throw InterruptedException()
                work(lines)
            } catch (e: InterruptedException) {
                lines.add("Stopped before it finished")
                false
            } catch (p: ParkSignal) {
                if (run.cancelled) {
                    lines.add("Stopped before it finished")
                } else {
                    park(app, run, p, source, tagUid, lines, failedEarlier)
                    parked = true
                }
                false
            } catch (t: Throwable) {
                lines.add("Stopped by an unexpected error: ${t.javaClass.simpleName}: ${t.message}")
                false
            }
            synchronized(runLock) {
                current = null
                worker = null
                Thread.interrupted() // a stop that arrived as this run ended mustn't hit the next one
            }
            runs.remove(run)
            if (!parked) {
                val allOk = ok && !failedEarlier
                Store.addLog(LogEntry(System.currentTimeMillis(), run.name, source, allOk, lines))
                val s = Store.settings()
                if (!run.cancelled) {
                    if (!allOk && s.toastOnError) toast(app, "${run.name}: ${lines.lastOrNull() ?: "failed"}")
                    if (allOk && s.toastOnSuccess) toast(app, "${run.name}: done")
                }
            }
            changed()
            if (onFinished != null) main.post(onFinished)
        }
    }

    /** Saves the run and sets the alarm. The queue moves on, so other macros can run meanwhile. */
    private fun park(
        app: Context, run: Run, p: ParkSignal, source: String, tagUid: String?, lines: List<String>, failedEarlier: Boolean
    ) {
        val r = ParkedRun(
            UUID.randomUUID().toString(), run.name, run.macroIds.toSet(), p.frames,
            System.currentTimeMillis() + p.seconds * 1000, source, tagUid, failedEarlier || p.failed, lines.toList()
        )
        Store.addParked(r)
        Waits.schedule(app, r)
        toast(app, "${run.name}: next step in ${Waits.formatDuration(p.seconds)}")
    }

    /** Ends a macro that is in a timed wait. */
    fun stopParked(ctx: Context, id: String) {
        val r = Store.takeParked(id) ?: return
        Waits.clear(ctx.applicationContext, id)
        Store.addLog(LogEntry(System.currentTimeMillis(), r.name, r.source, false, r.lines + "Stopped before it finished"))
        changed()
    }

    /** The macro running now, or null. */
    fun runningName(): String? = current?.name

    /** How many macros are waiting behind the running one. */
    fun waitingCount(): Int = runs.count { it !== current }

    fun isBusy(): Boolean = runs.isNotEmpty()

    /** Stops the running macro and everything queued behind it. */
    fun stopAll() = runs.forEach { stop(it) }

    /** Stops any run that is using this macro, including through "Run another tag". */
    fun stopMacro(ctx: Context, id: String) {
        runs.filter { id in it.macroIds }.forEach { stop(it) }
        Store.parked().filter { id in it.macroIds }.forEach { stopParked(ctx, it.id) }
    }

    private fun stop(run: Run) = synchronized(runLock) {
        run.cancelled = true
        if (current === run) worker?.interrupt()
    }

    private fun changed() {
        main.post { onRunsChanged?.invoke() }
    }

    /** Returns a reason the macro shouldn't run now, or null if it may run. */
    fun constraintProblem(m: Macro): String? {
        if (!m.enabled) return "Tag is turned off"
        val cal = Calendar.getInstance()
        val day = cal.get(Calendar.DAY_OF_WEEK)
        if (day !in m.days) return "Not set to run on ${dayName(day)}"
        if (m.useTimeWindow) {
            val now = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            val start = parseHm(m.windowStart)
            val end = parseHm(m.windowEnd)
            if (start != null && end != null && start != end) {
                val inside = if (start < end) now in start until end else (now >= start || now < end)
                if (!inside) return "Outside the allowed time (${m.windowStart}–${m.windowEnd})"
            }
        }
        if (m.cooldownSec > 0) {
            val since = System.currentTimeMillis() - Store.lastRun(m.id)
            if (since in 0 until m.cooldownSec * 1000L) return "Ran less than ${m.cooldownSec} s ago (cooldown)"
        }
        return null
    }

    fun parseHm(s: String): Int? {
        val parts = s.trim().split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }

    fun dayName(calendarDay: Int): String =
        listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")
            .getOrElse(calendarDay - 1) { "?" }

    private fun execute(
        ctx: Context, orig: Macro, source: String, tagUid: String?,
        checkConstraints: Boolean, depth: Int, lines: MutableList<String>, start: Int = 0
    ): Boolean {
        if (checkConstraints) {
            constraintProblem(orig)?.let {
                lines.add("Not run: $it")
                return false
            }
        }
        // A fresh run picks the ON or OFF side of a toggle and unrolls Pomodoro timers.
        // A resumed run (start > 0) already carries its resolved copy.
        val m = if (start == 0) resolve(ctx, orig, lines) else orig
        current?.macroIds?.add(m.id)
        if (start == 0) Store.markRun(m.id)
        val launching = m.actions.count { it.enabled && it.type in LAUNCH_ACTIONS }
        if (start == 0 && launching > 1 && !canLaunchFromBackground(ctx)) {
            lines.add(
                "Warning: this tag opens another app $launching times. Android blocks all but the " +
                    "first unless TagTag has \"Display over other apps\" (see the Settings tab). " +
                    "Blocked launches are silent, so the steps below may still say OK."
            )
        }
        if (start == 0 && m.actions.none { it.enabled }) {
            lines.add("This tag has no enabled actions")
            return false
        }
        var allOk = true
        for ((index, a) in m.actions.withIndex()) {
            if (index < start || !a.enabled) continue
            // Checked here too because some actions swallow the interrupt.
            if (current?.cancelled == true) throw InterruptedException()
            val label = Specs.summary(a)
            val error = try {
                perform(ctx, m, a, tagUid, depth, lines)
            } catch (e: InterruptedException) {
                throw e
            } catch (p: ParkSignal) {
                if (p.frames.isEmpty()) lines.add("Waiting: $label")
                p.frames.add(ParkedFrame(m, index + 1, depth))
                p.failed = p.failed || !allOk
                throw p
            } catch (t: Throwable) {
                "${t.javaClass.simpleName}: ${t.message}"
            }
            if (error == null) {
                lines.add("OK: $label")
            } else {
                lines.add("Failed: $label ($error)")
                allOk = false
                if (m.stopOnError) {
                    lines.add("Stopped because \"Stop at the first failed action\" is on")
                    break
                }
            }
        }
        return allOk
    }

    private const val POMODORO_LONG_EVERY = 4

    /**
     * Turns the macro as saved into the flat list of actions to run now:
     *  - a toggle macro picks its ON or OFF side and flips for the next tap (turning OFF also
     *    ends any of its own timers that are still counting down);
     *  - each Pomodoro action is unrolled into notifications and waits.
     */
    private fun resolve(ctx: Context, m: Macro, lines: MutableList<String>): Macro {
        var chosen: List<Action> = m.actions
        if (m.toggle) {
            val wasOn = Store.isOn(m)
            if (wasOn) {
                Store.parked().filter { m.id in it.macroIds }.forEach { stopParked(ctx, it.id) }
                chosen = m.offActions
                lines.add("Toggle: was ON, running the OFF actions")
            } else {
                lines.add("Toggle: was OFF, running the ON actions")
            }
            Store.setOn(m.id, !wasOn)
        }
        val flat = mutableListOf<Action>()
        for (a in chosen) {
            if (a.type == "POMODORO" && a.enabled) flat.addAll(unrollPomodoro(a.params)) else flat.add(a)
        }
        val r = m.deepCopy()
        r.toggle = false
        r.actions.clear()
        r.actions.addAll(flat)
        r.offActions.clear()
        return r
    }

    private fun unrollPomodoro(p: Map<String, String>): List<Action> {
        fun n(k: String, d: Double) = p[k]?.trim()?.toDoubleOrNull() ?: d
        val focus = (n("focus", 25.0) * 60).toLong().coerceIn(60, 86400)
        val rest = (n("rest", 5.0) * 60).toLong().coerceIn(0, 86400)
        val longRest = (n("longRest", 15.0) * 60).toLong().coerceIn(0, 86400)
        val rounds = n("rounds", 4.0).toInt().coerceIn(1, 12)
        val announce = p["announce"] ?: "buzz"
        fun act(type: String, vararg kv: Pair<String, String>) = Action(type, mutableMapOf(*kv))
        val out = mutableListOf<Action>()
        fun cue(title: String, text: String, ms: String) {
            out.add(act("NOTIFY", "title" to title, "text" to text))
            if (announce != "quiet") out.add(act("VIBRATE", "ms" to ms))
            if (announce == "voice") out.add(act("SPEAK", "text" to title))
        }
        for (r in 1..rounds) {
            cue("Focus $r of $rounds", "${focus / 60} minutes. Phone down, eyes on the work.", "250")
            out.add(act("WAIT", "seconds" to focus.toString()))
            if (r < rounds) {
                val long = r % POMODORO_LONG_EVERY == 0
                val len = if (long) longRest else rest
                if (len > 0) {
                    cue(if (long) "Long break" else "Break", "${(len + 59) / 60} minutes. Stretch, water, look away.", "500")
                    out.add(act("WAIT", "seconds" to len.toString()))
                }
            }
        }
        cue("Pomodoro done", "$rounds rounds finished. Nice work.", "800")
        return out
    }

    /** Performs one action. Returns an error message, or null on success. */
    private fun perform(
        ctx: Context, m: Macro, a: Action, tagUid: String?, depth: Int, lines: MutableList<String>
    ): String? {
        val p = a.params
        fun text(key: String) = expand(ctx, p[key].orEmpty(), m, tagUid)
        fun num(key: String, def: Double) = p[key]?.trim()?.toDoubleOrNull() ?: def

        return when (a.type) {
            "SIGNAL" -> SignalService.sendBlocking(ctx, p["contact"].orEmpty(), text("message"))

            "WHATSAPP" -> SignalService.whatsappBlocking(
                ctx, p["phone"].orEmpty(), text("message"), live = false, duration = "", comment = ""
            )

            "WHATSAPP_LIVE" -> SignalService.whatsappBlocking(
                ctx, p["phone"].orEmpty(), null, live = true, duration = p["duration"] ?: "1h", comment = text("comment")
            )

            "SMS" -> {
                val number = p["number"].orEmpty().trim()
                val body = text("message")
                if (p["mode"] == "compose") {
                    launch(ctx, Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number))).putExtra("sms_body", body))
                } else {
                    if (ctx.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
                        return "SMS permission isn't granted. Open this tag, edit the SMS action and tap Done to grant it."
                    }
                    val sms: SmsManager = (if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java)
                    else @Suppress("DEPRECATION") SmsManager.getDefault()) ?: return "Texting isn't available on this phone"
                    val parts = sms.divideMessage(body)
                    if (parts.size > 1) sms.sendMultipartTextMessage(number, null, parts, null, null)
                    else sms.sendTextMessage(number, null, body, null, null)
                    null
                }
            }

            "CALL" -> {
                val number = p["number"].orEmpty().trim()
                val uri = Uri.parse("tel:" + Uri.encode(number))
                if (p["mode"] == "dial") {
                    launch(ctx, Intent(Intent.ACTION_DIAL, uri))
                } else {
                    if (ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
                        return "Phone permission isn't granted. Open this tag, edit the call action and tap Done to grant it."
                    }
                    launch(ctx, Intent(Intent.ACTION_CALL, uri))
                }
            }

            "DIRECTIONS" -> {
                val place = text("place").trim()
                if (place.isEmpty()) return "No destination"
                val coords = Locator.parse(place)
                val uri = if (p["app"] == "any") {
                    if (coords != null) {
                        val c = Locator.format(coords.first, coords.second)
                        Uri.parse("geo:$c?q=$c")
                    } else Uri.parse("geo:0,0?q=" + Uri.encode(place))
                } else {
                    val dest = coords?.let { Locator.format(it.first, it.second) } ?: place
                    Uri.parse(
                        "https://www.google.com/maps/dir/?api=1&destination=" + Uri.encode(dest) +
                            "&travelmode=" + (p["travel"] ?: "driving")
                    )
                }
                launch(ctx, Intent(Intent.ACTION_VIEW, uri))
            }

            "LOG_ENTRY" -> {
                val label = text("label").trim()
                if (label.isEmpty()) return "Nothing to record"
                Store.addJournal(JournalEntry(System.currentTimeMillis(), label, text("note").trim(), m.name))
                null
            }

            "WAIT" -> {
                val seconds = num("seconds", 1.0).coerceIn(0.0, Specs.MAX_WAIT_SEC)
                if (seconds >= TIMED_WAIT_MIN_SEC) throw ParkSignal(seconds.toLong())
                Thread.sleep((seconds * 1000).toLong())
                null
            }

            "LAUNCH_APP" -> {
                val pkg = p["package"].orEmpty()
                val intent = ctx.packageManager.getLaunchIntentForPackage(pkg)
                    ?: return "App $pkg isn't installed or can't be opened"
                launch(ctx, intent)
            }

            "OPEN_URL" -> {
                val url = text("url").trim()
                if (url.isEmpty()) return "No link"
                launch(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }

            "TORCH" -> Torch.set(ctx, p["mode"] ?: "toggle")

            "VIBRATE" -> {
                val ms = num("ms", 300.0).toLong().coerceIn(1, 10_000)
                val v: Vibrator = (if (Build.VERSION.SDK_INT >= 31) {
                    ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
                } else {
                    ctx.getSystemService(Vibrator::class.java)
                }) ?: return "Vibration isn't available"
                if (!v.hasVibrator()) return "This phone can't vibrate"
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
                Thread.sleep(ms)
                null
            }

            "TOAST" -> {
                toast(ctx, text("text"))
                null
            }

            "SPEAK" -> Speaker.speak(ctx, text("text"))

            "MEDIA_VOLUME" -> {
                val am = ctx.getSystemService(AudioManager::class.java) ?: return "Audio isn't available"
                val stream = when (p["stream"]) {
                    "ring" -> AudioManager.STREAM_RING
                    "notification" -> AudioManager.STREAM_NOTIFICATION
                    "alarm" -> AudioManager.STREAM_ALARM
                    "call" -> AudioManager.STREAM_VOICE_CALL
                    else -> AudioManager.STREAM_MUSIC
                }
                val max = am.getStreamMaxVolume(stream)
                val pct = num("percent", 50.0).coerceIn(0.0, 100.0)
                val vol = Math.round(max * pct / 100.0).toInt()
                try {
                    am.setStreamVolume(stream, vol, AudioManager.FLAG_SHOW_UI)
                    null
                } catch (e: SecurityException) {
                    "Android refused: this change needs Do Not Disturb access (Settings tab)"
                }
            }

            "BEDTIME_START" -> {
                Bedtime.start(ctx, num("hours", 9.0))
                null
            }

            "MORNING_START" -> {
                ctx.startActivity(Intent(ctx, MorningActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                null
            }

            "BEDTIME_END" -> {
                Bedtime.end(ctx)
                null
            }

            "RINGER" -> {
                val am = ctx.getSystemService(AudioManager::class.java) ?: return "Audio isn't available"
                val mode = when (p["mode"]) {
                    "silent" -> AudioManager.RINGER_MODE_SILENT
                    "normal" -> AudioManager.RINGER_MODE_NORMAL
                    else -> AudioManager.RINGER_MODE_VIBRATE
                }
                try {
                    am.ringerMode = mode
                    null
                } catch (e: SecurityException) {
                    "Android refused: switching to or from Silent needs Do Not Disturb access (Settings tab)"
                }
            }

            "BRIGHTNESS" -> {
                if (!Settings.System.canWrite(ctx)) return NEED_WRITE_SETTINGS
                val cr = ctx.contentResolver
                if (p["mode"] == "auto") {
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                } else {
                    // A fixed level only sticks with adaptive brightness off.
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    val pct = num("percent", 50.0).coerceIn(1.0, 100.0)
                    val level = Math.round(pct * 255.0 / 100.0).toInt().coerceIn(1, 255)
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, level)
                }
                null
            }

            "SCREEN_TIMEOUT" -> {
                if (!Settings.System.canWrite(ctx)) return NEED_WRITE_SETTINGS
                val ms = (num("seconds", 60.0).toLong().coerceIn(5, 86_400) * 1000L).toInt()
                Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, ms)
                null
            }

            "AUTO_ROTATE" -> {
                if (!Settings.System.canWrite(ctx)) return NEED_WRITE_SETTINGS
                val cr = ctx.contentResolver
                val current = Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
                val target = when (p["mode"]) {
                    "on" -> true
                    "off" -> false
                    else -> !current
                }
                Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, if (target) 1 else 0)
                null
            }

            "MEDIA_CONTROL" -> {
                val am = ctx.getSystemService(AudioManager::class.java) ?: return "Audio isn't available"
                val code = when (p["key"]) {
                    "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                    "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                    "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                    "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
                    else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                null
            }

            "SETTINGS_PANEL" -> {
                val action = when (p["panel"]) {
                    "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                    else -> {
                        if (Build.VERSION.SDK_INT < 29) return "Settings panels need Android 10 or newer"
                        when (p["panel"]) {
                            "internet" -> Settings.Panel.ACTION_INTERNET_CONNECTIVITY
                            "nfc" -> Settings.Panel.ACTION_NFC
                            "volume" -> Settings.Panel.ACTION_VOLUME
                            else -> Settings.Panel.ACTION_WIFI
                        }
                    }
                }
                launch(ctx, Intent(action))
            }

            "LOCK_SCREEN" -> {
                if (Build.VERSION.SDK_INT < 28) return "Locking the screen needs Android 9 or newer"
                val svc = SignalService.instance
                    ?: return "Needs the TagTag accessibility service turned on (Settings tab)"
                val ok = onMain { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) }
                if (ok) null else "Android refused to lock the screen"
            }

            "CLIPBOARD" -> {
                val t = text("text")
                onMain {
                    val cm = ctx.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("TagMacro", t))
                }
                null
            }

            "ALARM" -> {
                // "time" is the current format; "hour"/"minute" are kept for macros made earlier.
                val hm = p["time"]?.let { parseHm(it) }
                val hour = hm?.div(60) ?: num("hour", 7.0).toInt()
                val minute = hm?.rem(60) ?: num("minute", 0.0).toInt()
                val i = Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
                    .putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                val label = text("label")
                if (label.isNotBlank()) i.putExtra(AlarmClock.EXTRA_MESSAGE, label)
                launch(ctx, i)
            }

            "TIMER" -> {
                val i = Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, num("seconds", 300.0).toInt().coerceIn(1, 86400))
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                val label = text("label")
                if (label.isNotBlank()) i.putExtra(AlarmClock.EXTRA_MESSAGE, label)
                launch(ctx, i)
            }

            "DND" -> {
                val nm = ctx.getSystemService(NotificationManager::class.java) ?: return "Notifications aren't available"
                if (!nm.isNotificationPolicyAccessGranted) {
                    return "Do Not Disturb access isn't granted (see the Settings tab)"
                }
                val filter = when (p["mode"]) {
                    "off" -> NotificationManager.INTERRUPTION_FILTER_ALL
                    "alarms" -> NotificationManager.INTERRUPTION_FILTER_ALARMS
                    "none" -> NotificationManager.INTERRUPTION_FILTER_NONE
                    else -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
                }
                nm.setInterruptionFilter(filter)
                null
            }

            "NOTIFY" -> postNotification(ctx, text("title"), text("text"))

            "ENSURE_ALARM" -> {
                val am = ctx.getSystemService(android.app.AlarmManager::class.java) ?: return "Alarms aren't available"
                val now = System.currentTimeMillis()
                val next = am.nextAlarmClock
                val horizonMs = (num("within", 16.0) * 3_600_000).toLong()
                if (next != null && next.triggerTime > now && next.triggerTime - now <= horizonMs) {
                    val t = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(next.triggerTime)
                    lines.add("Alarm already set for $t")
                    toast(ctx, "Alarm already set for $t")
                    null
                } else {
                    val hm = parseHm(p["time"].orEmpty()) ?: 7 * 60
                    val i = Intent(AlarmClock.ACTION_SET_ALARM)
                        .putExtra(AlarmClock.EXTRA_HOUR, hm / 60)
                        .putExtra(AlarmClock.EXTRA_MINUTES, hm % 60)
                        .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    val label = text("label")
                    if (label.isNotBlank()) i.putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    toast(ctx, "No alarm found, set one for %d:%02d".format(hm / 60, hm % 60))
                    launch(ctx, i)
                }
            }

            "CALENDAR_BRIEF" -> calendarBrief(ctx, p, lines)

            "MENU" -> "A bubble menu only works from a tag or shortcut, and must be the only action in its tag"

            "RUN_MACRO" -> {
                if (depth >= MAX_DEPTH) return "Too many tags calling each other"
                val other = Store.macro(p["macro"].orEmpty()) ?: return "That tag no longer exists"
                if (other.id == m.id) return "A tag can't run itself"
                val sub = mutableListOf<String>()
                val ok = try {
                    execute(ctx, other, "Called by ${m.name}", tagUid, true, depth + 1, sub)
                } catch (p: ParkSignal) {
                    sub.forEach { lines.add("  [${other.name}] $it") }
                    throw p
                }
                sub.forEach { lines.add("  [${other.name}] $it") }
                if (ok) null else "The other tag didn't finish cleanly"
            }

            else -> "Unknown action type ${a.type}"
        }
    }

    private fun postNotification(ctx: Context, title: String, body: String, big: Boolean = false): String? {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return "Notifications aren't allowed (Settings tab)"
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return "Notifications aren't available"
        nm.createNotificationChannel(
            android.app.NotificationChannel("alerts", "Tag alerts", NotificationManager.IMPORTANCE_HIGH)
        )
        val open = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let {
            android.app.PendingIntent.getActivity(ctx, 0, it, android.app.PendingIntent.FLAG_IMMUTABLE)
        }
        val b = android.app.Notification.Builder(ctx, "alerts")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(body.lineSequence().firstOrNull().orEmpty())
            .setAutoCancel(true)
            .setContentIntent(open)
        if (big) b.setStyle(android.app.Notification.BigTextStyle().bigText(body))
        nm.notify((System.nanoTime() and 0x7FFFFFFF).toInt(), b.build())
        return null
    }

    /**
     * Reads one day of the phone's calendars and summarises it: how many events, when the first
     * starts, and which look important (a keyword in the title, or an early start). Shown as a
     * notification and optionally read aloud. Needs the Calendar permission; nothing is sent anywhere.
     */
    private fun calendarBrief(ctx: Context, p: Map<String, String>, lines: MutableList<String>): String? {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            return "Calendar permission isn't granted. Open this tag, edit the calendar action and tap Done to grant it."
        }
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (p["day"] != "today") add(Calendar.DAY_OF_YEAR, 1)
        }
        val start = cal.timeInMillis
        cal.add(Calendar.DAY_OF_YEAR, 1)
        val end = cal.timeInMillis
        val dayWord = if (p["day"] == "today") "today" else "tomorrow"
        val keywords = (p["keywords"] ?: Specs.CAL_KEYWORDS).split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val earlyMin = parseHm(p["early"] ?: "08:00") ?: 8 * 60
        val timeFmt = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)

        class Ev(val title: String, val begin: Long, val allDay: Boolean, val where: String)
        val events = mutableListOf<Ev>()
        try {
            val uri = android.provider.CalendarContract.Instances.CONTENT_URI.buildUpon()
                .also { android.content.ContentUris.appendId(it, start); android.content.ContentUris.appendId(it, end) }
                .build()
            val cols = arrayOf(
                android.provider.CalendarContract.Instances.TITLE,
                android.provider.CalendarContract.Instances.BEGIN,
                android.provider.CalendarContract.Instances.ALL_DAY,
                android.provider.CalendarContract.Instances.EVENT_LOCATION
            )
            val sel = android.provider.CalendarContract.Instances.VISIBLE + "=1"
            val cursor = try {
                ctx.contentResolver.query(uri, cols, sel, null, android.provider.CalendarContract.Instances.BEGIN + " ASC")
            } catch (e: Exception) {
                ctx.contentResolver.query(uri, cols, null, null, android.provider.CalendarContract.Instances.BEGIN + " ASC")
            }
            cursor?.use {
                while (it.moveToNext()) {
                    events.add(Ev(it.getString(0).orEmpty().ifBlank { "(no title)" }, it.getLong(1), it.getInt(2) == 1, it.getString(3).orEmpty()))
                }
            }
        } catch (e: Exception) {
            return "Couldn't read the calendar: ${e.javaClass.simpleName}"
        }

        val title = "Your calendar for $dayWord"
        val body: String
        if (events.isEmpty()) {
            body = "Nothing on the calendar $dayWord."
        } else {
            val sb = StringBuilder()
            val timed = events.filter { !it.allDay }
            sb.append("${events.size} event${if (events.size == 1) "" else "s"}")
            timed.firstOrNull()?.let { sb.append(", the first at ${timeFmt.format(it.begin)}") }
            sb.append(".")
            val important = events.filter { e ->
                val t = e.title.lowercase()
                val early = !e.allDay && Calendar.getInstance().apply { timeInMillis = e.begin }
                    .let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) } < earlyMin
                keywords.any { t.contains(it) } || early
            }
            if (important.isNotEmpty()) {
                sb.append(" Important: ")
                sb.append(important.take(5).joinToString("; ") { e ->
                    (if (e.allDay) "" else timeFmt.format(e.begin) + " ") + e.title + (if (e.where.isNotBlank()) " at ${e.where}" else "")
                })
                sb.append(".")
            } else {
                sb.append(" Nothing looks urgent.")
            }
            body = sb.toString()
        }
        lines.add("Calendar: $body")
        postNotification(ctx, title, body, big = true)?.let { lines.add("Notification not shown: $it") }
        if (p["speak"] != "no") return Speaker.speak(ctx, "$title. $body")
        return null
    }

    /** Replaces {time}, {date}, {battery}, {location}, {tag}, {macro} in user text. */
    fun expand(ctx: Context, s: String, m: Macro, tagUid: String?): String {
        if (!s.contains('{')) return s
        var out = s
        val now = Date()
        out = out.replace("{time}", SimpleDateFormat("HH:mm", Locale.getDefault()).format(now))
        out = out.replace("{date}", SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(now))
        if (out.contains("{battery}")) {
            val level = ctx.getSystemService(BatteryManager::class.java)
                ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            out = out.replace("{battery}", if (level != null) "$level%" else "?")
        }
        if (out.contains("{location}")) {
            val loc = Locator.current(ctx)
            out = out.replace(
                "{location}",
                loc?.let { Locator.mapsLink(it) } ?: "(location unavailable)"
            )
        }
        out = out.replace("{tag}", tagUid ?: "none")
        out = out.replace("{macro}", m.name)
        return out
    }

    /**
     * Starts an activity, then pauses so the other app can finish handling it.
     *
     * Android 10 and later block activity starts from an app with no visible window, and the block
     * is silent: startActivity returns normally and the system only logs it. That is why several
     * activity-launching actions in a row can end with just the first one taking effect. The pause
     * gives the other app time, and canLaunchFromBackground() says whether the launch is likely to
     * be allowed at all.
     */
    fun launch(ctx: Context, intent: Intent): String? {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val c: Context = SignalService.instance ?: ctx
        try {
            c.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            return "No installed app can handle this"
        } catch (e: SecurityException) {
            return "Android blocked this: ${e.message}"
        }
        val settle = Store.settings().launchSettleMs.toLong().coerceIn(0, 10_000)
        if (settle > 0) Thread.sleep(settle)
        return null
    }

    /**
     * True when Android should allow this app to open another app while it has no visible window:
     * the "Display over other apps" permission and a bound accessibility service are both listed
     * exemptions from the background-activity-launch rules.
     */
    fun canLaunchFromBackground(ctx: Context): Boolean =
        Settings.canDrawOverlays(ctx) || SignalService.instance != null

    fun toast(ctx: Context, msg: String) {
        main.post { Toast.makeText(ctx.applicationContext, msg, Toast.LENGTH_LONG).show() }
    }

    /** Runs a block on the main thread and waits for its result. */
    fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var result: Result<T>? = null
        main.post {
            result = runCatching(block)
            latch.countDown()
        }
        if (!latch.await(15, TimeUnit.SECONDS)) throw IllegalStateException("Main thread didn't respond")
        val r = result ?: throw IllegalStateException("No result")
        return r.getOrThrow()
    }
}

object Torch {
    @Volatile private var on = false
    @Volatile private var registered = false

    fun set(ctx: Context, mode: String): String? {
        val cm = ctx.getSystemService(CameraManager::class.java) ?: return "Camera service isn't available"
        if (!registered) {
            registered = true
            cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    on = enabled
                }
            }, Runner.main)
            Thread.sleep(150) // give the first callback a moment to report the current state
        }
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return "No flashlight found"
        val target = when (mode) {
            "on" -> true
            "off" -> false
            else -> !on
        }
        cm.setTorchMode(id, target)
        on = target
        return null
    }
}

object Speaker {
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ready = false

    fun speak(ctx: Context, text: String): String? {
        if (text.isBlank()) return "Nothing to say"
        if (!ready) {
            val latch = CountDownLatch(1)
            Runner.main.post {
                tts?.shutdown()
                tts = TextToSpeech(ctx.applicationContext) { status ->
                    ready = status == TextToSpeech.SUCCESS
                    latch.countDown()
                }
            }
            if (!latch.await(10, TimeUnit.SECONDS) || !ready) return "No text-to-speech engine is available"
        }
        val engine = tts ?: return "Text-to-speech isn't ready"
        val done = CountDownLatch(1)
        val utteranceId = UUID.randomUUID().toString()
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) {
                if (id == utteranceId) done.countDown()
            }
            @Deprecated("Deprecated in Java")
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onError(id: String?) {
                if (id == utteranceId) done.countDown()
            }
        })
        if (engine.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceId) != TextToSpeech.SUCCESS) {
            return "Couldn't speak"
        }
        done.await(60, TimeUnit.SECONDS)
        return null
    }
}
