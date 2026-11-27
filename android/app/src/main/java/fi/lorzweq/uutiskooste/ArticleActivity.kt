package fi.lorzweq.uutiskooste

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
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
import android.widget.ScrollView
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
    private val allowedHosts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var pageUrl = ""
    private var userAgent = ""
    private var cookiesBefore = 0
    @Volatile private var storageBefore = false
    @Volatile private var storageBeforeBytes = 0L
    @Volatile private var wipedBeforeLoad = false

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
        userAgent = Privacy.genericUserAgent(this)
        pageUrl = url
        Privacy.harden(web, userAgent)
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
                request.url.host?.let { h -> allowedHosts.merge(h, 1) { a, b -> a + b } }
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
        // Tarkistus tehdään KOKONAAN ennen latausta, jotta sivun juuri luomia tietoja ei lasketa vanhoiksi.
        cookiesBefore = CookieManager.getInstance().getCookie(url)
            ?.split(";")?.count { it.isNotBlank() } ?: 0
        val host = android.net.Uri.parse(url).host ?: ""
        updateInfo()
        WebStorage.getInstance().getOrigins { origins ->
            storageBeforeBytes = (origins as? Map<*, *>)?.entries
                ?.filter { (k, _) -> k.toString().contains(host) }
                ?.sumOf { (_, v) -> (v as? WebStorage.Origin)?.usage ?: 0L } ?: 0L
            storageBefore = storageBeforeBytes > 0L
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                updateInfo()
                if (cookiesBefore > 0 || storageBefore) {
                    // Vanhaa dataa löytyi: pyyhitään se ennen kuin sivu ehtii nähdä sen
                    wipedBeforeLoad = true
                    Privacy.wipe(applicationContext) {
                        if (!isFinishing && !isDestroyed) { updateInfo(); web.loadUrl(url) }
                    }
                } else {
                    web.loadUrl(url)
                }
            }
        }
    }

    private fun updateInfo() {
        val clean = (cookiesBefore == 0 && !storageBefore) || wipedBeforeLoad
        val testing = Privacy.testAllowAll || Privacy.testAllowed.isNotEmpty()
        info.setTextColor(if (testing) Color.YELLOW else if (clean) Color.GREEN else Color.RED)
        info.text = (if (testing) "TESTI" else if (clean) "PUHDAS" else "VANHAA DATAA") + " · ESTETTY $blockedCount ⓘ"
    }

    /** Lataa sivun uudelleen puhtaalta pöydältä (evästeet ja tallennukset pyyhitty). */
    private fun reloadClean() {
        blockedCount = 0
        blockedHosts.clear()
        allowedHosts.clear()
        cookiesBefore = 0
        storageBefore = false
        storageBeforeBytes = 0L
        wipedBeforeLoad = false
        Privacy.wipe(applicationContext)
        web.clearCache(true)
        updateInfo()
        info.postDelayed({ web.reload() }, 700)
    }

    private fun showDetails() {
        val current = web.url ?: pageUrl
        val siteHost = android.net.Uri.parse(current).host ?: ""
        WebStorage.getInstance().getOrigins { origins ->
            val storageBytes = (origins as? Map<*, *>)?.entries
                ?.filter { (k, _) -> k.toString().contains(siteHost) }
                ?.sumOf { (_, v) -> (v as? WebStorage.Origin)?.usage ?: 0L } ?: 0L
            runOnUiThread { showReport(current, siteHost, storageBytes) }
        }
    }

    private fun showReport(current: String, siteHost: String, storageBytes: Long) {
        val cookieNames = (CookieManager.getInstance().getCookie(current) ?: "")
            .split(";").map { it.substringBefore("=").trim() }.filter { it.isNotEmpty() }
        val blocked = synchronized(blockedHosts) { blockedHosts.toList() }
        val allowed = allowedHosts.entries.sortedByDescending { it.value }
        val (trackersAllowed, normal) = allowed.partition { Privacy.isTracker(it.key) }
        val testing = Privacy.testAllowAll || Privacy.testAllowed.isNotEmpty()
        val clean = cookiesBefore == 0 && !storageBefore

        fun bytes(b: Long) = if (b < 1024) "$b tavua" else "${b / 1024} kt"

        val YEL = Color.YELLOW
        val CYA = Color.CYAN
        val GRN = Color.GREEN
        val RED = Color.rgb(255, 64, 64)
        val WHT = Color.WHITE
        val DIM = Color.rgb(140, 140, 140)
        val t = SpannableStringBuilder()
        fun add(text: String, color: Int, bold: Boolean = false, size: Float = 1f) {
            val start = t.length
            t.append(text)
            t.setSpan(ForegroundColorSpan(color), start, t.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (bold) t.setSpan(StyleSpan(Typeface.BOLD), start, t.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (size != 1f) t.setSpan(RelativeSizeSpan(size), start, t.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        fun head(text: String, color: Int = YEL) { add("\n$text\n", color, bold = true) }
        val trackingWords = listOf("mainos", "tunniste", "tallennus", "seuranta", "Analytics", "profiili")

        // Tila
        when {
            testing -> add("TESTI: SUOJAUS OSITTAIN POIS\n", YEL, true, 1.1f)
            clean -> add("PUHDAS: EI VANHOJA EVÄSTEITÄ\n", GRN, true, 1.1f)
            wipedBeforeLoad -> add("PUHDAS: VANHA DATA PYYHITTIIN\nENNEN AVAUSTA\n", GRN, true, 1.1f)
            else -> add("VANHAA DATAA LÖYTYI\n", RED, true, 1.1f)
        }

        head("MITÄ ${siteHost.uppercase()} SAI")
        add("IP-osoite        ", WHT); add("näkyy aina\n", DIM)
        add("Selain           ", WHT); add("Android-Chrome, ei mallia\n", GRN)
        add("Kieli            ", WHT); add(java.util.Locale.getDefault().toLanguageTag() + "\n", DIM)
        add("Tallennus        ", WHT); add(bytes(storageBytes) + "\n", DIM)

        head("EVÄSTEET (${cookieNames.size})")
        if (cookieNames.isEmpty()) add("ei evästeitä\n", GRN)
        cookieNames.take(40).forEach { name ->
            val info = Privacy.explainCookie(name)
            val tracking = trackingWords.any { info.contains(it, ignoreCase = true) }
            add(name + "\n", CYA)
            add("  → $info\n", if (tracking) RED else DIM)
        }

        if (trackersAllowed.isNotEmpty()) {
            head("⚠ SEURANTA PÄÄSI LÄPI (${trackersAllowed.size})", RED)
            trackersAllowed.forEach { add("✗ ${it.key}  ×${it.value}\n", RED) }
        }

        head("ESTETTY SEURANTA (${blocked.size})", GRN)
        add("estolistalla ${"%,d".format(Privacy.blocklistSize()).replace(',', ' ')} palvelinta\n", DIM)
        if (blocked.isEmpty()) add(if (testing) "esto pois päältä testissä\n" else "ei seurantayrityksiä\n", DIM)
        blocked.forEach { add("✓ $it\n", GRN) }

        head("SISÄLTÖPALVELIMET (${normal.size})", WHT)
        add("kuvat, fontit, videot. Kolmansien\nosapuolten evästeet estetty.\n", DIM)
        normal.take(30).forEach { add("  ${it.key}  ×${it.value}\n", DIM) }
        if (normal.size > 30) add("  … ja ${normal.size - 30} muuta\n", DIM)

        head("EI EVÄSTEKYSELYÄ?")
        add("Osalla sivuista kysely latautuu\nmainos- ja seurantaohjelmien mukana.\nKun ne estetään, kysely voi jäädä\ntulematta. Mitään ei ole hyväksytty\npuolestasi, eikä sivu saa tietojasi.\n", WHT)
        add("Jos kysely tulee, voit painaa\nHyväksy huoletta.\n", GRN)

        head("ENNEN AVAUSTA")
        add("Evästeitä        ", WHT); add("$cookiesBefore\n", if (cookiesBefore == 0) GRN else YEL)
        add("Tallennusta      ", WHT); add(bytes(storageBeforeBytes) + "\n", if (storageBeforeBytes == 0L) GRN else YEL)
        if (wipedBeforeLoad) add("Pyyhittiin ennen kuin sivu latautui:\nsivu ei nähnyt näitä.\n", GRN)

        head("KUN SULJET JUTUN")
        add("Kaikki evästeet ja tallennukset\npyyhitään.\n", WHT)
        add("Viimeksi: ${Privacy.lastWipe}\n", DIM)

        // Tekstitv-tyylinen koko näytön sivu
        val dlg = Dialog(this, android.R.style.Theme_Black_NoTitleBar)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
            setPadding(dp(14), dp(10), dp(14), 0)
        }
        val banner = teletextText("YKSITYISYYS", YEL).apply {
            setBackgroundColor(Color.rgb(0, 0, 224))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val body = teletextText("", WHT).apply {
            text = t
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(0f, 1.15f)
            setPadding(0, dp(6), 0, dp(12))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(body) }
        val keys = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
        }
        fun key(label: String, color: Int, action: () -> Unit) {
            val k = teletextText(label, color).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(14), 0, dp(14))
                setOnClickListener { dlg.dismiss(); action() }
            }
            keys.addView(k, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        key("TESTAA", RED) { pickTest(blocked) }
        if (testing) key("PALAUTA", GRN) {
            Privacy.testAllowed.clear()
            Privacy.testAllowAll = false
            reloadClean()
        }
        key("SULJE", YEL) {}

        root.addView(banner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(keys, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dlg.setContentView(root)
        dlg.show()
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
