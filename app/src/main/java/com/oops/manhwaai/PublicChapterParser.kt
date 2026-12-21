package com.oops.manhwaai

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.util.Locale

/**
 * Conservative parser for publicly accessible chapter indexes and chapter pages.
 * It does not authenticate, solve challenges, or bypass access controls.
 */
object PublicChapterParser {
    data class Chapter(val title: String, val url: String, val number: Double?)
    data class Page(val url: String, val order: Int)

    private val blockedWords = listOf("login", "sign-in", "subscribe", "subscription", "premium", "paywall", "checkout", "register")

    fun parseIndex(baseUrl: String, html: String): List<Chapter> {
        val base = URI(baseUrl)
        require(base.scheme == "https" || base.scheme == "http") { "Only HTTP(S) sources are supported" }
        val doc = Jsoup.parse(html, baseUrl)
        val found = LinkedHashMap<String, Chapter>()
        doc.select("a[href]").forEach { a ->
            val href = a.absUrl("href").ifBlank { return@forEach }
            val uri = runCatching { URI(href) }.getOrNull() ?: return@forEach
            if (uri.scheme !in listOf("http", "https")) return@forEach
            if (blockedWords.any { (uri.path.orEmpty() + " " + a.text()).lowercase(Locale.ROOT).contains(it) }) return@forEach
            val label = a.text().replace(Regex("\\s+"), " ").trim()
            val path = uri.path.orEmpty()
            val looksLikeChapter = Regex("(?i)(chapter|chap|episode|ep)[-_/ .]*[0-9]+").containsMatchIn("$label $path") ||
                (label.matches(Regex("(?i)(chapter|episode)?\\s*[0-9]+(\\.[0-9]+)?\\s*")) && path.count { it == '/' } >= 2)
            if (!looksLikeChapter || label.length !in 1..120) return@forEach
            val number = Regex("(?i)(?:chapter|chap|episode|ep)?[-_/ .]*([0-9]+(?:\\.[0-9]+)?)")
                .find(label)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                ?: Regex("(?i)(?:chapter|chap|episode|ep)[-_/ .]*([0-9]+(?:\\.[0-9]+)?)")
                    .find(path)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            found.putIfAbsent(uri.normalize().toString(), Chapter(label, uri.normalize().toString(), number))
        }
        return found.values.sortedWith(compareBy<Chapter> { it.number ?: Double.MAX_VALUE }.thenBy { it.title.lowercase(Locale.ROOT) })
    }

    fun parsePages(baseUrl: String, html: String): List<Page> {
        val doc: Document = Jsoup.parse(html, baseUrl)
        val seen = HashSet<String>()
        val result = ArrayList<Page>()
        doc.select("img").forEach { img ->
            val candidate = sequenceOf(
                img.attr("data-src"), img.attr("data-original"), img.attr("data-lazy-src"),
                img.attr("src"), img.attr("data-url")
            ).firstOrNull { it.isNotBlank() && !it.startsWith("data:", true) } ?: return@forEach
            val resolved = runCatching { URI(baseUrl).resolve(candidate).normalize().toString() }.getOrNull()
                ?: return@forEach
            val uri = runCatching { URI(resolved) }.getOrNull() ?: return@forEach
            if (uri.scheme !in listOf("http", "https")) return@forEach
            if (resolved.lowercase(Locale.ROOT).matches(Regex(".*(logo|avatar|icon|banner|sprite|placeholder).*"))) return@forEach
            if (seen.add(resolved)) result.add(Page(resolved, result.size))
        }
        return result
    }

    fun looksRestricted(html: String): Boolean {
        val text = Jsoup.parse(html).text().lowercase(Locale.ROOT)
        return listOf("subscribe to read", "premium chapter", "purchase chapter", "pay to unlock", "members only").any(text::contains)
    }
}
