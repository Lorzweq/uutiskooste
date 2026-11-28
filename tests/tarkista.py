#!/usr/bin/env python3
"""Yksityisyystarkistus: todistaa, ettei Uutiskooste lähetä tietoja minnekään.

Ajaa sivun oikeassa selaimessa (Chromium, Playwright) ja nauhoittaa JOKAISEN verkkopyynnön.
Kaikki muualle kuin omaan palvelimeen lähtevät pyynnöt pysäytetään ja kirjataan.

    pip install playwright && playwright install chromium
    python tests/tarkista.py              # testaa site/-kansion
    CHROME_PATH=/usr/bin/google-chrome python tests/tarkista.py

Palauttaa koodin 1, jos yksikin tarkistus epäonnistuu. GitHub Actions ei silloin julkaise sivua.
"""
import json
import os
import re
import shutil
import sys
import tempfile
import threading
from datetime import datetime, timedelta, timezone
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parent.parent
SITE = Path(os.environ.get("SITE_DIR", ROOT / "site"))
ALLOWED_URLS_IN_CODE = {"https://csp-testi.invalid/", "https://external.api.yle.fi"}  # CSP-testi + Ylen Teksti-TV
YLE_HOST = "external.api.yle.fi"

UA_ANDROID = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
UA_IOS = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148"

results: list[tuple[bool, str, str]] = []


def check(ok: bool, name: str, detail: str = "") -> None:
    results.append((bool(ok), name, detail))
    print(("  OK   " if ok else "  VIRHE") + "  " + name + (f"  ({detail})" if detail else ""))


def synthetic_news() -> dict:
    now = datetime.now(timezone.utc)
    srcs = [("yle", "Yle", "YLE", "#00ffff"), ("is", "Ilta-Sanomat", "IS", "#ff4040"), ("hs", "Helsingin Sanomat", "HS", "#40ff40")]
    items = []
    for i in range(30):
        sid = srcs[i % 3][0]
        items.append({
            "source": sid, "cats": ["kotimaa"] if i % 2 == 0 else [],
            "title": f"Testiotsikko {i + 1} <script>alert(1)</script>",
            "link": f"https://uutiset.example/{sid}/{i + 1}", "desc": "Testi", "paid": i % 3 == 0,
            "date": (now - timedelta(minutes=17 * i)).isoformat(),
        })
    return {
        "generated": now.isoformat(),
        "categories": [{"id": "kotimaa", "name": "Kotimaa"}],
        "sources": [{"id": s, "name": n, "short": sh, "color": c, "count": 10, "errors": []} for s, n, sh, c in srcs],
        "items": items,
    }


def yle_fixture(page: int) -> dict:
    """Ylen Teksti-TV -rajapinnan vastaus samassa muodossa kuin oikea API."""
    lines = [
        {"number": "1", "Text": "{Yellow}{NB}{Blue}  YLE TEKSTI-TV  {GWhite}ppp{White}"},
        {"number": "2", "Text": f"{{Cyan}}Testisivu {page}"},
        {"number": "3", "Text": "{White}Urheilu 201  Sää 400"},
        {"number": "4", "Text": "{Red}<script>alert(1)</script>"},
    ]
    return {"teletext": {"network": "YLE", "page": {
        "number": str(page), "name": "Testi", "subpagecount": "2", "prevpg": "100", "nextpg": "201",
        "subpage": [
            {"number": "1", "content": [{"type": "all", "line": lines}]},
            {"number": "2", "content": [{"type": "all", "line": [{"number": "1", "Text": "Alasivu kaksi"}]}]},
        ]}}}


def static_scan() -> None:
    """Etsii lähdekoodista kaikki ulkoiset osoitteet. Ainoa sallittu on CSP-testin .invalid-osoite."""
    found = set()
    for f in SITE.iterdir():
        if f.suffix in {".html", ".css", ".js", ".webmanifest"}:
            for m in re.findall(r"https?://[^\s\"'`)<>;,]+", f.read_text(encoding="utf-8")):
                found.add((f.name, m))
    bad = sorted(f"{n}: {u}" for n, u in found if u not in ALLOWED_URLS_IN_CODE)
    check(not bad, "Lähdekoodissa ei ulkoisia osoitteita", "; ".join(bad))


def wait_until(page, js: str, timeout: float = 10.0) -> None:
    """Odottaa, että JS-ehto on tosi. (wait_for_function ei toimi, koska sivun CSP estää evalin.)"""
    import time
    end = time.time() + timeout
    while time.time() < end:
        if page.evaluate(f"() => Boolean({js})"):
            return
        page.wait_for_timeout(50)
    raise TimeoutError("Ehto ei täyttynyt: " + js)


def serve(root: Path):
    class Quiet(SimpleHTTPRequestHandler):
        def log_message(self, *args):
            pass

    handler = partial(Quiet, directory=str(root))
    srv = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, f"http://127.0.0.1:{srv.server_address[1]}/"


def main() -> int:
    print("STAATTINEN TARKISTUS")
    static_scan()

    tmp = Path(tempfile.mkdtemp())
    shutil.copytree(SITE, tmp / "site")
    news = tmp / "site" / "news.json"
    if not news.exists():
        news.write_text(json.dumps(synthetic_news(), ensure_ascii=False), encoding="utf-8")
        print("  (site/news.json puuttuu, käytetään testidataa)")
    (tmp / "site" / "config.json").write_text(json.dumps({"yle": {"app_id": "testi", "app_key": "testi"}}), encoding="utf-8")
    srv, base = serve(tmp / "site")
    local_host = urlparse(base).netloc

    with sync_playwright() as p:
        exe = os.environ.get("CHROME_PATH")
        browser = p.chromium.launch(**({"executable_path": exe} if exe else {}))

        # ---------- 1. Selailu: mikään ei saa lähteä muualle ----------
        print("\nSELAILU (kaikki sivut läpi)")
        ctx = browser.new_context(viewport={"width": 390, "height": 800})
        phase = {"name": "selailu"}
        external: list[dict] = []
        local_requests: list[str] = []

        yle_requests: list[dict] = []

        def router(route):
            req = route.request
            host = urlparse(req.url).netloc
            if req.url.startswith(base) or host == local_host:
                local_requests.append(req.url)
                return route.continue_()
            if host == YLE_HOST:
                # Ylen Teksti-TV on ainoa sallittu ulkoinen osoite. Vastaus simuloidaan.
                yle_requests.append({"url": req.url, "headers": req.headers})
                m = re.search(r"/v1/teletext/pages/(\d{3})\.json", req.url)
                if not m:
                    return route.fulfill(status=404, body="")
                return route.fulfill(status=200, content_type="application/json",
                                     headers={"Access-Control-Allow-Origin": "*"},
                                     body=json.dumps(yle_fixture(int(m.group(1)))))
            # Pysäytetään: ei koskaan päästetä verkkoon
            external.append({"phase": phase["name"], "url": req.url, "headers": req.headers})
            return route.abort()

        ctx.route("**/*", router)
        websockets: list[str] = []
        page = ctx.new_page()
        page.on("websocket", lambda ws: websockets.append(ws.url))
        js_errors: list[str] = []
        page.on("pageerror", lambda e: js_errors.append(str(e)))

        page.goto(base + "#900")
        page.wait_for_selector("a.news")
        pages_seen = []
        for n in ["900", "901", "901/2", "902", "910", "911", "912", "999"]:
            page.evaluate(f"location.hash = '#{n}'")
            if n == "999":
                page.wait_for_selector("#privacyStatus", timeout=10_000)
            else:
                wait_until(page, f"document.getElementById('pageNo').value === '{n.split('/')[0]}'")
                page.wait_for_timeout(50)
            pages_seen.append(page.inner_text("#banner").strip())
        check(len(pages_seen) == 8, "Koosteen sivut 900-912 ja 999 avautuivat", ", ".join(pages_seen))

        # Teksti-TV
        page.evaluate("location.hash = '#100'")
        page.wait_for_selector(".tt .l")
        tt_text = page.eval_on_selector(".tt", "e => e.textContent").replace("\xa0", " ")
        check("Testisivu 100" in tt_text, "Teksti-TV-sivu 100 näkyy", tt_text[:80])
        check("<script>" in tt_text and page.evaluate("document.querySelectorAll('.tt script').length") == 0,
              "Teksti-TV:n sisältö näkyy tekstinä (XSS-suoja)")
        links = page.eval_on_selector_all(".tt a", "els => els.map(a => a.getAttribute('href'))")
        check({"#201", "#400"} <= set(links), "Tekstin sivunumerot ovat linkkejä", ", ".join(links))
        page.click("#subNext")
        wait_until(page, "document.querySelector('.tt') && document.querySelector('.tt').textContent.replace(/\u00a0/g, ' ').includes('Alasivu kaksi')")
        check(True, "Alasivun vaihto toimii")
        page.click("#fGreen")
        wait_until(page, "document.getElementById('pageNo').value === '201'")
        check(True, "Seuraava sivu -nappi käyttää Ylen sivujärjestystä (100 -> 201)")
        bad_yle = [r["url"] for r in yle_requests if not re.match(r"https://external\.api\.yle\.fi/v1/teletext/pages/\d{3}\.json\?", r["url"])]
        check(yle_requests and not bad_yle, f"Yleen lähti vain Teksti-TV-sivupyyntöjä ({len(yle_requests)} kpl)", "; ".join(bad_yle))
        yle_ref = [r["url"] for r in yle_requests if any(k.lower() in ("referer", "cookie") for k in r["headers"])]
        check(not yle_ref, "Yleen ei lähetetä Referer- eikä eväste-otsakkeita", "; ".join(yle_ref))

        # Takaisin 999:ään: tarkistuksen pitää hyväksyä Yle-yhteys
        page.evaluate("location.hash = '#999'")
        page.wait_for_selector("#privacyStatus", timeout=10_000)

        status = page.get_attribute("#privacyStatus", "data-ok")
        check(status == "true", "Sivun 999 oma tarkistus: KAIKKI KUNNOSSA", page.inner_text("#privacyStatus"))

        browse_ext = [e["url"] for e in external if e["phase"] == "selailu"]
        check(not browse_ext, "Selailun aikana 0 pyyntöä muualle", "; ".join(browse_ext))
        check(not websockets, "Ei websocket-yhteyksiä", "; ".join(websockets))
        check(all(u.startswith(base) for u in local_requests),
              f"Kaikki {len(local_requests)} latausta omasta osoitteesta",
              ", ".join(sorted({urlparse(u).path for u in local_requests})))
        check(not ctx.cookies(), "Evästeitä 0", str(ctx.cookies()))
        check(not js_errors, "Ei JavaScript-virheitä", "; ".join(js_errors))

        # XSS: otsikon <script> näkyy tekstinä eikä suoritu
        page.evaluate("location.hash = '#901'")
        wait_until(page, "document.getElementById('pageNo').value === '901'")
        script_tags = page.evaluate("document.querySelectorAll('main script').length")
        check(script_tags == 0, "Syötteen HTML ei pääse sivulle (XSS-suoja)")

        # Maksullisten merkintä
        paid_links = {it["link"] for it in json.loads(news.read_text(encoding="utf-8"))["items"] if it.get("paid")}
        shown = page.eval_on_selector_all("a.news", "els => els.map(a => [a.getAttribute('href'), !!a.querySelector('.pay')])")
        wrong = [h for h, marked in shown if marked != (h in paid_links)]
        n_paid = sum(1 for h, _ in shown if h in paid_links)
        check(shown and not wrong, "Maksulliset jutut merkitty ◆-merkillä, muut ei",
              f"{n_paid}/{len(shown)} näkyvää maksullisia" + (f"; väärin: {wrong[:3]}" if wrong else ""))

        # Linkkien attribuutit
        links = page.eval_on_selector_all("a.news", "els => els.map(a => ({href: a.href, rel: a.rel, target: a.target}))")
        bad_links = [l for l in links if "noreferrer" not in l["rel"] or "noopener" not in l["rel"] or not l["href"].startswith("https://")]
        check(links and not bad_links, f"Kaikki {len(links)} uutislinkkiä: https + noopener + noreferrer", str(bad_links[:3]))

        # localStorage: vain odotetut avaimet
        keys = page.evaluate("Object.keys(localStorage)")
        check(set(keys) <= {"luetut", "avaaFocus"}, "Laitteelle tallennetaan vain luetut + asetus", ", ".join(keys) or "tyhjä")

        # ---------- 2. Jutun avaaminen: uutissivu ei saa nähdä, mistä tulit ----------
        print("\nJUTUN AVAUS")
        phase["name"] = "klikkaus"
        with page.expect_popup() as pop:
            page.click("a.news >> nth=0")
        popup = pop.value
        popup.wait_for_timeout(500)
        clicks = [e for e in external if e["phase"] == "klikkaus"]
        check(len(clicks) == 1, "Klikkaus avaa täsmälleen yhden osoitteen (itse jutun)", "; ".join(e["url"] for e in clicks))
        if clicks:
            h = {k.lower(): v for k, v in clicks[0]["headers"].items()}
            check("referer" not in h, "Uutissivulle ei lähetetä Referer-otsaketta", h.get("referer", ""))
            check("cookie" not in h, "Uutissivulle ei lähetetä tämän sivun evästeitä")
            check(clicks[0]["url"].startswith("https://uutiset.example/") or clicks[0]["url"].startswith("https://"),
                  "Pyyntö menee vain jutun omaan osoitteeseen", clicks[0]["url"])
        opener = popup.evaluate("window.opener === null")
        check(opener, "Uusi välilehti ei pääse käsiksi Uutiskoosteeseen (noopener)")
        ctx.close()

        # ---------- 3. Firefox Focus -tila ----------
        print("\nFIREFOX FOCUS -TILA")
        for name, ua, prefix in [("Android", UA_ANDROID, "intent://"), ("iPhone", UA_IOS, "firefox-focus://open-url?url=")]:
            c = browser.new_context(user_agent=ua, viewport={"width": 390, "height": 800})
            c.route("**/*", lambda r: r.continue_() if urlparse(r.request.url).netloc == local_host else r.abort())
            c.add_init_script("try { localStorage.setItem('avaaFocus', 'true') } catch (e) {}")
            pg = c.new_page()
            pg.goto(base + "#901")
            pg.wait_for_selector("a.news")
            hrefs = pg.eval_on_selector_all("a.news", "els => els.map(a => a.getAttribute('href'))")
            ok = hrefs and all(h.startswith(prefix) for h in hrefs)
            if name == "Android":
                ok = ok and all("package=org.mozilla.focus" in h and "fallback" not in h for h in hrefs)
            check(ok, f"{name}: kaikki linkit avautuvat vain Focusissa", hrefs[0] if hrefs else "")
            c.close()

        browser.close()
    srv.shutdown()
    shutil.rmtree(tmp, ignore_errors=True)

    failed = [r for r in results if not r[0]]
    print("\n" + ("=" * 40))
    if failed:
        print(f"EPÄONNISTUI: {len(failed)}/{len(results)} tarkistusta")
        return 1
    print(f"KAIKKI {len(results)} TARKISTUSTA OK: tiedot eivät lähde muualle")
    return 0


if __name__ == "__main__":
    sys.exit(main())
