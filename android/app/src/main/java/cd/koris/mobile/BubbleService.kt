package cd.koris.mobile

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Bulle flottante de la messagerie (comme les « bulles » de Messenger).
 * - Reste au-dessus de toutes les applications, on peut la déplacer.
 * - Toucher la bulle : ouvre directement la messagerie choisie dans Koris.
 * - Glisser la bulle vers le ✕ en bas : la bulle se ferme.
 * - Compte les messages non lus et prévient (petite vibration + notification) quand un client écrit.
 */
class BubbleService : Service() {

    companion object {
        const val PREFS = "bulle"
        private const val CH_FG = "bulle_active"
        private const val CH_MSG = "bulle_messages"
        private const val FUNC = "https://eebqtggnmuzfrwgunpsa.supabase.co/functions/v1/accueil"
        @Volatile var appVisible = false
        @Volatile private var self: BubbleService? = null
        fun refresh() { self?.let { s -> s.main.post { s.applyVisible() } } }
        fun start(ctx: Context) {
            val i = Intent(ctx, BubbleService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, BubbleService::class.java)) }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var bubble: FrameLayout? = null
    private var badge: TextView? = null
    private var closeZone: FrameLayout? = null
    private lateinit var lp: WindowManager.LayoutParams
    private var lastN = -1
    private var lastAt = 0L
    private var lastId = ""
    private var running = false
    private var panel: FrameLayout? = null
    private var dim: View? = null
    private var web: WebView? = null
    private var webD = ""
    private var expanded = false
    private var savedX = 0
    private var savedY = 0

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()
    private val prefs get() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        self = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        channels()
    }

    private fun goForeground() {
        val label = prefs.getString("label", "Messagerie") ?: "Messagerie"
        val n = NotificationCompat.Builder(this, CH_FG)
            .setSmallIcon(R.drawable.ic_stat_bulle)
            .setContentTitle("Bulle « $label » active")
            .setContentText("Touche la bulle pour répondre à tes clients.")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setContentIntent(openIntent(""))
            .build()
        ServiceCompat.startForeground(this, 7, n, if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        if (!prefs.getBoolean("on", false) || !Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
        if (bubble == null) showBubble() else setIcon()
        if (!running) { running = true; main.post(poll) }
        if (intent?.action == "expand") main.post { expand(intent.getStringExtra("id") ?: "") }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        collapse(false)
        web?.destroy(); web = null
        bubble?.let { runCatching { wm.removeView(it) } }
        closeZone?.let { runCatching { wm.removeView(it) } }
        bubble = null; closeZone = null
        if (self === this) self = null
        super.onDestroy()
    }

    private fun channels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_FG, "Bulle de messagerie", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        nm.createNotificationChannel(NotificationChannel(CH_MSG, "Nouveaux messages des clients", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun overlayType() = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun iconRes(): Int = when (prefs.getString("d", "*")) {
        "1" -> R.drawable.bulle_m1
        "d2" -> R.drawable.bulle_d2
        "d3" -> R.drawable.bulle_d3
        else -> R.drawable.bulle_tout
    }

    private fun setIcon() { (bubble?.getChildAt(0) as? ImageView)?.setImageResource(iconRes()) }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        val size = dp(62f)
        val f = FrameLayout(this)
        val img = ImageView(this).apply {
            setImageResource(iconRes())
            elevation = dp(6f).toFloat()
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
        }
        f.addView(img, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        val b = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 12f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            minWidth = dp(22f); setPadding(dp(5f), 0, dp(5f), 0)
            background = GradientDrawable().apply { cornerRadius = dp(11f).toFloat(); setColor(Color.parseColor("#E5484D")); setStroke(dp(2f), Color.WHITE) }
            elevation = dp(8f).toFloat(); visibility = View.GONE
        }
        f.addView(b, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(22f), Gravity.TOP or Gravity.END))
        badge = b

        val box = size + dp(8f)
        lp = WindowManager.LayoutParams(box, box, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("x", resources.displayMetrics.widthPixels - box)
            y = prefs.getInt("y", resources.displayMetrics.heightPixels / 3)
        }

        // Zone ✕ pour fermer la bulle (visible seulement pendant qu'on la déplace)
        val cz = FrameLayout(this)
        val cx = TextView(this).apply {
            text = "✕"; textSize = 26f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#CC1C1C1E")); setStroke(dp(2f), Color.WHITE) }
        }
        cz.addView(cx, FrameLayout.LayoutParams(dp(64f), dp(64f), Gravity.CENTER))
        val clp = WindowManager.LayoutParams(dp(80f), dp(80f), overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(48f) }
        cz.visibility = View.GONE

        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var moved = false
        fun overClose(): Boolean {
            val dm = resources.displayMetrics
            val bx = lp.x + box / 2f; val by = lp.y + box / 2f
            val zx = dm.widthPixels / 2f; val zy = dm.heightPixels - dp(48f) - dp(40f).toFloat()
            return hypot(bx - zx, by - zy) < dp(90f)
        }
        f.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY; moved = false; img.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start() }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - tx; val dy = e.rawY - ty
                    if (!moved && !expanded && (abs(dx) > dp(8f) || abs(dy) > dp(8f))) { moved = true; cz.visibility = View.VISIBLE }
                    if (moved) {
                        lp.x = sx + dx.toInt(); lp.y = sy + dy.toInt()
                        runCatching { wm.updateViewLayout(f, lp) }
                        val o = overClose(); cx.scaleX = if (o) 1.25f else 1f; cx.scaleY = cx.scaleX
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    img.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    cz.visibility = View.GONE
                    if (!moved) { if (e.actionMasked == MotionEvent.ACTION_UP) { if (expanded) collapse(true) else expand(if (lastN > 0) lastId else "") } }
                    else if (overClose()) { prefs.edit().putBoolean("on", false).apply(); stopSelf() }
                    else snap()
                }
            }
            true
        }
        runCatching { wm.addView(cz, clp) }
        runCatching { wm.addView(f, lp) }
        bubble = f; closeZone = cz
        applyVisible()
    }

    private fun snap() {
        val f = bubble ?: return
        val dm = resources.displayMetrics
        val box = lp.width
        val target = if (lp.x + box / 2 < dm.widthPixels / 2) 0 else dm.widthPixels - box
        lp.y = lp.y.coerceIn(dp(24f), dm.heightPixels - box - dp(24f))
        val from = lp.x
        val anim = android.animation.ValueAnimator.ofInt(from, target).setDuration(220)
        anim.interpolator = OvershootInterpolator(1.2f)
        anim.addUpdateListener { lp.x = it.animatedValue as Int; runCatching { wm.updateViewLayout(f, lp) } }
        anim.start()
        prefs.edit().putInt("x", target).putInt("y", lp.y).apply()
    }

    // ---------- Fenêtre de discussion flottante (s'ouvre en touchant la bulle) ----------

    @SuppressLint("SetJavaScriptEnabled")
    private fun webView(): WebView {
        web?.let { return it }
        val w = WebView(this)
        w.setBackgroundColor(Color.WHITE)
        with(w.settings) {
            javaScriptEnabled = true; domStorageEnabled = true; databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false; allowFileAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW; setSupportZoom(false)
            userAgentString = "$userAgentString KorisApp/1.3 (Android natif) KorisBulle"
        }
        CookieManager.getInstance().setAcceptCookie(true)
        w.addJavascriptInterface(BulleJs(), "KorisBulle")
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.host == "koris-rdc.github.io" || (u.host ?: "").endsWith(".supabase.co")) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); collapse(true) } catch (_: Exception) { }
                return true
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                val ok = request.resources.filter {
                    (it == PermissionRequest.RESOURCE_AUDIO_CAPTURE && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) ||
                    (it == PermissionRequest.RESOURCE_VIDEO_CAPTURE && checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                }
                if (ok.isEmpty()) request.deny() else request.grant(ok.toTypedArray())
            }
        }
        web = w
        return w
    }

    /** Mini-messagerie de la bulle : n'a pas besoin de connexion, elle utilise la clé secrète de la bulle */
    private fun bulleUrl(id: String): String {
        val d = prefs.getString("d", "*") ?: "*"
        return "https://koris-rdc.github.io/bulle/?d=" + Uri.encode(d) + (if (id.isNotEmpty()) "&id=" + Uri.encode(id) else "") + "&v=" + System.currentTimeMillis() / 600000
    }

    inner class BulleJs {
        @android.webkit.JavascriptInterface fun key(): String = prefs.getString("key", "") ?: ""
    }

    private fun expand(id: String) {
        if (bubble == null) return
        if (expanded) { if (id.isNotEmpty()) web?.evaluateJavascript("window.bulleRefresh&&bulleRefresh('" + id.replace("'", "") + "')", null); return }
        expanded = true
        val dm = resources.displayMetrics
        val box = lp.width
        savedX = lp.x; savedY = lp.y
        val top = dp(28f)

        // Fond assombri : toucher en dehors referme la fenêtre
        val dv = View(this).apply { setBackgroundColor(Color.parseColor("#66000000")); setOnClickListener { collapse(true) } }
        val dlp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT)

        // Fenêtre de discussion
        val d = prefs.getString("d", "*") ?: "*"
        val w = webView()
        if (webD != d || w.url == null) { w.loadUrl(bulleUrl(id)); webD = d }
        else w.evaluateJavascript("window.bulleRefresh&&bulleRefresh('" + id.replace("'", "") + "')", null)
        val card = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) { val v = web; if (v != null && v.canGoBack()) v.goBack() else collapse(true) }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }
        card.background = GradientDrawable().apply { cornerRadius = dp(22f).toFloat(); setColor(Color.WHITE) }
        card.clipToOutline = true
        card.elevation = dp(12f).toFloat()
        (w.parent as? ViewGroup)?.removeView(w)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), 0, dp(6f), 0)
            setBackgroundColor(if (d == "d3") Color.parseColor("#F2E6B3") else if (d == "d2") Color.parseColor("#4B2E21") else Color.parseColor("#0C4029"))
        }
        val fg = if (d == "d3") Color.parseColor("#4B2E21") else if (d == "d2") Color.parseColor("#F2E6B3") else Color.WHITE
        bar.addView(TextView(this).apply { text = "💬 " + (prefs.getString("label", "Messagerie") ?: "Messagerie"); setTextColor(fg); textSize = 15f; typeface = Typeface.DEFAULT_BOLD; maxLines = 1 },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(TextView(this).apply { text = "↗ Appli"; setTextColor(fg); textSize = 13f; setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            setOnClickListener { collapse(true); startActivity(Intent(this@BubbleService, MainActivity::class.java).setData(Uri.parse(url(""))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) } })
        bar.addView(TextView(this).apply { text = "—"; setTextColor(fg); textSize = 20f; typeface = Typeface.DEFAULT_BOLD; setPadding(dp(12f), dp(4f), dp(12f), dp(8f)); setOnClickListener { collapse(true) } })
        col.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46f)))
        col.addView(w, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        card.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val plp = WindowManager.LayoutParams(dm.widthPixels - dp(16f), dm.heightPixels - (top + box + dp(6f)) - dp(12f), overlayType(),
            WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = top + box + dp(4f)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        runCatching { wm.addView(dv, dlp) }
        runCatching { wm.addView(card, plp) }
        dim = dv; panel = card
        card.alpha = 0f; card.translationY = -dp(20f).toFloat()
        card.animate().alpha(1f).translationY(0f).setDuration(180).start()

        // La bulle se place en haut à droite, au-dessus de la fenêtre
        bubble?.let { b ->
            runCatching { wm.removeView(b) }
            lp.x = dm.widthPixels - box - dp(6f); lp.y = top
            runCatching { wm.addView(b, lp) }
        }
        w.requestFocus()
    }

    private fun collapse(animate: Boolean) {
        if (!expanded) return
        expanded = false
        val p = panel; val dv = dim
        panel = null; dim = null
        val remove = {
            p?.let { (web?.parent as? ViewGroup)?.removeView(web); runCatching { wm.removeView(it) } }
            dv?.let { runCatching { wm.removeView(it) } }
        }
        if (animate && p != null) p.animate().alpha(0f).translationY(-dp(16f).toFloat()).setDuration(140).withEndAction { remove() }.start() else remove()
        bubble?.let { b -> lp.x = savedX; lp.y = savedY; runCatching { wm.updateViewLayout(b, lp) } }
    }

    fun applyVisible() { if (appVisible) collapse(false); bubble?.visibility = if (appVisible) View.GONE else View.VISIBLE }

    private fun url(id: String): String {
        val d = prefs.getString("d", "*") ?: "*"
        return "https://koris-rdc.github.io/?inbox" + (if (id.isNotEmpty()) "=$id" else "") + "&d=" + Uri.encode(d)
    }

    private fun openIntent(id: String): PendingIntent {
        val i = Intent(this, BubbleService::class.java).setAction("expand").putExtra("id", id)
        val fl = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(this, id.hashCode(), i, fl) else PendingIntent.getService(this, id.hashCode(), i, fl)
    }

    private val poll: Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            val key = prefs.getString("key", "") ?: ""
            val d = prefs.getString("d", "*") ?: "*"
            Thread {
                try {
                    val c = URL(FUNC).openConnection() as HttpURLConnection
                    c.requestMethod = "POST"; c.connectTimeout = 10000; c.readTimeout = 10000; c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(JSONObject().put("action", "bubble").put("key", key).put("d", d).toString().toByteArray()) }
                    if (c.responseCode == 200) {
                        val j = JSONObject(c.inputStream.bufferedReader().readText())
                        main.post { update(j.optInt("n"), j.optString("id"), j.optString("name"), j.optString("text"), j.optLong("at")) }
                    }
                    c.disconnect()
                } catch (_: Exception) { }
            }.start()
            main.postDelayed(this, if (appVisible) 30000L else 15000L)
        }
    }

    private fun update(n: Int, id: String, name: String, text: String, at: Long) {
        val b = badge ?: return
        b.text = if (n > 99) "99+" else n.toString()
        b.visibility = if (n > 0) View.VISIBLE else View.GONE
        val isNew = lastN >= 0 && n > 0 && at > lastAt
        lastN = n; lastId = id; if (at > lastAt) lastAt = at
        if (isNew && !appVisible) {
            bubble?.getChildAt(0)?.let { v -> v.animate().scaleX(1.18f).scaleY(1.18f).setDuration(140).withEndAction { v.animate().scaleX(1f).scaleY(1f).setInterpolator(OvershootInterpolator(2f)).setDuration(260).start() }.start() }
            buzz()
            notifyMsg(id, name, text)
        }
    }

    private fun buzz() {
        try {
            val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE)) else @Suppress("DEPRECATION") v.vibrate(60)
        } catch (_: Exception) { }
    }

    private fun notifyMsg(id: String, name: String, text: String) {
        try {
            val n: Notification = NotificationCompat.Builder(this, CH_MSG)
                .setSmallIcon(R.drawable.ic_stat_bulle)
                .setContentTitle("💬 " + (name.ifEmpty { "Client" }))
                .setContentText(text.ifEmpty { "Nouveau message" })
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setContentIntent(openIntent(id))
                .build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(1000 + (id.hashCode() and 0xffff), n)
        } catch (_: Exception) { }
    }
}
