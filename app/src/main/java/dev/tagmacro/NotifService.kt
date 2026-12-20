package dev.tagmacro

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Reads notifications on this phone, only to feed the Bedtime screen: messages from the few people
 * you chose, and what is playing so it can be paused from there. Nothing is stored on disk or sent anywhere.
 */
class NotifService : NotificationListenerService() {

    companion object {
        @Volatile var instance: NotifService? = null

        fun isEnabled(ctx: Context): Boolean {
            val list = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
            return list.split(':').any { it.startsWith(ctx.packageName + "/") }
        }
    }

    override fun onListenerConnected() {
        instance = this
        rescan()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
    }

    fun rescan() {
        runCatching { activeNotifications?.forEach { MiniInbox.onPosted(it) } }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) = MiniInbox.onPosted(sbn)

    override fun onNotificationRemoved(sbn: StatusBarNotification) {}
}

/** Messages from the chosen people, taken from live WhatsApp notifications. */
object MiniInbox {
    class Msg(val from: String, val text: String, val mine: Boolean)

    class Chat(val person: String) {
        val msgs = mutableListOf<Msg>()
        var reply: Notification.Action? = null
    }

    private val chats = LinkedHashMap<String, Chat>()
    @Volatile var version = 0
        private set
    @Volatile var last: String? = null
        private set

    private val whatsapp = setOf("com.whatsapp", "com.whatsapp.w4b")

    fun people(): List<String> =
        Store.settings().bedtimePeople.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    @Synchronized
    fun chat(person: String): Chat? = chats[person.lowercase()]

    @Synchronized
    fun onPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in whatsapp) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        val person = people().firstOrNull { title.equals(it, true) || title.startsWith(it, true) } ?: return

        val chat = chats.getOrPut(person.lowercase()) { Chat(person) }
        val list = mutableListOf<Msg>()
        val arr = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (arr != null) {
            val parsed = runCatching { Notification.MessagingStyle.Message.getMessagesFromBundleArray(arr) }.getOrNull()
            parsed?.forEach { m ->
                val text = m.text?.toString().orEmpty()
                if (text.isNotBlank()) {
                    val sender = m.senderPerson?.name?.toString()
                    list.add(Msg(sender ?: person, text, sender.equals("You", true)))
                }
            }
        }
        if (list.isEmpty()) {
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            if (text.isNotBlank()) list.add(Msg(person, text, false))
        }
        if (list.isNotEmpty()) {
            chat.msgs.clear()
            chat.msgs.addAll(list.takeLast(6))
        }
        n.actions?.firstOrNull { a -> a.remoteInputs?.isNotEmpty() == true }?.let { chat.reply = it }
        last = person
        version++
    }

    /** Sends a reply through WhatsApp's own quick-reply. Returns an error message or null. */
    @Synchronized
    fun reply(ctx: Context, person: String, text: String): String? {
        val chat = chats[person.lowercase()] ?: return "Nothing to reply to yet. It works after $person has messaged you."
        val action = chat.reply ?: return "WhatsApp isn't offering a quick reply for this chat right now."
        val inputs = action.remoteInputs ?: return "WhatsApp isn't offering a quick reply for this chat right now."
        val intent = Intent()
        val bundle = Bundle()
        inputs.forEach { bundle.putCharSequence(it.resultKey, text) }
        RemoteInput.addResultsToIntent(inputs, intent, bundle)
        return try {
            action.actionIntent.send(ctx, 0, intent)
            chat.msgs.add(Msg("You", text, true))
            version++
            null
        } catch (e: PendingIntent.CanceledException) {
            "That chat's notification is gone. Wait for $person's next message."
        }
    }
}

/** What is playing now (Spotify, a sleep-sounds app, anything with media controls). */
object NowPlaying {
    fun controller(ctx: Context): MediaController? {
        if (!NotifService.isEnabled(ctx)) return null
        return try {
            val msm = ctx.getSystemService(MediaSessionManager::class.java)
            val sessions = msm.getActiveSessions(ComponentName(ctx, NotifService::class.java))
            sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: sessions.firstOrNull()
        } catch (e: Exception) {
            null
        }
    }

    fun title(c: MediaController): String {
        val md = c.metadata
        val t = md?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val a = md?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
        return listOf(t, a).filter { it.isNotBlank() }.joinToString("  ·  ")
    }

    fun isPlaying(c: MediaController) = c.playbackState?.state == PlaybackState.STATE_PLAYING
}
