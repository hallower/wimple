package kr.blogspot.charlie0301.wimple


import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Message
import androidx.preference.PreferenceManager
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.webkit.*
import android.text.Html
import android.text.method.LinkMovementMethod
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kr.blogspot.charlie0301.wimple.databinding.ActivitySplashScreenBinding
import kr.blogspot.charlie0301.wimple.impl.IWimpleResponseListener
import kr.blogspot.charlie0301.wimple.impl.IWimpleStatusListener
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils
import kr.blogspot.charlie0301.wimple.model.*
import java.util.*
import androidx.core.net.toUri


class SplashScreenActivity : AppCompatActivity() {

    private val wimple = WimpleImpl.getInstance()
    private lateinit var binding: ActivitySplashScreenBinding
    private lateinit var settings: SharedPreferences

    private var storedTempToken: String = ""
    private var cacheRefreshed = false
    private var isLogInProcessDone = false
    private var isBiometricAuthDone = true
    private var movedToMain = false

    override fun onResume() {
        settings = applicationContext.getSharedPreferences(WimpleImpl.settingsKey, MODE_PRIVATE)
        Log.i(LOG_TAG, "csk, SplashScreen - onResume!!!")

        super.onResume()
    }

    /** On screen, as far as the system says; the main screen is only opened from here. */
    private var visible = false

    override fun onStart() {
        super.onStart()
        visible = true
        moveToMainWhenReady()
    }

    override fun onStop() {
        visible = false
        super.onStop()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        binding = ActivitySplashScreenBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN)

        settings = applicationContext.getSharedPreferences(WimpleImpl.settingsKey, MODE_PRIVATE)

        Log.i(LOG_TAG, "SplashScreen - onCreate!!!")

        afterUnlock = AppLock.takeAfterUnlock() ?: savedInstanceState?.let {
            androidx.core.os.BundleCompat.getParcelable(it, KEY_AFTER_UNLOCK, Intent::class.java)
        }

        setupHandler()
        // Before the "auth_again" check: after a process death the session store does not
        // exist until the context is set, and clearing it first crashed the restart.
        setupWimpleImpl()

        // double check if app is restarted by force
        val intent = intent
        // The restart that asked for a new login is the task's first screen, and Recents
        // opens a task with its first intent again: reopened from Recents after the user had
        // signed in anew, that intent dropped the new login. The request is only acted on
        // when it is new, not when Recents or a recreated screen brings it back.
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        val authAgain = intent.getStringExtra(EXTRA_AUTH_AGAIN) == AUTH_AGAIN_TOKEN
        if (authAgain && !fromHistory && savedInstanceState == null) {
            Log.e(LOG_TAG, "Need to do Auth again, clean auth!!!")

            binding.webview.clearHistory()
            binding.webview.clearCache(true)
            binding.webview.loadUrl("about:blank")

            Toast.makeText(applicationContext, applicationContext.resources.getString(R.string.notice_need_auth), Toast.LENGTH_LONG).show()
            wimple.cleanAuth()
        }

        if (!settings.getBoolean(KEY_TERMS_AGREED, false)) {
            showTermsDialog()
        } else {
            proceedWithAuth()
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)

        binding.webview.addJavascriptInterface(WebAppInterface(this), "Android")
        binding.webview.webViewClient = UriWebViewClient()
        binding.webview.webChromeClient = WebChromeClient()

        val webSettings = binding.webview.settings
        webSettings.javaScriptCanOpenWindowsAutomatically = true
        webSettings.setSupportMultipleWindows(true)

        webSettings.javaScriptEnabled = true
        webSettings.domStorageEnabled = true
        webSettings.loadWithOverviewMode = true
        webSettings.useWideViewPort = true
        webSettings.builtInZoomControls = true
        webSettings.displayZoomControls = false
        webSettings.setSupportZoom(true)
        webSettings.defaultTextEncodingName = "utf-8"



    }

    private fun showTermsDialog() {
        @Suppress("DEPRECATION")
        val message = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            Html.fromHtml(getString(R.string.terms_dialog_message_html), Html.FROM_HTML_MODE_COMPACT)
        } else {
            Html.fromHtml(getString(R.string.terms_dialog_message_html))
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.terms_dialog_title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(R.string.terms_agree) { _, _ ->
                settings.edit().putBoolean(KEY_TERMS_AGREED, true).apply()
                proceedWithAuth()
            }
            .setNegativeButton(R.string.terms_disagree) { _, _ ->
                exitApplication(getString(R.string.terms_exit_message))
            }
            .create()

        dialog.show()
        dialog.findViewById<TextView>(android.R.id.message)?.movementMethod = LinkMovementMethod.getInstance()
    }

    private fun proceedWithAuth() {
        sm(CommandID.SHOW_STATUS, applicationContext.resources.getString(R.string.loggin_auth))

        if (wimple.tempToken!!) {
            val sharedPref = PreferenceManager.getDefaultSharedPreferences(applicationContext)
            val isNeedBiometricAuthentication = sharedPref.getBoolean(SettingsFragment.KEY_BIOMETRIC_OPTION, false)
            if (isNeedBiometricAuthentication) {
                isBiometricAuthDone = false
                // The outcome arrives on the main thread, like the login result
                // (finishedAuthentication): the two "done" flags are then never read and
                // written concurrently. With a background executor both sides could miss
                // each other and leave the app stuck on the splash screen.
                AppLock.authenticate(this, getString(R.string.biometric_sign_in_description)) { outcome ->
                    when (outcome) {
                        is AppLock.Outcome.Passed -> {
                            AppLock.markUnlocked()
                            isBiometricAuthDone = true
                            moveToMainWhenReady()
                        }
                        // Nothing left on the phone to ask for. Only its owner can bring it
                        // to that state, so they get in rather than being locked out.
                        is AppLock.Outcome.NoDeviceLock -> {
                            sm(CommandID.TOAST_LONG, getString(R.string.app_lock_skipped_no_device_lock))
                            AppLock.markUnlocked()
                            isBiometricAuthDone = true
                            moveToMainWhenReady()
                        }
                        is AppLock.Outcome.Failed ->
                            exitApplication("${getString(R.string.need_biometric_authentication)} ( ${outcome.reason} )")
                    }
                }
            }

            val savedSectionID = settings.getString("section_id", null)
            if (null == savedSectionID || savedSectionID.isEmpty()) {
                Log.d(LOG_TAG, "logged in - get default section")
                wimple.getDefaultSections(true)
            } else {
                Log.d(LOG_TAG, "logged in - get all section, section id = $savedSectionID")
                wimple.getAllSections(true)
                // The ledger is known and its data is on the phone. A server that does not
                // answer held this screen for up to 15 s for each of its addresses; the main
                // screen asks for the ledgers itself when they have not come yet.
                if (wimple.isAuthed) binding.root.postDelayed({
                    if (!isLogInProcessDone && wimple.isAuthed) {
                        Log.w(LOG_TAG, "no answer yet; going on with what is stored")
                        isLogInProcessDone = true
                        moveToMainWhenReady()
                    }
                }, SLOW_SERVER_MS)
            }
        }
    }

    private fun refreshCache() {
        if (this.cacheRefreshed) {
            return
        }
        this.cacheRefreshed = true
        wimple.getAllAccounts(DateFormatUtils.getServerDateFormat().format(Calendar.getInstance().timeInMillis), true)
        wimple.getLatestItems(true)
        wimple.getMonthlyItems(true)
    }

    private fun setupWimpleImpl() {
        wimple.setApplicationContext(applicationContext)
        wimple.setStatusListener(object : IWimpleStatusListener {

            override fun onLoggedIn(status: Boolean) {
                if (status) {
                    sm(CommandID.SHOW_STATUS, applicationContext.resources.getString(R.string.loggin_success))
                    sm(CommandID.WIMPLE_LOGGIN_SUCCESS, "")
                    refreshCache()
                } else {
                    sm(CommandID.SHOW_STATUS, applicationContext.resources.getString(R.string.loggin_failed))
                    sm(CommandID.WIMPLE_LOGGIN_FAILED, "")
                }
            }

            override fun onLoggedOut() {
                sm(CommandID.WIMPLE_LOGGOUT, "")
            }

            override fun onNetworkConnectionEstablished() {}

            override fun onNetworkConnectionLost() {}

            override fun onProfilePictureUpdated() {}

        })

        wimple.setResponseListener(object : IWimpleResponseListener {

            override fun onGetAuthTempToken(status: Boolean, tempToken: String?) {

                if (!status) {
                    exitApplication(applicationContext.resources.getString(R.string.fatal_error))
                    return
                }

                if (null == tempToken || tempToken.isEmpty()) {
                    exitApplication(applicationContext.resources.getString(R.string.fatal_error))
                    return
                }

                storedTempToken = tempToken
                sm(CommandID.GET_PIN, tempToken)
            }

            override fun onGetAuthAccessToken(status: Boolean,
                                              result: Map<String, String>) {

                if (result.isEmpty()) {
                    Log.e(LOG_TAG, "Auth is failed.")
                    exitApplication(applicationContext.resources.getString(R.string.fatal_error))
                    return
                }

                val tokenSecret = result["token_secret"]
                if (null == tokenSecret || tokenSecret.isEmpty()) {
                    Log.e(LOG_TAG, "Auth is failed.")
                    exitApplication(applicationContext.resources.getString(R.string.fatal_error))
                    return
                }

                //sm( CommandID.SHOW_STATUS, applicationContext.resources.getString(R.string.loggin_user_info));

                val savedSectionID = settings.getString("section_id", null)
                if (null == savedSectionID || savedSectionID.isEmpty()) {
                    Log.d(LOG_TAG, "not logged in - get default section")
                    wimple.getDefaultSections(false)
                } else {
                    Log.d(LOG_TAG, "not logged in - get all section, section id = $savedSectionID")
                    wimple.getAllSections(false)
                    //wimple.getDefaultSections(false)
                }
            }

            override fun onGetUserInfoResponseReceived(status: Boolean, info: UserInfo) {
                if (status) {
                    Log.i(LOG_TAG, info.toString())
                }
            }

            override fun onGetAllSectionResponseReceived(status: Boolean, list: Collection<Section>) {
                sm(CommandID.GET_ALL_SECTION_RECEIVED, list)
            }

            override fun onGetAllAccountResponseReceived(status: Boolean, list: Collection<Account>) {
                sm(CommandID.GET_ALL_ACCOUNT_RECEIVED, list)
            }

            override fun onGetEntriesResponseReceived(status: Boolean, list: Collection<Entry>) {
                sm(CommandID.GET_ENTRIES_RECEIVED, list)
            }

            override fun onGetLatestEntriesResponseReceived(status: Boolean, list: Collection<Entry>) {
                sm(CommandID.GET_LATEST_ENTRY_RESPONSE_RECEIVED, status)
            }

            override fun onMakeEntryResponseReceived(status: Boolean, entryDate: String) {
                sm(CommandID.GET_MAKE_ENTRY_RESPONSE_RECEIVED, status)
            }

            override fun onGetFrequentItemsResponseReceived(status: Boolean,
                                                            list: Collection<Item>) {
                sm(CommandID.GET_FREQUENT_ITEMS_RESPONSE_RECEIVED, list)
            }

            override fun onGetLatestItemsResponseReceived(status: Boolean,
                                                          list: Collection<Item>) {
                sm(CommandID.GET_LATEST_ITEMS_RESPONSE_RECEIVED, list)
            }

            override fun onModifyEntryResponseReceived(status: Boolean, entry: Entry) {}

            override fun onGetMonthlyItemsResponseReceived(status: Boolean,
                                                           list: ArrayList<Item>) {
            }

            override fun onRemoveEntryResponseReceived(status: Boolean, id: String) {}

            override fun onRemoveMonthlyItemResponseReceived(status: Boolean, id: String) {}

            override fun onGetFinancialStateResponseReceived(status: Boolean,
                                                             list: Collection<AccountState>) {
            }

            override fun onGetIncomeAndExpenseResponseReceived(status: Boolean,
                                                               list: Collection<AccountState>) {
            }

            override fun onGetBudgetResponseReceived(status: Boolean, isIncome: Boolean,
                                                     list: Map<String, Budget>) {
            }

            override fun onPostNewsResponseReceived(status: Boolean, id: String) {}

            override fun onPostPaymentsResponseReceived(status: Boolean) {}

        })
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {

        if (requestCode == PIN_NUMBER_REQUEST) {
            if (resultCode == RESULT_OK) {
                val tempToken = data?.extras!!.getString("temp_token")
                val pin = data.extras!!.getString("pin")

                if (null != tempToken && null != pin) {
                    wimple.getAccessToken(tempToken, pin)
                    return
                }
            }

            // Exit
            exitApplication(applicationContext.resources.getString(R.string.program_exit))
        } else {
            super.onActivityResult(requestCode, resultCode, data)
        }
    }


    /** See [AppLock.openAfterUnlock]. */
    private var afterUnlock: Intent? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        afterUnlock?.let { outState.putParcelable(KEY_AFTER_UNLOCK, it) }
    }

    override fun onDestroy() {
        // The handler is shared through the companion; a newer splash may own it by now.
        if (mainHandler === ownHandler) mainHandler = null
        ownHandler = null
        super.onDestroy()
    }

    /** The handler made by this instance, to tell it apart from a newer splash's. */
    private var ownHandler: Handler? = null

    @SuppressLint("HandlerLeak")
    private fun setupHandler() {
        mainHandler = object : Handler(android.os.Looper.getMainLooper()) {

            override fun handleMessage(msg: Message) {

                val command = msg.what
                val obj = msg.obj


                when (command) {

                    CommandID.TOAST_LONG -> Toast.makeText(applicationContext, obj.toString(), Toast.LENGTH_LONG).show()

                    CommandID.TOAST_SHORT -> Toast.makeText(applicationContext, obj.toString(), Toast.LENGTH_SHORT).show()

                    CommandID.FATAL_ERROR -> Toast.makeText(applicationContext, applicationContext.resources.getString(R.string.fatal_error), Toast.LENGTH_LONG).show()

                    CommandID.SHOW_STATUS -> binding.splashStatus.text = obj as String

                    CommandID.GET_PIN -> {
                        /*
					Intent intent = new Intent(context, WebViewActivity.class);
					intent.putExtra("temp_token", obj.toString());
					startActivityForResult(intent, PIN_NUMBER_REQUEST);
					 */
                        binding.webview.loadUrl("$target_url?token=$storedTempToken")
                        binding.webview.visibility = View.VISIBLE
                    }

                    CommandID.GET_ALL_ACCOUNT_RECEIVED -> Log.d(LOG_TAG, "All Account Information received!")

                    CommandID.GET_LATEST_ITEMS_RESPONSE_RECEIVED -> Log.d(LOG_TAG, "Latest Items received")

                    CommandID.GET_ALL_SECTION_RECEIVED -> finishedAuthentication()

                    else -> {
                        Log.d(LOG_TAG, "Invalid Command ID=$command")
                    }
                }
                super.handleMessage(msg)
            }


        }
        ownHandler = mainHandler
    }

    private fun moveToMain() {
        val intent = Intent(applicationContext, WimpleActivity::class.java)
        startActivity(intent)
        afterUnlock?.let { startActivity(it) }
        afterUnlock = null
        finish()
    }

    private fun finishedAuthentication() {
        // The answer that ended the session (405) comes here too, while the restart at the
        // login page is on its way: that is no login, and the main screen is not to open.
        if (!wimple.isAuthed) return
        isLogInProcessDone = true

        sm(CommandID.SHOW_STATUS, applicationContext.resources.getString(R.string.loggin_end))
        if (!isBiometricAuthDone) {
            sm(CommandID.SHOW_STATUS, applicationContext.resources.getString(R.string.loggin_wait_for_authentication))
        }
        moveToMainWhenReady()
    }

    /** Main thread only. Moves on once both login and (if asked) biometric auth are done. */
    private fun moveToMainWhenReady() {
        if (movedToMain || !isLogInProcessDone || !isBiometricAuthDone) return
        // Left (Back, or closed for a failed lock) while the login ran: the main screen
        // used to open anyway once it finished.
        if (isFinishing || isDestroyed) return
        // In the background the system may refuse to open the main screen, and this one was
        // closed all the same; or it jumped to the front of another app. onStart moves on.
        if (!visible) return
        movedToMain = true
        moveToMain()
    }

    private fun exitApplication(toastMessage: String) {
        sm(CommandID.TOAST_LONG, toastMessage)
        finish()
    }

    private inner class UriWebViewClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, webRequest: WebResourceRequest): Boolean {
            val url = webRequest.url.toString()
            // Whooing's own pages only: "whooing.com.example.net" also starts with the name,
            // and its "pin=" would have been taken for the login's. A link without a host
            // (mailto:, tel:) used to crash the screen.
            if (isWhooingHost(webRequest.url.host)) {
                if (url.contains("pin=")) {

                    val startPos = url.indexOf("pin=") + 4
                    val endPos = url.indexOf("&", startPos)
                    val pin: String

                    pin = if (-1 == endPos) {
                        url.substring(startPos, url.length)
                    } else {
                        url.substring(startPos, endPos)
                    }

                    binding.webview.visibility = View.INVISIBLE

                    wimple.getAccessToken(storedTempToken, pin)
                    return true
                }

                if (url.contains("logout")) {
                    // Exit
                    exitApplication(applicationContext.resources.getString(R.string.program_exit))
                }
                return false
            }

            // Otherwise, the link is not for a page on my site, so launch
            // another Activity that handles URLs
            val intent = Intent(Intent.ACTION_VIEW, url.toUri())
            try {
                startActivity(intent)
            } catch (e: android.content.ActivityNotFoundException) {
                Log.w(LOG_TAG, "no app opens this link")
            }
            return true
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler,
                                        error: SslError) {
            // The login page is never shown over a connection that cannot be trusted. Left
            // unanswered, the page just hung.
            Log.w(LOG_TAG, "onReceivedSslError: ${error.primaryError}")
            handler.cancel()
        }
    }

    class WebAppInterface(private val mContext: Context) {

        @JavascriptInterface
        fun showToast(toast: String) {
            Toast.makeText(mContext, toast, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {

        private const val LOG_TAG = "SplashScreenActivity"
        private const val KEY_TERMS_AGREED = "terms_agreed"
        private const val EXTRA_AUTH_AGAIN = "auth_again"
        private const val KEY_AFTER_UNLOCK = "after_unlock"
        private const val SLOW_SERVER_MS = 7_000L

        /**
         * This screen is the launcher, open to every app. Its "log in again" request carries
         * this process's own value, so no other app can sign the user out.
         */
        private val AUTH_AGAIN_TOKEN = java.util.UUID.randomUUID().toString()

        /** The restart that asks for a new login, after this process dropped the session. */
        fun authAgainIntent(context: Context): Intent =
            Intent(context, SplashScreenActivity::class.java).putExtra(EXTRA_AUTH_AGAIN, AUTH_AGAIN_TOKEN)
        private var mainHandler: Handler? = null

        // binding.webview for Login
        private const val target_url = "https://whooing.com/app_auth/authorize"
        private const val target_url_prefix = "whooing.com"

        @androidx.annotation.VisibleForTesting
        internal fun isWhooingHost(host: String?): Boolean =
            host != null && (host.equals(target_url_prefix, ignoreCase = true) ||
                host.endsWith(".$target_url_prefix", ignoreCase = true))

        // Data
        private const val PIN_NUMBER_REQUEST = 1379

        fun sm(cmd: Int, msg: Any?) {
            val handler = this.mainHandler ?: return
            handler.sendMessage(Message.obtain(handler, cmd, 1, 0, msg))
        }
    }
}
