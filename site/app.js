"use strict";
/*
 * Uutiskooste, tekstitv-käyttöliittymä.
 *
 *   100-899   Ylen Teksti-TV (virallinen Yle API), oikeat sivunumerot
 *   900       Uutiskoosteen hakemisto
 *   901       Kaikki uutiset
 *   902-907   Aiheet: kotimaa, ulkomaat, talous, urheilu, maakunnat, på svenska
 *   910-...   Lähteet (Yle, IS, IL, HS, MTV, Keskisuomalainen…)
 *   999       Yksityisyys: tarkistus ja asetukset
 *
 * Yksityisyys: sivu ottaa yhteyttä vain omaan osoitteeseensa ja Ylen Teksti-TV-
 * rajapintaan (CSP index.html:ssä). Ei evästeitä, ei referreriä. localStorageen
 * tallentuu vain luetut linkit ja avaustapa, ja ne pysyvät tässä laitteessa.
 */
(() => {
  const PER_PAGE = 12;
  const COLS = 40;
  const YLE_API = "https://external.api.yle.fi";
  const ALLOWED_HOSTS = [location.host, "external.api.yle.fi"];
  const CSP_TEST_URL = "https://csp-testi.invalid/";
  const KOOSTE_HOME = 900;
  const TT_HOME = 100;
  const CAT_PAGE_START = 902;
  const SRC_PAGE_START = 910;

  // Kerätään kaikki CSP:n estämät yritykset heti alusta alkaen
  const violations = [];
  document.addEventListener("securitypolicyviolation", (e) => {
    violations.push({ uri: String(e.blockedURI || ""), directive: e.effectiveDirective || e.violatedDirective });
  });

  const store = {
    get(k, def) { try { const v = localStorage.getItem(k); return v === null ? def : JSON.parse(v); } catch { return def; } },
    set(k, v) { try { localStorage.setItem(k, JSON.stringify(v)); } catch {} },
    clear() { try { localStorage.removeItem("luetut"); localStorage.removeItem("avaaFocus"); localStorage.removeItem("piilotaMaksulliset"); } catch {} },
  };

  const UA = navigator.userAgent;
  const IN_APP = /UutiskoosteApp/.test(UA); // Android-sovellus avaa jutut omassa yksityisessä ikkunassaan
  const platform = IN_APP ? null : /Android/i.test(UA) ? "android" : /iPhone|iPad|iPod/i.test(UA) ? "ios" : null;

  const state = {
    data: null,
    config: { yle: null },
    pages: new Map(),     // koosteen sivut 900-999
    sections: [],
    srcById: {},
    page: 0,
    sub: 1,
    ttNav: null,          // Teksti-TV: { prev, next, subcount }
    read: new Set(store.get("luetut", [])),
    focus: store.get("avaaFocus", false),
    hidePaid: store.get("piilotaMaksulliset", false),
    renderId: 0,
  };
  const ttCache = new Map();

  const $ = (id) => document.getElementById(id);

  // ---------- apufunktiot ----------

  function el(tag, cls, text) {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text != null) e.textContent = text; // ei koskaan innerHTML: ulkopuolinen teksti ei voi ajaa koodia
    return e;
  }
  const blank = () => el("div", "blank");
  const pad2 = (n) => String(n).padStart(2, "0");
  const arr = (x) => (Array.isArray(x) ? x : x == null ? [] : [x]);

  function dots(left, right) {
    return [left + ".".repeat(Math.max(2, COLS - left.length - right.length)), right];
  }

  function chunk(a, n) {
    const out = [];
    for (let i = 0; i < a.length; i += n) out.push(a.slice(i, i + n));
    return out;
  }

  function dayKey(d) { return d.getFullYear() + "-" + d.getMonth() + "-" + d.getDate(); }
  function dayName(iso) {
    const d = new Date(iso), t = new Date(), y = new Date();
    y.setDate(t.getDate() - 1);
    if (dayKey(d) === dayKey(t)) return "TÄNÄÄN";
    if (dayKey(d) === dayKey(y)) return "EILEN";
    return ["SU", "MA", "TI", "KE", "TO", "PE", "LA"][d.getDay()] + " " + d.getDate() + "." + (d.getMonth() + 1) + ".";
  }
  function hhmm(iso) { const d = new Date(iso); return pad2(d.getHours()) + "." + pad2(d.getMinutes()); }

  function openUrl(url) {
    if (IN_APP || !state.focus || !platform) return url;
    if (platform === "ios") return "firefox-focus://open-url?url=" + encodeURIComponent(url);
    const u = new URL(url);
    return "intent://" + u.host + u.pathname + u.search + "#Intent;scheme=" +
      u.protocol.replace(":", "") + ";package=org.mozilla.focus;end";
  }

  const isTT = (n) => n >= 100 && n <= 899;

  // ---------- koosteen sivut (900-999) ----------

  function listPage(title, items, showSrc, failed) {
    const subs = chunk(items, PER_PAGE).slice(0, 30);
    return { kind: "list", title, subs: subs.length ? subs : [[]], showSrc, failed };
  }

  function buildPages() {
    const P = new Map();
    const d = { ...state.data, items: state.data.items.filter((it) => !(state.hidePaid && it.paid)) };
    state.srcById = Object.fromEntries(d.sources.map((s) => [s.id, s]));
    state.sections = [];

    P.set(KOOSTE_HOME, { kind: "index", title: "UUTISET", subs: [[]] });
    P.set(901, listPage("KAIKKI UUTISET", d.items, true));
    state.sections.push({ name: "Kaikki uutiset", page: 901 });

    (d.categories || []).forEach((c, i) => {
      const n = CAT_PAGE_START + i;
      if (n >= SRC_PAGE_START) return;
      P.set(n, listPage(c.name.toUpperCase(), d.items.filter((it) => (it.cats || []).includes(c.id)), true));
      state.sections.push({ name: c.name, page: n });
    });

    d.sources.forEach((s, i) => {
      const n = SRC_PAGE_START + i;
      if (n >= 999) return;
      const its = d.items.filter((it) => it.source === s.id);
      const failed = s.errors.length > 0 && its.length === 0;
      P.set(n, listPage(s.name.toUpperCase(), its, false, failed));
      state.sections.push({ name: s.name, page: n, color: s.color, failed, src: true });
    });

    P.set(999, { kind: "privacy", title: "YKSITYISYYS", subs: [[]] });
    state.pages = P;
  }

  function newsRow(it, showSrc) {
    const a = el("a", "row news" + (showSrc ? " src3" : "") + (state.read.has(it.link) ? " read" : ""));
    a.href = openUrl(it.link);
    if (a.href.startsWith("http")) a.target = "_blank";
    a.rel = "noopener noreferrer";
    a.append(el("span", "time", it.date ? hhmm(it.date) : "--.--"));
    if (showSrc) {
      const s = state.srcById[it.source];
      const sp = el("span", "src", s ? s.short : "?");
      if (s) sp.style.color = s.color;
      a.append(sp);
    }
    const title = el("span", "title");
    if (it.paid) title.append(el("span", "pay", "◆ "));
    title.append(document.createTextNode(it.title));
    a.append(title);
    a.addEventListener("click", () => {
      state.read.add(it.link);
      store.set("luetut", [...state.read].slice(-500));
      a.classList.add("read");
    });
    return a;
  }

  function navRow(label, page, color) {
    const [left, right] = dots(label, String(page));
    const a = el("a", "row nav");
    a.href = "#" + page;
    const l = el("span", null, left);
    if (color) l.style.color = color;
    a.append(l, el("span", "num", right));
    return a;
  }

  function renderList(body, pg) {
    const items = pg.subs[state.sub - 1] || [];
    if (!items.length) {
      body.append(el("p", "row " + (pg.failed ? "bad" : "dim"), pg.failed ? "SYÖTE EI VASTANNUT" : "EI UUTISIA"));
      return;
    }
    let lastDay = null;
    items.forEach((it, i) => {
      const day = it.date ? dayName(it.date) : "";
      if (day !== lastDay && (i > 0 || day !== "TÄNÄÄN")) body.append(el("p", "row sub", day || "EI PÄIVÄYSTÄ"));
      lastDay = day;
      body.append(newsRow(it, pg.showSrc));
    });
  }

  function renderIndex(body) {
    body.append(navRow("Yle Teksti-TV", TT_HOME, "#ffff00"));
    body.append(blank());
    for (const s of state.sections.filter((x) => !x.src)) body.append(navRow(s.name, s.page));
    body.append(blank(), el("p", "row sub", "LÄHTEET"));
    for (const s of state.sections.filter((x) => x.src)) body.append(navRow(s.name + (s.failed ? " (ei saatu)" : ""), s.page, s.color));
    body.append(navRow("Yksityisyys ja tarkistus", 999));
    body.append(blank(), el("p", "row sub", "TUOREIMMAT"));
    state.data.items.filter((it) => !(state.hidePaid && it.paid)).slice(0, 6).forEach((it) => body.append(newsRow(it, true)));
    if (state.data.items.some((it) => it.paid)) {
      body.append(blank(), el("p", "row dim small", state.hidePaid
        ? "Maksulliset jutut piilotettu (asetus sivulla 999)."
        : "◆ = maksullinen tai vaatii kirjautumisen"));
    }
  }

  // ---------- Ylen Teksti-TV (100-899) ----------

  const TT_COLORS = { Black: "#000000", Red: "#ff3030", Green: "#00ff00", Yellow: "#ffff00", Blue: "#3b6cff", Magenta: "#ff40ff", Cyan: "#00ffff", White: "#ffffff" };
  const TT_BG = { ...TT_COLORS, Blue: "#0000e0" };
  const TT_KEYWORD = /\{(G?(?:Black|Red|Green|Yellow|Blue|Magenta|Cyan|White)|BB|NB|Flash|Steady|Conceal|Hold|Release|ESC|NH|DH|CG|SG|EB|SB|DW|DS)\}/g;
  // Suomalainen merkistö: grafiikkatilassa nämä kirjaimet ovat oikeasti mosaiikkimerkkejä
  const NATIONAL = { "é": 0x60, "ä": 0x7b, "ö": 0x7c, "å": 0x7d, "ü": 0x7e };

  // Mosaiikkimerkin 6 pikseliä (2x3) bittimaskiksi: TL TR ML MR BL BR. null = kirjain (blast-through).
  function mosaicBits(ch) {
    const code = NATIONAL[ch] ?? ch.charCodeAt(0);
    if (code >= 0x40 && code < 0x60) return null; // isot kirjaimet näkyvät grafiikkatilassakin kirjaimina
    return (code & 0x1f) | ((code & 0x40) ? 0x20 : 0);
  }

  function decodeLine(text) {
    const cells = [];
    let fg = "White", bg = "Black", gfx = false, conceal = false, hold = false, lastMos = 0, last = 0;
    const putText = (ch) => cells.push({ ch, fg, bg, mos: null });
    const putMos = (bits) => { cells.push({ ch: " ", fg, bg, mos: bits }); lastMos = bits; };
    const plain = (s) => {
      for (const ch of s) {
        if (conceal) { putText(" "); continue; }
        if (gfx) {
          const bits = mosaicBits(ch);
          if (bits === null) putText(ch); else putMos(bits);
        } else putText(ch);
      }
    };
    TT_KEYWORD.lastIndex = 0;
    let m;
    while ((m = TT_KEYWORD.exec(text))) {
      plain(text.slice(last, m.index));
      last = m.index + m[0].length;
      const k = m[1];
      // "Set-at"-attribuutit vaikuttavat jo ohjausmerkin omaan ruutuun
      if (k === "BB") bg = "Black";
      if (k === "NB") bg = fg;
      if (k === "Hold") hold = true;
      // Ohjausmerkin ruutu: tyhjä, tai "hold"-tilassa edellinen mosaiikki
      if (hold && gfx) putMos(lastMos); else putText(" ");
      // "Set-after"-attribuutit vasta seuraavasta ruudusta
      if (TT_COLORS[k]) { fg = k; gfx = false; conceal = false; }
      else if (k.startsWith("G") && TT_COLORS[k.slice(1)]) { fg = k.slice(1); gfx = true; conceal = false; }
      else if (k === "Conceal") conceal = true;
      else if (k === "Release") hold = false;
    }
    plain(text.slice(last));
    while (cells.length < COLS) cells.push({ ch: " ", fg, bg: "Black", mos: null });
    return cells.slice(0, COLS);
  }

  // Mosaiikkiruutu piirretään CSS-taustoilla: täsmälleen 2x3 pikseliä, ei fonttiriippuvuutta
  const MOS_POS = ["0 0", "100% 0", "0 50%", "100% 50%", "0 100%", "100% 100%"];
  function mosaicCell(c) {
    const sp = el("span", "g");
    if (c.bg !== "Black") sp.style.backgroundColor = TT_BG[c.bg];
    const on = [0, 1, 2, 3, 4, 5].filter((b) => c.mos & (1 << b));
    if (on.length) {
      const g = "linear-gradient(" + TT_BG[c.fg] + "," + TT_BG[c.fg] + ")";
      sp.style.backgroundImage = on.map(() => g).join(",");
      sp.style.backgroundSize = on.map(() => "51% 34.5%").join(",");
      sp.style.backgroundPosition = on.map((b) => MOS_POS[b]).join(",");
      sp.style.backgroundRepeat = "no-repeat";
    }
    return sp;
  }

  function renderTTLine(cells) {
    const line = el("span", "l");
    const str = cells.map((c) => (c.mos !== null ? "\u0000" : c.ch)).join("");
    // Kolminumeroiset sivunumerot tekstissä ovat linkkejä
    const links = [];
    const re = /(^|[^0-9])([1-8][0-9]{2})(?![0-9])/g;
    let m;
    while ((m = re.exec(str))) links.push([m.index + m[1].length, m.index + m[1].length + 3, m[2]]);

    let i = 0;
    while (i < cells.length) {
      const link = links.find((l) => l[0] === i);
      const end = link ? link[1] : (links.find((l) => l[0] > i) || [cells.length])[0];
      const parent = link ? el("a") : line;
      if (link) { parent.href = "#" + link[2]; line.append(parent); }
      let j = i;
      while (j < end) {
        if (cells[j].mos !== null) { parent.append(mosaicCell(cells[j])); j++; continue; }
        let k = j;
        while (k < end && cells[k].mos === null && cells[k].fg === cells[j].fg && cells[k].bg === cells[j].bg) k++;
        // Sitovat välilyönnit: flex-asettelu pudottaisi pelkkiä välilyöntejä sisältävät osat pois
        const sp = el("span", null, cells.slice(j, k).map((c) => c.ch).join("").replace(/ /g, "\u00a0"));
        sp.style.color = TT_COLORS[cells[j].fg];
        if (cells[j].bg !== "Black") sp.style.backgroundColor = TT_BG[cells[j].bg];
        parent.append(sp);
        j = k;
      }
      i = end;
    }
    return line;
  }

  async function fetchTT(n) {
    const hit = ttCache.get(n);
    if (hit && Date.now() - hit.t < 60_000) return hit.res;
    const { app_id, app_key } = state.config.yle;
    const url = YLE_API + "/v1/teletext/pages/" + n + ".json?app_id=" + encodeURIComponent(app_id) + "&app_key=" + encodeURIComponent(app_key);
    let res;
    try {
      const r = await fetch(url, { cache: "no-store", credentials: "omit", referrerPolicy: "no-referrer" });
      if (r.status === 404) res = { error: "notfound" };
      else if (r.status === 401 || r.status === 403) res = { error: "auth" };
      else if (!r.ok) res = { error: "http", status: r.status };
      else res = { page: (await r.json()).teletext.page };
    } catch (e) {
      res = { error: "network" };
    }
    if (!res.error || res.error === "notfound") ttCache.set(n, { t: Date.now(), res });
    return res;
  }

  async function renderTeletext(body, n, rid) {
    document.body.classList.add("ttmode");
    $("banner").hidden = true;
    $("service").textContent = "YLE TEKSTI-TV";
    if (!state.config.yle) {
      body.append(
        el("p", "row warn", "Teksti-TV ei ole vielä käytössä."), blank(),
        el("p", "row small", "Se tarvitsee ilmaiset Yle API -avaimet. Ohje on README-tiedostossa."), blank(),
        navRow("Uutiskooste", KOOSTE_HOME));
      return;
    }
    body.append(el("p", "row dim", "Haetaan sivua " + n + "…"));
    const res = await fetchTT(n);
    if (rid !== state.renderId) return; // käyttäjä vaihtoi jo sivua
    body.replaceChildren();
    if (res.error) {
      const msg = { notfound: "SIVUA " + n + " EI OLE", auth: "YLE API -AVAIN EI KELPAA", network: "EI YHTEYTTÄ", http: "HÄIRIÖ (" + res.status + ")" }[res.error];
      body.append(el("p", "row bad", msg), blank(), navRow("Teksti-TV:n etusivu", TT_HOME), navRow("Uutiskooste", KOOSTE_HOME));
      state.ttNav = null;
      return;
    }
    const page = res.page;
    const subs = arr(page.subpage);
    const subcount = Math.max(1, subs.length);
    if (state.sub > subcount) state.sub = 1;
    const sub = subs.find((s) => Number(s.number) === state.sub) || subs[0];
    const content = sub ? arr(sub.content).find((c) => c.type === "all") || arr(sub.content).find((c) => c.type === "text") : null;
    const lines = content ? arr(content.line).sort((a, b) => Number(a.number) - Number(b.number)) : [];

    const tt = el("div", "tt");
    for (const ln of lines) {
      const text = ln.Text || ln.text || "";
      tt.append(content.type === "all" ? renderTTLine(decodeLine(text)) : el("span", "l", text));
    }
    body.append(tt, el("p", "row dim small attrib", "Sisältö: Yle Teksti-TV"));
    state.ttNav = { prev: Number(page.prevpg) || null, next: Number(page.nextpg) || null, subcount };
    updateSubnav(subcount);
  }

  // ---------- yksityisyystarkistus (sivu 999) ----------

  async function runChecks() {
    const results = [];
    const entries = [...performance.getEntriesByType("navigation"), ...performance.getEntriesByType("resource")];
    const hosts = new Set();
    for (const e of entries) { try { hosts.add(new URL(e.name).host); } catch { hosts.add("?"); } }
    const foreign = [...hosts].filter((h) => !ALLOWED_HOSTS.includes(h));
    const detail = ["Tämä sivu: " + location.host];
    if (hosts.has("external.api.yle.fi")) detail.push("Yle Teksti-TV: external.api.yle.fi");
    results.push({ label: "Yhteydet muualle", value: String(foreign.length), ok: foreign.length === 0, detail: foreign.length ? foreign : detail });

    const meta = document.querySelector('meta[http-equiv="Content-Security-Policy"]');
    const before = violations.length;
    try { await fetch(CSP_TEST_URL, { mode: "no-cors", cache: "no-store" }); } catch { /* odotettu */ }
    await new Promise((r) => setTimeout(r, 150));
    const blocked = violations.slice(before).some((v) => v.uri.includes("csp-testi.invalid"));
    results.push({ label: "Muualle lähtevä pyyntö estetty", value: blocked ? "KYLLÄ" : "EI", ok: Boolean(meta) && blocked });

    const other = violations.filter((v) => !v.uri.includes("csp-testi.invalid"));
    results.push({ label: "Muita estettyjä yrityksiä", value: String(other.length), ok: other.length === 0, detail: other.map((v) => v.directive + ": " + v.uri) });

    results.push({ label: "Evästeet", value: document.cookie ? "ON" : "0", ok: document.cookie === "" });

    const refMeta = document.querySelector('meta[name="referrer"]');
    const refOk = Boolean(refMeta) && refMeta.content === "no-referrer";
    results.push({ label: "Referrer piilotettu", value: refOk ? "KYLLÄ" : "EI", ok: refOk });

    let sw = 0;
    try { sw = navigator.serviceWorker ? (await navigator.serviceWorker.getRegistrations()).length : 0; } catch {}
    results.push({ label: "Taustaprosessit", value: String(sw), ok: sw === 0 });
    return results;
  }

  async function renderPrivacy(body, rid) {
    body.append(el("p", "row dim", "Tarkistetaan…"));
    const results = await runChecks();
    if (rid !== state.renderId) return;
    body.replaceChildren();

    const allOk = results.every((r) => r.ok);
    const sum = el("p", "row " + (allOk ? "ok" : "bad"), allOk ? "KAIKKI KUNNOSSA: TIEDOT EIVÄT LÄHDE" : "VIRHE: TARKISTA ALLA");
    sum.id = "privacyStatus";
    sum.dataset.ok = String(allOk);
    body.append(sum, blank());
    for (const r of results) {
      const row = el("div", "row chk");
      row.append(el("span", null, r.label), el("span", r.ok ? "ok" : "bad", r.value));
      body.append(row);
      for (const d of r.detail || []) body.append(el("p", "row detail small", d));
    }

    body.append(blank(), el("p", "row sub", "TALLENNETTU TÄHÄN LAITTEESEEN"));
    body.append(el("p", "row", "Luetut jutut: " + state.read.size + " kpl"));
    if (!IN_APP) body.append(el("p", "row", "Avaustapa: " + (state.focus ? "Firefox Focus" : "selain")));
    body.append(el("p", "row dim small", "Nämä eivät lähde laitteesta minnekään."));
    const clr = el("button", "btn", "[ Tyhjennä luetut ]");
    clr.type = "button";
    clr.onclick = () => { store.clear(); state.read.clear(); state.focus = false; render(); };
    body.append(clr);

    body.append(blank(), el("p", "row sub", "MAKSULLISET JUTUT"));
    body.append(el("p", "row small", "◆ merkitsee jutut, jotka ovat maksullisia tai vaativat kirjautumisen (esim. HS:n timantti)."));
    const hp = el("button", "btn", state.hidePaid ? "[ Piilotettu ]  näytä" : "[ Näytetään ]  piilota");
    hp.type = "button";
    hp.onclick = () => { state.hidePaid = !state.hidePaid; store.set("piilotaMaksulliset", state.hidePaid); buildPages(); render(); };
    body.append(hp);

    if (IN_APP) {
      const bridge = window.UutiskoosteApp;
      body.append(blank(), el("p", "row sub", "UUTISSIVUJEN EVÄSTEET"));
      body.append(el("p", "row small", "Jutut avautuvat sovelluksen omassa ikkunassa. Uutissivujen evästeet pyyhitään aina, kun suljet jutun tai poistut sovelluksesta."));
      if (bridge) {
        const last = el("p", "row small", "Pyyhitty viimeksi: " + bridge.lastWipe());
        const wipe = el("button", "btn", "[ Pyyhi uutissivujen evästeet nyt ]");
        wipe.type = "button";
        wipe.onclick = () => {
          bridge.wipeNow();
          setTimeout(() => { last.textContent = "Pyyhitty viimeksi: " + bridge.lastWipe(); }, 800);
        };
        body.append(last, wipe);
      }
      body.append(el("p", "row dim small", "Napauta jutun yläpalkin ⓘ-merkkiä: näet, mitä sivu sai (evästeet, sallitut yhteydet) ja mitkä seurantapalvelimet estettiin."));

      body.append(blank(), el("p", "row sub", "MIKSI EVÄSTEKYSELY EI AINA TULE?"));
      body.append(el("p", "row small", "Osalla uutissivuista evästekysely latautuu yhdessä mainos- ja seurantaohjelmien kanssa. Tämä sovellus estää ne, joten kysely voi jäädä tulematta."));
      body.append(el("p", "row small", "Se ei ole vika, eikä mitään ole hyväksytty puolestasi. Sivu ei saa sinusta tietoja, vaikka et painanut mitään."));
      body.append(el("p", "row small", "Jos kysely tulee, voit painaa Hyväksy huoletta. Seuranta on silti estetty, ja kaikki pyyhitään, kun suljet jutun."));
    } else if (platform) {
      body.append(blank(), el("p", "row sub", "AVAA JUTUT"));
      const tg = el("button", "btn", state.focus ? "[ Firefox Focus ]  vaihda" : "[ Selain ]  vaihda");
      tg.type = "button";
      tg.onclick = () => { state.focus = !state.focus; store.set("avaaFocus", state.focus); render(); };
      body.append(tg, el("p", "row dim small", "Focus pyyhkii evästeet, kun suljet sen."));
    }

    body.append(blank(), el("p", "row sub", "KUKA NÄKEE MITÄ"));
    body.append(el("p", "row small", "Tämä palvelin: IP-osoitteesi, kun sivu latautuu."));
    body.append(el("p", "row small", "Yle: IP-osoitteesi, kun avaat Teksti-TV-sivun."));
    body.append(el("p", "row small", "Uutissivu: IP-osoitteesi, kun avaat jutun."));
  }

  // ---------- navigointi ----------

  function updateSubnav(count) {
    const nav = $("subnav");
    nav.hidden = count <= 1;
    $("subInfo").textContent = state.sub + "/" + count;
  }

  function render() {
    const rid = ++state.renderId;
    const n = state.page;
    $("pageNo").value = String(n);
    const body = $("body");
    body.replaceChildren();
    $("subnav").hidden = true;
    state.ttNav = null;
    window.scrollTo(0, 0);

    if (isTT(n)) { renderTeletext(body, n, rid); return; }

    document.body.classList.remove("ttmode");
    $("banner").hidden = false;
    $("service").textContent = "UUTISKOOSTE";
    if (!state.data) { body.append(el("p", "row dim", "Ladataan…")); return; }
    const pg = state.pages.get(n);
    if (!pg) {
      $("banner").textContent = "SIVUA EI OLE";
      body.append(el("p", "row", "Sivua " + n + " ei löydy."), blank(), navRow("Uutiset", KOOSTE_HOME), navRow("Yle Teksti-TV", TT_HOME));
      return;
    }
    if (state.sub > pg.subs.length) state.sub = 1;
    $("banner").textContent = pg.title;
    updateSubnav(pg.subs.length);
    if (pg.kind === "index") renderIndex(body);
    else if (pg.kind === "list") renderList(body, pg);
    else if (pg.kind === "privacy") renderPrivacy(body, rid);
  }

  function parseHash() {
    const m = /^#(\d{3})(?:\/(\d+))?$/.exec(location.hash);
    if (!m) return null;
    return { page: Number(m[1]), sub: Number(m[2] || 1) };
  }

  function go(n, sub = 1) {
    n = Number(n);
    if (!Number.isInteger(n) || n < 100 || n > 999) n = defaultPage();
    const h = "#" + n + (sub > 1 ? "/" + sub : "");
    if (location.hash !== h) location.hash = h;
    else { state.page = n; state.sub = sub; render(); }
  }

  function defaultPage() { return state.config.yle ? TT_HOME : KOOSTE_HOME; }

  function step(dir) {
    if (isTT(state.page)) {
      const t = state.ttNav;
      const target = t && (dir > 0 ? t.next : t.prev);
      go(target || state.page + dir);
      return;
    }
    const keys = [...state.pages.keys()].sort((a, b) => a - b);
    const cur = state.page;
    const next = dir > 0 ? keys.find((k) => k > cur) ?? keys[0] : [...keys].reverse().find((k) => k < cur) ?? keys[keys.length - 1];
    go(next);
  }

  function stepSub(dir) {
    const count = isTT(state.page) ? (state.ttNav ? state.ttNav.subcount : 1) : (state.pages.get(state.page)?.subs.length || 1);
    if (count <= 1) return;
    const s = ((state.sub - 1 + dir + count) % count) + 1;
    go(state.page, s);
  }

  window.addEventListener("hashchange", () => {
    const h = parseHash();
    state.page = h ? h.page : defaultPage();
    state.sub = h ? h.sub : 1;
    render();
  });

  const input = $("pageNo");
  input.addEventListener("focus", () => { input.value = ""; });
  input.addEventListener("blur", () => { input.value = String(state.page); });
  input.addEventListener("input", () => {
    input.value = input.value.replace(/\D/g, "").slice(0, 3);
    if (input.value.length === 3) { const v = input.value; input.blur(); go(v); }
  });

  let typed = "";
  document.addEventListener("keydown", (e) => {
    if (e.target === input || e.ctrlKey || e.metaKey || e.altKey) return;
    if (/^[0-9]$/.test(e.key)) {
      typed += e.key; input.value = typed.padEnd(3, "-");
      if (typed.length === 3) { const v = typed; typed = ""; go(v); }
    } else if (e.key === "ArrowRight") stepSub(1);
    else if (e.key === "ArrowLeft") stepSub(-1);
    else if (e.key === "ArrowDown" || e.key === "PageDown") step(1);
    else if (e.key === "ArrowUp" || e.key === "PageUp") step(-1);
  });

  $("fRed").onclick = () => step(-1);
  $("fGreen").onclick = () => step(1);
  $("fYellow").onclick = () => go(TT_HOME);
  $("fCyan").onclick = () => go(KOOSTE_HOME);
  $("subPrev").onclick = () => stepSub(-1);
  $("subNext").onclick = () => stepSub(1);

  // Pyyhkäisy vasemmalle/oikealle vaihtaa alasivua
  let tx = null;
  document.addEventListener("touchstart", (e) => { tx = e.touches[0].clientX; }, { passive: true });
  document.addEventListener("touchend", (e) => {
    if (tx == null) return;
    const dx = e.changedTouches[0].clientX - tx;
    tx = null;
    if (Math.abs(dx) > 70) stepSub(dx < 0 ? 1 : -1);
  }, { passive: true });

  function tick() {
    const d = new Date();
    $("clock").textContent = ["su", "ma", "ti", "ke", "to", "pe", "la"][d.getDay()] + " " +
      d.getDate() + "." + (d.getMonth() + 1) + ". " + pad2(d.getHours()) + ":" + pad2(d.getMinutes()) + ":" + pad2(d.getSeconds());
  }
  tick();
  setInterval(tick, 1000);

  // ---------- data ----------

  async function load(first) {
    try {
      const [rn, rc] = await Promise.all([
        fetch("news.json", { cache: "no-store" }),
        fetch("config.json", { cache: "no-store" }).catch(() => null),
      ]);
      if (!rn.ok) throw new Error("HTTP " + rn.status);
      state.data = await rn.json();
      try { if (rc && rc.ok) state.config = await rc.json(); } catch {}
      if (!state.config || typeof state.config !== "object") state.config = { yle: null };
      buildPages();
      const g = new Date(state.data.generated);
      $("status").textContent = "Uutiset päivitetty " + pad2(g.getHours()) + "." + pad2(g.getMinutes()) + "  ·  " + state.data.items.length + " juttua";
      if (first) {
        const h = parseHash();
        state.page = h ? h.page : defaultPage();
        state.sub = h ? h.sub : 1;
      }
      if (first || !isTT(state.page)) render();
    } catch (e) {
      $("banner").hidden = false;
      $("banner").textContent = "HÄIRIÖ";
      $("body").replaceChildren(el("p", "row bad", "Uutisia ei saatu ladattua."), el("p", "row dim small", String(e.message || e)));
    }
  }

  document.addEventListener("visibilitychange", () => { if (!document.hidden && state.data) { ttCache.clear(); load(false); } });
  load(true);
})();
