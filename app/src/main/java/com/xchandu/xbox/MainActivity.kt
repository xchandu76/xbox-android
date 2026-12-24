package com.xchandu.xbox

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.view.WindowManager
import androidx.core.view.WindowCompat
import android.media.audiofx.LoudnessEnhancer
import android.os.Bundle
import android.view.View
import android.webkit.*
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.StatFs
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import android.util.Base64
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {
    private var lastExitBackMs = 0L
    private lateinit var webView: WebView
    private lateinit var fullscreenContainer: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null

    private val adHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "popads.net", "popcash.net",
        "adsterra.com", "propellerads.com", "exoclick.com", "juicyads.com",
        "onclickalgo.com", "highperformanceformat.com", "profitablegate.com",
        "histats.com", "mc.yandex.ru", "adnxs.com", "tsyndicate.com", "acscdn.com"
    )

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.setFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        window.navigationBarColor = Color.parseColor("#13161C")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        window.statusBarColor = Color.parseColor("#0F1115")
        window.navigationBarColor = Color.parseColor("#0F1115")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#0F1115"))
        root.fitsSystemWindows = true

        webView = WebView(this)
        fullscreenContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }

        root.addView(webView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        root.addView(fullscreenContainer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        setContentView(root)
        val splash = LinearLayout(this).apply {
            tag = "XBOX_SPLASH"
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0F1115"))
            addView(TextView(this@MainActivity).apply {
                text = "X"
                textSize = 76f
                setTextColor(Color.parseColor("#00E676"))
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
            })
            addView(TextView(this@MainActivity).apply {
                text = "XBOX"
                textSize = 20f
                letterSpacing = 0.35f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
            })
        }
        root.addView(splash, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        Handler(Looper.getMainLooper()).postDelayed({
            splash.animate().alpha(0f).setDuration(350).withEndAction {
                root.removeView(splash)
            }.start()
        }, 1200)

        webView.setBackgroundColor(Color.parseColor("#0F1115"))
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            allowContentAccess = true
            allowUniversalAccessFromFileURLs = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
        }

        android.webkit.CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.addJavascriptInterface(XboxBridge(), "XboxBridge")
        webView.addJavascriptInterface(XboxDownloader(this, webView), "XboxDL")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                request?.let { XboxDownloader.onIntercept(it.url.toString(), it.requestHeaders) }
                val url = request?.url?.toString()?.lowercase() ?: return null
                if (adHosts.any { url.contains(it) }) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream("".toByteArray()))
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return true
                val low = url.lowercase()
                if (adHosts.any { low.contains(it) }) return true
                if (url.startsWith("https://xbox.app") || url.startsWith("file:///") || url.contains("xbox-backend.onrender.com")) {
                    return false
                }
                if (!request.isForMainFrame && (low.startsWith("http://") || low.startsWith("https://"))) {
                    return false
                }
                return true // Block external pop-up redirects
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: android.webkit.WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                val req = request ?: return
                val u = req.url?.toString() ?: return
                val low = u.lowercase()
                if (!low.startsWith("http") || low.contains("xbox.app") || low.contains("127.0.0.1")) return
                if (adHosts.any { low.contains(it) }) return
                val dest = req.requestHeaders?.get("Sec-Fetch-Dest")?.lowercase() ?: ""
                val isFrameDoc = req.isForMainFrame || dest == "iframe" || dest == "document"
                if (!isFrameDoc) return
                val code = if (android.os.Build.VERSION.SDK_INT >= 23) error?.errorCode ?: -1 else -1
                val desc = if (android.os.Build.VERSION.SDK_INT >= 23) (error?.description?.toString() ?: "Blocked") else "Blocked"
                val safeDesc = desc.replace("'", "").replace("\"", "").take(60)
                view?.post {
                    view.evaluateJavascript("window._onEmbedNetErr && window._onEmbedNetErr($code, '$safeDesc');", null)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                fullscreenContainer.addView(view)
                fullscreenContainer.visibility = View.VISIBLE
                webView.visibility = View.GONE
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                hideSystemUI()
            }

            override fun onHideCustomView() {
                fullscreenContainer.removeAllViews()
                fullscreenContainer.visibility = View.GONE
                webView.visibility = View.VISIBLE
                customView = null
                customViewCallback?.onCustomViewHidden()
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                showSystemUI()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    webView.webChromeClient?.onHideCustomView()
                    return
                }
                webView.evaluateJavascript("window.handleAndroidBack ? window.handleAndroidBack() : 'exit'") { res ->
                    if (res != null && res.contains("exit")) {
                        val now = System.currentTimeMillis()
                        if (now - lastExitBackMs < 2000L) {
                            finish()
                        } else {
                            lastExitBackMs = now
                            Toast.makeText(this@MainActivity, "Press back again to exit", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        })

        val html = assets.open("index.html").bufferedReader().use { it.readText() }
        webView.loadDataWithBaseURL("https://xbox.app/", html, "text/html", "UTF-8", null)
    }

    private fun hideSystemUI() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        )
    }

    private fun showSystemUI() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
    }

    inner class XboxBridge {
        @JavascriptInterface
        fun fetchAsync(reqId: String, urlStr: String) {
            thread {
                try {
                    val c = URL(urlStr).openConnection() as HttpURLConnection
                    c.connectTimeout = 45000; c.readTimeout = 45000
                    val s = if (c.responseCode in 200..299) c.inputStream else c.errorStream
                    val b64 = Base64.encodeToString(s?.readBytes() ?: ByteArray(0), Base64.NO_WRAP)
                    runOnUiThread { webView.evaluateJavascript("window._apiCb('$reqId',true,'$b64')", null) }
                } catch (e: Exception) {
                    val m = (e.message ?: "Net error").replace("'", "")
                    runOnUiThread { webView.evaluateJavascript("window._apiCb('$reqId',false,'$m')", null) }
                }
            }
        }
        @JavascriptInterface
        fun setVolumeBoost(percent: Int) {
            runOnUiThread {
                try {
                    if (loudnessEnhancer == null) {
                        loudnessEnhancer = LoudnessEnhancer(0)
                    }
                    val gainMb = ((percent - 100).coerceIn(0, 150)) * 12
                    loudnessEnhancer?.setTargetGain(gainMb)
                    loudnessEnhancer?.enabled = gainMb > 0
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun setBrightness(level: Float) {
            runOnUiThread {
                val lp = window.attributes
                lp.screenBrightness = level.coerceIn(0.05f, 1.0f)
                window.attributes = lp
            }
        }

        @JavascriptInterface
        fun setLandscape(enable: Boolean) {
            runOnUiThread {
                requestedOrientation = if (enable) {
                    hideSystemUI()
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                } else {
                    showSystemUI()
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
            }
        }

        @JavascriptInterface
        fun startDownload(url: String, title: String) {
            runOnUiThread {
                try {
                    val req = DownloadManager.Request(Uri.parse(url))
                        .setTitle(title)
                        .setDescription("Downloading via Xbox")
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, title.replace(Regex("[^a-zA-Z0-9._-]"), "_") + ".mp4")
                    val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    dm.enqueue(req)
                    Toast.makeText(this@MainActivity, "Download started: $title", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Download error: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun openExternal(url: String) {
            runOnUiThread {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                catch (e: Exception) { Toast.makeText(this@MainActivity, "Cannot open link", Toast.LENGTH_SHORT).show() }
            }
        }

        @JavascriptInterface
        fun shareText(text: String) {
            runOnUiThread {
                val i = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                startActivity(Intent.createChooser(i, "Share via"))
            }
        }

        @JavascriptInterface
        fun requestStoragePerm(): Boolean {
            val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
            if (ContextCompat.checkSelfPermission(this@MainActivity, perm) == PackageManager.PERMISSION_GRANTED) return true
            runOnUiThread { ActivityCompat.requestPermissions(this@MainActivity, arrayOf(perm), 101) }
            return false
        }

        @JavascriptInterface
        fun getLocalVideos(): String {
            val res = JSONObject()
            val arr = JSONArray()
            try {
                val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val stat = StatFs(dlDir.path)
                val freeGb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024.0 * 1024.0 * 1024.0)
                res.put("free_gb", String.format("%.1f", freeGb))
                dlDir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { f ->
                    val n = f.name.lowercase()
                    if (f.isFile && (n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".webm"))) {
                        val o = JSONObject()
                        o.put("name", f.nameWithoutExtension)
                        o.put("url", "file://" + f.absolutePath)
                        o.put("size_mb", String.format("%.1f MB", f.length() / (1024.0 * 1024.0)))
                        arr.put(o)
                    }
                }
            } catch (e: Exception) {
                res.put("error", e.message ?: "err")
            }
            res.put("files", arr)
            return res.toString()
        }

        @JavascriptInterface
        fun toast(msg: String) {
            runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
        }
    }

    override fun onDestroy() {
        try { loudnessEnhancer?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
