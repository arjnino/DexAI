package com.example.dexai.selfdev

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class WebSearchResult(
    val title: String,
    val url: String,
    val snippet: String
)

/**
 * Strict domain-allowlisted, HTTPS-only, SSRF-hardened web research utilities
 * for Self-Evolution (developer docs, Kotlin/Android best practices, AI papers/APIs).
 */
class WebResearchTools(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(false)
        .build(),
    private val allowedDomains: Set<String> = DEFAULT_ALLOWED_DOMAINS,
    private val dnsResolver: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() }
) {
    fun validateUrl(rawUrl: String): Result<URI> = runCatching {
        val uri = URI(rawUrl.trim())
        val scheme = uri.scheme?.lowercase() ?: error("Missing URL scheme")
        require(scheme == "https") { "Only https:// URLs are allowed (got $scheme://)" }
        val host = uri.host?.lowercase()?.trimEnd('.') ?: error("Missing host")
        require(host != "localhost" && !host.endsWith(".local")) { "Loopback/local host blocked: $host" }
        require(isAllowedDomain(host)) { "Domain '$host' is not in the research allowlist." }

        val addrs = dnsResolver(host)
        require(addrs.isNotEmpty()) { "Could not resolve host: $host" }
        addrs.forEach { addr ->
            require(!addr.isLoopbackAddress && !addr.isSiteLocalAddress && !addr.isLinkLocalAddress && !addr.isAnyLocalAddress && !addr.isMulticastAddress) {
                "Private/internal IP blocked for host $host"
            }
        }
        uri
    }

    fun isAllowedDomain(host: String): Boolean {
        val clean = host.lowercase().trimEnd('.')
        return allowedDomains.any { allowed ->
            clean == allowed || clean.endsWith(".$allowed")
        }
    }

    suspend fun search(query: String, maxResults: Int = 6, preferredDomain: String = ""): Result<List<WebSearchResult>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val trimmed = query.trim()
                require(trimmed.isNotBlank()) { "Search query must not be empty" }
                val effectiveQuery = if (preferredDomain.isNotBlank()) {
                    val d = preferredDomain.trim().lowercase().removePrefix("https://").removePrefix("http://").substringBefore('/')
                    require(isAllowedDomain(d)) { "Preferred domain '$d' is not in the research allowlist." }
                    "site:$d $trimmed"
                } else {
                    trimmed
                }
                val enc = URLEncoder.encode(effectiveQuery, "UTF-8")
                val url = "https://html.duckduckgo.com/html/?q=$enc"
                validateUrl(url).getOrThrow()

                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "DexAI-Android-Research/1.0")
                    .get()
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("Search HTTP ${resp.code}")
                    val html = resp.body?.string().orEmpty()
                    parseDuckDuckGoHtml(html, maxResults.coerceIn(1, 10))
                }
            }
        }

    suspend fun fetchUrl(rawUrl: String, maxChars: Int = 14_000): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val uri = validateUrl(rawUrl).getOrThrow()
            val req = Request.Builder()
                .url(uri.toString())
                .header("User-Agent", "DexAI-Android-Research/1.0")
                .header("Accept", "text/html,text/plain,application/json,text/markdown")
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (resp.code in 300..399) {
                    val loc = resp.header("Location").orEmpty()
                    error("Redirect blocked (HTTP ${resp.code}) -> ${loc.take(120)}")
                }
                if (!resp.isSuccessful) error("Fetch HTTP ${resp.code}")
                val raw = resp.body?.string().orEmpty().take(250_000)
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                val text = if ("html" in ct) stripHtml(raw) else raw
                text.trim().take(maxChars.coerceIn(500, 20_000))
            }
        }
    }

    internal fun parseDuckDuckGoHtml(html: String, limit: Int): List<WebSearchResult> {
        val linkRegex = Regex("""class="result__a"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val snippetRegex = Regex("""class="result__snippet"[^>]*>(.*?)</(?:a|div)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val links = linkRegex.findAll(html).toList()
        val snippets = snippetRegex.findAll(html).map { cleanEntities(stripHtml(it.groupValues[1])) }.toList()
        val out = mutableListOf<WebSearchResult>()
        for ((idx, m) in links.withIndex()) {
            if (out.size >= limit) break
            val rawHref = cleanEntities(m.groupValues[1])
            val resolved = unwrapDuckDuckGoRedirect(rawHref)
            val title = cleanEntities(stripHtml(m.groupValues[2])).trim()
            if (title.isBlank() || resolved.isBlank()) continue
            out.add(WebSearchResult(title = title, url = resolved, snippet = snippets.getOrNull(idx).orEmpty().take(260)))
        }
        return out
    }

    private fun unwrapDuckDuckGoRedirect(href: String): String {
        val uddg = Regex("""[?&]uddg=([^&]+)""").find(href)?.groupValues?.get(1)
        return if (uddg != null) runCatching { URLDecoder.decode(uddg, "UTF-8") }.getOrDefault(href)
        else if (href.startsWith("//")) "https:$href"
        else href
    }

    internal fun stripHtml(html: String): String = html
        .replace(Regex("""<(script|style|noscript)[^>]*>.*?</\1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
        .replace(Regex("""<[^>]+>"""), " ")
        .let(::cleanEntities)
        .replace(Regex("""\s+"""), " ")
        .trim()

    private fun cleanEntities(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
        .replace("&nbsp;", " ")

    companion object {
        val DEFAULT_ALLOWED_DOMAINS = setOf(
            "developer.android.com",
            "kotlinlang.org",
            "github.com",
            "api.github.com",
            "raw.githubusercontent.com",
            "docs.nvidia.com",
            "build.nvidia.com",
            "ai.google.dev",
            "platform.openai.com",
            "docs.anthropic.com",
            "html.duckduckgo.com",
            "en.wikipedia.org",
            "stackoverflow.com"
        )
    }
}
