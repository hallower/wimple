package kr.blogspot.charlie0301.wimple

/** The text handling of the "share to Whooing" screen, kept apart so it can be tested. */
object PostNewsText {

    private val URL = Regex("(?i)https?://\\S+")
    private val TITLE = Regex("(?is)<title[^>]*>(.*?)</title>")

    /** The first web address in [shared], or null when there is none (plain text was shared). */
    fun firstUrl(shared: String?): String? = shared?.let { URL.find(it)?.value }

    /** The raw content of the page's title element, or null when [html] has none. */
    fun titleOf(html: String?): String? =
        html?.let { TITLE.find(it)?.groupValues?.get(1)?.trim() }?.takeIf { it.isNotEmpty() }
}
