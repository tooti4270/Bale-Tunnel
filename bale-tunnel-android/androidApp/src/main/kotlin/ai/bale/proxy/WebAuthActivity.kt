package ai.bale.proxy

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.edit

/**
 * Logs in through Bale's current web client and captures the resulting
 * access_token inside the app. The token is never shown to the user,
 * logged, or sent anywhere except Bale's own signaling connection.
 *
 * Detection is deliberately redundant because Bale web builds have kept
 * the token in different places (cookie, localStorage, IndexedDB) and
 * not always as a plain JWT: cookies on every Bale host, web storage,
 * and IndexedDB are all scanned, and a visible return button lets the
 * user force a deep scan after logging in.
 */
class WebAuthActivity : BaseActivity() {

    private lateinit var webView: WebView
    private val handler = Handler(Looper.getMainLooper())
    private var finished = false
    private var pollCount = 0

    private val poll = object : Runnable {
        override fun run() {
            if (finished) return
            pollCount++
            if (scanCookies()) return
            // Deep IndexedDB scan every 5 seconds; storage scan every second.
            scanStorage(deep = pollCount % 5 == 0)
            handler.postDelayed(this, 1_000)
        }
    }

    /** Receives a candidate token found by the in-page scan script. */
    inner class TokenBridge {
        @JavascriptInterface
        fun onToken(token: String?) {
            val value = token?.trim().orEmpty()
            if (!isPlausibleToken(value)) return
            handler.post { complete(value) }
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
            text = "با حساب بله وارد شو؛ بعد از ورود، دکمهٔ پایین صفحه رو بزن تا برگردی داخل اپ."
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
            addJavascriptInterface(TokenBridge(), "BaleTokenBridge")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean = !isBaleUrl(request.url)

                @Deprecated("Deprecated in Java")
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                    !isBaleUrl(Uri.parse(url))

                override fun onPageFinished(view: WebView, url: String) {
                    if (!finished && isBaleUrl(Uri.parse(url))) {
                        if (!scanCookies()) scanStorage(deep = true)
                    }
                }
            }
        }
        root.addView(webView)

        // Always-visible manual return: forces a deep scan right now.
        root.addView(Button(this).apply {
            text = "ورود انجام شد؛ برگرد به اپ"
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(56, 34, 83))
            setPadding(32, 36, 32, 36)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener {
                if (finished) return@setOnClickListener
                if (scanCookies()) return@setOnClickListener
                scanStorage(deep = true)
                Toast.makeText(
                    this@WebAuthActivity,
                    "در حال بررسی ورود…",
                    Toast.LENGTH_SHORT,
                ).show()
                handler.postDelayed({
                    if (!finished) {
                        Toast.makeText(
                            this@WebAuthActivity,
                            "توکن هنوز پیدا نشد؛ مطمئن شو وارد حسابت شدی، چند ثانیه صبر کن و دوباره بزن.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }, 2_500)
            }
        })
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

    /** Returns true when a token was found and login completed. */
    private fun scanCookies(): Boolean {
        val manager = CookieManager.getInstance()
        val urls = listOf(
            "https://web.bale.ai/",
            "https://bale.ai/",
            "https://api.bale.ai/",
            "https://next-ws.bale.ai/",
            "https://ws.bale.ai/",
        )
        var fallback: String? = null
        for (url in urls) {
            val cookies = manager.getCookie(url) ?: continue
            for (part in cookies.split(';')) {
                val item = part.trim()
                val name = item.substringBefore('=').trim().lowercase()
                if (!name.contains("token")) continue
                val value = Uri.decode(item.substringAfter('=', "")).trim()
                if (!isPlausibleToken(value)) continue
                if (name == "access_token") {
                    complete(value)
                    return true
                }
                if (fallback == null) fallback = value
            }
        }
        if (fallback != null) {
            complete(fallback)
            return true
        }
        return false
    }

    private fun scanStorage(deep: Boolean) {
        if (!::webView.isInitialized) return
        val url = webView.url ?: return
        if (!isBaleUrl(Uri.parse(url))) return
        // Inspect only this Bale page. Candidates are reported through
        // BaleTokenBridge; nothing is logged or shown.
        val script = """
            (function() {
              var sent = false;
              function send(t) {
                if (sent || !t) return;
                sent = true;
                try { BaleTokenBridge.onToken(t); } catch (e) {}
              }
              function scanText(text, keyHint) {
                if (sent || !text) return;
                var m = text.match(/access[_-]?token["']?\s*[:=]\s*["']([^"'\s]{20,})["']/i);
                if (m) { send(m[1]); return; }
                var jwt = text.match(/[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{5,}/);
                if (jwt) { send(jwt[0]); return; }
                if (keyHint && /access[_-]?token/i.test(keyHint)) {
                  var v = text.trim().replace(/^["']|["']$/g, '');
                  if (v.length >= 20 && !/\s/.test(v)) send(v);
                }
              }
              try { scanText(document.cookie || '', 'access_token'); } catch (e) {}
              var stores = [];
              try { stores.push(window.localStorage); } catch (e) {}
              try { stores.push(window.sessionStorage); } catch (e) {}
              for (var s = 0; s < stores.length && !sent; s++) {
                try {
                  for (var i = 0; i < stores[s].length && !sent; i++) {
                    var key = stores[s].key(i) || '';
                    var value = stores[s].getItem(key) || '';
                    scanText(value, key);
                    if (!sent && /token|auth|session/i.test(key)) {
                      var v = value.trim().replace(/^["']|["']$/g, '');
                      if (v.length >= 30 && !/\s/.test(v)) send(v);
                    }
                  }
                } catch (e) {}
              }
              if (sent || !${if (deep) "true" else "false"}) return;
              // IndexedDB deep scan (async, reports via the bridge).
              try {
                if (!window.indexedDB || !indexedDB.databases) return;
                indexedDB.databases().then(function(dbs) {
                  (dbs || []).forEach(function(info) {
                    if (!info || !info.name) return;
                    var req = indexedDB.open(info.name);
                    req.onsuccess = function() {
                      try {
                        var db = req.result;
                        Array.prototype.forEach.call(db.objectStoreNames, function(storeName) {
                          try {
                            var tx = db.transaction(storeName, 'readonly');
                            var getAll = tx.objectStore(storeName).getAll();
                            getAll.onsuccess = function() {
                              try { scanText(JSON.stringify(getAll.result || ''), 'access_token'); } catch (e) {}
                            };
                          } catch (e) {}
                        });
                      } catch (e) {}
                    };
                  });
                }).catch(function() {});
              } catch (e) {}
            })();
        """.trimIndent()
        webView.evaluateJavascript(script, null)
    }

    private fun isPlausibleToken(value: String): Boolean =
        value.length >= 30 &&
            !value.contains(' ') &&
            value.all { it.isLetterOrDigit() || it in "._-~+/=" }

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
