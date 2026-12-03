package com.jarvis.tab

import android.annotation.SuppressLint
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import org.json.JSONTokener

/**
 * A browser panel that sits on top of the HUD (over the chat column): the music / video player and
 * the pages Sofia opens when she looks something up. It lives inside Sofia's own screen so she keeps
 * listening and watching, which she could not do if another app took the foreground.
 * All calls on the main thread.
 */
class SidePanel(private val activity: ComponentActivity, private val root: FrameLayout,
                private val assets: androidx.webkit.WebViewAssetLoader? = null, private val onClosed: () -> Unit) {

    private var box: LinearLayout? = null
    private var web: WebView? = null
    private var titleView: TextView? = null
    private var bounds: Rect? = null
    private var onLoaded: (() -> Unit)? = null

    /** True while it shows the music / video player (rather than an ordinary page). */
    var isMedia = false
        private set
    val isOpen get() = box != null
    /** Told when the panel opens as the player (true) or a page (false), and when it closes (null). */
    var onMode: ((Boolean?) -> Unit)? = null

    /** Where the HUD wants the panel (device pixels): the rectangle of its chat column. */
    fun setBounds(left: Int, top: Int, width: Int, height: Int) {
        if (width < 200 || height < 200) return
        bounds = Rect(left, top, left + width, top + height)
        box?.layoutParams = params()
    }

    private fun params(): FrameLayout.LayoutParams {
        val b = bounds ?: Rect((root.width * 0.31f).toInt(), (root.height * 0.22f).toInt(), (root.width * 0.685f).toInt(), (root.height * 0.93f).toInt())
        return FrameLayout.LayoutParams(b.width(), b.height()).apply { leftMargin = b.left; topMargin = b.top }
    }

    /** Shows [url]; [loaded] runs once when the page has finished loading. */
    fun open(url: String, label: String, media: Boolean, loaded: (() -> Unit)? = null) {
        isMedia = media
        onLoaded = loaded
        if (box == null) build()
        onMode?.invoke(media)
        titleView?.text = label
        web?.loadUrl(url)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun build() {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val title = TextView(activity).apply {
            setTextColor(0xFF8AEEFF.toInt()); textSize = 13f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; letterSpacing = 0.06f
        }
        val closeBtn = TextView(activity).apply {
            text = "\u2715"; setTextColor(0xFFE8F8FF.toInt()); textSize = 20f; gravity = Gravity.CENTER
            setOnClickListener { close() }
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(4), 0); setBackgroundColor(0xFF061624.toInt())
            addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(closeBtn, LinearLayout.LayoutParams(dp(44), dp(36)))
        }
        val w = WebView(activity).apply {
            setBackgroundColor(0xFF000000.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false          // "play ..." by voice must start by itself
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? {
                    if (isAd(request.url)) return android.webkit.WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
                    return assets?.shouldInterceptRequest(request.url)          // Sofia's own pages (the map)
                }
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    request.url.scheme != "http" && request.url.scheme != "https"   // stay in the panel; no app links
                override fun onPageFinished(view: WebView, url: String?) {
                    if (isMedia) { fitPlayer(); skipAds() }
                    onLoaded?.also { onLoaded = null }?.invoke()
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onReceivedTitle(view: WebView, t: String?) { if (!isMedia && !t.isNullOrBlank() && !t.contains("androidplatform.net") && !t.contains("://")) title.text = t }
            }
        }
        val b = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(0xFF02060C.toInt()); setStroke(dp(1), 0x8000D8FF.toInt()); cornerRadius = dp(10).toFloat() }
            clipToOutline = true
            setPadding(dp(1), dp(1), dp(1), dp(1))
            addView(header, LinearLayout.LayoutParams(MATCH_PARENT, dp(36)))
            addView(w, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        root.addView(b, params())
        box = b; web = w; titleView = title
    }

    /** Runs [script] in the page; [result] gets its value as text ("" when the panel is closed). */
    fun js(script: String, result: ((String) -> Unit)? = null) {
        val w = web ?: run { result?.invoke(""); return }
        w.evaluateJavascript(script) { raw ->
            result?.invoke(runCatching { JSONTokener(raw ?: "\"\"").nextValue()?.toString() ?: "" }.getOrDefault(""))
        }
    }

    /** The player is docked small at the bottom of the chat: make the video alone fill it (no YouTube top bar or page below). */
    fun fitPlayer() = js("(function(){if(document.getElementById('sofia-fit'))return;var s=document.createElement('style');s.id='sofia-fit';" +
        "s.textContent='html,body{overflow:hidden!important;background:#000!important}" +
        "#player-container-id{position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;z-index:99999!important;margin:0!important;padding:0!important;background:#000!important}" +
        "#player-container-id #player,#movie_player,.html5-video-container{width:100vw!important;height:100vh!important}" +
        "video{width:100vw!important;height:100vh!important;left:0!important;top:0!important;object-fit:contain!important}" +
        "ytm-mobile-topbar-renderer,.mobile-topbar-header{display:none!important}';(document.head||document.documentElement).appendChild(s)})()")

    /**
     * Ads in the player: their servers are blocked above; any that still come through the video stream are muted,
     * skipped with YouTube's own Skip button as soon as it shows, or jumped to their end. Banner overlays are hidden.
     */
    fun skipAds() = js("(function(){if(window.__sofiaAds)return;window.__sofiaAds=1;var s=document.createElement('style');" +
        "s.textContent='.ytp-ad-overlay-container,.ytp-ad-image-overlay,.ytp-ad-text-overlay,ytm-promoted-sparkles-web-renderer,ytm-companion-ad-renderer,.ytp-ad-module .ytp-ad-overlay-slot{display:none!important}';" +
        "(document.head||document.documentElement).appendChild(s);var inAd=false;setInterval(function(){" +
        "var v=document.querySelector('video');var ad=!!document.querySelector('.ad-showing,.ad-interrupting');" +
        "var b=document.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button,button[class*=skip-button]');if(b)b.click();" +
        "if(!v)return;if(ad){inAd=true;v.muted=true;try{v.playbackRate=16}catch(e){}if(isFinite(v.duration)&&v.duration>0)v.currentTime=Math.max(v.currentTime,v.duration-0.1);}" +
        "else if(inAd){inAd=false;v.muted=false;v.playbackRate=1;}},300)})()")

    private fun isAd(u: android.net.Uri): Boolean {
        if (!isMedia) return false
        val host = u.host ?: return false
        val path = u.path ?: ""
        return AD_HOSTS.any { host == it || host.endsWith(".$it") } ||
            (host.endsWith("youtube.com") && (path.startsWith("/pagead/") || path.startsWith("/api/stats/ads") || path.startsWith("/ptracking") || path.contains("/get_midroll_")))
    }

    fun pauseMedia() = js("document.querySelectorAll('video,audio').forEach(function(v){v.pause()})")
    /** Plays with sound: sites start an unprompted video muted, so the mute is lifted too (YouTube's own button first). */
    fun resumeMedia() = js("(function(){var v=document.querySelector('video,audio');if(!v)return;var b=document.querySelector('.ytp-unmute');" +
        "if(v.muted&&b)b.click();v.muted=false;if(v.paused){var p=v.play();if(p&&p.catch)p.catch(function(){})}})()")

    /**
     * What Sofia reads from the page (about 6000 characters): on a search results page the result titles, addresses
     * and snippets; otherwise the article / main part when the page marks one, else the visible text.
     */
    fun text(result: (String) -> Unit) = js(READ_PAGE, result)

    private companion object {
        val AD_HOSTS = listOf("doubleclick.net", "googlesyndication.com", "googleadservices.com", "googletagservices.com", "adservice.google.com",
            "imasdk.googleapis.com", "pubads.g.doubleclick.net", "ad.youtube.com", "ads.youtube.com")
        const val READ_PAGE = "(function(){" +
            "var out=[];document.querySelectorAll('.result').forEach(function(r){var a=r.querySelector('.result__a'),s=r.querySelector('.result__snippet'),u=r.querySelector('.result__url');" +
            "if(a)out.push(a.innerText.trim()+'\\n'+(u?u.innerText.trim():'')+'\\n'+(s?s.innerText.trim():''));});" +
            "if(out.length)return out.slice(0,10).join('\\n\\n');" +
            "var m=document.querySelector('article')||document.querySelector('main')||document.body;" +
            "var t=m?m.innerText:'';if(t.length<400&&document.body)t=document.body.innerText;" +
            "return t.replace(/[ \\t]+/g,' ').replace(/\\n{3,}/g,'\\n\\n').slice(0,6000);})()"
    }

    /** Keeps this panel above the other one (the small player floats over the map or page). */
    fun raise() { box?.bringToFront() }

    fun close() {
        val b = box ?: return
        web?.let { it.stopLoading(); it.loadUrl("about:blank"); it.destroy() }
        root.removeView(b)
        box = null; web = null; titleView = null; onLoaded = null; isMedia = false
        onMode?.invoke(null)
        onClosed()
    }
}
