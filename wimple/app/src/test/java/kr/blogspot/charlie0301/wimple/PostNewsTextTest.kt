package kr.blogspot.charlie0301.wimple

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PostNewsTextTest {

    @Test
    fun firstUrl_findsTheLink_whereverItIs() {
        assertEquals("https://example.com/a", PostNewsText.firstUrl("https://example.com/a"))
        assertEquals("http://example.com/a?b=1&c=2", PostNewsText.firstUrl("제목 http://example.com/a?b=1&c=2 끝"))
        assertEquals("HTTPS://EXAMPLE.COM/A", PostNewsText.firstUrl("see HTTPS://EXAMPLE.COM/A"))
        assertEquals("https://a.example/1", PostNewsText.firstUrl("https://a.example/1\nhttps://b.example/2"))
    }

    @Test
    fun firstUrl_isNull_forTextWithoutALink() {
        assertNull(PostNewsText.firstUrl("링크 없는 메모"))
        assertNull(PostNewsText.firstUrl("httpish but not a link"))
        assertNull(PostNewsText.firstUrl(""))
        assertNull(PostNewsText.firstUrl(null))
    }

    @Test
    fun titleOf_readsTheTitleElement() {
        assertEquals("오늘의 뉴스", PostNewsText.titleOf("<html><head><title>오늘의 뉴스</title></head>"))
        assertEquals("Upper", PostNewsText.titleOf("<HTML><TITLE>Upper</TITLE>"))
        assertEquals("With attrs", PostNewsText.titleOf("""<title data-rh="true" lang="ko">  With attrs  </title>"""))
        assertEquals("Two\nlines", PostNewsText.titleOf("<title>Two\nlines</title>"))
        assertEquals("first", PostNewsText.titleOf("<title>first</title><title>second</title>"))
        assertEquals("A &amp; B", PostNewsText.titleOf("<title>A &amp; B</title>"))
    }

    /** Shapes that made the old index arithmetic misread the page or throw. */
    @Test
    fun titleOf_isNull_whenThereIsNoUsableTitle() {
        assertNull(PostNewsText.titleOf("<html><body>no title</body></html>"))
        assertNull(PostNewsText.titleOf("</title> stray close before <title>"))
        assertNull(PostNewsText.titleOf("<title>never closed"))
        assertNull(PostNewsText.titleOf("<title>   </title>"))
        assertNull(PostNewsText.titleOf(""))
        assertNull(PostNewsText.titleOf(null))
    }
}
