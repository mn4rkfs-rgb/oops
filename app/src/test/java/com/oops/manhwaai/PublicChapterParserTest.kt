package com.oops.manhwaai

import org.junit.Assert.*
import org.junit.Test

class PublicChapterParserTest {
    @Test fun chaptersAreSortedNumericallyIncludingDecimals() {
        val html = """<a href="/series/chapter-10">Chapter 10</a><a href="/series/chapter-2">Chapter 2</a><a href="/series/chapter-10-5">Chapter 10.5</a><a href="/series/chapter-1">Chapter 1</a>"""
        val chapters = PublicChapterParser.parseIndex("https://reader.example/series", html)
        assertEquals(listOf("Chapter 1", "Chapter 2", "Chapter 10", "Chapter 10.5"), chapters.map { it.title })
    }

    @Test fun chapterLinksAreDeduplicatedAndRestrictedLinksIgnored() {
        val html = """<a href="/series/chapter-1">Chapter 1</a><a href="/series/chapter-1">Chapter 1 duplicate</a><a href="/premium/chapter-2">Chapter 2</a><a href="/login">Login</a>"""
        val chapters = PublicChapterParser.parseIndex("https://reader.example/series", html)
        assertEquals(1, chapters.size)
        assertEquals("https://reader.example/series/chapter-1", chapters.single().url)
    }

    @Test fun imageCandidatesAreResolvedDeduplicatedAndKeptInDomOrder() {
        val html = """<img data-src="/pages/02.jpg" src="/blank.gif"><img data-original="https://cdn.example/pages/01.jpg"><img src="/pages/02.jpg"><img src="data:image/gif;base64,AAAA"><img src="/assets/logo.png">"""
        val pages = PublicChapterParser.parsePages("https://reader.example/chapter/1", html)
        assertEquals(listOf("https://reader.example/pages/02.jpg", "https://cdn.example/pages/01.jpg"), pages.map { it.url })
        assertEquals(listOf(0, 1), pages.map { it.order })
    }

    @Test fun readsSrcsetAndPublicImageManifestWithoutPlaceholders() {
        val html = """<picture><source srcset="/pages/a.webp 1x, /pages/b.webp 2x"></picture><script>window.pages=["https://cdn.example/chapter/p01.jpg","https://cdn.example/chapter/p02.jpg"];</script><img src="/assets/blank.gif"><img data-page-url="/pages/p03.png">"""
        val pages = PublicChapterParser.parsePages("https://reader.example/chapter/8", html)
        println("SRCSET_TEST_ACTUAL=" + pages.map { it.url })
        assertEquals(
            listOf(
                "https://reader.example/pages/b.webp",
                "https://cdn.example/chapter/p01.jpg",
                "https://cdn.example/chapter/p02.jpg",
                "https://reader.example/pages/p03.png"
            ),
            pages.map { it.url }
        )
    }

    @Test fun readsLazySrcsetAndCssBackgroundPageImages() {
        val html = """<img data-srcset="/pages/a.jpg 1x, /pages/b.jpg 2x"><div style="background-image:url('/pages/c.webp')"></div><img data-lazy-src="/pages/d.png">"""
        val pages = PublicChapterParser.parsePages("https://reader.example/chapter/9", html)
        assertEquals(
            listOf(
                "https://reader.example/pages/b.jpg",
                "https://reader.example/pages/c.webp",
                "https://reader.example/pages/d.png"
            ),
            pages.map { it.url }
        )
    }


    @Test fun extractsAllTwentyThreeLazyPagesInDocumentOrder() {
        val html = buildString {
            append("<div class='reader'>")
            for (i in 1..23) {
                append("<img data-lazy-src='/chapter/pages/page-$i.jpg' src='/assets/loading.gif'>")
            }
            append("</div>")
        }
        val pages = PublicChapterParser.parsePages("https://reader.example/read/1", html)
        assertEquals(23, pages.size)
        assertEquals("https://reader.example/chapter/pages/page-1.jpg", pages.first().url)
        assertEquals("https://reader.example/chapter/pages/page-23.jpg", pages.last().url)
    }

    @Test fun readsAdditionalLazyAttributesAndChoosesLargestSrcsetVariant() {
        val html = """<img data-original-src="/pages/one-small.jpg" data-full-src="/pages/one-full.jpg"><img data-lazy="/pages/two.jpg"><img srcset="/pages/three-640.jpg 640w, /pages/three-1600.jpg 1600w">"""
        val pages = PublicChapterParser.parsePages("https://reader.example/chapter/2", html)
        assertEquals(
            listOf(
                "https://reader.example/pages/one-small.jpg",
                "https://reader.example/pages/one-full.jpg",
                "https://reader.example/pages/two.jpg",
                "https://reader.example/pages/three-1600.jpg"
            ),
            pages.map { it.url }
        )
    }

    @Test fun ignoresNonImageAndPlaceholderCandidates() {
        val html = """<img src="/assets/blank.gif"><img src="javascript:void(0)"><img src="data:image/png;base64,AA">"""
        assertTrue(PublicChapterParser.parsePages("https://reader.example/chapter/1", html).isEmpty())
    }

    @Test fun paidChapterTextIsDetected() {
        assertTrue(PublicChapterParser.looksRestricted("<h1>Subscribe to read</h1>"))
        assertFalse(PublicChapterParser.looksRestricted("<h1>Chapter 4</h1><p>Free chapter</p>"))
    }

    @Test fun rejectsNonHttpBaseUrls() {
        try {
            PublicChapterParser.parseIndex("file:///etc/passwd", "<a href='/chapter-1'>Chapter 1</a>")
            fail("Expected validation failure")
        } catch (_: IllegalArgumentException) { }
    }
}
