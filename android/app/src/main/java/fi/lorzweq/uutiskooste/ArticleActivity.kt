package fi.lorzweq.uutiskooste

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import java.io.ByteArrayInputStream

/**
 * Yksityinen ikkuna uutisjutulle.
 *  - seurantaskriptit ja mainosverkot estetään (estolista)
 *  - kolmansien osapuolten evästeet estetty
 *  - sijainti, kamera, mikrofoni ja ponnahdusikkunat estetty
 *  - muihin sovelluksiin hyppäävät linkit estetty
 *  - evästeet pyyhitään, kun sovelluksesta poistutaan (App.kt)
 */
class ArticleActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var info: TextView
    @Volatile private var blockedCount = 0

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL)
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
            gravity = Gravity.CENTER_VERTICAL
        }
        val back = teletextText("◀ TAKAISIN", Color.YELLOW).apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener { finish() }
        }
        info = teletextText("", Color.GREEN).apply {
            gravity = Gravity.END
            setPadding(dp(8), dp(12), dp(14), dp(12))
        }
        bar.addView(back)
        bar.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        web = WebView(this)
        Privacy.harden(web, Privacy.genericUserAgent(this))
        web.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                callback.invoke(origin, false, false)
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                request.deny()
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (!request.isForMainFrame && Privacy.isBlocked(request.url.host)) {
                    blockedCount++
                    runOnUiThread { updateInfo() }
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme
                return !(scheme == "http" || scheme == "https") // muut (intent:, market:, tel:) estetään
            }
        }

        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        updateInfo()
        web.loadUrl(url)
    }

    private fun updateInfo() {
        info.text = if (blockedCount == 0) "SEURANTA ESTETTY" else "ESTETTY $blockedCount"
    }

    private fun teletextText(text: String, color: Int) = TextView(this).apply {
        this.text = text
        setTextColor(color)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::web.isInitialized && web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        if (this::web.isInitialized) {
            web.stopLoading()
            web.clearHistory()
            web.destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "url"
    }
}
