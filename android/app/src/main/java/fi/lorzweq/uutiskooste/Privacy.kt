package fi.lorzweq.uutiskooste

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import java.util.concurrent.atomic.AtomicReference

/**
 * Kaikki yksityisyyteen liittyvä yhdessä paikassa:
 *  - seurantadomainien estolista (assets/blocklist.txt, ladataan käännöksen yhteydessä)
 *  - WebView-asetukset (ei kolmansien osapuolten evästeitä, ei sijaintia, geneerinen user agent)
 *  - pyyhintä: evästeet, sivustojen tallennustila, välimuisti ja luvat
 */
object Privacy {

    /**
     * Estolista tallennetaan 64-bittisinä tarkistesummina järjestettyyn taulukkoon:
     * noin 300 000 domainia vie vain ~2,5 Mt muistia, ja haku on binäärihaku.
     */
    private val blocked = AtomicReference(LongArray(0))

    private fun hash(s: String): Long {
        var x = -3750763034362895579L // FNV-1a 64 offset basis
        for (c in s) {
            x = x xor c.code.toLong()
            x *= 1099511628211L
        }
        return x
    }

    /** Ladataan taustasäikeessä sovelluksen käynnistyessä. */
    fun loadBlocklist(context: Context) {
        Thread {
            var arr = LongArray(400_000)
            var n = 0
            fun add(d: String) {
                if (n == arr.size) arr = arr.copyOf(arr.size * 2)
                arr[n++] = hash(d)
            }
            try {
                context.assets.open("blocklist.txt").bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val d = line.trim().lowercase()
                        if (d.isNotEmpty() && !d.startsWith("#")) add(d)
                    }
                }
            } catch (_: Exception) {
                // Lista puuttuu (esim. paikallinen käännös): käytetään vain varalistaa
            }
            FALLBACK.forEach { add(it) }
            val result = arr.copyOf(n)
            result.sort()
            blocked.set(result)
        }.start()
    }

    /** Montako domainia estolistalla on (näytetään raportissa). */
    fun blocklistSize(): Int = blocked.get().size

    /** Testitila: käyttäjän väliaikaisesti sallimat palvelimet. Vain muistissa, nollautuu kun sovellus suljetaan. */
    val testAllowed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Testitila: kaikki estot pois (vain muistissa). */
    @Volatile var testAllowAll = false

    /** Estetäänkö osoite: tarkistetaan domain ja kaikki sen yläosat (a.b.example.com -> b.example.com -> example.com). */
    fun isBlocked(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        if (testAllowAll || testAllowed.contains(host.lowercase())) return false
        return isTracker(host)
    }

    /** Onko palvelin estolistalla (testitilasta riippumatta). Tarkistaa myös yläosat: a.b.example.com -> b.example.com -> example.com */
    fun isTracker(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        val list = blocked.get()
        var h = host.lowercase()
        while (true) {
            if (java.util.Arrays.binarySearch(list, hash(h)) >= 0) return true
            val dot = h.indexOf('.')
            if (dot < 0 || dot == h.length - 1) return false
            h = h.substring(dot + 1)
            if (!h.contains('.')) return false
        }
    }

    /** Tavallisen Android-Chromen user agent ilman laitemallia ja ilman WebView-tunnistetta. */
    fun genericUserAgent(context: Context): String {
        val def = try { WebSettings.getDefaultUserAgent(context) } catch (_: Exception) { "" }
        val major = Regex("Chrome/(\\d+)").find(def)?.groupValues?.get(1) ?: "130"
        return "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Mobile Safari/537.36"
    }

    fun harden(webView: WebView, userAgent: String) {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.userAgentString = userAgent
        s.setGeolocationEnabled(false)
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.setSupportMultipleWindows(false)
        s.javaScriptCanOpenWindowsAutomatically = false
        s.mediaPlaybackRequiresUserGesture = true
        s.saveFormData = false
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)
        // WebView lähettää oletuksena sovelluksen nimen X-Requested-With-otsakkeessa. Poistetaan.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(s, emptySet())
        }
    }

    /**
     * Pyyhkii uutissivujen jäljet: evästeet, localStorage/IndexedDB, välimuistin ja luvat.
     * Uutiskoosteen oma tallennus (luetut jutut) säilyy.
     */
    @Volatile var lastWipe: String = "ei vielä"

    /**
     * Pyyhkii uutissivujen jäljet: evästeet, sivustojen tallennukset (localStorage, IndexedDB,
     * välimuistit), välimuistin ja luvat. Uutiskoosteen oma tallennus (luetut jutut) säilyy.
     * onDone kutsutaan pääsäikeessä, kun pyyhintä on tehty.
     */
    fun wipe(context: Context, onDone: (() -> Unit)? = null) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val cm = CookieManager.getInstance()
        val keep = Uri.parse(BuildConfig.HOME_URL).let { "${it.scheme}://${it.host}" }
        cm.removeAllCookies { removed ->
            cm.flush()
            WebStorage.getInstance().getOrigins { origins ->
                (origins as? Map<*, *>)?.keys?.forEach { key ->
                    val origin = key.toString()
                    if (!origin.startsWith(keep)) WebStorage.getInstance().deleteOrigin(origin)
                }
                // Tallennuksen poisto on taustalla tapahtuva toimenpide: annetaan sille hetki
                main.postDelayed({
                    val left = cm.hasCookies()
                    lastWipe = java.text.SimpleDateFormat("HH.mm.ss", java.util.Locale.ROOT).format(java.util.Date()) +
                        (if (removed) ", evästeitä poistettiin" else ", ei poistettavaa") +
                        (if (left) ", VAROITUS: evästeitä jäi!" else ", jäljellä 0")
                    onDone?.invoke()
                }, 300)
            }
        }
        GeolocationPermissions.getInstance().clearAll()
        try {
            val w = WebView(context.applicationContext)
            w.clearCache(true)
            w.destroy()
        } catch (_: Exception) {
        }
    }

    /** Tunnettujen evästeiden selitykset (nimen alku -> mitä se tekee). */
    private val COOKIE_INFO = listOf(
        "__gads" to "Google-mainokset: mainostunniste",
        "__gpi" to "Google-mainokset: mainostunniste",
        "__eoi" to "Google-mainokset: tunniste",
        "_gcl_" to "Google Ads: mainosklikkausten seuranta",
        "_ga" to "Google Analytics: kävijätunniste",
        "_gid" to "Google Analytics: päivän tunniste",
        "_fbp" to "Facebook-mainonta: tunniste",
        "kndctr_" to "Adobe: käyttäjätunniste / profiili",
        "AMCV_" to "Adobe: käyttäjätunniste",
        "s_ecid" to "Adobe: käyttäjätunniste",
        "spid" to "Snowplow-analytiikka: kävijätunniste",
        "spses" to "Snowplow-analytiikka: istunto",
        "sa1pid" to "Sanoma: kävijätunniste",
        "_ce." to "Crazy Egg: klikkausten ja vierityksen tallennus",
        "_dd_s" to "Datadog: sivun suorituskyvyn seuranta",
        "_hj" to "Hotjar: käyttäytymisen tallennus",
        "_cb" to "Chartbeat: lukemisen seuranta",
        "_pcid" to "Piano: kävijätunniste",
        "euconsent" to "evästevalintasi (TCF)",
        "consentUUID" to "evästevalintasi (Sourcepoint)",
        "_sp_" to "evästevalintasi (Sourcepoint)",
        "sp" to "evästevalintasi tai istunto",
        "OptanonConsent" to "evästevalintasi (OneTrust)",
        "cp-sess" to "sivun oma istunto",
        "jankkosegments" to "Keskisuomalainen-konserni: kiinnostusryhmät mainontaan (todennäk.)",
        "jankko-session" to "Keskisuomalainen-konserni: kävijäistunto",
        "1p-data" to "sivun oma kävijädata (mainontaan, todennäk.)",
        "almad-" to "Alma: mainostunniste",
        "permutive" to "Permutive: kiinnostusprofiili",
        "sammio" to "Alma: istunto",
    )

    fun explainCookie(name: String): String =
        COOKIE_INFO.firstOrNull { name.startsWith(it.first) }?.second ?: "sivun oma / tuntematon"

    /** Varalista yleisimmistä seuraajista, jos ladattua listaa ei ole. */
    private val FALLBACK = setOf(
        "doubleclick.net", "googlesyndication.com", "google-analytics.com", "googletagmanager.com",
        "googletagservices.com", "adservice.google.com", "facebook.net", "connect.facebook.net",
        "scorecardresearch.com", "adform.net", "adnxs.com", "criteo.com", "criteo.net",
        "taboola.com", "outbrain.com", "hotjar.com", "chartbeat.com", "chartbeat.net",
        "amazon-adsystem.com", "rubiconproject.com", "pubmatic.com", "casalemedia.com",
        "smartadserver.com", "teads.tv", "quantserve.com", "bluekai.com", "krxd.net",
        "tiqcdn.com", "segment.io", "mixpanel.com", "clarity.ms", "bat.bing.com",
        "snap.licdn.com", "ads.linkedin.com", "analytics.tiktok.com", "ads-twitter.com",
    )
}
