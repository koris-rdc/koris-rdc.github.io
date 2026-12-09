package cd.koris.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/**
 * Koris — application Android native.
 * - Affiche koris-rdc.github.io dans une vue web intégrée (pas Chrome).
 * - Captures d'écran et enregistrement d'écran bloqués (FLAG_SECURE).
 * - Photos / vidéos, micro (vocaux), caméra (appels vidéo) et position autorisés à la demande.
 */
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermission: PermissionRequest? = null
    private var pendingGeo: Pair<String, GeolocationPermissions.Callback>? = null

    private val home = "https://koris-rdc.github.io/"
    private val inside = setOf("koris-rdc.github.io")

    private val pickFiles = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val cb = fileCallback ?: return@registerForActivityResult
        fileCallback = null
        cb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data)
            ?: if (res.resultCode == Activity.RESULT_OK && res.data?.clipData != null) {
                val c = res.data!!.clipData!!
                Array(c.itemCount) { c.getItemAt(it).uri }
            } else null)
    }

    private val askMedia = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        val req = pendingPermission ?: return@registerForActivityResult
        pendingPermission = null
        val ok = req.resources.filter {
            (it == PermissionRequest.RESOURCE_AUDIO_CAPTURE && granted(Manifest.permission.RECORD_AUDIO)) ||
            (it == PermissionRequest.RESOURCE_VIDEO_CAPTURE && granted(Manifest.permission.CAMERA))
        }
        if (ok.isEmpty()) req.deny() else req.grant(ok.toTypedArray())
    }

    private val askGeo = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        val (origin, cb) = pendingGeo ?: return@registerForActivityResult
        pendingGeo = null
        cb.invoke(origin, r.values.any { it }, false)
    }

    private val askNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }
    private var bubbleWaitPerm = false

    /** Pont entre la page Koris et l'appli : bulle flottante de la messagerie */
    inner class Native {
        @JavascriptInterface fun version(): String = "1.1"
        @JavascriptInterface fun bubbleState(): String {
            val p = getSharedPreferences(BubbleService.PREFS, MODE_PRIVATE)
            return org.json.JSONObject().put("on", p.getBoolean("on", false)).put("d", p.getString("d", "*"))
                .put("label", p.getString("label", "")).put("overlay", Settings.canDrawOverlays(this@MainActivity)).toString()
        }
        @JavascriptInterface fun bubbleOn(d: String, key: String, label: String): String {
            if (key.length < 24) return "key"
            getSharedPreferences(BubbleService.PREFS, MODE_PRIVATE).edit()
                .putBoolean("on", true).putString("d", d).putString("key", key).putString("label", label).apply()
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
                if (Settings.canDrawOverlays(this@MainActivity)) { BubbleService.stop(this@MainActivity); BubbleService.start(this@MainActivity) }
                else {
                    bubbleWaitPerm = true
                    try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } catch (_: Exception) { }
                }
            }
            return if (Settings.canDrawOverlays(this@MainActivity)) "ok" else "perm"
        }
        @JavascriptInterface fun bubbleOff() {
            getSharedPreferences(BubbleService.PREFS, MODE_PRIVATE).edit().putBoolean("on", false).apply()
            runOnUiThread { BubbleService.stop(this@MainActivity) }
        }
    }

    override fun onResume() {
        super.onResume()
        BubbleService.appVisible = true
        BubbleService.refresh()
        val p = getSharedPreferences(BubbleService.PREFS, MODE_PRIVATE)
        if (p.getBoolean("on", false) && Settings.canDrawOverlays(this)) { try { BubbleService.start(this) } catch (_: Exception) { } }
        if (bubbleWaitPerm) { bubbleWaitPerm = false; if (::web.isInitialized) web.evaluateJavascript("window.korisBubbleChanged&&korisBubbleChanged()", null) }
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Bloque les captures d'écran et l'enregistrement d'écran dans toute l'application
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#051910"))
        setContentView(web)

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            setGeolocationEnabled(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(false)
            userAgentString = "$userAgentString KorisApp/1.1 (Android natif)"
        }
        web.addJavascriptInterface(Native(), "KorisNative")
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if ((u.scheme == "https" || u.scheme == "http") && u.host in inside) return false
                if (u.scheme == "https" && (u.host ?: "").endsWith(".supabase.co")) return false
                openOutside(u)
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) showOffline()
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    val i = params.createIntent()
                    if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    pickFiles.launch(Intent.createChooser(i, "Choisir"))
                    true
                } catch (e: ActivityNotFoundException) {
                    fileCallback = null
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val need = mutableListOf<String>()
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources && !granted(Manifest.permission.RECORD_AUDIO)) need += Manifest.permission.RECORD_AUDIO
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in request.resources && !granted(Manifest.permission.CAMERA)) need += Manifest.permission.CAMERA
                    if (need.isEmpty()) {
                        val ok = request.resources.filter { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE || it == PermissionRequest.RESOURCE_VIDEO_CAPTURE }
                        if (ok.isEmpty()) request.deny() else request.grant(ok.toTypedArray())
                    } else {
                        pendingPermission = request
                        askMedia.launch(need.toTypedArray())
                    }
                }
            }

            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                if (granted(Manifest.permission.ACCESS_COARSE_LOCATION) || granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
                    callback.invoke(origin, true, false)
                } else {
                    pendingGeo = origin to callback
                    askGeo.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
                }
            }
        }

        // Téléchargements (ex. ancienne appli) : ouverts dans le navigateur
        web.setDownloadListener { url, _, _, _, _ -> openOutside(Uri.parse(url)) }

        // Bouton retour : page précédente de Koris, puis sortie de l'appli
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        else web.loadUrl(startUrl(intent))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val d = intent.data
        if (d != null && d.host in inside) web.loadUrl(d.toString())
    }

    private fun startUrl(i: Intent?): String {
        val d = i?.data
        return if (d != null && d.scheme == "https" && d.host in inside) d.toString() else home
    }

    private fun openOutside(u: Uri) {
        try {
            val i = if (u.scheme == "intent") Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, u)
            i.addCategory(Intent.CATEGORY_BROWSABLE)
            startActivity(i)
        } catch (_: Exception) { }
    }

    private fun showOffline() {
        val html = """
            <html><head><meta name="viewport" content="width=device-width,initial-scale=1"></head>
            <body style="margin:0;height:100vh;display:flex;flex-direction:column;align-items:center;justify-content:center;background:#051910;color:#EAF6EF;font-family:sans-serif;text-align:center;padding:24px;box-sizing:border-box">
            <div style="font-size:54px">📶</div><h2 style="margin:14px 0 6px">Pas de connexion</h2>
            <p style="color:#A5DABE;margin:0 0 22px">Vérifie ta connexion internet, puis réessaie.</p>
            <a href="$home" style="background:linear-gradient(135deg,#3F9764,#146640);color:#fff;text-decoration:none;padding:14px 28px;border-radius:999px;font-weight:bold">Réessayer</a>
            </body></html>""".trimIndent()
        web.loadDataWithBaseURL(home, html, "text/html", "utf-8", null)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        BubbleService.appVisible = false
        BubbleService.refresh()
        CookieManager.getInstance().flush()
    }
}
