package com.camdeck.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var videoLayer: FrameLayout
    private lateinit var ctl: CamController
    private lateinit var video: VideoManager
    private var boundNetwork: Network? = null
    private val prefs by lazy { getSharedPreferences("camdeck", Context.MODE_PRIVATE) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        goFullscreen()

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#0B0D10"))
        videoLayer = FrameLayout(this)
        root.addView(videoLayer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        web = WebView(this)
        web.setBackgroundColor(Color.TRANSPARENT)
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        ctl = CamController(
            emit = { s -> runOnUiThread { web.evaluateJavascript("window.camEvent&&window.camEvent($s)", null) } },
            persist = { cfg -> prefs.edit().putString("config", cfg.toString()).apply() }
        )
        video = VideoManager(this, videoLayer)
        ctl.load(loadConfig())
        video.load(ctl.cams.values)

        WebView.setWebContentsDebuggingEnabled(true)
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
        }
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "CamNative")
        web.loadUrl("file:///android_asset/index.html")

        bindToWifi()
    }

    private fun loadConfig(): JSONObject {
        prefs.getString("config", null)?.let { try { return JSONObject(it) } catch (_: Exception) { } }
        return JSONObject(assets.open("default-config.json").bufferedReader().use { it.readText() })
    }

    /** The cameras live on a Wi-Fi network with no internet. Android would normally send traffic
     *  over mobile data instead, so pin this app to the Wi-Fi network whether or not it has internet. */
    private fun bindToWifi() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.requestNetwork(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (boundNetwork == network) return
                    boundNetwork = network
                    cm.bindProcessToNetwork(network)
                    runOnUiThread { ctl.load(ctl.cfg); video.releaseAll(); video.load(ctl.cams.values); ctl.broadcast(true) }
                }
                override fun onLost(network: Network) {
                    if (boundNetwork == network) { boundNetwork = null; cm.bindProcessToNetwork(null) }
                }
            })
        } catch (_: Exception) { }
    }

    @Suppress("DEPRECATION")
    private fun goFullscreen() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) goFullscreen() }
    override fun onPause() { super.onPause(); video.pause() }
    override fun onResume() { super.onResume(); video.resume() }
    override fun onDestroy() { video.releaseAll(); web.destroy(); super.onDestroy() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("(function(){var d=document.getElementById('drawer');if(d&&d.classList.contains('open')){d.classList.remove('open');return 1}return 0})()") { r ->
            if (r != "1") finish()
        }
    }

    inner class Bridge {
        @JavascriptInterface fun getState(): String = ctl.stateJson(true)
        @JavascriptInterface fun getConfig(): String = ctl.cfg.toString()
        @JavascriptInterface fun saveConfig(s: String) {
            val j = try { JSONObject(s) } catch (e: Exception) { return }
            prefs.edit().putString("config", j.toString()).apply()
            runOnUiThread { ctl.load(j); video.load(ctl.cams.values); ctl.broadcast(true) }
        }
        @JavascriptInterface fun cmd(id: String, action: String, params: String): String =
            try { ctl.act(id, action, JSONObject(if (params.isBlank()) "{}" else params)) } catch (e: Exception) { "{\"error\":\"${e.javaClass.simpleName}\"}" }
        @JavascriptInterface fun setVideoRects(s: String) { runOnUiThread { video.layout(s) } }
    }
}
