package com.opencchat.app

import android.os.Handler
import android.os.Looper
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Lightweight OpenGraph link-preview service.
 * Port of OpenChat/LinkPreviewService.cs:
 *   1. realistic Chrome headers + gzip + redirects (OkHttp);
 *   2. og:* + twitter:* + JSON-LD + <title>/meta parsing;
 *   3. smart URL fallback (never a broken/empty card), including Ozon short links.
 * Cache is in-memory; the preview is attached to the message and persisted with it.
 */
object LinkPreviewService {

    const val MAX_BYTES = 100 * 1024
    const val TIMEOUT_MS = 5000L

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val main = Handler(Looper.getMainLooper())
    private val cache = ConcurrentHashMap<String, LinkPreviewData>()

    fun normalizeKey(url: String?): String = (url ?: "").trim().lowercase()

    /** First http(s) URL in a text message, without trailing punctuation. */
    fun firstUrl(text: String): String? {
        if (text.isBlank()) return null
        val match = Regex("https?://[^\\s<>\"']+", RegexOption.IGNORE_CASE).find(text) ?: return null
        var url = match.value.trim()
        while (url.isNotEmpty() && url.last() in ".,;:!?)]}>»”’") {
            url = url.substring(0, url.length - 1)
        }
        return if (isSafeHttpUrl(url)) url else null
    }

    /** Get preview: cache -> fetch -> smart fallback. Callback always on the main thread. */
    fun getPreview(url: String, callback: (LinkPreviewData?) -> Unit) {
        if (!isSafeHttpUrl(url)) {
            main.post { callback(null) }
            return
        }
        val key = normalizeKey(url)
        cache[key]?.let { cached ->
            main.post { callback(if (cached.hasContent) cached else null) }
            return
        }

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header(
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8"
            )
            .header("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8")
            .header("Sec-Fetch-Mode", "navigate")
            .header("Sec-Fetch-Site", "none")
            .header("Sec-Fetch-Dest", "document")
            .header("Sec-Fetch-User", "?1")
            .header("Upgrade-Insecure-Requests", "1")
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                deliver(url, key, buildUrlFallback(url), callback)
            }

            override fun onResponse(call: Call, response: Response) {
                var data: LinkPreviewData? = null
                try {
                    response.use { resp ->
                        if (resp.isSuccessful) {
                            val contentType = resp.header("Content-Type") ?: ""
                            val isPage = contentType.isEmpty() ||
                                contentType.contains("html", true) ||
                                contentType.contains("text", true)
                            if (isPage) {
                                val html = readFirstBytes(resp.body?.byteStream(), MAX_BYTES)
                                if (html.isNotEmpty() && !looksLikeAntiBot(html)) {
                                    val effectiveUrl = resp.request.url.toString()
                                    data = parseOpenGraph(html, URI(effectiveUrl), effectiveUrl)
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    data = null
                }
                if (data == null || !data!!.hasContent) data = buildUrlFallback(url)
                deliver(url, key, data, callback)
            }
        })
    }

    private fun deliver(url: String, key: String, data: LinkPreviewData?, callback: (LinkPreviewData?) -> Unit) {
        if (data != null && data.hasContent) cache[key] = data
        val result = if (data != null && data.hasContent) data else null
        main.post { callback(result) }
    }

    fun isSafeHttpUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.startsWith("http://", true) || url.startsWith("https://", true)
    }

    // ------------------------------------------------------------------
    //  level 1 + 2: fetch and parse
    // ------------------------------------------------------------------

    private fun readFirstBytes(stream: InputStream?, maxBytes: Int): String {
        if (stream == null) return ""
        return try {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (total < maxBytes) {
                val read = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (read <= 0) break
                out.write(buf, 0, read)
                total += read
            }
            String(out.toByteArray(), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    private fun looksLikeAntiBot(html: String): Boolean {
        if (html.isBlank()) return true
        if (html.length < 200) return true
        val low = html.lowercase()
        val hasMeta = low.contains("og:title") || low.contains("twitter:title") ||
            low.contains("<title") || low.contains("application/ld+json")
        if (hasMeta) return false
        return low.contains("captcha") || low.contains("robot") || low.contains("access denied") ||
            low.contains("доступ запрещен") || low.contains("подтвердите, что вы не робот") ||
            low.contains("checking your browser") || low.contains("just a moment") ||
            low.contains("cloudflare") || low.contains("incapsula") || low.contains("are you human")
    }

    /** og:* + twitter:* + JSON-LD + <title>/meta on <head>. */
    fun parseOpenGraph(html: String, baseUri: URI?, url: String): LinkPreviewData? {
        if (html.isBlank()) return null
        var head = html
        val hm = Regex("<head\\b[^>]*>(.*?)</head>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)
        if (hm != null) {
            head = hm.groupValues[1]
        } else {
            val end = html.indexOf("</head>", ignoreCase = true)
            if (end > 0) head = html.substring(0, end)
        }

        val d = LinkPreviewData(url = url)

        // site name: og:site_name -> known service -> domain
        var site = metaContent(head, "og:site_name")
        if (site.isEmpty()) site = knownServiceName(domainOf(url))
        if (site.isEmpty()) site = domainOf(url)
        d.siteName = htmlDecode(site)

        // JSON-LD
        var ldName = ""
        var ldDesc = ""
        var ldImage = ""
        val ld = extractJsonLd(html)
        if (ld.isNotEmpty()) {
            ldName = jsonLdString(ld, "name")
            ldDesc = jsonLdString(ld, "description")
            if (ldDesc.isEmpty()) ldDesc = jsonLdString(ld, "slogan")
            ldImage = jsonLdImage(ld)
        }

        // title: og -> twitter -> JSON-LD -> <title>
        var title = metaContent(head, "og:title")
        if (title.isEmpty()) title = metaContent(head, "twitter:title")
        if (title.isEmpty()) title = ldName
        if (title.isEmpty()) title = titleTag(head)
        d.title = htmlDecode(title.trim())

        // description: og -> twitter -> JSON-LD -> meta description
        var desc = metaContent(head, "og:description")
        if (desc.isEmpty()) desc = metaContent(head, "twitter:description")
        if (desc.isEmpty()) desc = ldDesc
        if (desc.isEmpty()) desc = metaContent(head, "description")
        d.description = htmlDecode(desc.trim())

        // image: og -> twitter -> JSON-LD, absolute
        var image = metaContent(head, "og:image")
        if (image.isEmpty()) image = metaContent(head, "og:image:url")
        if (image.isEmpty()) image = metaContent(head, "twitter:image")
        if (image.isEmpty()) image = metaContent(head, "twitter:image:src")
        if (image.isEmpty()) image = ldImage
        if (image.isNotEmpty()) {
            val img = htmlDecode(image.trim())
            try {
                val abs = if (baseUri != null) baseUri.resolve(img) else URI(img)
                if (isSafeHttpUrl(abs.toString())) d.imageUrl = abs.toString()
            } catch (_: Exception) {
            }
        }

        return d
    }

    // ------------------------------------------------------------------
    //  level 3: smart fallback (never a broken card)
    // ------------------------------------------------------------------

    fun buildUrlFallback(url: String): LinkPreviewData {
        val clean = cleanUrl(url)
        val domain = domainOf(url)
        var site = knownServiceName(domain)
        if (site.isEmpty()) site = domain

        val shortLink = isShortLink(url)
        val slug = if (shortLink) "" else slugTitle(url)
        val title: String = when {
            slug.isNotEmpty() -> slug
            shortLink -> {
                if (knownServiceName(domain) == "OZON") "Товар или подборка на Ozon"
                else "Перейти по короткой ссылке"
            }
            site.isNotEmpty() -> site
            else -> clean
        }
        val description = if (clean.isNotEmpty()) clean else url

        return LinkPreviewData(
            url = url,
            siteName = site,
            title = title,
            description = description,
            imageUrl = ""
        )
    }

    fun knownServiceName(host: String?): String {
        if (host.isNullOrBlank()) return ""
        var h = host.trim().lowercase()
        if (h.startsWith("www.")) h = h.substring(4)

        val map = listOf(
            "ozon.ru" to "OZON", "ozon.by" to "OZON", "ozon.kz" to "OZON",
            "wildberries.ru" to "Wildberries", "wb.ru" to "Wildberries", "wbbasket.ru" to "Wildberries",
            "music.youtube.com" to "YouTube Music", "youtube.com" to "YouTube", "youtu.be" to "YouTube",
            "github.com" to "GitHub", "github.io" to "GitHub",
            "habr.com" to "Habr", "wikipedia.org" to "Wikipedia",
            "aliexpress.ru" to "AliExpress", "aliexpress.com" to "AliExpress",
            "avito.ru" to "Avito", "kinopoisk.ru" to "Kinopoisk", "kinopoisk.com" to "Kinopoisk",
            "yandex.ru" to "Yandex", "ya.ru" to "Yandex", "vk.com" to "VK", "vk.ru" to "VK",
            "vk.cc" to "VK", "t.me" to "Telegram", "telegram.org" to "Telegram",
            "litres.ru" to "Litres", "market.yandex.ru" to "Яндекс.Маркет",
            "m.ok.ru" to "OK", "ok.ru" to "OK",
            "google.com" to "Google", "apple.com" to "Apple",
            "microsoft.com" to "Microsoft", "amazon.com" to "Amazon"
        )
        for ((dom, name) in map) {
            if (h == dom || h.endsWith(".$dom")) return name
        }
        return ""
    }

    private val skipSegments = setOf(
        "product", "products", "category", "categories", "catalog", "catalogs", "item", "items",
        "p", "d", "c", "cmd", "article", "articles", "news", "about", "page", "pages",
        "shop", "store", "goods", "good", "buy", "detail", "details", "section", "section_id",
        "brand", "brands", "com", "ru", "www", "index", "index.html", "index.php",
        "search", "tag", "tags", "id", "ref", "campaign", "t"
    )

    fun slugTitle(url: String): String {
        return try {
            val u = URI(url)
            val path = u.path ?: return ""
            val segs = path.split('/').filter { it.isNotEmpty() }
            for (i in segs.indices.reversed()) {
                var seg = stripExt(segs[i])
                if (seg.length <= 1) continue
                if (skipSegments.contains(seg.lowercase())) continue
                if (isNumeric(seg)) continue
                val core = stripTrailingId(seg)
                if (core.length <= 1) continue
                if (isRandomCode(core)) continue
                var spaced = core.replace('-', ' ').replace('_', ' ').replace('+', ' ')
                spaced = Regex("\\s+").replace(spaced, " ").trim()
                if (spaced.isEmpty()) continue
                if (isNumeric(spaced.replace(" ", ""))) continue
                val decoded = try {
                    URLDecoder.decode(spaced, "UTF-8")
                } catch (_: Exception) {
                    spaced
                }
                return capitalizeFirst(decoded)
            }
            // no slug -> section name (still skipping random codes / /t/)
            for (i in segs.indices.reversed()) {
                val seg = stripExt(segs[i])
                if (seg.isEmpty() || isNumeric(seg)) continue
                if (skipSegments.contains(seg.lowercase())) continue
                if (isRandomCode(seg)) continue
                return capitalizeFirst(seg.replace('-', ' ').replace('_', ' '))
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    /** Short redirect link (/t/...) or a single short random alphanumeric code. */
    fun isShortLink(url: String): Boolean {
        return try {
            val u = URI(url)
            var host = (u.host ?: "").lowercase()
            if (host.startsWith("www.")) host = host.substring(4)
            val segs = (u.path ?: "").split('/').filter { it.isNotEmpty() }

            // Ozon / generic short-redirect prefix /t/
            if (segs.isNotEmpty() && segs[0].equals("t", true)) return true

            val shortService = host == "vk.cc" || host.endsWith(".vk.cc") ||
                host == "vk.ru" || host.endsWith(".vk.ru") ||
                host == "youtu.be" || host.endsWith(".youtu.be") ||
                host == "ozon.ru" || host.endsWith(".ozon.ru")

            val meaningful = ArrayList<String>()
            for (raw in segs) {
                val s = stripExt(raw)
                if (s.isEmpty() || isNumeric(s) || skipSegments.contains(s.lowercase())) continue
                meaningful.add(s)
            }
            if (meaningful.size <= 1) {
                if (meaningful.size == 1 && isRandomCode(meaningful[0])) return true
                if (shortService && meaningful.size <= 1) return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    /** Short random alphanumeric token without words (9ivyrtg, dQw4w9WgXcQ, abc123). */
    fun isRandomCode(s: String): Boolean {
        if (s.isEmpty()) return false
        if (s.contains('-') || s.contains('_') || s.contains(' ') || s.contains('.')) return false
        val len = s.length
        if (len < 4 || len > 16) return false
        if (!s.all { it.isLetterOrDigit() }) return false
        if (skipSegments.contains(s.lowercase())) return false

        var hasDigit = false
        var hasLetter = false
        for (ch in s) {
            if (ch.isDigit()) hasDigit = true
            else if (ch.isLetter()) hasLetter = true
        }
        if (hasDigit && hasLetter) return true
        if (!hasVowel(s)) return true
        return false
    }

    private fun hasVowel(s: String): Boolean {
        val vowels = "aeiouyAEIOUYаеёиоуыэюяАЕЁИОУЫЭЮЯ"
        for (ch in s) if (vowels.indexOf(ch) >= 0) return true
        return false
    }

    /** Cleaned page address without long UTM markers / fragments. */
    fun cleanUrl(url: String): String {
        return try {
            val u = URI(url)
            var host = u.host ?: ""
            if (host.startsWith("www.")) host = host.substring(4)
            var path = u.path ?: ""
            if (path.length > 1 && path.endsWith("/")) path = path.substring(0, path.length - 1)
            val query = cleanQuery(u.query ?: "")
            var result = host + path
            if (query.isNotEmpty()) result += "?" + query
            result
        } catch (_: Exception) {
            var s = url
            val hash = s.indexOf('#')
            if (hash >= 0) s = s.substring(0, hash)
            s = Regex(
                "[?&](utm_[^=&]+|ref|referrer|source|from|gclid|fbclid|yclid|track|tracking|campaign|_ga)=[^&]*",
                RegexOption.IGNORE_CASE
            ).replace(s, "")
            s = Regex("^https?://", RegexOption.IGNORE_CASE).replace(s, "")
            s.trimEnd('/', '?', '&')
        }
    }

    private val trackingParams = setOf(
        "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id",
        "utm_name", "utm_reader", "utm", "ref", "referrer", "source", "from", "gclid",
        "fbclid", "yclid", "track", "tracking", "campaign", "_ga", "_gid",
        "mc_cid", "mc_eid", "sessionid", "session_id", "sid", "__cf_chl_tk"
    )

    private fun cleanQuery(query: String): String {
        if (query.isEmpty()) return ""
        val q = if (query.startsWith("?")) query.substring(1) else query
        val kept = StringBuilder()
        for (part in q.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val name = (if (eq >= 0) part.substring(0, eq) else part).lowercase()
            val tracking = name.startsWith("utm_") || trackingParams.contains(name)
            if (tracking) continue
            if (kept.isNotEmpty()) kept.append('&')
            kept.append(part)
        }
        return kept.toString()
    }

    private fun stripExt(seg: String): String {
        val exts = arrayOf(".html", ".htm", ".php", ".aspx", ".jsp", ".json")
        for (e in exts) {
            if (seg.endsWith(e, true)) return seg.substring(0, seg.length - e.length)
        }
        return seg
    }

    private fun stripTrailingId(value: String): String {
        var s = value
        s = Regex("-\\d{3,}$").replace(s, "")
        s = Regex("\\d{4,}$").replace(s, "")
        s = Regex("-(p|d|c|id|item|product)-?\\d+$", RegexOption.IGNORE_CASE).replace(s, "")
        return s.trimEnd('-', '_')
    }

    private fun isNumeric(s: String): Boolean = s.isNotEmpty() && s.all { it.isDigit() }

    private fun capitalizeFirst(s: String): String {
        if (s.isEmpty()) return s
        if (s.length == 1) return s.uppercase()
        return s.substring(0, 1).uppercase() + s.substring(1)
    }

    // ------------------------------------------------------------------
    //  JSON-LD / meta helpers
    // ------------------------------------------------------------------

    private fun extractJsonLd(html: String): String {
        val sb = StringBuilder()
        val re = Regex(
            "<script[^>]+type\\s*=\\s*[\"']application/ld\\+json[\"'][^>]*>(.*?)</script>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        for (m in re.findAll(html)) {
            val v = m.groupValues.getOrNull(1) ?: ""
            if (v.isNotEmpty()) {
                sb.append(v)
                sb.append('\n')
            }
        }
        return sb.toString()
    }

    private fun jsonLdString(json: String, key: String): String {
        val k = Regex.escape(key)
        val m = Regex(
            "[\"']$k[\"']\\s*:\\s*[\"']((?:\\\\.|[^\"'\\\\])*)[\"']",
            RegexOption.IGNORE_CASE
        ).find(json) ?: return ""
        var v = m.groupValues[1]
        v = v.replace("\\\"", "\"").replace("\\'", "'").replace("\\n", " ")
            .replace("\\/", "/").replace("\\\\", "\\")
        return htmlDecode(v).trim()
    }

    private fun jsonLdImage(json: String): String {
        val re = Regex(
            "[\"']image[\"']\\s*:\\s*(?:[\"']((?:\\\\.|[^\"'\\\\])*)[\"']|\\{[^}]*[\"'](?:url|contentUrl)[\"']\\s*:\\s*[\"']((?:\\\\.|[^\"'\\\\])*)[\"']|\\[\\s*[\"']((?:\\\\.|[^\"'\\\\])*)[\"'])",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val m = re.find(json) ?: return ""
        val v = when {
            m.groupValues[1].isNotEmpty() -> m.groupValues[1]
            m.groupValues[2].isNotEmpty() -> m.groupValues[2]
            else -> m.groupValues[3]
        }
        return v.replace("\\\"", "\"").replace("\\/", "/").replace("\\\\", "\\").trim()
    }

    private fun metaContent(head: String, name: String): String {
        val n = Regex.escape(name)
        val opts = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        val m1 = Regex(
            "<meta[^>]+(?:property|name)\\s*=\\s*[\"']$n[\"'][^>]*content\\s*=\\s*[\"']([^\"']*)[\"']",
            opts
        ).find(head)
        if (m1 != null) return m1.groupValues[1]
        val m2 = Regex(
            "<meta[^>]+content\\s*=\\s*[\"']([^\"']*)[\"'][^>]*(?:property|name)\\s*=\\s*[\"']$n[\"']",
            opts
        ).find(head)
        if (m2 != null) return m2.groupValues[1]
        return ""
    }

    private fun titleTag(head: String): String {
        val m = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(head)
        return m?.groupValues?.getOrNull(1)?.trim() ?: ""
    }

    fun domainOf(url: String): String = try {
        URI(url).host ?: ""
    } catch (_: Exception) {
        ""
    }

    private fun htmlDecode(value: String): String {
        if (value.isEmpty()) return value
        var s = value
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
        s = Regex("&#(\\d+);").replace(s) { m ->
            val code = m.groupValues[1].toIntOrNull() ?: 0
            if (code > 0) String(Character.toChars(code)) else m.value
        }
        s = Regex("&#x([0-9a-fA-F]+);").replace(s) { m ->
            val code = m.groupValues[1].toIntOrNull(16) ?: 0
            if (code > 0) String(Character.toChars(code)) else m.value
        }
        return s
    }
}
