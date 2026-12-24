package com.midori.acdashboard

import android.annotation.SuppressLint
import android.app.Activity
import android.os.*
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.*
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var store: SecureStore
    private lateinit var client: AciClient
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var resumed = false
    @Volatile private var polling = false

    private val poll = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            if (store.get("token") == null) return js("showLogin('')")
            if (polling || worker.isShutdown) return
            polling = true
            worker.execute {
                try {
                    js("render(${client.fetch()})")
                } catch (e: Exception) {
                    js("failed(${JSONObject.quote(e.message ?: "No connection")})")
                } finally {
                    polling = false
                    handler.removeCallbacks(this)
                    if (resumed && !isFinishing) handler.postDelayed(this, 10000)
                }
            }
        }
    }

    private fun js(code: String) = runOnUiThread {
        if (!isFinishing && !isDestroyed) web.evaluateJavascript(code, null)
    }

    private fun histFile(): File = File(filesDir, "history.json")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = SecureStore(this)
        client = AciClient(store)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(Bridge(), "App")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView?, url: String?) { poll.run() }
                override fun shouldOverrideUrlLoading(v: WebView?, r: WebResourceRequest?) = true
            }
        }
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    inner class Bridge {
        @JavascriptInterface fun login(email: String, password: String) {
            if (worker.isShutdown) return
            worker.execute {
                try {
                    client.login(email.trim(), password)
                    js("hideLogin()")
                    poll.run()
                } catch (e: Exception) {
                    js("showLogin(${JSONObject.quote(e.message ?: "Could not sign in")})")
                }
            }
        }

        @JavascriptInterface fun logout() {
            handler.removeCallbacks(poll)
            store.clear()
            runCatching { histFile().delete() }
            js("showLogin('')")
        }

        @JavascriptInterface fun loadHistory(): String =
            runCatching { histFile().takeIf { it.exists() }?.readText() ?: "{}" }.getOrDefault("{}")

        @JavascriptInterface fun saveHistory(json: String) {
            if (worker.isShutdown) return
            worker.execute { runCatching { histFile().writeText(json) } }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (web.progress == 100) poll.run()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        handler.removeCallbacks(poll)
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        worker.shutdownNow()
        web.destroy()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(focus: Boolean) {
        super.onWindowFocusChanged(focus)
        if (!focus) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.apply {
                hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        }
    }
}
