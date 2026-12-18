package dev.tagmacro

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle

/**
 * Has no visible screen. Android opens it when:
 *  - a tag carrying this app's trigger record is tapped (NDEF_DISCOVERED),
 *  - any tag is tapped while a serial-number macro exists (TECH_DISCOVERED via the UidTrigger alias),
 *  - a home screen shortcut is used (ACTION_RUN, checked against the macro's secret code).
 */
class TriggerActivity : Activity() {

    companion object {
        const val ACTION_RUN = "dev.tagmacro.RUN"
        const val EXTRA_MACRO = "macro"
        const val EXTRA_TOKEN = "token"
    }

    private val queue = ArrayDeque<Pair<Macro, String>>()
    private var tagUid: String? = null
    private var source = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        queue.clear()
        when (intent?.action) {
            NfcAdapter.ACTION_NDEF_DISCOVERED,
            NfcAdapter.ACTION_TECH_DISCOVERED,
            NfcAdapter.ACTION_TAG_DISCOVERED -> handleTag(intent)
            ACTION_RUN -> handleShortcut(intent)
        }
        next()
    }

    private fun tagFrom(intent: Intent): Tag? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)

    private fun handleTag(intent: Intent) {
        val tag = tagFrom(intent) ?: return
        val uid = NfcTools.uid(tag)
        if (TagGuard.isHeld(uid)) return // just written or scanned in the app; wait for a fresh tap
        tagUid = uid
        source = "NFC tag ${NfcTools.prettyUid(uid)}"
        val tokens = NfcTools.tokensOn(tag)
        val all = Store.macros()
        val matches = all.filter { m ->
            (m.trigger == TriggerType.NFC_TOKEN && m.token in tokens) ||
                (m.trigger == TriggerType.NFC_UID && m.tagUid.isNotBlank() && normaliseUid(m.tagUid) == uid)
        }
        if (matches.isEmpty()) {
            if (tokens.isNotEmpty()) {
                Runner.toast(this, "This tag's macro was deleted or given a new code. Rewrite the tag.")
            }
            return
        }
        matches.forEach { queue.add(it to source) }
    }

    private fun handleShortcut(intent: Intent) {
        val id = intent.getStringExtra(EXTRA_MACRO) ?: return
        val token = intent.getStringExtra(EXTRA_TOKEN) ?: return
        val m = Store.macro(id)
        if (m == null || m.token != token) {
            Runner.toast(this, "This shortcut is out of date. Add it to the home screen again.")
            return
        }
        tagUid = null
        source = "Home screen shortcut"
        queue.add(m to source)
    }

    /**
     * Runs queued macros one at a time, waiting for each to finish before starting the next.
     *
     * This activity deliberately stays on screen (invisible) for the whole run. Android blocks
     * activity starts from an app with no visible window, so finishing early would stop actions
     * like "Open an app", "Set an alarm" and "Start a timer" from working past the first one.
     */
    private fun next() {
        val item = queue.removeFirstOrNull()
        if (item == null) {
            finish()
            return
        }
        val (m, src) = item
        if (m.askFirst) {
            AlertDialog.Builder(this)
                .setTitle(if (m.toggle) (if (Store.isOn(m)) "Turn \"${m.name}\" OFF?" else "Turn \"${m.name}\" ON?") else "Run \"${m.name}\"?")
                .setMessage((if (m.toggle && Store.isOn(m)) m.offActions else m.actions)
                    .filter { it.enabled }.joinToString("\n") { Specs.summary(it) })
                .setPositiveButton("Run") { _, _ -> start(m, src) }
                .setNegativeButton("Cancel") { _, _ -> next() }
                .setOnCancelListener { next() }
                .show()
        } else {
            start(m, src)
        }
    }

    private fun start(m: Macro, src: String) {
        val menu = m.actions.firstOrNull { it.enabled && it.type == "MENU" }
        if (menu != null) {
            showMenu(m, menu, src)
            return
        }
        Runner.run(this, m, src, tagUid, true) {
            if (!isFinishing && !isDestroyed) next()
        }
    }

    /**
     * A small bubble over whatever is on screen, with one button per option. Each option runs one
     * of the user's other macros. The activity stays on screen (invisibly) so the chosen macro can
     * open apps, like any other tag run.
     */
    private fun showMenu(m: Macro, a: Action, src: String) {
        val chosen = (1..6).mapNotNull { i -> a.params["opt$i"]?.takeIf { it.isNotBlank() }?.let { Store.macro(it) } }
        if (chosen.isEmpty()) {
            Runner.toast(this, "This menu has no options yet. Edit \"${m.name}\" to add some.")
            next()
            return
        }
        val ui = Ui(this)
        val p = ui.p
        val col = ui.column(20, 8)
        col.background = ui.sticker(p.surface, 16f)
        col.setPadding(ui.dp(20), ui.dp(18), ui.dp(23), ui.dp(23))
        col.addView(ui.section(a.params["title"].orEmpty().ifBlank { m.name }).apply {
            (layoutParams as android.widget.LinearLayout.LayoutParams).topMargin = 0
        })
        lateinit var dlg: AlertDialog
        var picked = false
        chosen.forEachIndexed { i, other ->
            col.addView(ui.button(other.name, primary = i == 0) {
                picked = true
                dlg.dismiss()
                Runner.run(this, other, "Menu: ${m.name}", tagUid, true) {
                    if (!isFinishing && !isDestroyed) next()
                }
            })
        }
        col.addView(ui.textButton("Close") { dlg.cancel() })
        dlg = AlertDialog.Builder(this).setView(col).create()
        dlg.setOnCancelListener { if (!picked) next() }
        dlg.show()
        dlg.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setDimAmount(0.35f)
            setLayout(ui.dp(300), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        }
        col.alpha = 0f
        col.scaleX = 0.82f
        col.scaleY = 0.82f
        col.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.1f)).start()
    }
}
