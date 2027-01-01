package ai.bale.proxy

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.edit
import org.json.JSONTokener

/**
 * Logs in through Bale's current web client and captures the resulting
 * access_token inside the app. The token is never shown to the user,
 * logged, or sent anywhere except Bale's own signaling connection.
 */
class WebAuthActivity : BaseActivity() {

    private lateinit var webView: WebView
    private val handler = Handler(Looper.getMainLooper())
    private var finished = false

    private val poll = object : Runnable {
        override fun run() {
            if (finished) return
            cookieToken()?.let { complete(it); return }
            storageToken()
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        root.addView(TextView(this).apply {
            text = "با حساب بله وارد شو؛ بعد از ورود، خودکار برمی‌گردی داخل اپ."
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(56, 34, 83))
            setPadding(32, 28, 32, 28)
        })

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadsImagesAutomatically = true
            settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/138.0.0.0 Mobile Safari/537.36"
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean = !isBaleUrl(request.url)

                @Deprecated("Deprecated in Java")
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                    !isBaleUrl(Uri.parse(url))
            }
        }
        root.addView(webView)
        setContentView(root)

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.loadUrl("https://web.bale.ai/")
        handler.postDelayed(poll, 1_500)
    }

    private fun isBaleUrl(uri: Uri): Boolean {
        if (uri.scheme != "https") return false
        val host = uri.host?.lowercase() ?: return false
        return host == "bale.ai" || host.endsWith(".bale.ai")
    }

    private fun cookieToken(): String? {
        val manager = CookieManager.getInstance()
        for (url in listOf("https://web.bale.ai/", "https://bale.ai/")) {
            val cookies = manager.getCookie(url) ?: continue
            for (part in cookies.split(';')) {
                val item = part.trim()
                if (item.startsWith("access_token=")) {
                    val value = Uri.decode(item.substringAfter('=')).trim()
                    if (isPlausibleToken(value)) return value
                }
            }
        }
        return null
    }

    private fun storageToken() {
        if (!::webView.isInitialized) return
        val url = webView.url ?: return
        if (!isBaleUrl(Uri.parse(url))) return
        // Current Bale web builds may keep the token in web storage rather
        // than a cookie. Inspect only this Bale page, preferring token-like
        // keys, and return just the candidate token to native code.
        val script = """
            (function() {
              var stores = [window.localStorage, window.sessionStorage];
              var fallback = '';
              var jwt = /[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]{10,}/;
              for (var s = 0; s < stores.length; s++) {
                try {
                  for (var i = 0; i < stores[s].length; i++) {
                    var key = stores[s].key(i) || '';
                    var value = stores[s].getItem(key) || '';
                    var match = value.match(jwt);
                    if (!match) continue;
                    if (/access[_-]?token/i.test(key)) return match[0];
                    if (!fallback && /token|auth|session/i.test(key)) fallback = match[0];
                  }
                } catch (e) {}
              }
              return fallback;
            })();
        """.trimIndent()
        webView.evaluateJavascript(script) { raw ->
            if (finished || raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
            val value = try {
                JSONTokener(raw).nextValue() as? String
            } catch (_: Exception) {
                null
            }?.trim().orEmpty()
            if (isPlausibleToken(value)) complete(value)
        }
    }

    private fun isPlausibleToken(value: String): Boolean =
        value.length >= 40 && !value.contains(' ') && value.count { it == '.' } >= 2

    private fun complete(token: String) {
        if (finished) return
        finished = true
        handler.removeCallbacks(poll)
        getSharedPreferences("config", MODE_PRIVATE).edit(commit = true) {
            putString("token", token)
        }
        // The app now owns the token in its private preferences; do not keep
        // a second logged-in copy in the WebView profile.
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        webView.clearCache(true)
        webView.clearHistory()
        Toast.makeText(this, "ورود بله انجام شد", Toast.LENGTH_SHORT).show()
        BaleConnection.connect(token)
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
        )
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}
