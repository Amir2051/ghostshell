"""Web tools the relay runs for GhostShell's AI: web search, weather and reading a page.
Search uses official APIs only (no scraping of pages that block bots).

The tablet sends only the query, place or URL. Every fetch goes through an opener that refuses
private, loopback, link-local and Tailscale addresses (checked at connect time, redirects included),
so a page link can't be used to reach this PC or the home network.
"""
import html
import html.parser
import ipaddress
import json
import re
import socket
import ssl
import http.client
import urllib.parse
import urllib.request

API_UA = "GhostShellRelay/1.0 (personal home assistant; python-urllib)"
UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
MAX_BYTES = 1_500_000
TIMEOUT = 12


class Blocked(Exception):
    pass


def _public_ip(host, port):
    infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    ips = [i[4][0] for i in infos]
    if not ips:
        raise Blocked("no address")
    for ip in ips:
        a = ipaddress.ip_address(ip.split("%")[0])
        if not a.is_global or a in ipaddress.ip_network("100.64.0.0/10"):
            raise Blocked("address not allowed")
    return ips[0]


class _HTTP(http.client.HTTPConnection):
    def connect(self):
        self.sock = socket.create_connection((_public_ip(self.host, self.port), self.port), self.timeout)


class _HTTPS(http.client.HTTPSConnection):
    def connect(self):
        sock = socket.create_connection((_public_ip(self.host, self.port), self.port), self.timeout)
        self.sock = self._context.wrap_socket(sock, server_hostname=self.host)


class _HTTPHandler(urllib.request.HTTPHandler):
    def http_open(self, req):
        return self.do_open(_HTTP, req)


class _HTTPSHandler(urllib.request.HTTPSHandler):
    def https_open(self, req):
        return self.do_open(_HTTPS, req, context=ssl.create_default_context())


_opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), _HTTPHandler, _HTTPSHandler)


def fetch(url, data=None, ua=UA):
    if urllib.parse.urlsplit(url).scheme not in ("http", "https"):
        raise Blocked("only http and https")
    req = urllib.request.Request(url, data=data, headers={"User-Agent": ua, "Accept-Language": "en"})
    with _opener.open(req, timeout=TIMEOUT) as r:
        ctype = r.headers.get("Content-Type", "")
        raw = r.read(MAX_BYTES)
        charset = r.headers.get_content_charset() or "utf-8"
    return raw.decode(charset, "replace"), ctype


class _Text(html.parser.HTMLParser):
    SKIP = {"script", "style", "noscript", "svg", "nav", "footer", "header", "form", "aside", "iframe"}

    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.out, self.depth, self.title, self.in_title = [], 0, "", False

    def handle_starttag(self, tag, attrs):
        if tag in self.SKIP:
            self.depth += 1
        elif tag == "title":
            self.in_title = True
        elif tag in ("p", "br", "li", "h1", "h2", "h3", "h4", "tr", "div"):
            self.out.append("\n")

    def handle_endtag(self, tag):
        if tag in self.SKIP and self.depth:
            self.depth -= 1
        elif tag == "title":
            self.in_title = False

    def handle_data(self, d):
        if self.in_title:
            self.title += d
        elif not self.depth:
            self.out.append(d)


def _clip(s, n):
    return s if len(s) <= n else s[: n - 1].rsplit(" ", 1)[0] + "…"


def _brave_key():
    import os, eleven_key
    eleven_key.load_env_file()
    return os.environ.get("BRAVE_API_KEY", "").strip()


def _strip(s):
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", s or ""))).strip()


def web(q, limit):
    """Full web results with a Brave Search key (BRAVE_API_KEY in ghostshell/.env), otherwise
    DuckDuckGo's Instant Answer API plus Wikipedia search. Both are official, keyless APIs."""
    out = []
    key = _brave_key()
    if key:
        try:
            g = grounded(q, limit)
            if g:
                return g
        except Exception:
            pass  # fall back to plain web results
        req = urllib.request.Request("https://api.search.brave.com/res/v1/web/search?count=5&q=" + urllib.parse.quote(q),
                                     headers={"X-Subscription-Token": key, "Accept": "application/json", "User-Agent": UA})
        with _opener.open(req, timeout=TIMEOUT) as r:
            for x in json.loads(r.read(MAX_BYTES)).get("web", {}).get("results", [])[:5]:
                out.append("%s — %s (%s)" % (_strip(x.get("title")), _strip(x.get("description")), x.get("url")))
    else:
        ia = json.loads(fetch("https://api.duckduckgo.com/?format=json&no_html=1&skip_disambig=1&q=" + urllib.parse.quote(q), ua=API_UA)[0] or "{}")
        if ia.get("Answer"):
            out.append("Answer: %s" % _strip(str(ia["Answer"])))
        if ia.get("AbstractText"):
            out.append("%s — %s (%s)" % (ia.get("Heading", ""), ia["AbstractText"], ia.get("AbstractURL", "")))
        wk = json.loads(fetch("https://en.wikipedia.org/w/api.php?action=query&list=search&format=json&srlimit=4&srsearch="
                              + urllib.parse.quote(q), ua=API_UA)[0])
        for x in wk.get("query", {}).get("search", []):
            out.append("%s — %s (https://en.wikipedia.org/wiki/%s)" % (
                x["title"], _strip(x.get("snippet")), urllib.parse.quote(x["title"].replace(" ", "_"))))
    if not out:
        return "No results for %r." % q
    return _clip("\n".join("%d. %s" % (i + 1, r) for i, r in enumerate(out)), limit)


WMO = {0: "clear", 1: "mostly clear", 2: "partly cloudy", 3: "overcast", 45: "fog", 48: "freezing fog",
       51: "light drizzle", 53: "drizzle", 55: "heavy drizzle", 56: "freezing drizzle", 57: "freezing drizzle",
       61: "light rain", 63: "rain", 65: "heavy rain", 66: "freezing rain", 67: "freezing rain",
       71: "light snow", 73: "snow", 75: "heavy snow", 77: "snow grains", 80: "light showers", 81: "showers",
       82: "heavy showers", 85: "snow showers", 86: "heavy snow showers", 95: "thunderstorm",
       96: "thunderstorm with hail", 99: "thunderstorm with hail"}


def weather(place, limit):
    place = (place or "").strip()
    if not place:
        return "No place given. Ask the user which city, then remember it with the memory tool."
    g = json.loads(fetch("https://geocoding-api.open-meteo.com/v1/search?count=1&language=en&name=" +
                         urllib.parse.quote(place.split(",")[0].strip()))[0])
    if not g.get("results"):
        return "Couldn't find a place called %r." % place
    p = g["results"][0]
    q = urllib.parse.urlencode({
        "latitude": p["latitude"], "longitude": p["longitude"], "timezone": "auto", "forecast_days": 3,
        "current": "temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m",
        "daily": "weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max",
    })
    w = json.loads(fetch("https://api.open-meteo.com/v1/forecast?" + q)[0])
    c, d = w["current"], w["daily"]
    lines = ["%s, %s: now %.0f°C (feels %.0f°C), %s, humidity %d%%, wind %.0f km/h." % (
        p["name"], p.get("country", ""), c["temperature_2m"], c["apparent_temperature"],
        WMO.get(c["weather_code"], "unknown"), c["relative_humidity_2m"], c["wind_speed_10m"])]
    for i, day in enumerate(("Today", "Tomorrow", d["time"][2] if len(d["time"]) > 2 else "")):
        if i >= len(d["time"]):
            break
        lines.append("%s: %s, %.0f to %.0f°C, rain chance %s%%." % (
            day, WMO.get(d["weather_code"][i], "unknown"), d["temperature_2m_min"][i], d["temperature_2m_max"][i],
            d["precipitation_probability_max"][i]))
    return _clip(" ".join(lines), limit)


def page(url, limit):
    url = (url or "").strip()
    if not re.match(r"^https?://", url):
        url = "https://" + url
    body, ctype = fetch(url)
    if "html" not in ctype and "text" not in ctype:
        return "That link is not a web page (%s)." % (ctype or "unknown type")
    p = _Text()
    p.feed(body)
    text = re.sub(r"[ \t\r\f\v]+", " ", "".join(p.out))
    text = re.sub(r"\s*\n\s*", "\n", text).strip()
    return _clip("%s\n%s" % (p.title.strip(), text), limit)


# ---------------------------------------------------------------- places (OpenStreetMap Nominatim)
# Nominatim's usage policy: at most 1 request a second, an identifying User-Agent, no bulk use.
import math, threading, time as _time
_osm_lock = threading.Lock()
_osm_last = [0.0]


def _osm(path):
    with _osm_lock:
        wait = 1.1 - (_time.time() - _osm_last[0])
        if wait > 0:
            _time.sleep(wait)
        try:
            return json.loads(fetch("https://nominatim.openstreetmap.org" + path, ua=API_UA)[0] or "null")
        finally:
            _osm_last[0] = _time.time()


def _coords(args):
    lat, lon = float(args.get("lat")), float(args.get("lon"))
    if not (-90 <= lat <= 90 and -180 <= lon <= 180):
        raise ValueError
    return lat, lon


def _km(lat1, lon1, lat2, lon2):
    p = math.pi / 180
    a = 0.5 - math.cos((lat2 - lat1) * p) / 2 + math.cos(lat1 * p) * math.cos(lat2 * p) * (1 - math.cos((lon2 - lon1) * p)) / 2
    return 12742 * math.asin(math.sqrt(a))


def reverse(args, limit):
    lat, lon = _coords(args)
    r = _osm("/reverse?format=jsonv2&zoom=18&addressdetails=0&lat=%.6f&lon=%.6f" % (lat, lon))
    if not r or "display_name" not in r:
        return "No address found for %.5f, %.5f." % (lat, lon)
    return _clip("Address: %s" % r["display_name"], limit)


def places(args, limit):
    """Places matching `what` near lat/lon (within ~10 km), nearest first, with distances."""
    lat, lon = _coords(args)
    what = str(args.get("what", "")).strip()[:100]
    if not what:
        return "What kind of place?"
    try:
        b = local(lat, lon, what, limit)
        if b:
            return b
    except Exception:
        pass  # fall back to OpenStreetMap
    out = []
    for d in (0.03, 0.09):  # ~3 km box first, then ~10 km
        vb = "%.5f,%.5f,%.5f,%.5f" % (lon - d, lat + d, lon + d, lat - d)
        res = _osm("/search?format=jsonv2&limit=8&bounded=1&viewbox=%s&q=%s" % (vb, urllib.parse.quote(what))) or []
        if res:
            for x in res:
                km = _km(lat, lon, float(x["lat"]), float(x["lon"]))
                name = x.get("name") or x["display_name"].split(",")[0]
                addr = ", ".join(x["display_name"].split(", ")[1:4])
                out.append((km, "%s (%s) — %s" % (name, x.get("type", "").replace("_", " "), addr)))
            break
    if not out:
        return "Found no %r within about 10 km." % what
    out.sort()
    return _clip("\n".join("%d. %s · %.1f km" % (i + 1, t, km) for i, (km, t) in enumerate(out[:6])), limit)


# ---------------------------------------------------------------- email (optional, read-only IMAP)
# Set MAIL_IMAP_HOST, MAIL_USER and MAIL_APP_PASSWORD in ghostshell/.env to enable. The inbox is
# opened read-only, so nothing is marked as read, moved or sent.
def mail(args, limit):
    import os, imaplib, email, email.header, email.utils, eleven_key
    eleven_key.load_env_file()
    host, user, pw = (os.environ.get(k, "").strip() for k in ("MAIL_IMAP_HOST", "MAIL_USER", "MAIL_APP_PASSWORD"))
    if not (host and user and pw):
        return "NOT_CONFIGURED"
    count = max(1, min(int(args.get("count") or 5), 10))
    who = str(args.get("from", "")).strip()[:80]
    unread = str(args.get("unread", "")).lower() in ("1", "true", "yes")

    def dec(v):
        return "".join(t.decode(c or "utf-8", "replace") if isinstance(t, bytes) else t
                       for t, c in email.header.decode_header(v or ""))

    def body_of(m):
        part = next((p for p in m.walk() if p.get_content_type() == "text/plain" and not p.get_filename()), None)
        if part is None:
            part = next((p for p in m.walk() if p.get_content_type() == "text/html"), None)
        if part is None:
            return ""
        raw = part.get_payload(decode=True) or b""
        text = raw.decode(part.get_content_charset() or "utf-8", "replace")
        if part.get_content_type() == "text/html":
            text = _strip(re.sub(r"(?is)<(script|style).*?</\1>", " ", text))
        text = re.sub(r"(?m)^>.*$", "", text)  # drop quoted replies
        return re.sub(r"\s+", " ", text).strip()

    with imaplib.IMAP4_SSL(host, timeout=20) as box:
        try:
            box.login(user, pw)
        except imaplib.IMAP4.error:
            return "Email login failed: check MAIL_USER and MAIL_APP_PASSWORD in the PC's .env."
        box.select("INBOX", readonly=True)
        crit = ["UNSEEN"] if unread else ["ALL"]
        if who:
            crit += ["FROM", '"%s"' % who.replace('"', "")]
        typ, data = box.search("UTF-8" if who else None, *crit)
        ids = data[0].split()[-count:][::-1] if typ == "OK" and data and data[0] else []
        if not ids:
            return "No %semails%s." % ("unread " if unread else "", " from %s" % who if who else "")
        out = []
        per = max(200, limit // len(ids) - 120)
        for i in ids:
            typ, msg = box.fetch(i, "(BODY.PEEK[]<0.60000>)")
            if typ != "OK" or not msg or not isinstance(msg[0], tuple):
                continue
            m = email.message_from_bytes(msg[0][1])
            name, addr = email.utils.parseaddr(dec(m.get("From")))
            when = m.get("Date", "")
            try:
                when = email.utils.parsedate_to_datetime(when).strftime("%a %d %b %H:%M")
            except Exception:
                pass
            out.append("From %s · %s\nSubject: %s\n%s" % (name or addr, when, dec(m.get("Subject")), _clip(body_of(m), per)))
        box.logout()
    return _clip("\n\n".join(out), limit)


# ---------------------------------------------------------------- Brave Search (needs BRAVE_API_KEY)
BRAVE = "https://api.search.brave.com/res/v1"


def _brave(path, **params):
    key = _brave_key()
    if not key:
        return None
    url = BRAVE + path + "?" + urllib.parse.urlencode({k: v for k, v in params.items() if v not in (None, "")})
    req = urllib.request.Request(url, headers={"X-Subscription-Token": key, "Accept": "application/json", "User-Agent": API_UA})
    with _opener.open(req, timeout=TIMEOUT) as r:
        return json.loads(r.read(MAX_BYTES))


def _snips(x):
    s = x.get("snippets") or x.get("snippet") or ""
    return " … ".join(_strip(t) for t in s) if isinstance(s, list) else _strip(s)


def grounded(q, limit):
    """Brave LLM Context: the relevant text from the best pages, ready for the model to answer from."""
    d = _brave("/llm/context", q=q)
    items = (d or {}).get("grounding", {}).get("generic", [])
    if not items:
        return None
    out, per = [], max(250, limit // min(len(items), 5) - 80)
    for i, x in enumerate(items[:5]):
        out.append("%d. %s (%s)\n%s" % (i + 1, _strip(x.get("title")), x.get("url", ""), _clip(_snips(x), per)))
    return _clip("\n".join(out), limit)


def news(q, limit):
    d = _brave("/news/search", q=q, count=6)
    if d is None:
        return "News search needs a Brave Search key on the PC."
    res = d.get("results", [])
    if not res:
        return "No news found for %r." % q
    out = ["%d. %s — %s (%s, %s)" % (i + 1, _strip(x.get("title")), _clip(_strip(x.get("description")), 220),
                                    (x.get("meta_url") or {}).get("hostname", ""), x.get("age", ""))
           for i, x in enumerate(res[:6])]
    return _clip("\n".join(out), limit)


def media(kind, q, limit):
    """Images or videos: text for the model plus a list the tablet can show as thumbnails."""
    d = _brave("/%s/search" % kind, q=q, count=8, safesearch="strict")
    if d is None:
        return {"result": "Image and video search needs a Brave Search key on the PC.", "media": []}
    items, lines = [], []
    for x in d.get("results", [])[:8]:
        thumb = (x.get("thumbnail") or {}).get("src", "")
        if kind == "images":
            url = (x.get("properties") or {}).get("url") or x.get("url", "")
            extra = x.get("source", "")
        else:
            url = x.get("url", "")
            v = x.get("video") or {}
            extra = " · ".join(t for t in (v.get("creator") or v.get("publisher") or "", v.get("duration") or "") if t)
        if not (thumb.startswith("https://") and url.startswith(("https://", "http://"))):
            continue
        items.append({"title": _strip(x.get("title"))[:120], "thumb": thumb, "url": url, "page": x.get("url", url), "kind": kind[:-1]})
        lines.append("%d. %s%s" % (len(items), _strip(x.get("title")), " (%s)" % extra if extra else ""))
    if not items:
        return {"result": "No %s found for %r." % (kind, q), "media": []}
    return {"result": _clip("Showing %d %s on screen:\n%s" % (len(items), kind, "\n".join(lines)), limit), "media": items}


def local(lat, lon, what, limit):
    """Brave place search near lat/lon; None if there's no key or no result (OpenStreetMap is the fallback)."""
    d = _brave("/local/place_search", q=what, latitude="%.5f" % lat, longitude="%.5f" % lon, count=8)
    res = (d or {}).get("results", [])
    out = []
    for x in res:
        c = x.get("coordinates") or []
        km = _km(lat, lon, float(c[0]), float(c[1])) if len(c) == 2 else None
        addr = (x.get("postal_address") or {}).get("displayAddress", "")
        tel = (x.get("contact") or {}).get("telephone", "")
        cat = ", ".join((x.get("categories") or [])[:2])
        out.append((km if km is not None else 99, "%s%s — %s%s" % (_strip(x.get("title")), " (%s)" % cat if cat else "", addr, " · tel %s" % tel if tel else "")))
    if not out:
        return None
    out.sort()
    return _clip("\n".join("%d. %s%s" % (i + 1, t, " · %.1f km" % km if km != 99 else "") for i, (km, t) in enumerate(out[:6])), limit)


# ---------------------------------------------------------------- conversions, trivia, jokes, words
def _get_json(url, headers=None):
    h = {"User-Agent": API_UA, "Accept": "application/json"}
    h.update(headers or {})
    with _opener.open(urllib.request.Request(url, headers=h), timeout=TIMEOUT) as r:
        return json.loads(r.read(MAX_BYTES))


_UNITS = {  # unit -> (dimension, factor to the base unit)
    "m": ("len", 1), "meter": ("len", 1), "metre": ("len", 1), "km": ("len", 1000), "kilometer": ("len", 1000), "kilometre": ("len", 1000),
    "cm": ("len", .01), "mm": ("len", .001), "mi": ("len", 1609.344), "mile": ("len", 1609.344), "yd": ("len", .9144), "yard": ("len", .9144),
    "ft": ("len", .3048), "foot": ("len", .3048), "feet": ("len", .3048), "in": ("len", .0254), "inch": ("len", .0254), "inches": ("len", .0254),
    "kg": ("mass", 1), "kilogram": ("mass", 1), "g": ("mass", .001), "gram": ("mass", .001), "mg": ("mass", 1e-6), "lb": ("mass", .45359237),
    "lbs": ("mass", .45359237), "pound": ("mass", .45359237), "oz": ("mass", .028349523), "ounce": ("mass", .028349523), "stone": ("mass", 6.35029318),
    "st": ("mass", 6.35029318), "t": ("mass", 1000), "tonne": ("mass", 1000),
    "l": ("vol", 1), "liter": ("vol", 1), "litre": ("vol", 1), "ml": ("vol", .001), "gal": ("vol", 3.785411784), "gallon": ("vol", 3.785411784),
    "qt": ("vol", .946352946), "quart": ("vol", .946352946), "pt": ("vol", .473176473), "pint": ("vol", .473176473), "cup": ("vol", .2365882365),
    "floz": ("vol", .0295735296), "fl oz": ("vol", .0295735296), "tbsp": ("vol", .0147867648), "tsp": ("vol", .00492892159),
    "kmh": ("speed", 1), "km/h": ("speed", 1), "kph": ("speed", 1), "mph": ("speed", 1.609344), "m/s": ("speed", 3.6), "knot": ("speed", 1.852), "kn": ("speed", 1.852),
    "m2": ("area", 1), "sqm": ("area", 1), "km2": ("area", 1e6), "ft2": ("area", .09290304), "sqft": ("area", .09290304), "acre": ("area", 4046.8564224),
    "ha": ("area", 1e4), "hectare": ("area", 1e4),
    "b": ("data", 1), "byte": ("data", 1), "kb": ("data", 1e3), "mb": ("data", 1e6), "gb": ("data", 1e9), "tb": ("data", 1e12),
    "s": ("time", 1), "sec": ("time", 1), "second": ("time", 1), "min": ("time", 60), "minute": ("time", 60), "h": ("time", 3600), "hr": ("time", 3600),
    "hour": ("time", 3600), "day": ("time", 86400), "week": ("time", 604800), "year": ("time", 31557600),
}
_TEMPS = {"c": "c", "celsius": "c", "°c": "c", "f": "f", "fahrenheit": "f", "°f": "f", "k": "k", "kelvin": "k"}
_CURR = {"dollar": "USD", "dollars": "USD", "usd": "USD", "$": "USD", "euro": "EUR", "euros": "EUR", "eur": "EUR", "€": "EUR",
         "pound sterling": "GBP", "gbp": "GBP", "£": "GBP", "sterling": "GBP", "yen": "JPY", "jpy": "JPY", "yuan": "CNY", "rmb": "CNY",
         "rupee": "INR", "rupees": "INR", "franc": "CHF", "swiss franc": "CHF", "canadian dollar": "CAD", "australian dollar": "AUD", "won": "KRW",
         "peso": "MXN", "real": "BRL", "lira": "TRY", "rand": "ZAR", "krona": "SEK", "krone": "NOK", "zloty": "PLN", "dirham": "AED", "riyal": "SAR"}


def _unit(u):
    u = u.strip().lower().replace("²", "2").replace("per hour", "/h")
    if u in _UNITS:
        return u
    if u.endswith("s") and u[:-1] in _UNITS:
        return u[:-1]
    if u.endswith("es") and u[:-2] in _UNITS:
        return u[:-2]
    return None


def convert(args, limit):
    try:
        amount = float(args.get("amount", 1) or 1)
    except (TypeError, ValueError):
        return "Bad arguments."
    a, b = str(args.get("from", "")).strip(), str(args.get("to", "")).strip()
    if not a or not b:
        return "Convert from what to what?"
    al, bl = a.lower(), b.lower()
    if al in _TEMPS and bl in _TEMPS:
        f, t = _TEMPS[al], _TEMPS[bl]
        c = amount if f == "c" else (amount - 32) * 5 / 9 if f == "f" else amount - 273.15
        r = c if t == "c" else c * 9 / 5 + 32 if t == "f" else c + 273.15
        return "%g °%s = %.1f °%s" % (amount, f.upper(), r, t.upper())
    ua, ub = _unit(a), _unit(b)
    if ua and ub:
        da, fa = _UNITS[ua]
        db, fb = _UNITS[ub]
        if da != db:
            return "Can't convert %s to %s." % (a, b)
        return "%g %s = %.6g %s" % (amount, a, amount * fa / fb, b)
    ca = _CURR.get(al, a.upper() if len(a) == 3 and a.isalpha() else None)
    cb = _CURR.get(bl, b.upper() if len(b) == 3 and b.isalpha() else None)
    if not (ca and cb):
        return "I don't know the unit %r or %r." % (a, b)
    try:
        d = _get_json("https://api.frankfurter.app/latest?" + urllib.parse.urlencode({"amount": amount, "from": ca, "to": cb}))
        rate = d["rates"][cb]
        return "%s %s = %s %s (ECB rate of %s)" % (format(amount, ",g"), ca, format(round(rate, 2), ",.2f"), cb, d.get("date", "today"))
    except Exception:
        return "Couldn't get exchange rates for %s to %s." % (ca, cb)


_TRIVIA_CATS = {"general": 9, "book": 10, "film": 11, "movie": 11, "music": 12, "tv": 14, "game": 15, "science": 17, "nature": 17,
                "computer": 18, "tech": 18, "math": 19, "myth": 20, "sport": 21, "geography": 22, "history": 23, "politic": 24,
                "art": 25, "celebr": 26, "animal": 27, "vehicle": 28, "car": 28, "comic": 29, "anime": 31, "cartoon": 32}


def trivia(topic, limit):
    import html as _h
    import random
    cat = next((v for k, v in _TRIVIA_CATS.items() if k in topic.lower()), None)
    q = {"amount": 1, "type": "multiple"}
    if cat:
        q["category"] = cat
    try:
        d = _get_json("https://opentdb.com/api.php?" + urllib.parse.urlencode(q))
        x = d["results"][0]
    except Exception:
        return "The trivia service didn't answer. Make up a fun trivia question yourself."
    opts = [_h.unescape(o) for o in x["incorrect_answers"]] + [_h.unescape(x["correct_answer"])]
    random.shuffle(opts)
    letters = "ABCD"
    ans = letters[opts.index(_h.unescape(x["correct_answer"]))]
    return ("TRIVIA (%s, %s): %s\n%s\nANSWER (secret until the user guesses): %s) %s" % (
        _h.unescape(x["category"]), x["difficulty"], _h.unescape(x["question"]),
        "\n".join("%s) %s" % (letters[i], o) for i, o in enumerate(opts)), ans, _h.unescape(x["correct_answer"])))


def joke(limit):
    try:
        return "Joke: " + _get_json("https://icanhazdadjoke.com/")["joke"]
    except Exception:
        return "The joke service didn't answer. Tell a clean, short joke of your own."


_WORDS = ["serendipity", "ephemeral", "sonder", "petrichor", "luminous", "mellifluous", "halcyon", "eloquent", "resilience", "wanderlust",
          "ineffable", "sanguine", "ebullient", "quintessential", "labyrinth", "nebulous", "zenith", "solace", "vivacious", "ethereal",
          "candor", "epiphany", "gregarious", "meticulous", "nostalgia", "panacea", "ubiquitous", "whimsical", "tenacious", "eclectic",
          "benevolent", "cacophony", "dauntless", "effervescent", "felicity", "gossamer", "harbinger", "idyllic", "jubilant", "kinetic",
          "lucid", "mercurial", "nonchalant", "opulent", "paradigm", "quixotic", "reverie", "sublime", "tranquil", "umbra", "verdant",
          "wistful", "xenial", "yearn", "zephyr", "aplomb", "bucolic", "cogent", "demure", "enigma"]


def word(limit):
    import datetime
    w = _WORDS[datetime.date.today().toordinal() % len(_WORDS)]
    try:
        d = _get_json("https://api.dictionaryapi.dev/api/v2/entries/en/" + urllib.parse.quote(w))[0]
        m = d["meanings"][0]
        df = m["definitions"][0]
        ex = df.get("example", "")
        return "Word of the day: %s (%s) — %s%s" % (w, m.get("partOfSpeech", ""), df["definition"], " Example: " + ex if ex else "")
    except Exception:
        return "Word of the day: %s. Explain what it means and use it in a sentence." % w


def run(name, args):
    limit = max(300, min(int(args.get("max") or 2500), 4000))
    try:
        if name == "web":
            return web(str(args.get("q", ""))[:300], limit)
        if name == "weather":
            return weather(str(args.get("place", ""))[:120], limit)
        if name == "page":
            return page(str(args.get("url", ""))[:2000], limit)
        if name == "aegis":
            import ghost_aegis
            return ghost_aegis.run(args, limit)
        if name == "convert":
            return convert(args, limit)
        if name == "trivia":
            return trivia(str(args.get("q", ""))[:60], limit)
        if name == "joke":
            return joke(limit)
        if name == "word":
            return word(limit)
        if name == "news":
            return news(str(args.get("q", ""))[:300], limit)
        if name in ("images", "videos"):
            return media(name, str(args.get("q", ""))[:300], limit)
        if name == "places":
            return places(args, limit)
        if name == "reverse":
            return reverse(args, limit)
        if name == "mail":
            return mail(args, limit)
        return "Unknown tool."
    except Blocked as e:
        return "Blocked: %s." % e
    except (ValueError, TypeError):
        return "Bad arguments."
    except Exception as e:
        return "Lookup failed (%s)." % e.__class__.__name__
