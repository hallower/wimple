package kr.blogspot.charlie0301.wimple.impl;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;

import kr.blogspot.charlie0301.wimple.BuildConfig;
import kr.blogspot.charlie0301.wimple.R;
import kr.blogspot.charlie0301.wimple.impl.RestAPIInvoker.HTTPMethod;
import kr.blogspot.charlie0301.wimple.impl.db.AccountDBHandler;
import kr.blogspot.charlie0301.wimple.impl.db.AccountStateDBHandler;
import kr.blogspot.charlie0301.wimple.impl.db.BudgetDBHandler;
import kr.blogspot.charlie0301.wimple.impl.db.EntryDBHandler;
import kr.blogspot.charlie0301.wimple.impl.db.IncomeExpenseDBHandler;
import kr.blogspot.charlie0301.wimple.impl.db.ItemDBHandler;
import kr.blogspot.charlie0301.wimple.impl.db.SectionDBHandler;
import kr.blogspot.charlie0301.wimple.impl.db.UserInfoDBHandler;
import kr.blogspot.charlie0301.wimple.impl.util.DrawableBitmapCache;
import kr.blogspot.charlie0301.wimple.impl.util.ImageUtils;
import kr.blogspot.charlie0301.wimple.impl.util.RemoteContent;
import kr.blogspot.charlie0301.wimple.model.Account;
import kr.blogspot.charlie0301.wimple.model.AccountState;
import kr.blogspot.charlie0301.wimple.model.Budget;
import kr.blogspot.charlie0301.wimple.model.Entry;
import kr.blogspot.charlie0301.wimple.model.Item;
import kr.blogspot.charlie0301.wimple.model.Section;
import kr.blogspot.charlie0301.wimple.model.UserInfo;


public class WimpleImpl implements IWimpleImpl {

    private static final WimpleImpl INSTANCE = new WimpleImpl();

    private static WeakReference<Context> context;
    private MainHandler mainHandler;

    // subsystems
    private final EntryManager em = new EntryManager(this);
    private final ItemManager im = new ItemManager(this);
    private final RestAPIInvoker rai;
    private final RestResponseHandler rrh;
    private WimpleAuthStore authStore;
    private WimpleProfileStore profileStore;

    private UserInfoDBHandler uidbh = null;
    private AccountDBHandler adbh = null;
    private ItemDBHandler lidbh = null;
    private SectionDBHandler sdbh = null;
    private EntryDBHandler edbh = null;
    private ItemDBHandler midbh = null;
    private AccountStateDBHandler asdbh = null;        // financial status
    private IncomeExpenseDBHandler iedbh = null;    // income and expense
    private BudgetDBHandler bddbh = null;

    // static references
    // Each request runs on a thread of its own and a SimpleDateFormat is not safe to share
    // between threads: one parser shared by all of them could read one request's date into
    // another's. Server dates are plain digits, whatever the phone's language.
    private static final ThreadLocal<SimpleDateFormat> SERVER_DAY = ThreadLocal.withInitial(() -> {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.US);
        f.setLenient(false);
        return f;
    });
    public static final String settingsKey = "wimple.auth";

    // Data
    private final WimpleApiQuota apiQuota = new WimpleApiQuota();
    // Replaced only by resetForTest: a request a test left running must not hold the next one's.
    private WimpleApiGate apiGate = new WimpleApiGate();
    // Empty, never null, until a section is known: it is passed on as it is.
    private String defaultSectionID = "";
    private String defaultSectionName = "Default";

    private static IWimpleStatusListener statusListener = new IWimpleStatusListener() {

        @Override
        public void onLoggedIn(boolean status) {
        }

        @Override
        public void onLoggedOut() {
        }

        @Override
        public void onProfilePictureUpdated() {
        }

        @Override
        public void onNetworkConnectionEstablished() {
        }

        @Override
        public void onNetworkConnectionLost() {
        }
    };

    private static IWimpleResponseListener responseListener = new IWimpleResponseListener() {

        @Override
        public void onGetAllSectionResponseReceived(boolean status, Collection<Section> list) {
        }

        @Override
        public void onGetAuthTempToken(boolean status, String tempToken) {
        }

        @Override
        public void onGetAuthAccessToken(boolean status, Map<String, String> result) {
        }

        @Override
        public void onGetUserInfoResponseReceived(boolean status, UserInfo info) {
        }

        @Override
        public void onGetAllAccountResponseReceived(boolean status, Collection<Account> list) {
        }

        @Override
        public void onGetEntriesResponseReceived(boolean status, Collection<Entry> list) {
        }

        @Override
        public void onGetLatestEntriesResponseReceived(boolean status, Collection<Entry> list) {
        }

        @Override
        public void onMakeEntryResponseReceived(boolean status, String entryDate) {
        }

        @Override
        public void onGetFrequentItemsResponseReceived(boolean status, Collection<Item> list) {
        }

        @Override
        public void onGetLatestItemsResponseReceived(boolean status, Collection<Item> list) {
        }

        @Override
        public void onModifyEntryResponseReceived(boolean status, Entry entry) {
        }

        @Override
        public void onGetMonthlyItemsResponseReceived(boolean status, ArrayList<Item> list) {
        }

        @Override
        public void onRemoveEntryResponseReceived(boolean status, String id) {
        }

        @Override
        public void onRemoveMonthlyItemResponseReceived(boolean status, String id) {
        }

        @Override
        public void onGetFinancialStateResponseReceived(boolean status, Collection<AccountState> list) {
        }

        @Override
        public void onGetIncomeAndExpenseResponseReceived(boolean status, Collection<AccountState> list) {
        }

        @Override
        public void onGetBudgetResponseReceived(boolean status, boolean isIncome, Map<String, Budget> list) {
        }

        @Override
        public void onPostNewsResponseReceived(boolean status, String id) {
        }

        @Override
        public void onPostPaymentsResponseReceived(boolean status) {
        }
    };

    protected WimpleImpl() {

        HandlerThread dispatchHandlerThread = new HandlerThread("Dispatching");
        dispatchHandlerThread.start();
        mainHandler = new MainHandler(dispatchHandlerThread.getLooper());
        rai = new RestAPIInvoker(this);
        rrh = new RestResponseHandler();

    }

    public Semaphore getApiAvailableSemaphore(String key) {
        return apiGate.get(key);
    }

    public static WimpleImpl getInstance() {
        return INSTANCE;
    }

    // -------------------- test seams --------------------

    /** Tests: route every API call to a local server. */
    @androidx.annotation.VisibleForTesting
    public static void setServiceHostForTest(String host) {
        serviceHost = host;
    }

    /** Tests: the looper that delivers responses to the listeners, so they can drain it. */
    @androidx.annotation.VisibleForTesting
    public Looper dispatchLooperForTest() {
        return mainHandler.getLooper();
    }

    /**
     * Tests: back to the state of a process that has not called setApplicationContext yet.
     * The singleton outlives a Robolectric test, so each test starts from here.
     */
    @androidx.annotation.VisibleForTesting
    public void resetForTest() {
        // Robolectric retires background loopers after each test: deliver on a fresh one.
        Looper old = mainHandler.getLooper();
        HandlerThread dispatchHandlerThread = new HandlerThread("Dispatching");
        dispatchHandlerThread.start();
        mainHandler = new MainHandler(dispatchHandlerThread.getLooper());
        old.quitSafely();
        WimpleImpl.context = null;
        token = "";
        tokenSecret = "";
        userID = "";
        defaultSectionID = "";
        defaultSectionName = "";
        isAuthed = false;
        isInitializedFinished = false;
        authStore = null;
        profileStore = null;
        uidbh = null;
        adbh = null;
        lidbh = null;
        sdbh = null;
        edbh = null;
        midbh = null;
        asdbh = null;
        iedbh = null;
        bddbh = null;
        userInfoFetchedAt = 0;
        lastProfileUrl = null;
        synchronized (this) {
            apiGate = new WimpleApiGate();
            pendingFinancialStateRefresh = null;
            pendingFinancialStateForce = false;
            pendingIncomeAndExpenseRefresh = null;
            pendingIncomeAndExpenseForce = false;
            pendingIncomeBudgetRefresh = null;
            pendingIncomeBudgetForce = false;
            pendingExpenseBudgetRefresh = null;
            pendingExpenseBudgetForce = false;
        }
    }

    public void setApplicationContext(Context context) {
        if(WimpleImpl.context != null)
            return;

        WimpleImpl.context = new WeakReference<>(context);
        rrh.setApplicationContext(context);
        // The default avatar is read through this cache, which had no resources to read it
        // from: a user without a picture saw an empty circle.
        DrawableBitmapCache.setResource(context.getApplicationContext().getResources());

        authStore = new WimpleAuthStore(context);
        profileStore = new WimpleProfileStore(context);
        WimpleAuthStore.StoredSession storedSession = authStore.load();

        if (token.isEmpty() &&
                null != storedSession.token) {
            token = storedSession.token;
        }

        if (tokenSecret.isEmpty() &&
                null != storedSession.tokenSecret) {
            tokenSecret = storedSession.tokenSecret;
        }

        if (!token.isEmpty() &&
                !tokenSecret.isEmpty()) {
            this.isAuthed = true;
        }

        if (userID.isEmpty() &&
                null != storedSession.userID) {
            userID = storedSession.userID;
        }

        if (null != storedSession.sectionID) {
            defaultSectionID = storedSession.sectionID;
            defaultSectionName = storedSession.sectionName;
        }

        if (null == uidbh) {
            uidbh = new UserInfoDBHandler(WimpleImpl.context.get());
        }

        if (null == adbh) {
            adbh = new AccountDBHandler(WimpleImpl.context.get());
        }

        if (null == lidbh) {
            lidbh = new ItemDBHandler(WimpleImpl.context.get(), "frequentitems");
        }

        if (null == sdbh) {
            sdbh = new SectionDBHandler(WimpleImpl.context.get());
        }

        if (null == edbh) {
            edbh = new EntryDBHandler(WimpleImpl.context.get());
        }

        if (null == midbh) {
            midbh = new ItemDBHandler(WimpleImpl.context.get(), "monthlyitems");
        }

        if (null == asdbh) {
            asdbh = new AccountStateDBHandler(WimpleImpl.context.get());
        }

        if (null == iedbh) {
            iedbh = new IncomeExpenseDBHandler(WimpleImpl.context.get());
        }

        if (null == bddbh) {
            bddbh = new BudgetDBHandler(WimpleImpl.context.get());
        }
    }

    public void setStatusListener(IWimpleStatusListener listener) {
        WimpleImpl.statusListener = listener;
    }

    public void setResponseListener(IWimpleResponseListener listener) {
        WimpleImpl.responseListener = listener;
    }

    public static IWimpleStatusListener getStatusListener() {
        return statusListener;
    }

    public static IWimpleResponseListener getResponseListener() {
        return responseListener;
    }

    public String getDefaultSectionID() {
        return defaultSectionID;
    }

    public void setDefaultSectionID(String defaultSectionID) {
        this.defaultSectionID = defaultSectionID == null ? "" : defaultSectionID;
    }

    public String getDefaultSectionName() {
        Context ctx = context != null ? context.get() : null;
        if (ctx == null) return defaultSectionName;
        return defaultSectionName + " " + ctx.getResources().getString(R.string.section);
    }

    /**
     * The working section's name as the section list has it. The stored name can be stale:
     * the section was renamed on the server, or an older version stored it with the
     * " Section" suffix already attached (the header then showed the suffix twice).
     */
    /** CMD_GET_SECTIONS's second argument: the list is the server's, not the cache's. */
    static final int SECTIONS_FROM_SERVER = 1;

    /**
     * The working ledger was deleted on Whooing: every request for it failed from then on.
     * Moves to the first ledger the server still lists, as a switch in the settings does,
     * and says so. Only the server's full list can tell: the cache may hold just one.
     */
    private void leaveAMissingSection(Collection<Section> sections) {
        if (sections.isEmpty() || defaultSectionID == null || defaultSectionID.isEmpty()) return;
        Section first = null;
        for (Section section : sections) {
            if (section == null) continue;
            if (defaultSectionID.equals(section.getId())) return;
            if (first == null) first = section;
        }
        Context c = context != null ? context.get() : null;
        if (first == null || c == null) return;
        Log.w(LOG_TAG, "the working section is gone; moving to the first one listed");
        kr.blogspot.charlie0301.wimple.SessionActions.INSTANCE.switchSection(c, first.getId(), first.getTitle());
        final Context app = c.getApplicationContext();
        final String message = app.getString(R.string.section_gone_switched, first.getTitle());
        new Handler(Looper.getMainLooper()).post(() ->
                android.widget.Toast.makeText(app, message, android.widget.Toast.LENGTH_LONG).show());
    }

    private void refreshSectionName(Collection<Section> sections) {
        if (sections == null || defaultSectionID == null || defaultSectionID.isEmpty()) return;
        for (Section section : sections) {
            if (section == null || !defaultSectionID.equals(section.getId())) continue;
            String title = section.getTitle();
            if (title != null && !title.isEmpty() && !title.equals(defaultSectionName)) {
                defaultSectionName = title;
                if (authStore != null) authStore.saveSection(defaultSectionID, title);
            }
            return;
        }
    }

    public void setDefaultSectionName(String defaultSectionName) {
        if (null == defaultSectionName ||
                0 == defaultSectionName.length())
            return;
        this.defaultSectionName = defaultSectionName;
    }

    private static final String LOG_TAG = "Wimple";

    // Not final: tests point it at a local server (see setServiceHostForTest).
    private static String serviceHost = "https://whooing.com/";
    private static final String appID = "140";
    // Injected from local.properties / WIMPLE_APP_SECRET env via BuildConfig
    // so the Whooing app secret never lives in tracked source.
    private static final String vo42iw5me4vxz = BuildConfig.WIMPLE_APP_SECRET;

    //private final Semaphore authInProgress = new Semaphore(0);
    private static final java.util.concurrent.atomic.AtomicInteger sequence = new java.util.concurrent.atomic.AtomicInteger(10000);

    private volatile String token = "";
    private volatile String tokenSecret = "";
    private volatile String userID = "";

    /*
     *  Login success = isAuthed(true) >> success getting section, account = isInitializedFinished(true)
     *  In case of isAuthed(true), token & tokenSecret & userID are all filled(!isEmpty())
     */
    private volatile boolean isAuthed = false;
    private volatile boolean isInitializedFinished = false;

    static final class Path {

        static final String AUTH_REQUEST_TOKEN = "app_auth/request_token";
        static final String AUTH_AUTHORIZE = "app_auth/authorize";
        static final String AUTH_ACCESS_TOKEN = "app_auth/access_token";

        static final String USER_INFO = "api/user.json";

        static final String SECTIONS_ALL = "api/sections.json";
        static final String SECTIONS_DEFAULT = "api/sections/default.json";

        static final String ACCOUNT_ALL = "api/accounts.json_array";

        static final String ENTRIES_ALL = "api/entries.json_array";
        static final String ENTRIES_LATEST = "api/entries/latest.json_array";
        static final String ENTRIES_MODIFY = "api/entries/";
        static final String ENTRIES_REMOVE = ENTRIES_MODIFY;
        static final String POST_PAYMENT = "api/entries/outside.json";
        static final String REPORT_FAILED_PAYMENT = "api/entries/outside_report.json";

        static final String ITEM_FREQUENT = "api/frequent_items.json_array";
        static final String ITEM_LATEST = "api/entries/latest_items.json_array";
        static final String ITEM_MONTHLY = "api/monthly_items.json_array";
        static final String ITEM_MONTHLY_REMOVE = "api/monthly_items/";

        static final String FINANCIAL_STATE = "api/bs.json_array";

        static final String INCOME_AND_EXPENSE = "api/pl.json_array";
        static final String BUDGET_INCOME = "api/budget/income.json_array";
        static final String BUDGET_EXPENSES = "api/budget/expenses.json_array";

        static final String MONEYNEWS = "api/bbs/moneynews.json";

        static final String NOTIFICATIONS = "api/notifications.json";

    }

    ;


    /*
     * These APIs are regarding Promise Library management
     */

    public String getServicehost() {
        return serviceHost;
    }

    public String getAppid() {
        return appID;
    }

    public String getVo42iw5me4vxz() {
        return vo42iw5me4vxz;
    }

    public String getToken() {
        return token;
    }

    public String getTokenSecret() {
        return tokenSecret;
    }

    public String getUserID() {
        return userID;
    }

    public Integer getSequence() {
        // Every request carries a nonce; requests run on their own threads at once.
        return sequence.getAndIncrement();
    }


    /*
     * Utils
     */
    public JSONObject invokeRESTAPI(HTTPMethod method, String path, String params) {
        return invokeRESTAPIReply(method, path, params).json;
    }

    @Override
    public RestAPIInvoker.Reply invokeRESTAPIReply(HTTPMethod method, String path, String params) {
        RestAPIInvoker.Reply reply = rai.call(method, path, params);
        JSONObject json = reply.json;
        // The token can be revoked at any time, on any call. Handle it here so no caller
        // can forget: the session is cleared and the splash restarted (once, see the
        // response handler). Other codes stay with the callers that already check them.
        if (json != null && "405".equals(json.optString("code"))) {
            handleRESTErrorResponse(405);
        }
        return reply;
    }

    public void handleRESTErrorResponse(int code) {
        rrh.handleRestResponse(code);
    }

    /*
     * Handler
     */

    public static final class CommandID {

        private CommandID() {
        }

        static final int CMD_BASE = 1000;

        static final int CMD_AUTHENTICATION_SUCCEED = CMD_BASE + 1;
        static final int CMD_AUTHENTICATION_FAILED = CMD_BASE + 3;
        static final int CMD_GET_TEMP_TOKEN = CMD_BASE + 5;
        static final int CMD_GET_ACCESS_TOKEN = CMD_BASE + 7;

        static final int CMD_GET_USER_INFO = CMD_BASE + 9;

        static final int CMD_GET_SECTIONS = CMD_BASE + 11;
        static final int CMD_GET_SECTIONS_DEFAULT = CMD_BASE + 13;
        static final int CMD_GET_ACCOUNT_ALL = CMD_BASE + 15;
        static final int CMD_GET_ENTRIES = CMD_BASE + 17;
        static final int CMD_GET_LATEST_ENTRIES = CMD_BASE + 19;
        static final int CMD_POST_ENTRY = CMD_BASE + 21;
        static final int CMD_GET_FRQUENT_ITEMS = CMD_BASE + 23;
        static final int CMD_GET_LATEST_ITEMS = CMD_BASE + 25;
        static final int CMD_PUT_ENTRY = CMD_BASE + 27;
        static final int CMD_GET_MONTHLY_ITEMS = CMD_BASE + 29;
        static final int CMD_PROFILE_PICTURE_UPDATED = CMD_BASE + 31;
        static final int CMD_DELETE_ENTRY = CMD_BASE + 33;
        static final int CMD_DELETE_MONTHLY_ITEMS = CMD_BASE + 35;
        static final int CMD_GET_FINANCIAL_STATE = CMD_BASE + 37;
        static final int CMD_GET_INCOME_AND_EXPENSE = CMD_BASE + 39;
        static final int CMD_GET_BUDGET = CMD_BASE + 41;
        static final int CMD_POST_NEWS = CMD_BASE + 43;
        static final int CMD_POST_PAYMENTS = CMD_BASE + 45;
    }


    public void sm(int cmd, Object msg) {
        mainHandler.sendMessage(Message.obtain(mainHandler, cmd, 1, 0, msg));
    }

    public void sm(int cmd, int a1, int a2, Object msg) {
        mainHandler.sendMessage(Message.obtain(mainHandler, cmd, a1, a2, msg));
    }

    private class MainHandler extends Handler {

        @SuppressLint("HandlerLeak")
        MainHandler(Looper looper) {
            super(looper);
        }

        public void handleMessage(Message msg) {
            // This thread delivers every API response for the life of the process. One
            // listener throwing must not kill it: that would freeze the app on the next
            // screen that waits for a response.
            try {
                dispatch(msg);
            } catch (RuntimeException e) {
                Log.e(LOG_TAG, "Response handling failed for command " + msg.what, e);
            }
        }

        @SuppressWarnings("unchecked")
        private void dispatch(Message msg) {

            int command = msg.what;
            boolean booleanStatus = (msg.arg1 == 1);
            Object obj = msg.obj;

            Log.d(LOG_TAG, "CMDCode = " + command + " Status = " + booleanStatus + " OBJ= " + ((null != obj) ? obj.getClass().getName() : ""));

            switch (command) {

                case CommandID.CMD_AUTHENTICATION_SUCCEED:
                    Log.d(LOG_TAG, "Wimple authentication is succeed!!!");
                    break;

                case CommandID.CMD_AUTHENTICATION_FAILED:
                    Log.d(LOG_TAG, "Wimple authentication is failed!!!");
                    break;

                case CommandID.CMD_GET_TEMP_TOKEN:
                    // A failed request carries no token.
                    responseListener.onGetAuthTempToken(booleanStatus, obj instanceof String ? (String) obj : null);
                    break;

                case CommandID.CMD_GET_ACCESS_TOKEN: {
                    Map<String, String> list = (Map<String, String>) obj;

                    if (list == null) {
                        return;
                    }
                    String newToken = list.get("token");
                    String newSecret = list.get("token_secret");
                    if (booleanStatus && newToken != null && newSecret != null) {
                        Log.d(LOG_TAG, "CMD_GET_ACCESS_TOKEN is succeed!!!");
                        token = newToken;
                        tokenSecret = newSecret;
                        userID = list.get("user_id") != null ? list.get("user_id") : "";
                        authStore.saveAuth(token, tokenSecret, userID);
                    } else {
                        // A failed exchange leaves whatever session there was: nulls here
                        // used to reach every later request as "token=null".
                        Log.d(LOG_TAG, "CMD_GET_ACCESS_TOKEN is failed!!!");
                    }
                    responseListener.onGetAuthAccessToken(booleanStatus, list);
                }
                break;

                case CommandID.CMD_GET_USER_INFO: {
                    if (null == obj)
                        return;

                    UserInfo ui = (UserInfo) obj;
                    if (booleanStatus) {
                        apiQuota.setTotalByApiCountLevel(ui.getAPICountLevel());
                    }

                    // Every answer (each return to the app) downloaded the picture again.
                    String imageUrl = ui.getUserImgURL() == null ? "" : ui.getUserImgURL();
                    if (!imageUrl.equals(lastProfileUrl) || !new java.io.File(getProfilePath()).exists()) {
                        lastProfileUrl = imageUrl;
                        new ProfileDownloadTaskThread(imageUrl).start();
                    }
                    responseListener.onGetUserInfoResponseReceived(booleanStatus, ui);
                    break;
                }

                case CommandID.CMD_PROFILE_PICTURE_UPDATED: {
                    statusListener.onProfilePictureUpdated();
                    break;
                }

                case CommandID.CMD_GET_SECTIONS:
                case CommandID.CMD_GET_SECTIONS_DEFAULT:
                    if (booleanStatus && obj instanceof Collection) {
                        if (msg.arg2 == SECTIONS_FROM_SERVER) leaveAMissingSection((Collection<Section>) obj);
                        refreshSectionName((Collection<Section>) obj);
                    }
                    // The answer that ended the session (405) does not make it ready.
                    if (isAuthed) isInitializedFinished = true;
                    statusListener.onLoggedIn(booleanStatus);
                    responseListener.onGetAllSectionResponseReceived(booleanStatus, (Collection<Section>) obj);
                    break;

                case CommandID.CMD_GET_ACCOUNT_ALL:
                    responseListener.onGetAllAccountResponseReceived(booleanStatus, (Collection<Account>) obj);
                    break;

                case CommandID.CMD_GET_ENTRIES:
                    if (!booleanStatus && msg.arg2 == ENTRIES_NONE) {
                        responseListener.onGetEntriesNone();
                        break;
                    }
                    responseListener.onGetEntriesResponseReceived(booleanStatus, (Collection<Entry>) obj);
                    break;

                case CommandID.CMD_GET_LATEST_ENTRIES:
                    responseListener.onGetLatestEntriesResponseReceived(booleanStatus, (Collection<Entry>) obj);
                    break;

                case CommandID.CMD_POST_ENTRY:
                    if (msg.arg2 == POST_ENTRY_UNKNOWN) {
                        entriesChanged();
                        responseListener.onMakeEntryOutcomeUnknown();
                        break;
                    }
                    if (booleanStatus) entriesChanged();
                    responseListener.onMakeEntryResponseReceived(booleanStatus, (String) obj);
                    break;

                case CommandID.CMD_GET_FRQUENT_ITEMS:
                    responseListener.onGetFrequentItemsResponseReceived(booleanStatus, (Collection<Item>) obj);
                    break;

                case CommandID.CMD_GET_LATEST_ITEMS:
                    responseListener.onGetLatestItemsResponseReceived(booleanStatus, (Collection<Item>) obj);
                    break;

                case CommandID.CMD_PUT_ENTRY:
                    if (booleanStatus) entriesChanged();
                    responseListener.onModifyEntryResponseReceived(booleanStatus, (Entry) obj);
                    break;

                case CommandID.CMD_GET_MONTHLY_ITEMS:
                    responseListener.onGetMonthlyItemsResponseReceived(booleanStatus, (ArrayList<Item>) obj);
                    break;

                case CommandID.CMD_DELETE_ENTRY:
                    if (booleanStatus) entriesChanged();
                    responseListener.onRemoveEntryResponseReceived(booleanStatus, (String) obj);
                    break;

                case CommandID.CMD_DELETE_MONTHLY_ITEMS:
                    responseListener.onRemoveMonthlyItemResponseReceived(booleanStatus, (String) obj);
                    break;

                case CommandID.CMD_GET_FINANCIAL_STATE:
                    responseListener.onGetFinancialStateResponseReceived(booleanStatus, (Collection<AccountState>) obj);
                    break;

                case CommandID.CMD_GET_INCOME_AND_EXPENSE:
                    responseListener.onGetIncomeAndExpenseResponseReceived(booleanStatus, (Collection<AccountState>) obj);
                    break;

                case CommandID.CMD_GET_BUDGET:
                    responseListener.onGetBudgetResponseReceived(booleanStatus, (msg.arg2 == 1), (Map<String, Budget>) obj);
                    break;

                case CommandID.CMD_POST_NEWS:
                    responseListener.onPostNewsResponseReceived(booleanStatus, (String) obj);
                    break;

                default:
                    break;

            }

        }
    }




    /*
     * Server APIs
     */


    /*
     * Auth APIs
     */

    public Boolean isAuthed() {
        return this.isAuthed;
    }

    public Boolean isInitializedFinished() {
        return this.isInitializedFinished;
    }

    public void cleanAuth() {

        token = "";
        tokenSecret = "";
        userID = "";
        defaultSectionID = "";
        defaultSectionName = "";
        // Whoever signs in next is asked for afresh.
        userInfoFetchedAt = 0;
        lastProfileUrl = null;
        apiQuota.reset();

        // Null until setApplicationContext; a restart with "auth_again" may clear first.
        if (authStore != null) authStore.clear();

        this.isInitializedFinished = false;
        this.isAuthed = false;
    }

    public Boolean getTempToken() {

        if (isAuthed()) {
            Log.e(LOG_TAG, "[getTempToken] Already authenticated.");
            return true;
        }

        new Thread() {
            @Override
            public void run() {

                String params = "app_id=" + appID + "&app_secret=" + vo42iw5me4vxz;
                Map<String, String> list = rai.invokeRESTAPIForMap(Path.AUTH_REQUEST_TOKEN, params);

                // The invoker answers an empty map on failure, never null.
                if (null == list || null == list.get("token")) {
                    Log.e(LOG_TAG, "[getTempToken] failed.");
                    sm(CommandID.CMD_GET_TEMP_TOKEN, 0, 0, null);
                    return;
                }
                sm(CommandID.CMD_GET_TEMP_TOKEN, 1, 0, list.get("token"));
            }
        }.start();

        return true;
    }

    private final java.util.concurrent.atomic.AtomicInteger cacheWipes = new java.util.concurrent.atomic.AtomicInteger();

    // ---- the month a summary cache holds ----
    // The income/expense and budget caches hold one month. Without the month noted, the
    // cache was served as this month's whatever month it was: opened offline on the 1st,
    // the screens showed last month's figures as this month's.
    private static final String SUMMARY_CACHE_PREFS = "wimple.summary.cache";

    /** An entry was booked, changed or deleted: the widget's months are older than that. */
    private void entriesChanged() {
        Context c = context == null ? null : context.get();
        if (c != null) kr.blogspot.charlie0301.wimple.MonthlySummaryWidgetProvider.onEntriesChanged(c);
    }

    private boolean cacheIsFor(String key, String startDate) {
        Context c = context == null ? null : context.get();
        if (c == null || startDate == null) return true;
        // A cache written before the month was noted is taken as it was taken before.
        String noted = c.getSharedPreferences(SUMMARY_CACHE_PREFS, Context.MODE_PRIVATE).getString(key, null);
        return noted == null || noted.equals(startDate);
    }

    private void noteCacheFor(String key, String startDate) {
        Context c = context == null ? null : context.get();
        if (c == null || startDate == null) return;
        c.getSharedPreferences(SUMMARY_CACHE_PREFS, Context.MODE_PRIVATE).edit().putString(key, startDate).apply();
    }

    /**
     * Counts up every time the caches are emptied (logout, another ledger). A request that
     * was started before must not write its answer into the caches afterwards: it belongs
     * to the ledger that was current then.
     */
    public int getCacheGeneration() {
        return cacheWipes.get();
    }

    public void clearAllDBRecords() {
        cacheWipes.incrementAndGet();
        if (uidbh != null) uidbh.clean();
        if (adbh != null) adbh.clean();
        if (lidbh != null) lidbh.clean();
        if (sdbh != null) sdbh.clean();
        if (edbh != null) edbh.clean();
        if (midbh != null) midbh.clean();
        if (asdbh != null) asdbh.clean();
        if (iedbh != null) iedbh.clean();
        if (bddbh != null) bddbh.clean();

        Context ctx = context != null ? context.get() : null;
        if (ctx != null) {
            ctx.getSharedPreferences(ENTRY_CACHE_PREFS, Context.MODE_PRIVATE).edit().clear().apply();
        }
    }

	/*
	private String getPin(String token){

		String params = "token=" + token;
		Map<String, String> list = invokeRESTAPIForMap(Path.AUTH_AUTHORIZE, params);

		return list.get("pin");
	}
	 */

    public Boolean getAccessToken(String token, String pin) {

		/*
		if(isAuthed()){
			Log.e(LOG_TAG, "[getAccessToken] Already authenticated.");
			return false;
		}
		 */

        new GetAccessTokenTaskThread(token, pin).start();

        return true;
    }

    private class GetAccessTokenTaskThread extends Thread {

        private final String token;
        private final String pin;

        GetAccessTokenTaskThread(String token, String pin) {
            super();
            this.token = token;
            this.pin = pin;
        }

        @Override
        public void run() {

            String params = "app_id=" + appID + "&app_secret=" + vo42iw5me4vxz + "&token=" + token + "&pin=" + pin;
            //Log.d(LOG_TAG, "[GetAccessTokenTaskThread] PARAMS : " + params);
            Map<String, String> list = rai.invokeRESTAPIForMap(Path.AUTH_ACCESS_TOKEN, params);

            // The invoker answers an empty map on failure, never null.
            if (null == list || null == list.get("token_secret")) {
                Log.e(LOG_TAG, "[GetAccessTokenTaskThread] failed.");
                sm(CommandID.CMD_GET_ACCESS_TOKEN, 0, 0, new HashMap<String, String>());
                return;
            }

            String tokenSecret = list.get("token_secret");
            if (null != tokenSecret &&
                    !tokenSecret.isEmpty()) {
                isAuthed = true;
            }

            sm(CommandID.CMD_GET_ACCESS_TOKEN, 1, 0, list);
        }
    }

    public boolean getAllSections(Boolean forceUpdate) {

        if (!isAuthed()) {
            Log.e(LOG_TAG, "[getAllSections] Not authenticated.");
            return false;
        }

        if(sdbh == null) {
            Log.e(LOG_TAG, "[getAllSections] db handler is not yet prepared!!!");
            return false;
        }

        new GetAllSectionsTaskThread(forceUpdate).start();
        return true;
    }

    private class GetAllSectionsTaskThread extends Thread {

        final Boolean forceUpdate;
        // Signed out meanwhile: the old user's ledgers must not decide the next one's.
        final String askedBy = userID;

        GetAllSectionsTaskThread(Boolean forceUpdate) {
            this.forceUpdate = forceUpdate;
        }

        @Override
        public void run() {

            Collection<Section> list = new ArrayList<>();

            if ((!forceUpdate) &&
                    (sdbh.hasData())) {
                Log.d(LOG_TAG, "[All Sections] Providing Section from Cache");
                list = sdbh.getAllSections();
                sm(CommandID.CMD_GET_SECTIONS, 1, 0, list);
                return;
            }

            JSONObject json = invokeRESTAPI(HTTPMethod.GET, Path.SECTIONS_ALL, "");

            if (null == json) {
                Log.e(LOG_TAG, "[All Sections] Error response - null returned");
                sm(CommandID.CMD_GET_SECTIONS, 0, 0, list);
                return;
            }

            try {
                if (!json.get("code").toString().startsWith("2")) {
                    Log.e(LOG_TAG, "[All Sections] Error response - " + json.get("message").toString());
                    sm(CommandID.CMD_GET_SECTIONS, 0, 0, list);
                    return;
                }

                JSONObject results = json.getJSONObject("results");

                // An isolated ledger is not offered in the list, but it still exists: working
                // in one is no reason to be moved to another.
                boolean workingIsIsolated = false;
                Iterator<String> iterator = results.keys();
                while (iterator.hasNext()) {
                    String key = iterator.next();
                    JSONObject section = results.getJSONObject(key);

                    if (section.optString("isolation").equalsIgnoreCase("y")
                            && section.optString("section_id").equals(defaultSectionID)) {
                        workingIsIsolated = true;
                    }

                    if (section.has("isolation") &&
                            0 == section.getString("isolation").compareToIgnoreCase("y")) {
                        continue;
                    }

                    list.add(new Section(section));
                }
                if (askedBy != null && !askedBy.equals(userID)) {
                    Log.d(LOG_TAG, "[All Sections] signed out meanwhile; not used");
                    sm(CommandID.CMD_GET_SECTIONS, 0, 0, new ArrayList<Section>());
                    return;
                }
                sm(CommandID.CMD_GET_SECTIONS, 1, workingIsIsolated ? 0 : SECTIONS_FROM_SERVER, list);

            } catch (JSONException e) {
                Log.e(LOG_TAG, "[All Sections] Error response - null returned");
                sm(CommandID.CMD_GET_SECTIONS, 0, 0, new ArrayList<Section>());
            }
        }
    }

    /** How long the user's details from the server are used before they are asked again. */
    static final long USER_INFO_TTL_MS = 6L * 60 * 60 * 1000;
    private volatile long userInfoFetchedAt = 0;
    private volatile String lastProfileUrl = null;

    /**
     * The user's details: from the server once in [USER_INFO_TTL_MS], from the cache
     * otherwise. Asked on every return to the app, where each ask used to cost an API call.
     */
    public boolean refreshUserInfo() {
        long now = System.currentTimeMillis();
        boolean stale = userInfoFetchedAt == 0 || now - userInfoFetchedAt > USER_INFO_TTL_MS;
        return getUserInfo(stale);
    }

    public boolean getUserInfo(boolean forceUpdate) {

        if ((!forceUpdate) &&
                (!isAuthed())) {
            Log.e(LOG_TAG, "[User Info] Already authenticated.");
            return false;
        }

        if(uidbh == null) {
            Log.e(LOG_TAG, "[User Info] db handler is not yet prepared!!!");
            return false;
        }

        new GetUserInfoTaskThread(forceUpdate).start();

        return true;
    }

    private class GetUserInfoTaskThread extends Thread {

        final Boolean forceUpdate;
        // Signed out meanwhile: the old user's details are not stored for the next one.
        final int generation = cacheWipes.get();

        GetUserInfoTaskThread(Boolean forceUpdate) {
            this.forceUpdate = forceUpdate;
        }

        @Override
        public void run() {

            UserInfo info = new UserInfo();

            if ((!forceUpdate) &&
                    (uidbh.hasData())) {
                Log.d(LOG_TAG, "[User Info] Providing User Information from Cache");
                sm(CommandID.CMD_GET_USER_INFO, 1, 0, uidbh.get());
                return;
            }

            JSONObject json = invokeRESTAPI(HTTPMethod.GET, Path.USER_INFO, "");

            if (null == json) {
                Log.e(LOG_TAG, "[User Info] Error response - null returned");
                sm(CommandID.CMD_GET_USER_INFO, 0, 0, null);
                return;
            }

            try {
                if (!json.getString("code").startsWith("2")) {
                    Log.e(LOG_TAG, "[User Info] Error response - " + json.getString("message"));
                    sm(CommandID.CMD_GET_USER_INFO, 0, 0, null);
                    return;
                }

                setRemainedAPICall(json.getString("rest_of_api"));
                JSONObject result = json.getJSONObject("results");

                info = new UserInfo(result);
                if (generation != cacheWipes.get()) {
                    Log.d(LOG_TAG, "[User Info] signed out meanwhile; not stored");
                    sm(CommandID.CMD_GET_USER_INFO, 0, 0, null);
                    return;
                }
                uidbh.cleanAndInsert(info);
                // Only an answer counts: after a failed request the next return asks again.
                userInfoFetchedAt = System.currentTimeMillis();
                sm(CommandID.CMD_GET_USER_INFO, 1, 0, info);

            } catch (JSONException e) {
                Log.e(LOG_TAG, "[User Info] Error response - null returned");
                sm(CommandID.CMD_GET_USER_INFO, 0, 0, null);
            }
        }
    }

    public boolean getDefaultSections(Boolean forceUpdate) {

        if (!isAuthed()) {
            Log.e(LOG_TAG, "[Default Sections] No authentication.");
            return false;
        }

        if(sdbh == null) {
            Log.e(LOG_TAG, "[Default Sections] db handler is not yet prepared!!!");
            return false;
        }

        new GetDefaultSectionTaskThread(forceUpdate).start();
        return true;
    }

    private class GetDefaultSectionTaskThread extends Thread {

        final Boolean forceUpdate;
        // Signed out meanwhile: the old user's ledger must not become the working one.
        final int generation = cacheWipes.get();

        GetDefaultSectionTaskThread(Boolean forceUpdate) {
            this.forceUpdate = forceUpdate;
        }

        @Override
        public void run() {

            Collection<Section> list = new ArrayList<>();

            if ((!forceUpdate) &&
                    (sdbh.hasData())) {
                Log.d(LOG_TAG, "[Default Sections] Providing Section from Cache");
                list = sdbh.getAllSections();
                defaultSectionID = ((Section) list.toArray()[0]).getId();
                defaultSectionName = ((Section) list.toArray()[0]).getTitle();
                authStore.saveSection(defaultSectionID, defaultSectionName);
                sm(CommandID.CMD_GET_SECTIONS_DEFAULT, 1, 0, list);
                return;
            }

            JSONObject json = invokeRESTAPI(HTTPMethod.GET, Path.SECTIONS_DEFAULT, "");

            if (null == json) {
                Log.e(LOG_TAG, "[Default Sections] Error response - null returned");
                sm(CommandID.CMD_GET_SECTIONS_DEFAULT, 0, 0, list);
                return;
            }

            try {
                if (!json.getString("code").startsWith("2")) {
                    Log.e(LOG_TAG, "[Default Sections] Error response - " + json.getString("message"));
                    sm(CommandID.CMD_GET_SECTIONS_DEFAULT, 0, 0, list);
                    return;
                }

                setRemainedAPICall(json.getString("rest_of_api"));
                JSONObject results = json.getJSONObject("results");

                // An ordinary ledger is marked "n": that used to be refused, and the user was
                // left without one.
                if (results.optString("section_id").isEmpty()) {
                    Log.e(LOG_TAG, "[Default Sections] No Default Sections");
                    sm(CommandID.CMD_GET_SECTIONS_DEFAULT, 0, 0, list);
                    return;
                }
                Section section = new Section(results);
                if (generation != cacheWipes.get()) {
                    Log.d(LOG_TAG, "[Default Sections] signed out meanwhile; not taken");
                    sm(CommandID.CMD_GET_SECTIONS_DEFAULT, 0, 0, list);
                    return;
                }
                sdbh.insert(section);
                list = sdbh.getAllSections();
                defaultSectionID = ((Section) list.toArray()[0]).getId();
                defaultSectionName = ((Section) list.toArray()[0]).getTitle();
                authStore.saveSection(defaultSectionID, defaultSectionName);
                Log.d(LOG_TAG, "[Default Sections] Providing Section from Server");
                sm(CommandID.CMD_GET_SECTIONS_DEFAULT, 1, 0, list);

            } catch (JSONException e) {
                Log.e(LOG_TAG, "[Default Sections] Error response - null returned");
                sm(CommandID.CMD_GET_SECTIONS_DEFAULT, 0, 0, list);
            }
        }
    }

    public boolean getAllAccounts(String dateFilter, boolean forceUpdate) {

        if ((forceUpdate) &&
                (!isInitializedFinished())) {
            Log.e(LOG_TAG, "[Account] Initialization is on progressing.");
            return false;
        }

        if(adbh == null) {
            Log.e(LOG_TAG, "[Account] db handler is not yet prepared!!!");
            return false;
        }

		/*
		if(!apiGate.tryAcquire("getAllAccounts")){
			return true;
		}
		 */
        new GetAllAccountsTaskThread(defaultSectionID, dateFilter, forceUpdate).start();
        return true;
    }

    private class GetAllAccountsTaskThread extends Thread {

        final String sectionID;
        final String dateFilter;
        final Boolean forceUpdate;
        // See GetFinancialStateTaskThread: an answer for a ledger since left is not stored.
        final int generation = cacheWipes.get();

        GetAllAccountsTaskThread(String sectionID, String dateFilter, Boolean forceUpdate) {
            this.sectionID = sectionID;
            this.dateFilter = dateFilter;
            this.forceUpdate = forceUpdate;
        }

        @Override
        public void run() {

            if ((!forceUpdate) &&
                    adbh.hasData()) {

                Collection<Account> list = filterOutAccounts();
                Log.d(LOG_TAG, "[Account] Providing FILTERRED GetAllAccountsTaskThread from Cache!!!");
                sm(CommandID.CMD_GET_ACCOUNT_ALL, 1, 0, list);
                return;
            }

            Collection<Account> list = new ArrayList<>();

            if (null == sectionID ||
                    sectionID.isEmpty()) {
                Log.e(LOG_TAG, "[Account] Initialization is on progressing !!!");
                sm(CommandID.CMD_GET_ACCOUNT_ALL, 0, 0, list);
                return;
            }

            String path = "?section_id=" + sectionID;

            try {
                JSONObject json = invokeRESTAPI(HTTPMethod.GET, Path.ACCOUNT_ALL + path, "");
                if (null == json) {
                    Log.e(LOG_TAG, "[Account] Error response - null returned");
                    sm(CommandID.CMD_GET_ACCOUNT_ALL, 0, 0, list);
                    return;
                }

                if (!json.get("code").toString().startsWith("2")) {
                    Log.e(LOG_TAG, "[Account] Error response - " + json.get("message").toString());
                    sm(CommandID.CMD_GET_ACCOUNT_ALL, 0, 0, list);
                    return;
                }

                setRemainedAPICall(json.getString("rest_of_api"));
                JSONObject results = json.getJSONObject("results");
                int seq = 1;

                Iterator<String> iterator = results.keys();
                while (iterator.hasNext()) {
                    String type = iterator.next();

                    JSONArray accountType = results.getJSONArray(type);

                    for (int i = 0; i < accountType.length(); i++) {

                        JSONObject account = accountType.getJSONObject(i);

                        Account newlyAccount = new Account(type, account);
                        newlyAccount.setSeq(seq++);
                        //Log.e(LOG_TAG, "---" + newlyAccount.toString());
                        list.add(newlyAccount);
                    }
                }
            } catch (Exception e) {
                Log.e(LOG_TAG, "[Account] Failed - GetAllAccountsTaskThread!!!");
                e.printStackTrace();
                sm(CommandID.CMD_GET_ACCOUNT_ALL, 0, 0, list);
                return;
            }

            // A closed or deleted account must not stay in the cache when a new one takes
            // its place: the count alone does not change then.
            if (generation != cacheWipes.get()) {
                Log.d(LOG_TAG, "[Account] the caches were emptied meanwhile; not stored");
                sm(CommandID.CMD_GET_ACCOUNT_ALL, 0, 0, new ArrayList<Account>());
                return;
            }
            adbh.replaceAll(list);

            {
                Collection<Account> filtredList = filterOutAccounts();
                Log.d(LOG_TAG, "[Account] Providing GetAllAccountsTaskThread from Server!!!");
                sm(CommandID.CMD_GET_ACCOUNT_ALL, 1, 0, filtredList);
            }

        }

        private synchronized Collection<Account> filterOutAccounts() {

            Collection<Account> accountList = adbh.getAllAccounts();
            Collection<Account> list = new ArrayList<>();
            Date itemDate;

            /*
            for (Account acc : accountList) {
                Log.e(LOG_TAG, "Account = " + acc.getId() +", " + acc.getTitle());
            }
            */

            try {
                itemDate = SERVER_DAY.get().parse(dateFilter);
            } catch (Exception e) {
                Log.d(LOG_TAG, "[Account] Filtering failed !!! date fileter=" + dateFilter);
                return accountList;
            }

            for (Account item : accountList) {
                String open = item.getOpenedDate();
                String closed = item.getClosedDate();

                try {
                    Date openDate = SERVER_DAY.get().parse(open);
                    if (closed.startsWith("2999")) {
                        if (itemDate.getTime() >= openDate.getTime()) {
                            list.add(item);
                        }
                    } else {
                        Date closedDate = SERVER_DAY.get().parse(closed);
                        if (itemDate.getTime() >= openDate.getTime() &&
                                itemDate.getTime() <= closedDate.getTime()) {
                            list.add(item);
                        }
                    }
                } catch (Exception e) {
                    Log.d(LOG_TAG, "[Account] Filtering failed !!! with item=" + item.getTitle() + ", open=" + open + ", close=" + closed);
                    list.add(item);
                    continue;
                }
            }
            return list;
        }

    }

    public boolean getStoredEntries() {
        return em.getStoredEntries();
    }

    private static final String ENTRY_CACHE_PREFS = "wimple.entrycache";

    /**
     * Background fill of the last few months of entries into the local cache (classifier
     * candidate pool). Throttled inside EntryManager to roughly once a week.
     */
    public boolean syncEntryCacheIfNeeded() {
        if (!isInitializedFinished() || defaultSectionID == null || defaultSectionID.isEmpty()) {
            return false;
        }
        Context ctx = context != null ? context.get() : null;
        if (ctx == null) return false;
        return em.syncEntryCacheIfNeeded(defaultSectionID,
                ctx.getSharedPreferences(ENTRY_CACHE_PREFS, Context.MODE_PRIVATE), false);
    }

    public Entry getEntry(String entryID) {

        return edbh.getEntry(entryID);
    }

    /**
     * Synchronous read of the cached entry collection. Used by {@code BankNotificationClassifier}
     * to feed candidate transactions into Gemini Nano without needing to round-trip a network
     * fetch — the cache is what the rest of the UI also reads from. Returns an empty list if
     * the handler hasn't been initialized yet (pre-auth path).
     */
    public java.util.Collection<Entry> getCachedEntries() {
        if (edbh == null) return java.util.Collections.emptyList();
        return edbh.getAllEntrys();
    }

    /**
     * Synchronous read of the cached account collection. Used by the classifier to validate
     * that AI-suggested account ids actually exist (and to resolve titles for display).
     */
    public java.util.Collection<Account> getCachedAccounts() {
        if (adbh == null) return java.util.Collections.emptyList();
        return adbh.getAllAccounts();
    }

    public boolean getAllEntries(String latestDate, String oldestDate) {

        if (!isInitializedFinished()) {
            Log.e(LOG_TAG, "[getAllEntries] Initialization is on progressing.");
            return false;
        }

        // Refused while another entry request runs: no response will follow, and the
        // caller must know (the list screen keeps its "updating" banner otherwise).
        if (!apiGate.tryAcquire("getAllEntries")) {
            Log.d(LOG_TAG, "[getAllEntries] another request is running.");
            return false;
        }

        return em.getAllEntries(defaultSectionID, latestDate, oldestDate);
    }

    public boolean getAllEntries(String latestDate, String oldestDate, int count) {

        if (!isInitializedFinished()) {
            Log.e(LOG_TAG, "[getAllEntries] Initialization is on progressing.");
            return false;
        }

        if (!apiGate.tryAcquire("getAllEntries")) {
            Log.d(LOG_TAG, "[getAllEntries] another request is running.");
            return false;
        }

        return em.getAllEntries(defaultSectionID, latestDate, oldestDate, count);
    }


    public boolean getLatestEntries(int count, boolean noDuplicate) {

        if (!isInitializedFinished()) {
            Log.e(LOG_TAG, "[getLatestEntries] Initialization is on progressing.");
            return false;
        }

        return em.getLatestEntries(defaultSectionID, count, noDuplicate);
    }

    public boolean makeEntry(Long date, Account left, Account right,
                             String title, Double amount, String memo) {
        return makeEntry(date, left, right, title, amount, memo, null);
    }

    /** Result of one {@link #makeEntry(Long, Account, Account, String, Double, String, MakeEntryCallback)} call. */
    public interface MakeEntryCallback {
        /**
         * Called on the request's background thread. {@code status} is null when no answer
         * came back after the request may have reached Whooing: the entry may be stored.
         */
        void onResult(Boolean status, String entryDate);
    }

    /** {@code CMD_POST_ENTRY}'s second argument: the answer was lost, the entry may be stored. */
    static final int POST_ENTRY_UNKNOWN = 1;

    /** {@code CMD_GET_ENTRIES}'s second argument: the server answered, with no entry. */
    static final int ENTRIES_NONE = 1;

    /**
     * makeEntry whose result goes to {@code callback} instead of the global response listener,
     * so a caller that outlives the screen it started on (review-queue confirm) still hears back.
     */
    public boolean makeEntry(Long date, Account left, Account right,
                             String title, Double amount, String memo, MakeEntryCallback callback) {
        if (!isInitializedFinished()) {
            Log.e(LOG_TAG, "[makeEntry] Initialization is on progressing.");
            return false;
        }

        return em.makeEntry(defaultSectionID, date, left, right, title, amount, memo, callback);
    }

    public boolean modifyEntry(String entryID, String date, Account left, Account right,
                               String title, Double amount, String memo) {
        if (!isInitializedFinished()) {
            Log.e(LOG_TAG, "[modifyEntry] Initialization is on progressing.");
            return false;
        }

        return em.modifyEntry(defaultSectionID, entryID, date, left, right, title, amount, memo);
    }

    public boolean removeEntry(String entryID) {
        if (!isInitializedFinished()) {
            Log.e(LOG_TAG, "[removeEntry] Initialization is on progressing.");
            return false;
        }

        return em.removeEntry(defaultSectionID, entryID);
    }

    public boolean getFrequentItems() {
        if (!isInitializedFinished()) {
            Log.e(LOG_TAG, "[getFrequentItems] Initialization is on progressing.");
            return false;
        }

        return im.getFrequentItems(defaultSectionID);
    }

    public boolean getLatestItems() {
		/*
		if(!isInitializedFinished()){
			Log.e(LOG_TAG, "[getLatestItems] Initialization is on progressing.");
			return false;
		}
		 */

        return im.getLatestItems(defaultSectionID, false);
    }

    public boolean getLatestItems(boolean forceUpdate) {

        if ((forceUpdate) &&
                (!isInitializedFinished())) {
            Log.e(LOG_TAG, "[getLatestItems] Initialization is on progressing.");
            return false;
        }

        return im.getLatestItems(defaultSectionID, forceUpdate);
    }

    public Item getMonthlyItem(String itemID) {

        midbh.print();
        return midbh.getItem(itemID);
    }

    public boolean getMonthlyItems() {
		/*
		if(!isInitializedFinished()){
			Log.e(LOG_TAG, "[getMonthlyItems] Initialization is on progressing.");
			return false;
		}
		 */

        return im.getMonthlyItems(defaultSectionID, false);
    }

    public boolean getMonthlyItems(boolean forceUpdate) {
        if (!isInitializedFinished()) {
            Log.e(LOG_TAG, "[getMonthlyItems] Initialization is on progressing.");
            return false;
        }

        return im.getMonthlyItems(defaultSectionID, forceUpdate);
    }

    public boolean removeMonthlyItem(String itemID) {
        if (!isInitializedFinished()) {
            Log.e(LOG_TAG, "[removeMonthlyItem] Initialization is on progressing.");
            return false;
        }

        return im.removeMonthlyItem(defaultSectionID, itemID);
    }

    public String getAccountName(String accountCode) {
        String name = "?";

        try {
            Collection<Account> accountList = adbh.getAllAccounts();

            for (Account account : accountList) {
                if (0 == accountCode.compareTo(account.getId())) {
                    return account.getTitle();
                }
            }
        } catch (Exception e) {
            return name;
        }

        return name;
    }

    /**
     * Snapshot of the cached account directory keyed by account id (e.g. "x21" -> Account).
     * Used by the home-screen widget to classify each entry's left/right account as
     * income / expense / asset / debt / capital without firing additional API calls.
     */
    public java.util.Map<String, Account> getAccountIdMap() {
        java.util.Map<String, Account> map = new java.util.HashMap<>();
        if (adbh == null) return map;
        try {
            for (Account account : adbh.getAllAccounts()) {
                if (account.getId() != null) map.put(account.getId(), account);
            }
        } catch (Exception e) {
            // empty map — caller treats unknown ids as "transfer" and skips them
        }
        return map;
    }


    public boolean getFinancialState(String date, boolean forceUpdate) {
		/*
		if(!isInitializedFinished()){
			return false;
		}
		 */

        if(asdbh == null) {
            Log.e(LOG_TAG, "[Financial State] db handler is not yet prepared!!!");
            return false;
        }

        // A refresh asked for while the cached answer is still being read is not
        // dropped (as budgets): the screen asks for it on that very answer, and it was
        // lost whenever the reading thread had not let go yet.
        // A plain request is kept too: a screen opened while the last one's request
        // runs got no answer at all, and so never asked for its refresh.
        // Refusal and keeping happen under the lock the running request lets go under
        // (runPendingFinancialStateRefresh): it either sees the kept request or has let go.
        synchronized (this) {
            if (!apiGate.tryAcquire("getFinancialState")) {
                boolean force = forceUpdate || (pendingFinancialStateRefresh != null && pendingFinancialStateForce);
                pendingFinancialStateRefresh = date;
                pendingFinancialStateForce = force;
                return true;
            }
        }

        new GetFinancialStateTaskThread(defaultSectionID, date, forceUpdate).start();
        return true;
    }

    private String pendingFinancialStateRefresh = null;
    private boolean pendingFinancialStateForce = false;
    private String[] pendingIncomeAndExpenseRefresh = null;
    private boolean pendingIncomeAndExpenseForce = false;

    /** Lets go of the request and runs the one kept meanwhile, if any. */
    private void runPendingFinancialStateRefresh() {
        String waiting;
        boolean force;
        synchronized (this) {
            apiGate.release("getFinancialState");
            waiting = pendingFinancialStateRefresh;
            force = pendingFinancialStateForce;
            pendingFinancialStateRefresh = null;
            pendingFinancialStateForce = false;
        }
        if (waiting != null) getFinancialState(waiting, force);
    }

    /** Lets go of the request and runs the one kept meanwhile, if any. */
    private void runPendingIncomeAndExpenseRefresh() {
        String[] waiting;
        boolean force;
        synchronized (this) {
            apiGate.release("getIncomeAndExpense");
            waiting = pendingIncomeAndExpenseRefresh;
            force = pendingIncomeAndExpenseForce;
            pendingIncomeAndExpenseRefresh = null;
            pendingIncomeAndExpenseForce = false;
        }
        if (waiting != null) getIncomeAndExpense(waiting[0], waiting[1], force);
    }

    private class GetFinancialStateTaskThread extends Thread {

        final String sectionID;
        final String date;
        final boolean forceUpdate;

        // The caches as they were when asked: an answer for a ledger since left is not stored.
        final int generation = cacheWipes.get();

        GetFinancialStateTaskThread(String sectionID, String date, boolean forceUpdate) {
            this.sectionID = sectionID;
            this.date = date;
            this.forceUpdate = forceUpdate;
        }

        @Override
        public void run() {

            try {

                if ((!forceUpdate) &&
                        asdbh.hasData()) {

                    Collection<AccountState> list;
                    list = asdbh.getAllAccountStates();

                    Log.d(LOG_TAG, "[FState] Providing FILTERRED GetFinancialStateTaskThread from Cache!!!");
                    sm(CommandID.CMD_GET_FINANCIAL_STATE, 1, 0, list);
                    return;
                }

                Collection<AccountState> list = new ArrayList<>();

                if (null == sectionID ||
                        sectionID.isEmpty()) {
                    Log.e(LOG_TAG, "[FState] Initialization is on progressing !!!");
                    sm(CommandID.CMD_GET_FINANCIAL_STATE, 0, 0, list);
                    return;
                }

                String path = "?section_id=" + sectionID;

                if (!date.isEmpty()) {
                    try {
                        SERVER_DAY.get().parse(date);
                        path += "&end_date=" + date;
                    } catch (Exception e) {
                        e.printStackTrace();
                        path += "&end_date=" + date;
                    }
                }

                try {
                    JSONObject json = invokeRESTAPI(HTTPMethod.GET, Path.FINANCIAL_STATE + path, "");
                    if (null == json) {
                        Log.e(LOG_TAG, "[FState] Error response - null returned");
                        sm(CommandID.CMD_GET_FINANCIAL_STATE, 0, 0, list);
                        return;
                    }

                    if (!json.get("code").toString().startsWith("2")) {
                        Log.e(LOG_TAG, "[FState] Error response - " + json.get("message").toString());
                        sm(CommandID.CMD_GET_FINANCIAL_STATE, 0, 0, list);

                        int code = Integer.parseInt(json.get("code").toString());
                        handleRESTErrorResponse(code);
                        return;
                    }

                    setRemainedAPICall(json.get("rest_of_api").toString());
                    JSONObject results = json.getJSONObject("results");
                    Iterator<String> iterator = results.keys();
                    while (iterator.hasNext()) {
                        String type = iterator.next();

                        JSONObject accountType = results.getJSONObject(type);

                        Iterator<String> iterName = accountType.keys();
                        while (iterName.hasNext()) {
                            String name = iterName.next();

                            if (0 == name.compareTo("accounts")) {
                                JSONArray rows = accountType.getJSONArray(name);

                                for (int i = 0; i < rows.length(); i++) {

                                    JSONObject row = rows.getJSONObject(i);
                                    AccountState as = new AccountState(row, type);

                                    Account account = adbh.getAccountName(as.getAccountID());
                                    if (null == account) {
                                        continue;
                                    }

                                    //Log.d(LOG_TAG, "---[" + account.getId() + "], " + account.getTitle() + ", date=" +
                                    //		account.getOpenedDate() + " - " + account.getClosedDate());
                                    as.setGroup(0 == account.getType().compareTo("group"));
                                    as.setAccountName(account.getTitle());
                                    as.setSeq(i);
                                    list.add(as);
                                }
                            }

                        }
                    }
                } catch (Exception e) {
                    Log.e(LOG_TAG, "[FState] Failed - GetFinancialStateTaskThread!!!");
                    e.printStackTrace();
                    sm(CommandID.CMD_GET_FINANCIAL_STATE, 0, 0, list);
                    return;
                }

                if (generation == cacheWipes.get()) asdbh.replaceAll(list);

                Log.d(LOG_TAG, "[FState] Providing GetFinancialStateTaskThread from Server!!!");
                sm(CommandID.CMD_GET_FINANCIAL_STATE, 1, 0, list);

            } finally {
                runPendingFinancialStateRefresh();
            }
        }

    }


    public boolean getIncomeAndExpense(String startDate, String endDate, boolean forceUpdate) {
		/*
		if(!isInitializedFinished()){
			return false;
		}
		 */

        if(iedbh == null) {
            Log.e(LOG_TAG, "[Income Expense] db handler is not yet prepared!!!");
            return false;
        }

        // See getFinancialState: refused and kept under the lock the running request lets go under.
        synchronized (this) {
            if (!apiGate.tryAcquire("getIncomeAndExpense")) {
                boolean force = forceUpdate || (pendingIncomeAndExpenseRefresh != null && pendingIncomeAndExpenseForce);
                pendingIncomeAndExpenseRefresh = new String[]{startDate, endDate};
                pendingIncomeAndExpenseForce = force;
                return true;
            }
        }

        new GetIncomeAndExpenseTaskThread(defaultSectionID, startDate, endDate, forceUpdate).start();
        return true;
    }

    private class GetIncomeAndExpenseTaskThread extends Thread {

        final String sectionID;
        final String startDate;
        final String endDate;
        final boolean forceUpdate;

        final int generation = cacheWipes.get();

        GetIncomeAndExpenseTaskThread(String sectionID, String startDate, String endDate, boolean forceUpdate) {
            this.sectionID = sectionID;
            this.startDate = startDate;
            this.endDate = endDate;
            this.forceUpdate = forceUpdate;
        }

        @Override
        public void run() {

            try {

                if ((!forceUpdate) &&
                        iedbh.hasData() && cacheIsFor("income_expense", startDate)) {

                    Collection<AccountState> list;
                    list = iedbh.getAllAccountStates();

                    Log.d(LOG_TAG, "[InE] Providing FILTERRED GetIncomeAndExpenseTaskThread from Cache!!!");
                    sm(CommandID.CMD_GET_INCOME_AND_EXPENSE, 1, 0, list);
                    return;
                }

                Collection<AccountState> list = new ArrayList<>();

                if (null == sectionID ||
                        sectionID.isEmpty()) {
                    Log.e(LOG_TAG, "[InE] Initialization is on progressing !!!");
                    sm(CommandID.CMD_GET_INCOME_AND_EXPENSE, 0, 0, list);
                    return;
                }

                String path = "?section_id=" + sectionID;

                try {
                    SERVER_DAY.get().parse(startDate);
                    path += "&start_date=" + startDate;
                } catch (Exception e) {
                    e.printStackTrace();
                    path += "&start_date=" + startDate;
                }

                try {
                    SERVER_DAY.get().parse(endDate);
                    path += "&end_date=" + endDate;
                } catch (Exception e) {
                    e.printStackTrace();
                    path += "&end_date=" + endDate;
                }

                try {
                    JSONObject json = invokeRESTAPI(HTTPMethod.GET, Path.INCOME_AND_EXPENSE + path, "");
                    if (null == json) {
                        Log.e(LOG_TAG, "[InE] Error response - null returned");
                        sm(CommandID.CMD_GET_INCOME_AND_EXPENSE, 0, 0, list);
                        return;
                    }

                    if (!json.get("code").toString().startsWith("2")) {
                        Log.e(LOG_TAG, "[InE] Error response - " + json.get("message").toString());
                        sm(CommandID.CMD_GET_INCOME_AND_EXPENSE, 0, 0, list);

                        int code = Integer.parseInt(json.get("code").toString());
                        handleRESTErrorResponse(code);
                        return;
                    }

					/*
	"results" : {
		"income" : {
			"total" : 11621000,
			"total_steady" : 10920000,
			"total_floating" : 701000,
			"accounts" : [
				{
					"account_id" : "x21",
					"money" : 500000
				},
				{
					"account_id" : "x22",
					"money" : 201000
				}
				...
			]
		},
		"expenses" : {
			...
		}
	}
					 */

                    setRemainedAPICall(json.get("rest_of_api").toString());
                    JSONObject results = json.getJSONObject("results");
                    Iterator<String> iterator = results.keys();
                    while (iterator.hasNext()) {
                        String type = iterator.next();

                        JSONObject accountType = results.getJSONObject(type);

                        Iterator<String> iterName = accountType.keys();
                        while (iterName.hasNext()) {
                            String name = iterName.next();

							/*
							if(0 == name.toString().compareTo("total")){

							}else if(0 == name.toString().compareTo("total_steady")){


							}else if(0 == name.toString().compareTo("total_floating")){

							}else*/
                            if (0 == name.compareTo("accounts")) {
                                JSONArray rows = accountType.getJSONArray(name);

                                for (int i = 0; i < rows.length(); i++) {

                                    JSONObject row = rows.getJSONObject(i);
                                    AccountState as = new AccountState(row, type);

                                    Account account = adbh.getAccountName(as.getAccountID());
                                    if (null == account) {
                                        continue;
                                    }

                                    //Log.d(LOG_TAG, "---[" + account.getId() + "], " + account.getTitle() + ", date=" +
                                    //		account.getOpenedDate() + " - " + account.getClosedDate());
                                    as.setGroup(0 == account.getType().compareTo("group"));
                                    as.setAccountName(account.getTitle());
                                    as.setSeq(i);
                                    list.add(as);
                                }
                            }

                        }
                    }
                } catch (Exception e) {
                    Log.e(LOG_TAG, "[InE] Failed - GetIncomeAndExpenseTaskThread!!!");
                    e.printStackTrace();
                    sm(CommandID.CMD_GET_INCOME_AND_EXPENSE, 0, 0, list);
                    return;
                }

                if (generation == cacheWipes.get()) {
                    iedbh.replaceAll(list);
                    noteCacheFor("income_expense", startDate);
                }

                Log.d(LOG_TAG, "[InE] Providing GetIncomeAndExpenseTaskThread from Server!!!");
                sm(CommandID.CMD_GET_INCOME_AND_EXPENSE, 1, 0, list);


            } finally {
                runPendingIncomeAndExpenseRefresh();
            }

        }

    }


    public boolean getBudget(Boolean isIncome, String startDate, String endDate, boolean forceUpdate) {
		/*
		if(!isInitializedFinished()){
			return false;
		}
		 */

        if(bddbh == null) {
            Log.e(LOG_TAG, "[Budget] db handler is not yet prepared!!!");
            return false;
        }

        // A request asked for while the last one is still out is not dropped: it runs as
        // soon as that one is done. Refused and kept under the lock the running request lets
        // go under (runPendingBudgetRefresh), as for getFinancialState.
        synchronized (this) {
            if (!apiGate.tryAcquire(isIncome ? "getIncomeBudget" : "getExpenseBudget")) {
                String[] waiting = new String[]{startDate, endDate};
                if (isIncome) {
                    pendingIncomeBudgetForce = forceUpdate || (pendingIncomeBudgetRefresh != null && pendingIncomeBudgetForce);
                    pendingIncomeBudgetRefresh = waiting;
                } else {
                    pendingExpenseBudgetForce = forceUpdate || (pendingExpenseBudgetRefresh != null && pendingExpenseBudgetForce);
                    pendingExpenseBudgetRefresh = waiting;
                }
                return true;
            }
        }

        new GetBudgetTaskThread(defaultSectionID, isIncome, startDate, endDate, forceUpdate).start();
        return true;
    }

    private String[] pendingIncomeBudgetRefresh = null;
    private boolean pendingIncomeBudgetForce = false;
    private String[] pendingExpenseBudgetRefresh = null;
    private boolean pendingExpenseBudgetForce = false;

    /** Lets go of the request and runs the one kept meanwhile, if any. */
    private void runPendingBudgetRefresh(boolean isIncome) {
        String[] waiting;
        boolean force;
        synchronized (this) {
            if (isIncome) {
                apiGate.release("getIncomeBudget");
                waiting = pendingIncomeBudgetRefresh;
                force = pendingIncomeBudgetForce;
                pendingIncomeBudgetRefresh = null;
                pendingIncomeBudgetForce = false;
            } else {
                apiGate.release("getExpenseBudget");
                waiting = pendingExpenseBudgetRefresh;
                force = pendingExpenseBudgetForce;
                pendingExpenseBudgetRefresh = null;
                pendingExpenseBudgetForce = false;
            }
        }
        if (waiting != null) {
            getBudget(isIncome, waiting[0], waiting[1], force);
        }
    }

    private class GetBudgetTaskThread extends Thread {

        final String sectionID;
        final Boolean isIncome;
        final String startDate;
        final String endDate;
        final boolean forceUpdate;

        final int generation = cacheWipes.get();

        GetBudgetTaskThread(String sectionID, Boolean isIncome,
                            String startDate, String endDate, boolean forceUpdate) {
            this.sectionID = sectionID;
            this.isIncome = isIncome;
            this.startDate = startDate;
            this.endDate = endDate;
            this.forceUpdate = forceUpdate;
        }

        @Override
        public void run() {

            try {

                if ((!forceUpdate) &&
                        bddbh.hasData(isIncome) && cacheIsFor(isIncome ? "budget_income" : "budget_expense", startDate)) {

                    Collection<Budget> list;
                    list = bddbh.getAllBudgets(isIncome);

                    Map<String, Budget> map = new HashMap<>();

                    for (Budget budget : list) {
                        map.put(budget.getAccountID(), budget);
                    }
                    Log.d(LOG_TAG, "[InE] Providing FILTERRED GetBudgetTaskThread from Cache!!! " + isIncome);
                    sm(CommandID.CMD_GET_BUDGET, 1, isIncome ? 1 : 0, map);
                    return;
                }

                Map<String, Budget> map = new HashMap<>();

                if (null == sectionID ||
                        sectionID.isEmpty()) {
                    Log.e(LOG_TAG, "[Budget] Initialization is on progressing !!!");
                    sm(CommandID.CMD_GET_BUDGET, 0, isIncome ? 1 : 0, map);
                    return;
                }

                String path = "?section_id=" + sectionID;

                try {
                    SERVER_DAY.get().parse(startDate);
                    path += "&start_date=" + startDate;
                } catch (Exception e) {
                    e.printStackTrace();
                    path += "&start_date=" + startDate;
                }

                try {
                    SERVER_DAY.get().parse(endDate);
                    path += "&end_date=" + endDate;
                } catch (Exception e) {
                    e.printStackTrace();
                    path += "&end_date=" + endDate;
                }

                try {
                    JSONObject json;

                    if (isIncome) {
                        json = invokeRESTAPI(HTTPMethod.GET, Path.BUDGET_INCOME + path, "");

                    } else {
                        json = invokeRESTAPI(HTTPMethod.GET, Path.BUDGET_EXPENSES + path, "");

                    }
                    if (null == json) {
                        Log.e(LOG_TAG, "[Budget] Error response - null returned");
                        sm(CommandID.CMD_GET_BUDGET, 0, isIncome ? 1 : 0, map);
                        return;
                    }

                    if (!json.get("code").toString().startsWith("2")) {
                        Log.e(LOG_TAG, "[Budget] Error response - " + json.get("message").toString());
                        sm(CommandID.CMD_GET_BUDGET, 0, isIncome ? 1 : 0, map);

                        int code = Integer.parseInt(json.get("code").toString());
                        handleRESTErrorResponse(code);
                        return;
                    }

					/*
	"results" : {
		"aggregate" : {
			"total" : {
				"budget" : 9929000,
				"money" : 2399000,
				"remains" : 7530000
			}
			"total_steady" : {
				"budget" : 2983023,
				"money" : 182000,
				"remains" : 2304000
			}
			"total_floating" : {
				"budget" : 6945977,
				"money" : 234000,
				"remains" 44320023
			}
			"accounts" : [
				{
					"account_id" : "x12",
					"budget" : 120000,
					"money" : 234002,
					"remains" : -59203
				}
				{
					"account_id" : "x13",
					"budget" : 120000,
					"money" : 234002,
					"remains" : -59203
				}
				.
				.
				.
			],
			"misc" : {
				"standard" : 2939,
				"possibility" : 29.239892,
				"daily_remains" : 23983,
				"weekly_remains" : 82983,
				"today" : {
					"budget" : 2300,
					"money" : 300,
					"remains" : 2000
				}
			}
		},					 */

                    setRemainedAPICall(json.get("rest_of_api").toString());
                    JSONObject results = json.getJSONObject("results");
                    Iterator<String> iterator = results.keys();
                    while (iterator.hasNext()) {
                        String type = iterator.next();

                        if (0 == type.compareTo("aggregate")) {

                            JSONObject accountType = results.getJSONObject(type);
                            //String category = type.toString();

                            Iterator<String> iterName = accountType.keys();
                            while (iterName.hasNext()) {
                                String name = iterName.next();

                                if (0 == name.compareTo("total")) {

                                    JSONObject rows = accountType.getJSONObject(name);

                                    double budget = 0;
                                    double money = 0;
                                    double remains = 0;

                                    Iterator<String> iterTotalKey = rows.keys();
                                    while (iterTotalKey.hasNext()) {
                                        String totalKey = iterTotalKey.next();

                                        // A ledger with decimal places has totals like 1200.5.
                                        double totalValue = rows.optDouble(totalKey, 0.0);

                                        if (0 == totalKey.compareTo("budget")) {
                                            budget = totalValue;
                                        } else if (0 == totalKey.compareTo("money")) {
                                            money = totalValue;
                                        } else if (0 == totalKey.compareTo("remains")) {
                                            remains = totalValue;
                                        }
                                    }

                                    Budget bd = new Budget(Budget.SUMMARYACCOUNTID, budget, money, remains, Budget.TYPE_ACCOUNT);
                                    map.put(Budget.SUMMARYACCOUNTID, bd);

									/*
							}else if(0 == name.toString().compareTo("total_steady")){


							}else if(0 == name.toString().compareTo("total_floating")){
									 */
                                } else if (0 == name.compareTo("accounts")) {
                                    JSONArray rows = accountType.getJSONArray(name);

                                    for (int i = 0; i < rows.length(); i++) {

                                        JSONObject row = rows.getJSONObject(i);
                                        Budget bd = new Budget(row);

                                        Account account = adbh.getAccountName(bd.getAccountID());
                                        if (null != account) {
                                            if (0 == account.getType().compareTo("group")) {
                                                bd.setType(Budget.TYPE_GROUP);
                                            }
                                        }

                                        map.put(bd.getAccountID(), bd);
                                    }
                                }

                            }
                        }
                    }
                } catch (Exception e) {
                    Log.e(LOG_TAG, "[Budget] Failed - GetBudgetTaskThread!!!");
                    e.printStackTrace();
                    sm(CommandID.CMD_GET_BUDGET, 0, isIncome ? 1 : 0, map);
                    return;
                }

                if (generation == cacheWipes.get()) {
                    bddbh.replace(isIncome, map);
                    noteCacheFor(isIncome ? "budget_income" : "budget_expense", startDate);
                }

                Log.d(LOG_TAG, "[Budget] Providing GetBudgetTaskThread from Server!!!");
                sm(CommandID.CMD_GET_BUDGET, 1, isIncome ? 1 : 0, map);


            } finally {
                runPendingBudgetRefresh(isIncome);
            }
        }

    }


    public boolean postNews(String subject, String contents) {
        return postNews(subject, contents, null);
    }

    /** Result of one {@link #postNews(String, String, PostNewsCallback)} call. */
    public interface PostNewsCallback {
        /** Called on the request's background thread. */
        void onResult(boolean status);
    }

    /**
     * postNews whose result goes to {@code callback} instead of the global response listener:
     * the sharing screen may sit beside the main screen (split screen), which takes the
     * listener over whenever it resumes, and the post's answer was lost with it.
     * False when nothing was sent (empty, or another post still out).
     */
    public boolean postNews(String subject, String contents, PostNewsCallback callback) {

        if (subject.isEmpty() ||
                contents.isEmpty()) {
            return false;
        }

        if (!apiGate.tryAcquire("postNews")) {
            // Another post is out: nothing is sent, and no answer would come for this one.
            return callback == null;
        }

        new PostNewsTaskThread(subject, contents, callback).start();
        return true;
    }

    private class PostNewsTaskThread extends Thread {

        final String subject;
        final String contents;
        final PostNewsCallback callback;

        PostNewsTaskThread(String subject, String contents, PostNewsCallback callback) {
            this.subject = subject;
            this.contents = contents;
            this.callback = callback;
        }

        private void report(boolean status) {
            if (callback != null) callback.onResult(status);
            else sm(CommandID.CMD_POST_NEWS, status ? 1 : 0, 0, "");
        }

        @Override
        public void run() {

            try {

                String postingContent;
                String formatNewsPost = "subject=%s&contents=%s";

                postingContent = String.format(formatNewsPost, TextUtils.htmlEncode(subject), TextUtils.htmlEncode(contents));

                try {
                    JSONObject json = invokeRESTAPI(HTTPMethod.POST, Path.MONEYNEWS, postingContent);
                    if (null == json) {
                        Log.e(LOG_TAG, "[PostNews] Error response - null returned");
                        report(false);
                        return;
                    }

                    if (!json.optString("code").startsWith("2")) {
                        Log.e(LOG_TAG, "[PostNews] Error response - " + json.optString("message"));
                        report(false);

                        int code = Integer.parseInt(json.get("code").toString());
                        handleRESTErrorResponse(code);
                        return;
                    }

                } catch (Exception e) {
                    Log.e(LOG_TAG, "[PostNews] Failed - PostNewsTaskThread!!!");
                    e.printStackTrace();
                    report(false);
                    return;
                }
                Log.d(LOG_TAG, "[PostNews] Posted News!!!");
                report(true);

            } finally {
                apiGate.release("postNews");
            }
        }

    }


    public boolean postPayments(String message, String sender) {

        Log.e(LOG_TAG, "[PostPayments] start");

        if (message.isEmpty() ||
                sender.isEmpty()) {
            return false;
        }

        if (!apiGate.tryAcquire("postPayments")) {
            return true;
        }

        new PostPaymentsTaskThread(defaultSectionID, message, sender).start();
        return true;
    }

    private class PostPaymentsTaskThread extends Thread {

        final String section;
        final String message;
        final String sender;

        PostPaymentsTaskThread(String section, String message, String sender) {
            this.section = section;
            this.message = message;
            this.sender = sender;
        }

        @Override
        public void run() {

            try {
                String postingContent = "section_id=";
                postingContent += section;
                postingContent += "&rows=";
                postingContent += TextUtils.htmlEncode(message);

                try {
                    JSONObject json = invokeRESTAPI(HTTPMethod.POST, Path.POST_PAYMENT, postingContent);
                    if (null == json) {
                        Log.e(LOG_TAG, "[PostPayments] Error response - null returned");
                        sm(CommandID.CMD_POST_PAYMENTS, 0, 0, "");
                        return;
                    }

                    if (!json.optString("code").startsWith("2")) {
                        Log.e(LOG_TAG, "[PostPayments] Error response - " + json.get("message").toString());
                        sm(CommandID.CMD_POST_PAYMENTS, 0, 0, "");

                        int code = Integer.parseInt(json.get("code").toString());
                        if (400 == code) {
                            Log.e(LOG_TAG, "[PostPayments] Unrecognized message, reporting it!");
                            invokeRESTAPI(HTTPMethod.POST, Path.REPORT_FAILED_PAYMENT, sender + "\n" + postingContent);
                        }
						/*
						// handleRESTErrorResponse can be show a dialog, so it should be avoided.
						else{
							handleRESTErrorResponse(code);	
						}
						 */
                        return;
                    }

                } catch (Exception e) {
                    Log.e(LOG_TAG, "[PostPayments] Failed - PostNewsTaskThread!!!");
                    e.printStackTrace();
                    sm(CommandID.CMD_POST_PAYMENTS, 0, 0, "");
                    return;
                }
                Log.d(LOG_TAG, "[PostPayments] Posted Payments!!!");
                sm(CommandID.CMD_POST_PAYMENTS, 1, 0, "");

            } finally {
                apiGate.release("postPayments");
            }
        }
    }


    @Override
    public Integer getRemainedAPICall() {
        return apiQuota.getRemaining();
    }

    @Override
    public void setRemainedAPICall(String count) {

        try {
            apiQuota.setRemaining(count);
        } catch (Exception e) {
            e.printStackTrace();
        }
        Log.d(LOG_TAG, "Remained API call count = " + apiQuota.getRemaining());
    }

    @Override
    public ItemDBHandler getLatestItemDBHandler() {
        return lidbh;
    }

    @Override
    public EntryDBHandler getEntryDBHandler() {
        return edbh;
    }

    @Override
    public ItemDBHandler getMonthlyItemDBHandler() {
        return midbh;
    }

    private String getProfilePath() {
        return profileStore.getProfilePath(userID);
    }

    public Bitmap getProfilePicture() {
        try {
            Bitmap b = DrawableBitmapCache.getBitmap(getProfilePath(), 80, 80);
            if (b == null)
                return DrawableBitmapCache.getBitmap(R.drawable.user);
            else
                return ImageUtils.getCircleBitmap(b);
            //return b;
        } catch (Exception e) {
            return DrawableBitmapCache.getBitmap(R.drawable.user);
        } catch (Error e) {
            return DrawableBitmapCache.getBitmap(R.drawable.user);
        }
    }

    private class ProfileDownloadTaskThread extends Thread {

        private final String url;

        ProfileDownloadTaskThread(String url) {
            this.url = url;
        }

        public void run() {

            String sPath = getProfilePath();
            if (url.isEmpty() || url.equals("")) {
                Log.e(LOG_TAG, "Invalid Profile Image");
                return;
            }

            if (RemoteContent.getInstance().download(url, sPath, true)) {
                // The cache keeps pictures by file: without this the old picture stayed.
                DrawableBitmapCache.forget(sPath);
                Log.d(LOG_TAG, "Profile Image download is succeed!!!");
            } else {
                Log.e(LOG_TAG, "Profile Image download is failed!!!");
            }

            sm(CommandID.CMD_PROFILE_PICTURE_UPDATED, 1, 0, "");
        }
    }
}
