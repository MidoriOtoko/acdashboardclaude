package com.midori.acdashboard

import android.annotation.SuppressLint
import android.app.Activity
import android.os.*
import android.view.View
import android.view.WindowManager
import android.webkit.*
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var store: SecureStore
    private lateinit var client: AciClient
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    // One worker thread, and the next poll is queued only after this one ends.
    private val poll = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            if (store.get("token") == null) return js("showLogin('')")
            worker.execute {
                try { js("render(${client.fetch()})") }
                catch (e: Exception) { js("failed(${JSONObject.quote(e.message ?: "No connection")})") }
                handler.removeCallbacks(this)
                if (resumed) handler.postDelayed(this, 10000)
            }
        }
    }
    @Volatile private var resumed = false

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = SecureStore(this); client = AciClient(store)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "App")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView?, url: String?) { poll.run() }
            override fun shouldOverrideUrlLoading(v: WebView?, r: WebResourceRequest?) = true
        }
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    inner class Bridge {
        @JavascriptInterface fun login(email: String, password: String) {
            worker.execute {
                try { client.login(email.trim(), password); runOnUiThread { js("hideLogin()"); poll.run() } }
                catch (e: Exception) { js("showLogin(${JSONObject.quote(e.message ?: "Could not sign in")})") }
            }
        }
        @JavascriptInterface fun logout() { store.clear(); js("showLogin('')") }
    }

    override fun onResume() { super.onResume(); resumed = true; if (web.progress == 100) poll.run() }
    override fun onPause() { super.onPause(); resumed = false; handler.removeCallbacks(poll) }

    override fun onWindowFocusChanged(focus: Boolean) {
        super.onWindowFocusChanged(focus)
        if (focus) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }
}
