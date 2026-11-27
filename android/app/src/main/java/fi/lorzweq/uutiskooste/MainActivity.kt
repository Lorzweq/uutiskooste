package fi.lorzweq.uutiskooste

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Pääikkuna: näyttää Uutiskoosteen (tekstitv-sivut). Uutislinkit avataan
 * ArticleActivityssä, joka estää seurannan. Muihin sovelluksiin ei hypätä.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private val homeHost: String by lazy { Uri.parse(BuildConfig.HOME_URL).host ?: "" }
    private val homePath: String by lazy { Uri.parse(BuildConfig.HOME_URL).path ?: "/" }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        web.fitsSystemWindows = true
        // Tunniste kertoo sivulle, että se pyörii sovelluksessa (näkyy vain omalle sivulle)
        Privacy.harden(web, Privacy.genericUserAgent(this) + " UutiskoosteApp")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == homeHost) return false // oma sivu: ladataan tässä
                // GitHub Pages voi ohjata omaan domainiin (esim. lorzweq.dev/uutiskooste/)
                if (request.isForMainFrame && request.isRedirect && (url.path ?: "").startsWith(homePath)) return false
                if (url.scheme == "http" || url.scheme == "https") {
                    startActivity(
                        Intent(this@MainActivity, ArticleActivity::class.java)
                            .putExtra(ArticleActivity.EXTRA_URL, url.toString())
                    )
                }
                return true // intent:, tel:, market: jne. estetään
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    view.loadDataWithBaseURL(
                        null,
                        OFFLINE_HTML.replace("HOME", BuildConfig.HOME_URL),
                        "text/html", "utf-8", null
                    )
                }
            }
        }
        // Silta sivulle 999: "pyyhi nyt" -nappi ja viimeisimmän pyyhinnän aika
        web.addJavascriptInterface(Bridge(), "UutiskoosteApp")
        setContentView(web)
        if (savedInstanceState == null) web.loadUrl(BuildConfig.HOME_URL) else web.restoreState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    inner class Bridge {
        @JavascriptInterface
        fun wipeNow(): String {
            Handler(Looper.getMainLooper()).post { Privacy.wipe(applicationContext) }
            return "ok"
        }

        @JavascriptInterface
        fun lastWipe(): String = Privacy.lastWipe
    }

    companion object {
        private const val OFFLINE_HTML = """<html><body style="background:#000;color:#fff;font-family:monospace;font-size:20px;padding:24px">
<p style="color:#ff0">EI YHTEYTTÄ</p><p>Tarkista nettiyhteys.</p>
<p><a style="color:#0ff" href="HOME">[ Yritä uudelleen ]</a></p></body></html>"""
    }
}
