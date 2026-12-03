package com.jarvis.tab

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat

/**
 * Reads the tablet's e-mail notifications (Gmail, Samsung Email, Outlook...) so the HUD can list new mail
 * and Sofia can announce it. Nothing is fetched from a mail server: it only sees what the mail app itself
 * puts in the notification shade (sender and subject), and only after the user turns on "Notification
 * access" for Sofia in the system settings. The list lives in memory and never leaves the tablet,
 * except when the user asks the AI about their mail.
 */
class MailListener : NotificationListenerService() {

    class Mail(val key: String, val from: String, val subject: String, val app: String, val time: Long)

    override fun onListenerConnected() {
        connected = true
        runCatching { activeNotifications?.forEach { take(it, fresh = false) } }
        onChange?.invoke(null)
    }

    override fun onListenerDisconnected() { connected = false; onChange?.invoke(null) }

    override fun onNotificationPosted(sbn: StatusBarNotification) = take(sbn, fresh = true)

    /** Read or swiped away (on the tablet, or on the phone and synced): it is no longer "new". */
    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName !in MAIL_APPS) return
        val changed = synchronized(list) { list.removeAll { it.key == sbn.key } }
        if (changed) onChange?.invoke(null)
    }

    private fun take(sbn: StatusBarNotification, fresh: Boolean) {
        val app = MAIL_APPS[sbn.packageName] ?: return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return           // "3 new messages": the single ones follow
        val from = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (n.extras.getCharSequence(Notification.EXTRA_TEXT) ?: n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))?.toString()?.trim().orEmpty()
        if (from.isEmpty() && text.isEmpty()) return
        val mail = Mail(sbn.key, from.take(60), text.lineSequence().firstOrNull().orEmpty().take(140), app, sbn.postTime)
        val isNew = synchronized(list) {
            val seen = list.any { it.key == mail.key && it.subject == mail.subject }
            list.removeAll { it.key == mail.key }
            list.add(mail); list.sortByDescending { it.time }
            while (list.size > 20) list.removeAt(list.size - 1)
            !seen
        }
        onChange?.invoke(if (fresh && isNew) mail else null)
    }

    companion object {
        /** Mail apps whose notifications count, with the name shown on the panel. */
        val MAIL_APPS = mapOf(
            "com.google.android.gm" to "Gmail", "com.samsung.android.email.provider" to "Email",
            "com.microsoft.office.outlook" to "Outlook", "com.yahoo.mobile.client.android.mail" to "Yahoo Mail",
            "ch.protonmail.android" to "Proton Mail", "com.fsck.k9" to "K-9 Mail", "net.thunderbird.android" to "Thunderbird",
        )
        private val list = ArrayList<Mail>()
        @Volatile var connected = false
            private set
        /** Called (any thread) when the list changed; the argument is a mail that has just arrived, else null. */
        @Volatile var onChange: ((Mail?) -> Unit)? = null

        fun recent(): List<Mail> = synchronized(list) { ArrayList(list) }
        /** Has the user turned on notification access for Sofia? */
        fun enabled(context: Context) = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }
}
