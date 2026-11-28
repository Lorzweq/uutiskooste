#!/usr/bin/env python3
"""Uutiskooste: hakee otsikot RSS/Atom-syötteistä ja kirjoittaa ne news.json-tiedostoon.

Käyttää vain Pythonin vakiokirjastoa, joten asennettavaa ei ole.

    python fetch.py                       # oletukset: feeds.json -> site/news.json
    python fetch.py --feeds omat.json --out site/news.json

Kirjoittaa myös site/config.json-tiedoston. Jos ympäristömuuttujat YLE_APP_ID ja
YLE_APP_KEY on asetettu (GitHub Secrets), Teksti-TV-sivut 100-899 toimivat.
"""
import argparse
import html
import json
import os
import re
import sys
import urllib.request
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from email.utils import parsedate_to_datetime
from pathlib import Path
from urllib.parse import urljoin

USER_AGENT = "Mozilla/5.0 (compatible; Uutiskooste/1.0)"
TIMEOUT = 15            # sekuntia per syöte
MAX_BYTES = 5_000_000   # isompia syötteitä ei ladata
MAX_AGE_HOURS = 48      # vanhemmat jutut pudotetaan
MAX_ITEMS = 1500        # enintään näin monta juttua sivulle
DESC_LEN = 220          # ingressin maksimipituus merkkeinä

TAG_RE = re.compile(r"<[^>]+>")
WS_RE = re.compile(r"\s+")


def local(tag: str) -> str:
    """Poistaa XML-nimiavaruuden: '{http://...}title' -> 'title'."""
    return tag.rsplit("}", 1)[-1]


def child_text(el, name: str) -> str:
    for ch in el:
        if local(ch.tag) == name:
            return (ch.text or "").strip()
    return ""


def clean(s: str, limit: int | None = None) -> str:
    """HTML pois, entiteetit auki, välilyönnit siistiksi, tarvittaessa lyhennys."""
    s = TAG_RE.sub(" ", s or "")
    s = html.unescape(s)
    s = TAG_RE.sub(" ", s)
    s = WS_RE.sub(" ", s).strip()
    if limit and len(s) > limit:
        s = s[:limit].rsplit(" ", 1)[0] + "…"
    return s


def parse_date(s: str):
    if not s:
        return None
    s = s.strip()
    try:
        d = parsedate_to_datetime(s)           # RSS: "Fri, 27 Nov 2026 18:00:00 +0200"
    except (TypeError, ValueError, IndexError):
        try:
            d = datetime.fromisoformat(s.replace("Z", "+00:00"))  # Atom: ISO 8601
        except ValueError:
            return None
    if d.tzinfo is None:
        d = d.replace(tzinfo=timezone.utc)
    return d.astimezone(timezone.utc)


def safe_link(url: str) -> str:
    """Hyväksytään vain http(s)-linkit, ettei syöte voi syöttää javascript:-linkkejä."""
    url = (url or "").strip()
    return url if url.startswith(("https://", "http://")) else ""


BAD_CTRL_RE = re.compile(rb"[\x00-\x08\x0b\x0c\x0e-\x1f]")
BARE_AMP_RE = re.compile(rb"&(?!(?:[a-zA-Z][a-zA-Z0-9]*|#[0-9]+|#x[0-9a-fA-F]+);)")
FEED_LINK_RE = re.compile(r"<link\b[^>]*>", re.I)


def parse_xml(data: bytes):
    """Jäsentää XML:n. Jos syöte on rikki (ohjausmerkkejä, paljaita &-merkkejä), korjataan ja yritetään uudelleen."""
    try:
        return ET.fromstring(data)
    except ET.ParseError:
        fixed = BARE_AMP_RE.sub(b"&amp;", BAD_CTRL_RE.sub(b"", data))
        return ET.fromstring(fixed)


def discover_feed(home: str) -> str:
    """Etsii lehden etusivulta RSS/Atom-syötteen osoitteen (<link rel="alternate" type="application/rss+xml">)."""
    html_text = fetch(home).decode("utf-8", errors="replace")
    for tag in FEED_LINK_RE.findall(html_text):
        if re.search(r"application/(rss|atom)\+xml", tag, re.I):
            m = re.search(r'href\s*=\s*["\']([^"\']+)["\']', tag, re.I)
            if m:
                return urljoin(home, html.unescape(m.group(1)))
    raise ValueError("etusivulta ei löytynyt syötelinkkiä")


LDJSON_RE = re.compile(r"<script[^>]+application/ld\+json[^>]*>(.*?)</script>", re.S | re.I)
TIER_RE = re.compile(r"<meta[^>]+(?:property|name)=[\"']article:content_tier[\"'][^>]*>", re.I)
PAYWALL_CHECK_MAX = 500   # enintään näin monta uutta juttua tarkistetaan per ajo


def _walk_free(obj):
    """Etsii JSON-LD:stä isAccessibleForFree-arvon. Palauttaa True/False tai None."""
    if isinstance(obj, dict):
        if "isAccessibleForFree" in obj:
            v = obj["isAccessibleForFree"]
            return not (v is False or str(v).strip().lower() == "false")
        for v in obj.values():
            r = _walk_free(v)
            if r is not None:
                return r
    elif isinstance(obj, list):
        for v in obj:
            r = _walk_free(v)
            if r is not None:
                return r
    return None


def check_paywall(url: str):
    """Onko juttu maksullinen tai kirjautumisen takana? True/False, None = ei tiedossa.
    Lukee vain sivun metatiedot (schema.org isAccessibleForFree, article:content_tier)."""
    try:
        page = fetch(url).decode("utf-8", errors="replace")
    except Exception:
        return "virhe"  # ei tallenneta, yritetään uudelleen seuraavalla ajolla
    for m in LDJSON_RE.finditer(page):
        try:
            r = _walk_free(json.loads(m.group(1).strip()))
        except Exception:
            continue
        if r is not None:
            return not r
    for tag in TIER_RE.findall(page):
        c = re.search(r"content=[\"']([^\"']+)", tag, re.I)
        if c:
            return c.group(1).strip().lower() in ("locked", "metered")
    return None


def parse_feed(data: bytes) -> list[dict]:
    root = parse_xml(data)
    raw = []
    if local(root.tag) == "feed":  # Atom
        for e in root:
            if local(e.tag) != "entry":
                continue
            link = ""
            for ch in e:
                if local(ch.tag) == "link" and ch.get("rel", "alternate") == "alternate":
                    link = ch.get("href", "")
                    break
            raw.append({
                "title": child_text(e, "title"),
                "link": link,
                "desc": child_text(e, "summary") or child_text(e, "content"),
                "date": child_text(e, "published") or child_text(e, "updated"),
            })
    else:  # RSS 2.0 ja RDF/RSS 1.0
        for it in root.iter():
            if local(it.tag) != "item":
                continue
            raw.append({
                "title": child_text(it, "title"),
                "link": child_text(it, "link") or child_text(it, "guid"),
                "desc": child_text(it, "description"),
                "date": child_text(it, "pubDate") or child_text(it, "date"),
            })
    return raw


def fetch(url: str) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=TIMEOUT) as r:
        data = r.read(MAX_BYTES + 1)
    if len(data) > MAX_BYTES:
        raise ValueError("syöte on liian suuri")
    return data


def load_source(src: dict) -> tuple[dict, list[dict], str | None]:
    try:
        raw = parse_feed(fetch(src["url"]))
        if not raw:
            raise ValueError("syötteessä ei ole juttuja (osoite palautti ehkä tavallisen sivun)")
    except Exception as exc:  # yksi rikkinäinen syöte ei kaada koko ajoa
        if not src.get("home"):
            return src, [], f"{type(exc).__name__}: {exc}"
        # Varasuunnitelma: etsitään syöte lehden etusivulta
        try:
            found = discover_feed(src["home"])
            raw = parse_feed(fetch(found))
            print(f"LÖYTYI {src['name']}: {found}  (päivitä feeds.json)", file=sys.stderr)
        except Exception as exc2:
            return src, [], f"{type(exc).__name__}: {exc}; etsintä: {type(exc2).__name__}: {exc2}"
    items = []
    for r in raw:
        link = safe_link(r["link"])
        title = clean(r["title"])
        if not link or not title:
            continue
        d = parse_date(r["date"])
        items.append({
            "source": src["id"],
            "cats": [src["cat"]] if src.get("cat") else [],
            "title": title,
            "link": link,
            "desc": clean(r["desc"], DESC_LEN),
            "date": d.isoformat() if d else None,
        })
    return src, items, None


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--feeds", default="feeds.json")
    ap.add_argument("--out", default="site/news.json")
    ap.add_argument("--cache", default=".cache/paywall.json", help="maksullisuustarkistusten välimuisti")
    ap.add_argument("--no-paywall-check", action="store_true")
    args = ap.parse_args()

    conf = json.loads(Path(args.feeds).read_text(encoding="utf-8"))
    sources = conf["feeds"] if isinstance(conf, dict) else conf
    categories = conf.get("categories", []) if isinstance(conf, dict) else []
    now = datetime.now(timezone.utc)
    cutoff = now - timedelta(hours=MAX_AGE_HOURS)

    with ThreadPoolExecutor(max_workers=8) as pool:
        results = list(pool.map(load_source, sources))

    by_link, items, meta = {}, [], {}
    for src, its, err in results:
        m = meta.setdefault(src["id"], {
            "id": src["id"], "name": src["name"],
            "short": src.get("short", src["name"][:3].upper()),
            "color": src.get("color", "#ffffff"), "count": 0, "errors": [],
        })
        if err:
            m["errors"].append(err)
            print(f"VIRHE {src['name']} ({src['url']}): {err}", file=sys.stderr)
        for it in its:
            if it["date"] and datetime.fromisoformat(it["date"]) < cutoff:
                continue
            old = by_link.get(it["link"])
            if old:  # sama juttu useammasta syötteestä: yhdistetään aiheet
                old["cats"] = sorted(set(old["cats"]) | set(it["cats"]))
                continue
            by_link[it["link"]] = it
            items.append(it)
            m["count"] += 1
        print(f"{src['name']}: {len(its)} juttua", file=sys.stderr)

    if not items:
        print("Yhtään juttua ei saatu, news.json jätetään kirjoittamatta.", file=sys.stderr)
        return 1

    # Uusimmat ensin, päiväyksettömät loppuun
    items.sort(key=lambda x: x["date"] or "", reverse=True)
    items = items[:MAX_ITEMS]

    # Maksullisuus: tarkistetaan vain uudet jutut, tulokset muistetaan välimuistissa
    cache_path = Path(args.cache)
    try:
        cache = json.loads(cache_path.read_text(encoding="utf-8"))
    except Exception:
        cache = {}
    if not args.no_paywall_check:
        todo = [it["link"] for it in items if it["link"] not in cache][:PAYWALL_CHECK_MAX]
        with ThreadPoolExecutor(max_workers=8) as pool:
            errors = 0
            for link, res in zip(todo, pool.map(check_paywall, todo)):
                if res == "virhe":
                    errors += 1
                else:
                    cache[link] = res
        print(f"Maksullisuus tarkistettu {len(todo)} uudesta jutusta ({errors} ei auennut)", file=sys.stderr)
    per_src = {}
    for it in items:
        it["paid"] = cache.get(it["link"]) is True
        st = per_src.setdefault(it["source"], [0, 0, 0, 0])
        st[0] += 1
        st[1] += it["paid"]
        st[2] += it["link"] in cache and cache[it["link"]] is None
        st[3] += it["link"] not in cache
    for sid, (n, paid, nosig, todo_n) in per_src.items():
        print(f"  {sid}: maksullisia {paid}/{n}, ei merkintää {nosig}, tarkistamatta {todo_n}", file=sys.stderr)
    # Välimuistiin jätetään vain nykyiset jutut
    keep = {it["link"] for it in items}
    cache_path.parent.mkdir(parents=True, exist_ok=True)
    cache_path.write_text(json.dumps({k: v for k, v in cache.items() if k in keep}), encoding="utf-8")
    out = {
        "generated": now.isoformat(),
        "categories": categories,
        "sources": list(meta.values()),
        "items": items,
    }
    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    Path(args.out).write_text(json.dumps(out, ensure_ascii=False), encoding="utf-8")

    # Yle API -avaimet. Ylen ohjeiden mukaan avaimia ei tarvitse piilottaa loppukäyttäjiltä.
    app_id, app_key = os.environ.get("YLE_APP_ID", "").strip(), os.environ.get("YLE_APP_KEY", "").strip()
    config = {"yle": {"app_id": app_id, "app_key": app_key} if app_id and app_key else None}
    (Path(args.out).parent / "config.json").write_text(json.dumps(config), encoding="utf-8")
    print("Teksti-TV: " + ("avaimet asetettu" if config["yle"] else "ei avaimia (sivut 100-899 pois päältä)"), file=sys.stderr)
    print(f"Kirjoitettu {len(out['items'])} juttua -> {args.out}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
