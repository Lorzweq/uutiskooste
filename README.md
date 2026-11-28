# Uutiskooste

Ylen Teksti-TV ja suomalaisten uutissivujen otsikot yhdessä tekstitv-tyylisessä näkymässä. Toimii selaimessa ja Android-sovelluksena.

| Sivu | Sisältö |
|---|---|
| 100–899 | **Ylen Teksti-TV** oikeilla sivunumeroilla (100 etusivu, 201 urheilu, 400 sää jne.) |
| 900 | Uutiskoosteen hakemisto |
| 901 | Kaikki uutiset |
| 902–909 | Kotimaa, ulkomaat, talous, urheilu, tekniikka, maakunnat, selkouutiset ja English, på svenska |
| 910– | Lähteet: noin 30 mediaa (Yle, HS, IS, IL, MTV, Kauppalehti, Talouselämä, Tivi, Aamulehti, Turun Sanomat, maakuntalehdet, HBL ym.) |
| 999 | Yksityisyys: tarkistus ja asetukset |

Sivunumeron voi näppäillä yläkulmaan. Värinapit: punainen edellinen sivu, vihreä seuraava, keltainen Teksti-TV, syaani uutiset. Alasivuja (esim. 1/3) vaihdetaan nuolista tai pyyhkäisemällä. Teksti-TV-sivujen sivunumerot ovat linkkejä.

## Käyttöönotto

1. Puske koodi GitHubiin `main`-haaraan (julkinen repo).
2. *Settings → Pages → Source*: **GitHub Actions**.
3. *Actions* → *Päivitä uutiset* → *Run workflow*. Sivu: `https://<käyttäjä>.github.io/uutiskooste/`

### Ylen Teksti-TV (ilmainen, 5 min)

1. Hae ilmaiset API-avaimet: <https://developer.yle.fi> → *API-avaimet* (vaatii Yle Tunnuksen).
2. Repossa: *Settings → Secrets and variables → Actions → New repository secret*:
   - `YLE_APP_ID` = app_id
   - `YLE_APP_KEY` = app_key
3. Aja *Päivitä uutiset* uudelleen. Sivut 100–899 toimivat, ja sovellus aukeaa sivulta 100.

Ylen rajapinnan ehdot: vain ei-kaupalliseen käyttöön, sisältöä ei saa muokata eikä jakaa eteenpäin, ja Ylen nimi näytetään. Sivut haetaan suoraan Yleltä katsomishetkellä, eikä niitä tallenneta mihinkään.

### Android-sovellus

GitHub kääntää sovelluksen automaattisesti, kun `android/`-kansio muuttuu (tai *Actions* → *Android-sovellus* → *Run workflow*).

1. Avaa puhelimella: `https://github.com/<käyttäjä>/uutiskooste/releases/download/apk/uutiskooste.apk`
2. Salli asennus tuntemattomista lähteistä, kun puhelin kysyy.
3. Päivitykset asentuvat vanhan päälle samalla tavalla.

Sovellus avaa jutut omaan yksityiseen ikkunaansa: Firefoxia tai muuta selainta ei tarvita.

## Yksityisyys

**Web-sivu**
- Content-Security-Policy: selain saa ottaa yhteyttä vain omaan osoitteeseen ja Ylen Teksti-TV-rajapintaan. Kaikki muu estetään.
- Ei evästeitä, ei taustaprosesseja, ei referreriä.
- Laitteelle tallennetaan vain luetut linkit ja avaustapa (sivu 999 näyttää ja tyhjentää ne).

**Android-sovellus**
- Seurantaskriptit ja mainosverkot estetään (noin 310 000 domainia: StevenBlack hosts, Hagezi Pro++ ja omat lisäykset `android/blocklist-extra.txt`).
- Kolmansien osapuolten evästeet estetty. Evästeet ja sivustojen tallennukset pyyhitään aina, kun sovelluksesta poistutaan.
- Ei lupia sijaintiin, kameraan, mikrofoniin tai yhteystietoihin. Ainoa lupa on internet.
- Geneerinen user agent ilman puhelimen mallia, eikä sovelluksen nimeä lähetetä (X-Requested-With).
- Linkit eivät voi avata muita sovelluksia (intent:, market: jne. estetty).
- Juttuikkunan yläpalkki näyttää, montako seurantapyyntöä estettiin.

**Mitä EI piiloteta:** IP-osoite näkyy GitHub Pagesille, Ylelle (Teksti-TV) ja uutissivulle, kun avaat jutun.

### Automaattinen tarkistus

`tests/tarkista.py` avaa sivun oikeassa selaimessa ja nauhoittaa jokaisen verkkopyynnön (25 tarkistusta). Ylen rajapinta simuloidaan. Testi ajetaan ennen jokaista julkaisua: **jos yksikin tarkistus epäonnistuu, sivua ei julkaista.**

```bash
pip install playwright && python -m playwright install chromium
python tests/tarkista.py
```

## Paikallisesti

```bash
python fetch.py                       # YLE_APP_ID=... YLE_APP_KEY=... python fetch.py
python -m http.server -d site 8000
```

## Syötteet

`feeds.json`: `feeds`-listan syötteet ja `categories`-aiheet. Jos syötteellä on `home`-kenttä ja osoite ei toimi, skripti etsii syötteen lehden etusivulta automaattisesti ja kertoo lokissa löytyneen osoitteen. Saman `id`:n syötteet yhdistetään yhdeksi lähteeksi, ja `cat` lisää jutut aihesivulle. Jos syöte ei vastaa, lähde näkyy merkinnällä "(ei saatu)", ja muut toimivat normaalisti.

## Huomioita

- Sovellus allekirjoitetaan repon avaimella (`android/app/uutiskooste.keystore`), jotta päivitykset asentuvat vanhan päälle. Avain on julkinen, joten asenna sovellus vain tämän repon Releases-sivulta. Oman salaisen avaimen voi antaa Secretseillä (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`).
- GitHub pysäyttää ajastetut ajot, jos repossa ei ole ollut toimintaa 60 päivään. Ne saa takaisin päälle Actions-välilehdeltä.
