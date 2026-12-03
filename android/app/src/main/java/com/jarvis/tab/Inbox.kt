package com.jarvis.tab

import java.util.Properties
import javax.mail.FetchProfile
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Session
import javax.mail.internet.InternetAddress

/**
 * The newest messages of a Gmail inbox, for the INBOX list on the HUD and "any new mail?".
 *
 * Read-only IMAP (imap.gmail.com, TLS) with a Google "app password": a 16-letter password that the user
 * creates at myaccount.google.com/apppasswords for this one purpose and types on the tablet themselves.
 * It is stored encrypted (Settings.mailPass) and can be revoked there at any time without touching the
 * real Google password. Only the envelope is fetched: sender, subject, date, read/unread. No message
 * bodies, nothing is changed or marked as read.
 */
object Inbox {
    class Item(val from: String, val subject: String, val time: Long, val unread: Boolean)

    /** The [count] newest inbox messages, newest first. Blocking; throws with a readable message on failure. */
    fun fetch(user: String, appPassword: String, count: Int = 12): List<Item> {
        val props = Properties().apply {
            put("mail.store.protocol", "imaps")
            put("mail.imaps.host", "imap.gmail.com"); put("mail.imaps.port", "993")
            put("mail.imaps.ssl.enable", "true")
            put("mail.imaps.connectiontimeout", "15000"); put("mail.imaps.timeout", "20000")
        }
        val store = Session.getInstance(props).getStore("imaps")
        try {
            store.connect("imap.gmail.com", user.trim(), appPassword.replace(" ", ""))
            val inbox = store.getFolder("INBOX")
            inbox.open(Folder.READ_ONLY)
            val total = inbox.messageCount
            if (total == 0) return emptyList()
            val messages = inbox.getMessages(maxOf(1, total - count + 1), total)
            inbox.fetch(messages, FetchProfile().apply { add(FetchProfile.Item.ENVELOPE); add(FetchProfile.Item.FLAGS) })
            return messages.reversed().map { m ->
                val a = m.from?.firstOrNull() as? InternetAddress
                Item(
                    from = (a?.personal?.takeIf { it.isNotBlank() } ?: a?.address ?: "").take(60),
                    subject = (m.subject ?: "(no subject)").take(160),
                    time = (m.receivedDate ?: m.sentDate)?.time ?: 0L,
                    unread = !m.isSet(Flags.Flag.SEEN),
                )
            }
        } catch (e: javax.mail.AuthenticationFailedException) {
            // Gmail's own words tell the cases apart: "Application-specific password required" (the normal password
            // was used) or "Invalid credentials" (wrong address / app password, or the app password was revoked).
            val why = e.message.orEmpty()
            throw IllegalStateException(when {
                why.contains("Application-specific", true) -> "Gmail wants an app password here, not your normal password"
                why.contains("Invalid credentials", true) -> "Gmail says the address or app password is wrong ($why)"
                else -> "Gmail refused the sign-in: $why"
            })
        } finally {
            runCatching { store.close() }
        }
    }
}
