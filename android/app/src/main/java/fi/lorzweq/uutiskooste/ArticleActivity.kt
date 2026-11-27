package fi.lorzweq.uutiskooste

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.WebStorage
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
    private val blockedHosts = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    private var cookiesBefore = 0
    @Volatile private var storageBefore = false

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
        val back = teletextText("◀ SULJE", Color.YELLOW).apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener { finish() }
        }
        info = teletextText("", Color.GREEN).apply {
            gravity = Gravity.END
            setPadding(dp(8), dp(12), dp(14), dp(12))
            setOnClickListener { showDetails() }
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
                    request.url.host?.let { blockedHosts.add(it) }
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

        // Diagnostiikka: onko tälle sivulle jäänyt vanhoja evästeitä tai tallennuksia?
        cookiesBefore = CookieManager.getInstance().getCookie(url)
            ?.split(";")?.count { it.isNotBlank() } ?: 0
        val host = android.net.Uri.parse(url).host ?: ""
        WebStorage.getInstance().getOrigins { origins ->
            // Lasketaan vain origin, jolla on oikeasti dataa (tyhjät merkinnät eivät ole vanhaa dataa)
            storageBefore = (origins as? Map<*, *>)?.entries?.any { (k, v) ->
                k.toString().contains(host) && ((v as? WebStorage.Origin)?.usage ?: 0L) > 0L
            } == true
            runOnUiThread { updateInfo() }
        }
        updateInfo()
        web.loadUrl(url)
    }

    private fun updateInfo() {
        val clean = cookiesBefore == 0 && !storageBefore
        val testing = Privacy.testAllowAll || Privacy.testAllowed.isNotEmpty()
        info.setTextColor(if (testing) Color.YELLOW else if (clean) Color.GREEN else Color.RED)
        info.text = (if (testing) "TESTI" else if (clean) "PUHDAS" else "VANHAA DATAA") + " · ESTETTY $blockedCount ⓘ"
    }

    /** Lataa sivun uudelleen puhtaalta pöydältä (evästeet ja tallennukset pyyhitty). */
    private fun reloadClean() {
        blockedCount = 0
        blockedHosts.clear()
        cookiesBefore = 0
        storageBefore = false
        Privacy.wipe(applicationContext)
        web.clearCache(true)
        updateInfo()
        info.postDelayed({ web.reload() }, 700)
    }

    private fun showDetails() {
        val hosts = synchronized(blockedHosts) { blockedHosts.toList() }
        val msg = buildString {
            append("Ennen avausta tälle sivulle oli:\n")
            append("  evästeitä: $cookiesBefore\n")
            append("  sivuston tallennuksia: ${if (storageBefore) "kyllä" else "ei"}\n\n")
            append("Evästeet pyyhitty viimeksi: ${Privacy.lastWipe}\n\n")
            append("Estetyt seurantapalvelimet (${hosts.size}):\n")
            hosts.forEach { append("  $it\n") }
        }
        val b = AlertDialog.Builder(this).setTitle("Yksityisyys").setMessage(
            when {
                Privacy.testAllowAll -> msg + "\nTESTI: KAIKKI ESTOT POIS PÄÄLTÄ\n"
                Privacy.testAllowed.isNotEmpty() -> msg + "\nTESTI, sallittu väliaikaisesti:\n" + Privacy.testAllowed.joinToString("\n") { "  $it" }
                else -> msg
            }
        ).setPositiveButton("OK", null)
        b.setNeutralButton("Testaa…") { _, _ -> pickTest(hosts) }
        if (Privacy.testAllowAll || Privacy.testAllowed.isNotEmpty()) b.setNegativeButton("Palauta esto") { _, _ ->
            Privacy.testAllowed.clear()
            Privacy.testAllowAll = false
            reloadClean()
        }
        b.show()
    }

    private fun pickTest(hosts: List<String>) {
        val options = listOf("KAIKKI ESTOT POIS (yksi lataus)") + hosts
        AlertDialog.Builder(this)
            .setTitle("Testaa väliaikaisesti")
            .setItems(options.toTypedArray()) { _, i ->
                if (i == 0) Privacy.testAllowAll = true else Privacy.testAllowed.add(hosts[i - 1].lowercase())
                reloadClean()
            }
            .setNegativeButton("Peruuta", null)
            .show()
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
            web.clearCache(true)
            web.destroy()
        }
        // Jutun sulkeminen pyyhkii kaiken: evästeet, sivuston tallennukset ja välimuistin
        if (isFinishing) Privacy.wipe(applicationContext)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "url"
    }
}
