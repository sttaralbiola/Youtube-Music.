package com.ytm.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import kotlin.math.abs

// ───────────────────────── constants ─────────────────────────

private const val HOME = "https://music.youtube.com/"
private const val UA =
    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/126.0.0.0 Mobile Safari/537.36"
private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT

private fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

// ───────────────────────── ad blocking ─────────────────────────

private val AD_PATTERNS = listOf(
    "doubleclick.net", "googlesyndication.com", "googleadservices.com",
    "googletagservices.com", "imasdk.googleapis.com", "2mdn.net", "moatads.com",
    "adservice.google.", "/pagead/", "/api/stats/ads", "/pcs/activeview",
    "/ptracking", "/get_midroll_info", "/ad_break"
)

private fun isAd(url: String): Boolean {
    val l = url.lowercase()
    return AD_PATTERNS.any { l.contains(it) }
}

// Injected at document start (and again on page start as fallback).
// 1) spoofs page visibility so playback never pauses in background
// 2) strips ad data from YouTube player responses
// 3) skips any ad that still slips through, and dismisses "Are you still there?"
private val AD_JS = """
(function(){
if(window.__ytmx){return;}
window.__ytmx=1;
var d=document,w=window;
try{
  var def=function(o,k,v){try{Object.defineProperty(o,k,{get:function(){return v;},configurable:true});}catch(e){}};
  def(d,'hidden',false);def(d,'webkitHidden',false);
  def(d,'visibilityState','visible');def(d,'webkitVisibilityState','visible');
  var stop=function(e){e.stopImmediatePropagation();};
  ['visibilitychange','webkitvisibilitychange'].forEach(function(n){
    d.addEventListener(n,stop,true);w.addEventListener(n,stop,true);
  });
  d.hasFocus=function(){return true;};
}catch(e){}
var KEYS=['adPlacements','playerAds','adSlots'];
var clean=function(o){
  try{
    if(o&&typeof o==='object'){
      var t=[o,o.playerResponse];
      if(Array.isArray(o)){o.forEach(function(x){if(x&&x.playerResponse){t.push(x.playerResponse);}});}
      t.forEach(function(x){
        if(x&&typeof x==='object'){KEYS.forEach(function(k){if(k in x){delete x[k];}});}
      });
    }
  }catch(e){}
  return o;
};
var _parse=JSON.parse;
JSON.parse=function(){return clean(_parse.apply(this,arguments));};
var _fetch=w.fetch;
if(_fetch){
  w.fetch=function(){
    var a=arguments;
    return _fetch.apply(this,a).then(function(r){
      try{
        var u=(a[0]&&a[0].url)?a[0].url:String(a[0]);
        if(u.indexOf('/youtubei/v1/player')>-1){
          return r.clone().text().then(function(t){
            return new Response(JSON.stringify(clean(_parse(t))),{status:r.status,statusText:r.statusText,headers:r.headers});
          }).catch(function(){return r;});
        }
      }catch(e){}
      return r;
    });
  };
}
try{
  var st=d.createElement('style');
  st.textContent='.ytp-ad-module,.ytp-ad-overlay-container,.ytp-ad-image-overlay,ytmusic-mealbar-promo-renderer,ytmusic-statement-banner-renderer{display:none!important;}';
  (d.head||d.documentElement).appendChild(st);
}catch(e){}
var n=0;
setInterval(function(){
  try{
    n++;
    w._lact=Date.now();
    if(n%20===0){d.dispatchEvent(new MouseEvent('mousemove',{bubbles:true,clientX:1,clientY:1}));}
    var v=d.querySelector('video');
    var ad=d.querySelector('.ad-showing,.ad-interrupting,.ytp-ad-player-overlay,.ytp-ad-text');
    if(v&&ad&&isFinite(v.duration)&&v.duration>0){v.currentTime=v.duration;}
    d.querySelectorAll('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button').forEach(function(b){b.click();});
    var y=d.querySelector('ytmusic-you-there-renderer');
    if(y){var b2=y.querySelector('button');if(b2){b2.click();}}
  }catch(e){}
},1000);
})();
"""

// ───────────────────────── shared WebView ─────────────────────────
// One WebView lives for the whole process. It is moved between the activity
// and the floating window, so the music never restarts or stutters.

object Web {
    private var wv: WebView? = null
    private lateinit var app: Context

    /** called when the user touches the page (used to enable typing in the floating window) */
    var onDown: (() -> Unit)? = null

    val view: WebView get() = wv!!

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun init(c: Context): WebView {
        wv?.let { return it }
        app = c.applicationContext
        val w = WebView(MutableContextWrapper(app))
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.useWideViewPort = true
        s.setSupportZoom(false)
        s.userAgentString = UA
        w.setBackgroundColor(Color.BLACK)
        w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(w, true)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(w, AD_JS, setOf("*"))
        }

        w.webChromeClient = WebChromeClient()
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val u = request?.url?.toString() ?: return null
                if (isAd(u)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url ?: return false
                val scheme = u.scheme ?: return true
                if (scheme != "http" && scheme != "https") return true // blocks intent:// "open app" links
                val h = u.host ?: return true
                val ok = listOf(
                    "youtube.com", "google.com", "gstatic.com", "googleusercontent.com",
                    "ytimg.com", "youtu.be", "googlevideo.com"
                ).any { h == it || h.endsWith(".$it") }
                if (ok) return false
                try {
                    app.startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view?.evaluateJavascript(AD_JS, null)
            }
        }

        w.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) onDown?.invoke()
            false
        }

        w.loadUrl(HOME)
        wv = w
        return w
    }

    fun attachTo(parent: ViewGroup, lp: ViewGroup.LayoutParams, ctx: Context?) {
        val w = wv ?: return
        (w.parent as? ViewGroup)?.removeView(w)
        (w.context as? MutableContextWrapper)?.baseContext = ctx ?: app
        parent.addView(w, lp)
    }

    fun detach() {
        val w = wv ?: return
        (w.parent as? ViewGroup)?.removeView(w)
        (w.context as? MutableContextWrapper)?.baseContext = app
    }

    fun js(code: String) {
        val w = wv ?: return
        w.post { w.evaluateJavascript(code, null) }
    }

    fun playPause() = js(
        """(function(){var v=document.querySelector('video');if(v){if(v.paused){v.play();}else{v.pause();}}})();"""
    )

    fun pause() = js(
        """(function(){var v=document.querySelector('video');if(v){v.pause();}})();"""
    )

    fun next() = js(
        """(function(){var b=document.querySelector('.next-button,[aria-label="Next"],[aria-label="Next song"]');if(b){b.click();}})();"""
    )

    fun prev() = js(
        """(function(){var b=document.querySelector('.previous-button,[aria-label="Previous"],[aria-label="Previous song"]');if(b){b.click();}})();"""
    )
}

// ───────────────────────── main screen ─────────────────────────

class MainActivity : Activity() {
    private lateinit var holder: FrameLayout
    private var pendingFloat = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Web.init(this)

        val rootLayout = FrameLayout(this)
        rootLayout.setBackgroundColor(Color.BLACK)
        holder = FrameLayout(this)
        rootLayout.addView(holder, FrameLayout.LayoutParams(MATCH, MATCH))

        // draggable button that opens the floating window
        val fab = ImageView(this)
        fab.setImageResource(R.drawable.ic_open)
        fab.setPadding(dp(10), dp(10), dp(10), dp(10))
        fab.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xB3000000.toInt())
            setStroke(dp(1), 0x66FFFFFF)
        }
        rootLayout.addView(fab, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.START))
        fab.x = (resources.displayMetrics.widthPixels - dp(54)).toFloat()
        fab.y = resources.displayMetrics.heightPixels * 0.35f

        val th = dp(6).toFloat()
        var dx = 0f
        var dy = 0f
        var sx = 0f
        var sy = 0f
        var moved = false
        fab.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dx = v.x - e.rawX
                    dy = v.y - e.rawY
                    sx = e.rawX
                    sy = e.rawY
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawX - sx) > th || abs(e.rawY - sy) > th) moved = true
                    if (moved) {
                        v.x = (e.rawX + dx).coerceIn(0f, (rootLayout.width - v.width).toFloat())
                        v.y = (e.rawY + dy).coerceIn(0f, (rootLayout.height - v.height).toFloat())
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) startFloat()
            }
            true
        }

        setContentView(rootLayout)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onStart() {
        super.onStart()
        AppService.start(this)
    }

    override fun onResume() {
        super.onResume()
        AppService.instance?.hideFloat()
        if (Web.view.parent !== holder) {
            Web.attachTo(holder, FrameLayout.LayoutParams(MATCH, MATCH), this)
        }
        if (pendingFloat) {
            pendingFloat = false
            if (Settings.canDrawOverlays(this)) startFloat()
        }
    }

    private fun startFloat() {
        if (!Settings.canDrawOverlays(this)) {
            pendingFloat = true
            Toast.makeText(this, "I-allow ang \"Display over other apps\" para sa floating window", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        AppService.start(this, AppService.A_FLOAT)
        moveTaskToBack(true)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (Web.view.canGoBack()) Web.view.goBack() else moveTaskToBack(true)
    }

    override fun onDestroy() {
        if (Web.view.parent === holder) Web.detach()
        super.onDestroy()
    }
}

// ───────────────────────── background + floating window ─────────────────────────

class AppService : Service() {
    companion object {
        const val CH = "ytm_player"
        const val NID = 7
        const val A_START = "ytm.start"
        const val A_FLOAT = "ytm.float"
        const val A_PLAY = "ytm.play"
        const val A_STOP = "ytm.stop"

        @Volatile
        var instance: AppService? = null

        fun start(c: Context, action: String = A_START) {
            c.startForegroundService(Intent(c, AppService::class.java).setAction(action))
        }
    }

    private lateinit var wm: WindowManager
    private var root: View? = null
    private var lp: WindowManager.LayoutParams? = null
    private var mode = 0 // 0 = none, 1 = window, 2 = bubble
    private var winW = 0
    private var winH = 0
    private var winX = 0
    private var winY = 0
    private var bubX = 0
    private var bubY = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        Web.init(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CH, "Music player", NotificationManager.IMPORTANCE_LOW)
        )
        val dm = resources.displayMetrics
        winW = minOf(dp(340), dm.widthPixels - dp(16))
        winH = dp(300)
        winX = (dm.widthPixels - winW) / 2
        winY = dp(80)
        bubX = dm.widthPixels - dp(64)
        bubY = dp(240)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        when (intent?.action) {
            A_FLOAT -> showFloat()
            A_PLAY -> Web.playPause()
            A_STOP -> {
                Web.pause()
                hideFloat()
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        removeRoot()
        instance = null
        super.onDestroy()
    }

    // ── notification ──

    private fun goForeground() {
        val n = buildNotif()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NID, n)
        }
    }

    private fun pi(action: String, code: Int): PendingIntent =
        PendingIntent.getService(
            this, code,
            Intent(this, AppService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun buildNotif(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        fun act(label: String, a: String, code: Int): Notification.Action =
            Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_play), label, pi(a, code)
            ).build()

        return Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle("YT Music")
            .setContentText("Tumutugtog sa background")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(act("Play/Pause", A_PLAY, 1))
            .addAction(act("Float", A_FLOAT, 2))
            .addAction(act("Stop", A_STOP, 3))
            .build()
    }

    // ── floating window ──

    fun showFloat() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "I-allow muna ang Display over other apps", Toast.LENGTH_LONG).show()
            return
        }
        setMode(1)
    }

    fun hideFloat() {
        removeRoot()
        mode = 0
    }

    private fun setMode(m: Int) {
        removeRoot()
        mode = m
        if (m == 1) buildWindow() else buildBubble()
    }

    private fun removeRoot() {
        val r = root ?: return
        Web.onDown = null
        (Web.view.parent as? ViewGroup)?.removeView(Web.view)
        try {
            wm.removeView(r)
        } catch (e: Exception) {
        }
        root = null
        lp = null
    }

    private fun overlayParams(w: Int, h: Int, x: Int, y: Int, watchOutside: Boolean): WindowManager.LayoutParams {
        var f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (watchOutside) f = f or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        val p = WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, f, PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.START
        p.x = x
        p.y = y
        p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        return p
    }

    /** the window can't show the keyboard while NOT_FOCUSABLE, so we toggle it on touch */
    private fun makeFocusable(on: Boolean) {
        val p = lp ?: return
        val r = root ?: return
        val isFocusable = (p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
        if (isFocusable == on) return
        p.flags = if (on) {
            p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        try {
            wm.updateViewLayout(r, p)
        } catch (e: Exception) {
        }
    }

    private fun ib(res: Int, f: () -> Unit): ImageView {
        val v = ImageView(this)
        v.setImageResource(res)
        v.setPadding(dp(8), dp(8), dp(8), dp(8))
        v.setOnClickListener { f() }
        return v
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildWindow() {
        val dm = resources.displayMetrics

        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = GradientDrawable().apply {
            setColor(0xFF030303.toInt())
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), 0x55FFFFFF)
        }
        card.setPadding(dp(1), dp(1), dp(1), dp(1))

        // title bar: drag handle + controls
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setBackgroundColor(0xFF1E1E1E.toInt())

        val logo = ImageView(this)
        logo.setImageResource(R.drawable.ic_ytm)
        val logoLp = LinearLayout.LayoutParams(dp(22), dp(22))
        logoLp.leftMargin = dp(8)
        bar.addView(logo, logoLp)

        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) // spacer = drag area

        val bw = dp(34)
        bar.addView(ib(R.drawable.ic_prev) { Web.prev() }, LinearLayout.LayoutParams(bw, bw))
        bar.addView(ib(R.drawable.ic_play) { Web.playPause() }, LinearLayout.LayoutParams(bw, bw))
        bar.addView(ib(R.drawable.ic_next) { Web.next() }, LinearLayout.LayoutParams(bw, bw))
        bar.addView(ib(R.drawable.ic_min) { setMode(2) }, LinearLayout.LayoutParams(bw, bw))
        bar.addView(ib(R.drawable.ic_open) { openApp() }, LinearLayout.LayoutParams(bw, bw))
        bar.addView(ib(R.drawable.ic_close) { closeAll() }, LinearLayout.LayoutParams(bw, bw))
        card.addView(bar, LinearLayout.LayoutParams(MATCH, dp(36)))

        // page area + resize grip
        val frame = FrameLayout(this)
        card.addView(frame, LinearLayout.LayoutParams(MATCH, 0, 1f))
        Web.attachTo(frame, FrameLayout.LayoutParams(MATCH, MATCH), this)

        val grip = ImageView(this)
        grip.setImageResource(R.drawable.ic_grip)
        grip.setPadding(dp(6), dp(6), dp(6), dp(6))
        grip.setBackgroundColor(0x33000000)
        frame.addView(grip, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.END or Gravity.BOTTOM))

        // drag by title bar
        var sx = 0f
        var sy = 0f
        var ox = 0
        var oy = 0
        bar.setOnTouchListener { _, e ->
            val p = lp
            if (p != null) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = e.rawX
                        sy = e.rawY
                        ox = p.x
                        oy = p.y
                    }
                    MotionEvent.ACTION_MOVE -> {
                        p.x = (ox + (e.rawX - sx).toInt()).coerceIn(0, dm.widthPixels - dp(60))
                        p.y = (oy + (e.rawY - sy).toInt()).coerceIn(0, dm.heightPixels - dp(60))
                        winX = p.x
                        winY = p.y
                        root?.let { wm.updateViewLayout(it, p) }
                    }
                }
            }
            true
        }

        // resize by bottom-right grip
        var rx = 0f
        var ry = 0f
        var rw = 0
        var rh = 0
        grip.setOnTouchListener { _, e ->
            val p = lp
            if (p != null) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        rx = e.rawX
                        ry = e.rawY
                        rw = p.width
                        rh = p.height
                    }
                    MotionEvent.ACTION_MOVE -> {
                        p.width = (rw + (e.rawX - rx).toInt()).coerceIn(dp(200), dm.widthPixels)
                        p.height = (rh + (e.rawY - ry).toInt()).coerceIn(dp(150), dm.heightPixels)
                        winW = p.width
                        winH = p.height
                        root?.let { wm.updateViewLayout(it, p) }
                    }
                }
            }
            true
        }

        // tap the page -> allow keyboard; tap outside -> release focus again
        Web.onDown = { makeFocusable(true) }
        card.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) makeFocusable(false)
            false
        }

        val p = overlayParams(winW, winH, winX, winY, true)
        root = card
        lp = p
        try {
            wm.addView(card, p)
        } catch (e: Exception) {
            root = null
            lp = null
            Toast.makeText(this, "Hindi mabuksan ang floating window", Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildBubble() {
        val size = dp(56)
        val frame = FrameLayout(this)

        val img = ImageView(this)
        img.setImageResource(R.drawable.ic_ytm)
        frame.addView(img, FrameLayout.LayoutParams(size, size))

        // keep the WebView attached (1px) so audio keeps playing while minimized
        Web.attachTo(frame, FrameLayout.LayoutParams(1, 1), this)

        val th = dp(6).toFloat()
        var sx = 0f
        var sy = 0f
        var ox = 0
        var oy = 0
        var moved = false
        frame.setOnTouchListener { _, e ->
            val p = lp
            if (p != null) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = e.rawX
                        sy = e.rawY
                        ox = p.x
                        oy = p.y
                        moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(e.rawX - sx) > th || abs(e.rawY - sy) > th) moved = true
                        if (moved) {
                            p.x = ox + (e.rawX - sx).toInt()
                            p.y = oy + (e.rawY - sy).toInt()
                            bubX = p.x
                            bubY = p.y
                            wm.updateViewLayout(frame, p)
                        }
                    }
                    MotionEvent.ACTION_UP -> if (!moved) frame.post { setMode(1) }
                }
            }
            true
        }

        val p = overlayParams(size, size, bubX, bubY, false)
        root = frame
        lp = p
        try {
            wm.addView(frame, p)
        } catch (e: Exception) {
            root = null
            lp = null
        }
    }

    private fun openApp() {
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun closeAll() {
        Web.pause()
        hideFloat()
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
}
