package kr.blogspot.charlie0301.wimple

import androidx.appcompat.app.AlertDialog
import android.app.ProgressDialog
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.text.Html
import android.util.Log
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.blogspot.charlie0301.wimple.databinding.ActivityPostNewsBinding
import kr.blogspot.charlie0301.wimple.impl.IWimpleResponseListener
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.impl.util.RemoteContent
import kr.blogspot.charlie0301.wimple.model.*
import java.net.URLEncoder
import java.util.*

/**
 * "Share to Whooing": takes a text shared from another app (usually a link), lets the user
 * add a subject and a comment, and posts it to the Whooing money-news board.
 */
class PostNewsActivity : AppCompatActivity() {

    private val wimple = WimpleImpl.getInstance()
    private lateinit var binding: ActivityPostNewsBinding

    /** The "please wait" spinner while a post is on its way; gone with the screen. */
    private var progress: ProgressDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLock.mustAsk(this)) {
            // Shared from another app: not lost, but opened again once the owner has passed.
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (intent.action == Intent.ACTION_SEND && !shared.isNullOrEmpty()) {
                AppLock.openAfterUnlock(Intent(Intent.ACTION_SEND).setClass(this, PostNewsActivity::class.java)
                    .setType(intent.type).putExtra(Intent.EXTRA_TEXT, shared))
            }
        }
        if (AppLock.guard(this, savedInstanceState) { super.onCreate(it) }) return
        binding = ActivityPostNewsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val intent = intent
        val type = intent.type
        var shared: String? = null
        if (Intent.ACTION_SEND == intent.action && type != null) {
            if (type.startsWith("text/") || type.startsWith("plain/")) {
                shared = intent.getStringExtra(Intent.EXTRA_TEXT)
            }
        }

        if (shared.isNullOrEmpty()) {
            Toast.makeText(applicationContext, resources.getString(R.string.post_invalid_news_share_method), Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setupWimpleImpl()

        if (!wimple.isAuthed) {
            Toast.makeText(applicationContext, resources.getString(R.string.program_exit), Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        binding.postNewsUrl.text = shared
        suggestTitleOf(shared)
        prefillSubjectFromClipboard(shared)

        binding.postNewsDoPost.setOnClickListener { post() }
    }

    override fun onDestroy() {
        progress?.dismiss()
        progress = null
        super.onDestroy()
    }

    /**
     * Fetches the linked page's title and offers it as the subject. Plain text without a link
     * has nothing to fetch. Tied to the screen: an answer that comes after it closed is
     * dropped instead of opening a dialog on a screen that is gone.
     */
    private fun suggestTitleOf(shared: String) {
        val url = PostNewsText.firstUrl(shared) ?: return
        lifecycleScope.launch {
            val html = withContext(Dispatchers.IO) {
                try {
                    titleFetcher(url)
                } catch (e: Exception) {
                    Log.d(LOG_TAG, "title fetch failed", e)
                    null
                }
            }
            val raw = PostNewsText.titleOf(html) ?: return@launch
            if (isFinishing || isDestroyed) return@launch
            val title = if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.N) {
                @Suppress("DEPRECATION")
                Html.fromHtml(raw).toString()
            } else {
                Html.fromHtml(raw, Html.FROM_HTML_MODE_LEGACY).toString()
            }
            if (title.isNotBlank()) showTitleSelectionWindow(title.trim())
        }
    }

    /** As before: what was last copied is offered as the subject. Never fails the screen. */
    private fun prefillSubjectFromClipboard(shared: String) {
        try {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            // The system may withhold the clip from a screen that is not in front yet.
            val clip = clipboard.primaryClip ?: return
            if (clip.itemCount == 0) return
            clipboardSubject(clip.getItemAt(0).text, shared)?.let { binding.postNewsSubject.setText(it) }
        } catch (e: RuntimeException) {
            Log.d(LOG_TAG, "clipboard not readable", e)
        }
    }

    internal fun showTitleSelectionWindow(exportedTitle: String) {
        val alertDialog = AlertDialog.Builder(this)
        alertDialog.setMessage(resources.getString(R.string.post_news_set_title) + "\n\n\"" + exportedTitle + "\"")
        alertDialog.setCancelable(false).setPositiveButton("Yes") { _, _ ->
            binding.postNewsSubject.setText(exportedTitle)
        }
        alertDialog.setNegativeButton("No") { dialog, _ ->
            dialog.cancel()
        }

        val alert = alertDialog.create()
        alert.setTitle(resources.getString(R.string.post_news_title_imported))
        alert.show()
    }

    private fun post() {
        val subject = binding.postNewsSubject.text.toString().trim()
        if (subject.isEmpty()) {
            // The request is refused without a subject and no answer follows: asking here
            // keeps the spinner from staying up for good.
            Toast.makeText(applicationContext, R.string.post_news_need_subject, Toast.LENGTH_SHORT).show()
            binding.postNewsSubject.requestFocus()
            return
        }
        if (progress != null) return

        val escapedSubject = URLEncoder.encode(subject, "UTF-8")
        val escapedURL = URLEncoder.encode(binding.postNewsUrl.text.toString(), "UTF-8")
        val escapedComment = URLEncoder.encode(binding.postNewsContent.text.toString(), "UTF-8")

        var newsContents = escapedURL
        newsContents += " %0A%0A"
        newsContents += escapedComment
        newsContents += " %0A%0A"
        newsContents += " posted by Wimple (https://whooing.com/zS2h)"

        progress = ProgressDialog.show(this, "", resources.getText(R.string.post_news_wait_for_while), true)
        if (!wimple.postNews(escapedSubject, newsContents) { status -> runOnUiThread { onPosted(status) } }) {
            onPosted(false)
        }
    }

    /** Main thread. A failed post keeps the screen, so what was typed can be sent again. */
    private fun onPosted(status: Boolean) {
        progress?.dismiss()
        progress = null
        if (isFinishing || isDestroyed) return
        if (status) {
            Toast.makeText(applicationContext, resources.getString(R.string.post_news_succeed), Toast.LENGTH_SHORT).show()
            finish()
        } else {
            Toast.makeText(applicationContext, resources.getString(R.string.post_news_failed), Toast.LENGTH_LONG).show()
        }
    }

    private fun setupWimpleImpl() {
        wimple.setApplicationContext(applicationContext)

        wimple.setResponseListener(object : IWimpleResponseListener {
            override fun onGetAuthTempToken(status: Boolean, tempToken: String?) {}
            override fun onGetAuthAccessToken(status: Boolean, result: Map<String, String>) {}
            override fun onGetUserInfoResponseReceived(status: Boolean, info: UserInfo) {}
            override fun onGetAllSectionResponseReceived(status: Boolean, list: Collection<Section>) {}
            override fun onGetAllAccountResponseReceived(status: Boolean, list: Collection<Account>) {}
            override fun onGetEntriesResponseReceived(status: Boolean, list: Collection<Entry>) {}
            override fun onGetLatestEntriesResponseReceived(status: Boolean, list: Collection<Entry>) {}
            override fun onMakeEntryResponseReceived(status: Boolean, entryDate: String) {}
            override fun onGetFrequentItemsResponseReceived(status: Boolean, list: Collection<Item>) {}
            override fun onGetLatestItemsResponseReceived(status: Boolean, list: Collection<Item>) {}
            override fun onModifyEntryResponseReceived(status: Boolean, entry: Entry) {}
            override fun onGetMonthlyItemsResponseReceived(status: Boolean, list: ArrayList<Item>) {}
            override fun onRemoveEntryResponseReceived(status: Boolean, id: String) {}
            override fun onRemoveMonthlyItemResponseReceived(status: Boolean, id: String) {}
            override fun onGetFinancialStateResponseReceived(status: Boolean, list: Collection<AccountState>) {}
            override fun onGetIncomeAndExpenseResponseReceived(status: Boolean, list: Collection<AccountState>) {}
            override fun onGetBudgetResponseReceived(status: Boolean, isIncome: Boolean, list: Map<String, Budget>) {}

            // Answers arrive on the API's own thread; the screen is touched on the main one.
            override fun onPostNewsResponseReceived(status: Boolean, id: String?) {
                runOnUiThread { onPosted(status) }
            }

            override fun onPostPaymentsResponseReceived(status: Boolean) {}
        })
    }

    companion object {
        private const val LOG_TAG = "PostNewsActivity"

        /** Fetches the start of a page, up to its title. Replaced in tests: no network there. */
        @Volatile
        @VisibleForTesting
        internal var titleFetcher: (String) -> String? = { url -> RemoteContent.getInstance().getTitlePartOfPage(url) }

        private val LONG_NUMBER = Regex("""\d{6,}""")

        /**
         * What was last copied, when it reads like a title: one short line, without a long
         * run of digits. The board is public, and whatever had been copied (an account
         * number, a code, a whole message) went into the subject of the post.
         */
        @VisibleForTesting
        internal fun clipboardSubject(clip: CharSequence?, shared: String): String? {
            val text = clip?.toString()?.trim().orEmpty()
            if (text.isEmpty() || text.length > 80 || text.contains('\n')) return null
            if (text == shared.trim() || PostNewsText.firstUrl(text) != null) return null
            if (LONG_NUMBER.containsMatchIn(text.replace("-", "").replace(" ", ""))) return null
            return text
        }

        @VisibleForTesting
        internal fun resetForTest() {
            titleFetcher = { url -> RemoteContent.getInstance().getTitlePartOfPage(url) }
        }
    }
}
