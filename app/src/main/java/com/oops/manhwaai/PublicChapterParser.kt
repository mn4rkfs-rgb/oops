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
    private val excludedFileNames = listOf("logo", "avatar", "icon", "banner", "sprite", "placeholder", "loading", "profile", "blank", "spacer", "pixel", "tracking")

    fun parseIndex(baseUrl: String, html: String): List<Chapter> {
        val base = URI(baseUrl)
        require(base.scheme == "https" || base.scheme == "http") { "Only HTTP(S) sources are supported" }
        val doc = Jsoup.parse(html, baseUrl)
        val found = LinkedHashMap<String, Chapter>()
        doc.select("a[href]").forEach { a ->
            val href = a.absUrl("href").ifBlank { return@forEach }
            val uri = runCatching { URI(href) }.getOrNull() ?: return@forEach
            if (uri.scheme !in listOf("http", "https")) return@forEach
            val label = a.text().replace(Regex("\\s+"), " ").trim()
            val path = uri.path.orEmpty()
            if (blockedWords.any { (path + " " + label).lowercase(Locale.ROOT).contains(it) }) return@forEach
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
        val seen = LinkedHashSet<String>()
        val candidates = ArrayList<String>()
        fun add(raw: String) {
            val value = raw.trim().substringBefore(Regex("\\s+(?=[0-9.]+[wx]($|\\s))")).trim().trim('"', '\\'')
            if (value.isBlank() || value.startsWith("data:", true) || value.startsWith("javascript:", true) || value.startsWith("blob:", true)) return
            val resolved = runCatching { URI(baseUrl).resolve(value).normalize().toString() }.getOrNull() ?: return
            val uri = runCatching { URI(resolved) }.getOrNull() ?: return
            if (uri.scheme !in listOf("http", "https")) return
            val fileName = uri.path.orEmpty().substringAfterLast('/').substringBefore('?').lowercase(Locale.ROOT)
            if (excludedFileNames.any { hint -> fileName.matches(Regex("^" + Regex.escape(hint) + "([._-].*)?$")) }) return
            if (seen.add(resolved)) candidates.add(resolved)
        }
        fun addSrcset(raw: String) {
            // srcset entries are alternate resolutions of ONE image, not separate pages.
            val options = raw.split(',')
                .mapNotNull { item ->
                    val parts = item.trim().split(Regex("\\s+"))
                    val url = parts.firstOrNull()?.trim().orEmpty()
                    if (url.isBlank()) return@mapNotNull null
                    val descriptor = parts.getOrNull(1).orEmpty()
                    val score = when {
                        descriptor.endsWith("w") -> descriptor.dropLast(1).toDoubleOrNull() ?: 1.0
                        descriptor.endsWith("x") -> (descriptor.dropLast(1).toDoubleOrNull() ?: 1.0) * 10000.0
                        else -> 1.0
                    }
                    url to score
                }
            options.maxByOrNull { it.second }?.first?.let(::add)
        }

        doc.select("img, picture source, [style], [data-bg], [data-background], [data-background-image], [data-page], [data-image], [data-page-url], [data-image-url]").forEach { el ->
            listOf(
                "data-src", "data-original", "data-original-src", "data-lazy-src", "data-lazy", "data-url",
                "data-echo", "data-ks-lazyload", "data-cfsrc", "data-image-src", "data-page-src",
                "data-full", "data-full-src", "data-zoom-image", "data-ll-src", "data-actualsrc", "src"
            ).forEach { key -> if (el.hasAttr(key)) add(el.attr(key)) }
            listOf("srcset", "data-srcset", "data-lazy-srcset").forEach { key -> if (el.hasAttr(key)) addSrcset(el.attr(key)) }
            listOf("data-bg", "data-background", "data-background-image", "data-page", "data-image", "data-page-url", "data-image-url").forEach { key ->
                if (el.hasAttr(key)) add(el.attr(key))
            }
            Regex("""url\(["']?([^"')]+)["']?\)""").findAll(el.attr("style")).forEach { match ->
                match.groupValues.getOrNull(1)?.let(::add)
            }
        }

        // Public image lists are sometimes embedded in JSON or inline JavaScript.
        val jsonImage = Regex("(?i)(?:https?:)?//[^\\s\\\\"'<>]+?\\.(?:jpe?g|png|webp|avif)(?:\\?[^\\s\\\\"'<>]*)?|(?:/|\\./)[^\\s\\\\"'<>]+?\\.(?:jpe?g|png|webp|avif)(?:\\?[^\\s\\\\"'<>]*)?")
        doc.select("script").forEach { script ->
            jsonImage.findAll(script.data().ifBlank { script.html() })
                .forEach { match -> add(match.value.replace("\\\\/", "/")) }
        }

        return candidates.mapIndexed { index, url -> Page(url, index) }
    }

    fun looksRestricted(html: String): Boolean {
        val text = Jsoup.parse(html).text().lowercase(Locale.ROOT)
        return listOf("subscribe to read", "premium chapter", "purchase chapter", "pay to unlock", "members only").any(text::contains)
    }
}
