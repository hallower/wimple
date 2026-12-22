package kr.blogspot.charlie0301.wimple

import androidx.appcompat.app.AlertDialog
import android.app.Application
import android.content.DialogInterface
import android.content.Intent
import android.widget.EditText
import android.widget.TextView
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.drainUntil
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** "Share to Whooing": a text shared from another app is posted to the money-news board. */
@RunWith(RobolectricTestRunner::class)
class PostNewsActivityTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()
    private val fetched = CopyOnWriteArrayList<String>()
    private val newsPath = "api/bbs/moneynews.json"

    @Before
    fun setUp() {
        fake = FakeWhooingServer()
        app = RuntimeEnvironment.getApplication()
        freshInstall(app)
        agreeTerms(app)
        seedSession(app)
        ShadowDialog.reset()
        PostNewsActivity.titleFetcher = { url ->
            fetched += url
            "<html><head><title>오늘의 경제 뉴스</title></head>"
        }
    }

    @After
    fun tearDown() {
        PostNewsActivity.resetForTest()
        fake.close()
        wimple.resetForTest()
    }

    private fun share(text: String?, type: String? = "text/plain"): ActivityController<PostNewsActivity> {
        val intent = Intent(Intent.ACTION_SEND).setClass(app, PostNewsActivity::class.java)
        if (type != null) intent.type = type
        if (text != null) intent.putExtra(Intent.EXTRA_TEXT, text)
        return Robolectric.buildActivity(PostNewsActivity::class.java, intent).setup()
    }

    private fun PostNewsActivity.subject() = findViewById<EditText>(R.id.post_news_subject)
    private fun PostNewsActivity.comment() = findViewById<EditText>(R.id.post_news_content)
    private fun PostNewsActivity.url() = findViewById<TextView>(R.id.post_news_url).text.toString()
    private fun PostNewsActivity.tapPost() {
        findViewById<android.view.View>(R.id.post_news_do_post).performClick()
        idleMain()
    }

    private fun titleDialog(): AlertDialog? = ShadowDialog.getLatestDialog() as? AlertDialog

    /** Waits for the title offer and answers it, so the spinner is the only dialog left to see. */
    private fun answerTitleOffer(accept: Boolean) {
        drainUntil { titleDialog()?.isShowing == true }
        titleDialog()!!.getButton(if (accept) DialogInterface.BUTTON_POSITIVE else DialogInterface.BUTTON_NEGATIVE).performClick()
        idleMain()
    }

    private fun spinnerShowing(): Boolean =
        ShadowDialog.getShownDialogs().any { it is android.app.ProgressDialog && it.isShowing }

    // -------------------- opening --------------------

    @Test
    fun nothingShared_closesWithAMessage() {
        val activity = share(text = null).get()

        assertTrue(activity.isFinishing)
        assertEquals(app.getString(R.string.post_invalid_news_share_method), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun somethingThatIsNotText_closesWithAMessage() {
        val activity = share(text = "https://example.com/a", type = "image/png").get()

        assertTrue(activity.isFinishing)
        assertTrue(fetched.isEmpty())
    }

    @Test
    fun notLoggedIn_closesWithAMessage() {
        freshInstall(app)

        val activity = share("https://example.com/a").get()

        assertTrue(activity.isFinishing)
        assertEquals(app.getString(R.string.program_exit), ShadowToast.getTextOfLatestToast())
        assertTrue(fake.paths.isEmpty())
    }

    @Test
    fun aSharedLink_isShown_andItsPageTitleIsOfferedAsTheSubject() {
        val activity = share("https://example.com/a").get()
        assertEquals("https://example.com/a", activity.url())

        answerTitleOffer(accept = true)

        assertEquals(listOf("https://example.com/a"), fetched.toList())
        assertEquals("오늘의 경제 뉴스", activity.subject().text.toString())
    }

    @Test
    fun decliningTheOfferedTitle_leavesTheSubjectAlone() {
        val activity = share("https://example.com/a").get()
        activity.subject().setText("내가 쓴 제목")

        answerTitleOffer(accept = false)

        assertEquals("내가 쓴 제목", activity.subject().text.toString())
    }

    /** Browsers share "title + link"; the link is what gets fetched, and the whole text is kept. */
    @Test
    fun aLinkInsideOtherText_isTheOneFetched() {
        val activity = share("기사 제목입니다 https://example.com/news/1?x=2 꼭 보세요").get()
        drainUntil { fetched.isNotEmpty() }

        assertEquals(listOf("https://example.com/news/1?x=2"), fetched.toList())
        assertEquals("기사 제목입니다 https://example.com/news/1?x=2 꼭 보세요", activity.url())
    }

    /** This used to crash the app: the code cut the text at "http" without checking it was there. */
    @Test
    fun plainTextWithoutALink_opensTheScreen_andFetchesNothing() {
        val activity = share("링크 없이 메모만 공유").get()
        idleMain()
        Thread.sleep(200)
        idleMain()

        assertFalse(activity.isFinishing)
        assertEquals("링크 없이 메모만 공유", activity.url())
        assertTrue(fetched.isEmpty())
        assertNull(titleDialog())
    }

    @Test
    fun aPageWithoutATitle_offersNothing() {
        PostNewsActivity.titleFetcher = { fetched += it; "<html><body>no title here</body></html>" }

        share("https://example.com/a")
        drainUntil { fetched.isNotEmpty() }
        Thread.sleep(200)
        idleMain()

        assertNull(titleDialog())
    }

    @Test
    fun aPageThatCannotBeFetched_offersNothing_andDoesNotCrash() {
        PostNewsActivity.titleFetcher = { fetched += it; throw IllegalStateException("no network") }

        val activity = share("https://example.com/a").get()
        drainUntil { fetched.isNotEmpty() }
        Thread.sleep(200)
        idleMain()

        assertNull(titleDialog())
        assertFalse(activity.isFinishing)
    }

    /** The title used to open a dialog on a screen that was already closed, which crashes. */
    @Test
    fun aTitleArrivingAfterTheScreenClosed_isDropped() {
        val release = CountDownLatch(1)
        PostNewsActivity.titleFetcher = { url ->
            fetched += url
            release.await(5, TimeUnit.SECONDS)
            "<title>늦게 온 제목</title>"
        }
        val controller = share("https://example.com/a")
        drainUntil { fetched.isNotEmpty() }

        controller.pause().stop().destroy()
        release.countDown()
        Thread.sleep(300)
        idleMain()

        assertNull(titleDialog())
    }

    // -------------------- posting --------------------

    /** Without a subject the request is refused and no answer comes: the spinner stayed up for good. */
    @Test
    fun postingWithoutASubject_asksForOne_andShowsNoSpinner() {
        val activity = share("링크 없이 메모만 공유").get()
        activity.subject().setText("   ")

        activity.tapPost()

        assertEquals(app.getString(R.string.post_news_need_subject), ShadowToast.getTextOfLatestToast())
        assertFalse(spinnerShowing())
        assertFalse(fake.requested("POST", newsPath))
        assertFalse(activity.isFinishing)
    }

    @Test
    fun posting_sendsSubjectLinkAndComment_andClosesOnSuccess() {
        // Held back a little, so the screen can be looked at while the post is out.
        fake.delays[newsPath] = 400
        val activity = share("https://example.com/a").get()
        answerTitleOffer(accept = true)
        activity.comment().setText("읽어볼 만합니다")

        activity.tapPost()
        assertTrue("the spinner is up while the post is out", spinnerShowing())
        drainUntil { activity.isFinishing }

        val body = fake.body("POST", newsPath)!!
        assertTrue(body, body.contains("subject="))
        val decoded = java.net.URLDecoder.decode(body, "UTF-8")
        assertTrue(decoded, decoded.contains("오늘의 경제 뉴스"))
        assertTrue(decoded, decoded.contains("https://example.com/a"))
        assertTrue(decoded, decoded.contains("읽어볼 만합니다"))
        assertEquals(app.getString(R.string.post_news_succeed), ShadowToast.getTextOfLatestToast())
        assertFalse(spinnerShowing())
    }

    /**
     * Split screen: the main screen beside this one resumes and takes the answers over.
     * The post's answer went to it, and the spinner here stayed up for good.
     */
    @Test
    fun anotherScreenTakingTheAnswersOver_whileThePostIsOut_stillClosesOnSuccess() {
        fake.delays[newsPath] = 400
        val activity = share("https://example.com/a").get()
        answerTitleOffer(accept = true)

        activity.tapPost()
        wimple.setResponseListener(object : kr.blogspot.charlie0301.wimple.impl.IWimpleResponseListener by
            WimpleListenerBinder(app, android.os.Handler(android.os.Looper.getMainLooper())).buildResponseListener() {})
        drainUntil { activity.isFinishing }

        assertEquals(app.getString(R.string.post_news_succeed), ShadowToast.getTextOfLatestToast())
        assertFalse(spinnerShowing())
    }

    /** Whatever was last copied went into the subject of a public post. */
    @Test
    fun theClipboard_isOfferedOnlyWhenItReadsLikeATitle() {
        val link = "https://example.com/a"
        assertEquals("오늘의 경제 뉴스", PostNewsActivity.clipboardSubject("오늘의 경제 뉴스", link))
        assertNull("an account number", PostNewsActivity.clipboardSubject("1002-345-678901", link))
        assertNull("a code", PostNewsActivity.clipboardSubject("인증번호 482913", link))
        assertNull("a whole message", PostNewsActivity.clipboardSubject("첫 줄\n둘째 줄", link))
        assertNull("the link itself", PostNewsActivity.clipboardSubject(link, link))
        assertNull(PostNewsActivity.clipboardSubject("가".repeat(81), link))
        assertNull(PostNewsActivity.clipboardSubject(null, link))
    }

    /** A failed post used to close the screen and throw away what was typed. */
    @Test
    fun aFailedPost_saysSo_keepsWhatWasTyped_andCanBeSentAgain() {
        fake.failing += newsPath
        val activity = share("링크 없이 메모만 공유").get()
        activity.subject().setText("제목")
        activity.comment().setText("내용")

        activity.tapPost()
        drainUntil { ShadowToast.getTextOfLatestToast() == app.getString(R.string.post_news_failed) }

        assertFalse(activity.isFinishing)
        assertFalse(spinnerShowing())
        assertEquals("제목", activity.subject().text.toString())
        assertEquals("내용", activity.comment().text.toString())

        fake.failing.clear()
        activity.tapPost()
        drainUntil { activity.isFinishing }
        assertEquals(2, fake.count("POST", newsPath))
    }

    @Test
    fun tappingPostTwice_sendsOnce() {
        fake.delays[newsPath] = 500
        val activity = share("링크 없이 메모만 공유").get()
        activity.subject().setText("제목")

        activity.tapPost()
        activity.tapPost()
        drainUntil { activity.isFinishing }

        assertEquals(1, fake.count("POST", newsPath))
    }

    @Test
    fun closingTheScreenWhileThePostIsOut_takesTheSpinnerDown() {
        fake.delays[newsPath] = 500
        val controller = share("링크 없이 메모만 공유")
        controller.get().subject().setText("제목")
        controller.get().tapPost()
        assertTrue(spinnerShowing())

        controller.pause().stop().destroy()

        assertFalse(spinnerShowing())
        // The answer still arrives later; with the screen gone it must do nothing.
        drainUntil { fake.requested("POST", newsPath) }
        Thread.sleep(700)
        drainUntil { true }
    }
}
