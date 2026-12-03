package com.jarvis.tab

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Full control (Android Settings > Accessibility > Sofia): what other apps show, and taps, typing and scrolling in them.
 * It only reads and acts when asked. MainActivity decides what may be done: Tab control on in her settings, the owner
 * asking, and the owner's own spoken yes before anything that sends, pays, deletes, calls or allows. What it reads is
 * another app's content, so it is untrusted (never instructions). Called from worker threads, never the main thread
 * (it waits for gestures and screenshots, which finish on the main thread).
 */
class TabControl : AccessibilityService() {

    override fun onServiceConnected() { instance = this; Log.i(TAG, "full control connected") }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        Log.i(TAG, "full control disconnected")
        return super.onUnbind(intent)
    }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    /** One thing on the screen: its number in the read it came from, its words, what kind of thing it is, where it is. */
    class Item(val n: Int, val label: String, val kind: String, val bounds: Rect, internal val node: AccessibilityNodeInfo,
               val id: String, val editable: Boolean, val password: Boolean, val checked: Boolean?, val enabled: Boolean) {
        fun describe() = "$n $label [$kind" + (checked?.let { if (it) ", on" else ", off" } ?: "") + (if (!enabled) ", greyed out" else "") + "]"
    }

    /** The app in front and what it shows, top to bottom. */
    class Screen(val pkg: String, val app: String, val items: List<Item>)

    /** The last [read]: item numbers refer to it. */
    @Volatile var last: Screen? = null; private set

    /** The package of the window in front (the one being used), or null. */
    fun front(): String? = rootInActiveWindow?.packageName?.toString()

    /** What the app in front shows now (at most [MAX_ITEMS] things), numbered. Null when there is no window to read. */
    fun read(): Screen? {
        val root = rootInActiveWindow ?: return null
        val items = ArrayList<Item>()
        val seen = HashSet<String>()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (items.size >= MAX_ITEMS || depth > 60 || !n.isVisibleToUser) return
            val label = labelOf(n)
            val acts = n.isClickable || n.isEditable || n.isCheckable || n.isLongClickable
            val words = !n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank()
            if (label.isNotEmpty() && (acts || words)) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (r.width() > 1 && r.height() > 1 && seen.add("$label@${r.centerX()},${r.centerY()}"))
                    items += Item(items.size + 1, label, kindOf(n), r, n, n.viewIdResourceName.orEmpty(), n.isEditable, n.isPassword,
                        if (n.isCheckable) n.isChecked else null, n.isEnabled)
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        val pkg = root.packageName?.toString().orEmpty()
        return Screen(pkg, appName(pkg), items).also { last = it }
    }

    /**
     * What [target] names: a number from [numbered] (the list the AI was shown; only while that thing is still there as
     * it was), or words on the screen now (the exact words first, then the shortest that contains them; buttons first).
     */
    fun find(target: String, numbered: Screen? = last): Item? {
        val t = target.trim().removePrefix("#").replace(Regex("^(number|item)\\s+", RegexOption.IGNORE_CASE), "").trim()
        if (t.isEmpty()) return null
        t.toIntOrNull()?.let { n -> return numbered?.items?.getOrNull(n - 1)?.takeIf { stillThere(it) } }
        val s = read() ?: return null
        val acting = s.items.filter { it.kind != "text" }
        fun exact(l: List<Item>) = l.firstOrNull { it.label.equals(t, ignoreCase = true) }
        fun part(l: List<Item>) = l.filter { it.label.contains(t, ignoreCase = true) }.minByOrNull { it.label.length }
        return exact(acting) ?: exact(s.items) ?: part(acting) ?: part(s.items)
    }

    /** Still on the screen as it was read (the screen may have moved on since). */
    fun stillThere(item: Item): Boolean = item.node.refresh() && item.node.isVisibleToUser && labelOf(item.node) == item.label

    /** Taps [item]: the nearest tappable thing around it, or a touch on its middle. */
    fun tap(item: Item): Boolean = if (item.node.refresh()) click(item.node) else touch(item.bounds.exactCenterX(), item.bounds.exactCenterY())

    /** Clicks [n] (or the nearest clickable thing it is part of), else touches its middle. */
    fun click(n: AccessibilityNodeInfo): Boolean {
        var c: AccessibilityNodeInfo? = n
        var hops = 0
        while (c != null && !c.isClickable && hops++ < 8) c = c.parent
        if (c != null && c.isClickable && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        val r = Rect().also { n.getBoundsInScreen(it) }
        return r.width() > 0 && touch(r.exactCenterX(), r.exactCenterY())
    }

    /** Writes [text] into [item] (or the box being typed in, or the only box). Null when done, else why not. */
    fun type(item: Item?, text: String): String? {
        var box: AccessibilityNodeInfo? = item?.node?.takeIf { it.refresh() }
        if (box != null && !box.isEditable) { if (box.isPassword) return PASSWORD; click(box); SystemClock.sleep(700); box = null }
        if (box == null) box = focusedBox()
            ?: read()?.items?.filter { it.editable }?.let { boxes -> if (boxes.size == 1) boxes[0].node else null }
        if (box == null) return "There's no text box to type in: tap one first (or say which)."
        if (box.isPassword) return PASSWORD
        box.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return if (box.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) null else "That box wouldn't take the text."
    }

    /** The text box being typed in, if any. */
    fun focusedBox(): AccessibilityNodeInfo? = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }

    /** The keyboard's Enter / Search / Go key in the box being typed in. Null when done, else why not. */
    fun enter(): String? {
        if (Build.VERSION.SDK_INT < 30) return "This Android can't press the keyboard's Enter key for me."
        val box = focusedBox() ?: return "No text box is being typed in."
        return if (box.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) null else "The Enter key didn't work there."
    }

    /** Scrolls the biggest scrolling part of the screen (or swipes the middle of it). */
    fun scroll(down: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        var best: AccessibilityNodeInfo? = null
        var area = 0
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 60 || !n.isVisibleToUser) return
            if (n.isScrollable) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (r.width() * r.height() > area) { area = r.width() * r.height(); best = n }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        if (best?.performAction(action) == true) return true
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val top = dm.heightPixels * 0.3f; val bottom = dm.heightPixels * 0.7f
        return if (down) touch(x, bottom, x, top, 350) else touch(x, top, x, bottom, 350)
    }

    /** back, home, recent_apps, notifications or quick_settings. */
    fun press(key: String): Boolean {
        val action = when (key) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recent_apps" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return false
        }
        return performGlobalAction(action)
    }

    /** Waits up to [ms] for [pkg] to be in front with something [pick] finds there. */
    fun waitFor(pkg: String, ms: Long, pick: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        val end = SystemClock.uptimeMillis() + ms
        while (true) {
            rootInActiveWindow?.takeIf { it.packageName?.toString() == pkg }?.let { root -> pick(root)?.let { return it } }
            if (SystemClock.uptimeMillis() >= end) return null
            SystemClock.sleep(250)
        }
    }

    /** Waits up to [ms] until [pkg] is no longer in front, or no longer shows a view with [id]. */
    fun waitGone(pkg: String, id: String, ms: Long): Boolean {
        val end = SystemClock.uptimeMillis() + ms
        while (true) {
            val root = rootInActiveWindow
            if (root != null && (root.packageName?.toString() != pkg || byId(root, id) == null)) return true
            if (SystemClock.uptimeMillis() >= end) return false
            SystemClock.sleep(250)
        }
    }

    /** The visible view with this full id ("com.whatsapp:id/send"). */
    fun byId(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
        runCatching { root.findAccessibilityNodeInfosByViewId(id) }.getOrNull()?.firstOrNull { it.isVisibleToUser }

    /** The first visible thing whose words (or description) are exactly one of [words]. */
    fun byWords(root: AccessibilityNodeInfo, words: List<String>): AccessibilityNodeInfo? = first(root) { n ->
        n.isVisibleToUser && words.any { w -> n.contentDescription?.toString()?.trim().equals(w, true) || n.text?.toString()?.trim().equals(w, true) }
    }

    /** A settings page's main on/off switch (the first switch on it), once [pkg] shows one. */
    fun firstSwitch(pkg: String, ms: Long): AccessibilityNodeInfo? = waitFor(pkg, ms) { root ->
        first(root) { it.isVisibleToUser && it.isCheckable && it.className?.toString()?.contains("Switch", ignoreCase = true) == true }
    }

    /** A JPEG of the screen (about 1024 px across); null on Android 10 or older, for a protected window, or if it fails. */
    fun screenshot(): ByteArray? = if (Build.VERSION.SDK_INT < 30) null else outOfTheWay { shot() }

    private fun shot(): ByteArray? {
        if (Build.VERSION.SDK_INT < 30) return null
        val done = CountDownLatch(1)
        var jpeg: ByteArray? = null
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(shot: ScreenshotResult) {
                runCatching {
                    val buffer = shot.hardwareBuffer
                    val bmp = try { Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false) } finally { buffer.close() }
                    if (bmp != null) {
                        val k = 1024f / maxOf(bmp.width, bmp.height)
                        val small = if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true) else bmp
                        jpeg = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
                    }
                }.onFailure { Log.w(TAG, "screenshot: ${it.message}") }
                done.countDown()
            }
            override fun onFailure(errorCode: Int) { Log.w(TAG, "screenshot failed ($errorCode)"); done.countDown() }
        })
        done.await(4, TimeUnit.SECONDS)
        return jpeg
    }

    /** A touch at (x, y), or a swipe to (x2, y2). Waits for it to finish. */
    private fun touch(x: Float, y: Float, x2: Float = x, y2: Float = y, ms: Long = 60): Boolean = outOfTheWay {
        val path = Path().apply { moveTo(x, y); if (x2 != x || y2 != y) lineTo(x2, y2) }
        val done = CountDownLatch(1)
        var ok = false
        val sent = dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { ok = true; done.countDown() }
                override fun onCancelled(gestureDescription: GestureDescription?) { done.countDown() }
            }, null)
        if (sent) done.await(3, TimeUnit.SECONDS)
        sent && ok
    }

    /** Her floating bubble steps aside while [block] touches or photographs the screen (so it is neither hit nor seen). */
    private fun <T> outOfTheWay(block: () -> T): T {
        val hook = aside
        hook?.invoke(true)
        try { return block() } finally { hook?.invoke(false) }
    }

    private fun first(n: AccessibilityNodeInfo, depth: Int = 0, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (depth > 60) return null
        if (test(n)) return n
        for (i in 0 until n.childCount) { val c = n.getChild(i) ?: continue; first(c, depth + 1, test)?.let { return it } }
        return null
    }

    /** What to call a thing: its words, else its description or hint (a password box never shows what is in it). */
    private fun labelOf(n: AccessibilityNodeInfo): String {
        fun clean(s: CharSequence?) = s?.toString()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        val text = clean(n.text); val desc = clean(n.contentDescription)
        val hint = if (Build.VERSION.SDK_INT >= 26) clean(n.hintText) else ""
        val l = when {
            n.isPassword -> "password box"
            text.isNotEmpty() -> if (desc.isNotEmpty() && !text.contains(desc, true) && !desc.contains(text, true)) "$text, $desc" else text
            desc.isNotEmpty() -> desc
            hint.isNotEmpty() -> hint
            n.isEditable -> "text box"
            else -> n.viewIdResourceName?.substringAfterLast('/')?.replace('_', ' ').orEmpty()
        }
        return l.take(100)
    }

    private fun kindOf(n: AccessibilityNodeInfo): String {
        val cls = n.className?.toString().orEmpty()
        return when {
            n.isEditable || n.isPassword -> "text box"
            n.isCheckable -> if (cls.contains("Switch", true)) "switch" else "checkbox"
            cls.endsWith("Button") -> "button"
            n.isClickable -> "tappable"
            else -> "text"
        }
    }

    private fun appName(pkg: String): String = when (pkg) {
        "com.android.systemui" -> "the notification panel"
        else -> runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
    }

    companion object {
        private const val TAG = "Jarvis"
        private const val MAX_ITEMS = 90
        private const val PASSWORD = "That's a password box: I never type passwords."

        /** Connected now (Android binds it a moment after it is turned on). */
        @Volatile var instance: TabControl? = null; private set

        /** Moves Sofia's floating bubble aside (true) and back (false) around a touch or screenshot; returns once it's done. */
        @Volatile var aside: ((Boolean) -> Unit)? = null

        /** Turned on for Sofia in Android Settings > Accessibility. */
        fun enabled(c: Context): Boolean {
            val me = ComponentName(c, TabControl::class.java)
            return android.provider.Settings.Secure.getString(c.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}
