package com.novel.reader

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

data class Chapter(
    val url: String,
    val title: String,
    val paragraphs: List<String>,
    val nextUrl: String?
) {
    /** What gets spoken, in order: the title, then each paragraph (long ones split in parts). */
    val pieces: List<String> by lazy { listOf(title) + paragraphs.flatMap { ChapterFetcher.split(it, 3900) } }
}

/** Downloads a chapter page and pulls out the story text and the "Next chapter" link. */
object ChapterFetcher {

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

    private val cache = object : LinkedHashMap<String, Chapter>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Chapter>?) = size > 8
    }

    fun cached(url: String): Chapter? = synchronized(cache) { cache[url] }

    /** From memory if already downloaded, otherwise from the site. */
    fun get(url: String): Chapter {
        cached(url)?.let { return it }
        val ch = fetch(url)
        synchronized(cache) { cache[url] = ch; cache[ch.url] = ch }
        return ch
    }

    fun fetch(url: String): Chapter {
        val doc = Jsoup.connect(url)
            .userAgent(USER_AGENT)
            .referrer(url)
            .timeout(30_000)
            .followRedirects(true)
            .get()
        val content = findContent(doc)
            ?: throw IllegalStateException("Couldn't find the chapter text on this page")
        val paragraphs = content.select("p")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { content.wholeText().split(Regex("\\n\\s*\\n")).map { it.trim() }.filter { it.isNotEmpty() } }
        val title = doc.selectFirst("h1, h2, .chapter-title")?.text()?.takeIf { it.isNotBlank() } ?: doc.title()
        return Chapter(doc.location(), title, paragraphs, findNext(doc))
    }

    fun split(text: String, max: Int): List<String> {
        if (text.length <= max) return listOf(text)
        val out = mutableListOf<String>()
        var rest = text
        while (rest.length > max) {
            var cut = rest.lastIndexOf(". ", max)
            if (cut < max / 2) cut = rest.lastIndexOf(' ', max)
            if (cut <= 0) cut = max
            out += rest.substring(0, cut + 1).trim()
            rest = rest.substring(cut + 1)
        }
        if (rest.isNotBlank()) out += rest.trim()
        return out
    }

    /** The story is the block holding the most paragraph text. */
    private fun findContent(doc: Document): Element? {
        var best: Element? = null
        var bestLen = 0
        for (el in doc.select("div, article, section, main")) {
            var len = 0
            for (child in el.children()) if (child.tagName() == "p") len += child.text().length
            if (len > bestLen) { bestLen = len; best = el }
        }
        return if (bestLen > 200) best else null
    }

    private fun findNext(doc: Document): String? {
        doc.selectFirst("a[rel=next][href]")?.let { return it.absUrl("href") }
        for (a in doc.select("a[href]")) {
            val label = (a.text() + " " + a.attr("title") + " " + a.attr("aria-label")).lowercase()
            val href = a.absUrl("href")
            if (label.contains("next") && href.contains("chapter", ignoreCase = true) && href != doc.location()) {
                return href
            }
        }
        // Fallback: chapter-833 -> chapter-834
        val m = Regex("chapter-(\\d+)").find(doc.location()) ?: return null
        val n = m.groupValues[1].toInt() + 1
        return doc.location().replaceRange(m.range, "chapter-$n")
    }
}
