package kr.blogspot.charlie0301.wimple

import android.app.Activity
import android.app.Application
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.drainUntil
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.skipLaunchPrompts
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

/**
 * Choosing a backup file in the system file picker. The picker is another app: while it is
 * in front the system may recreate this app's screen (rotation, dark mode, low memory), and
 * the chosen file must still be restored when the user comes back.
 */
@RunWith(RobolectricTestRunner::class)
class BackupPickFlowTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()
    private val backupUri: Uri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADocuments%2FWimple%2Fbackup.json")

    @Before
    fun setUp() {
        fake = FakeWhooingServer()
        app = RuntimeEnvironment.getApplication()
        freshInstall(app)
        agreeTerms(app)
        skipLaunchPrompts(app)
        seedSession(app)
        clearLearned()
    }

    @After
    fun tearDown() {
        clearLearned()
        fake.close()
        wimple.resetForTest()
    }

    private fun clearLearned() {
        MerchantMappingDBHandler(app).clear()
        ExtractionExampleDBHandler(app).clear()
    }

    private fun learnedRows() = MerchantMappingDBHandler(app).findAll().size

    private val oneMapping = """{"merchantNorm":"스타벅스","kind":"expense","lAccountType":"expenses","lAccountId":"x41",
        "rAccountType":"assets","rAccountId":"x1","lastUsed":1,"hitCount":2}"""

    /**
     * A backup holding one learned merchant, served for [backupUri]. Unless [content] says
     * otherwise it was written by the account that is logged in (u1).
     */
    private fun aBackupFileExists(content: String? = null) {
        val json = content
            ?: """{"version":1,"whooingUserId":"u1","merchantMappings":[$oneMapping],"extractionExamples":[]}"""
        shadowOf(app.contentResolver).registerInputStreamSupplier(backupUri) { json.byteInputStream() }
    }

    private fun launch(): ActivityController<WimpleActivity> {
        val controller = Robolectric.buildActivity(WimpleActivity::class.java).setup()
        drainUntil { wimple.isInitializedFinished }
        return controller
    }

    /** The picker request the screen sent, with the code its answer must carry. */
    private fun pickerRequest(activity: WimpleActivity): Int {
        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, started.intent.action)
        return started.requestCode
    }

    private fun WimpleActivity.pickerAnswers(requestCode: Int, uri: Uri?) {
        if (uri == null) shadowOf(this).callOnActivityResult(requestCode, Activity.RESULT_CANCELED, null)
        else shadowOf(this).callOnActivityResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
        idleMain()
    }

    private fun appPickerOpened(activity: WimpleActivity): Boolean {
        val shadow = shadowOf(activity)
        while (true) {
            val next = shadow.nextStartedActivity ?: return false
            if (next.component?.className == BankAppPickerActivity::class.java.name) return true
        }
    }

    private fun latestDialog() = ShadowDialog.getLatestDialog() as AlertDialog

    // -------------------- the screen stays --------------------

    @Test
    fun aChosenBackup_isRestored() {
        aBackupFileExists()
        val activity = launch().get()

        BackupRestoreOffer.pickAndRestore(activity)
        activity.pickerAnswers(pickerRequest(activity), backupUri)

        drainUntil { learnedRows() == 1 }
        drainUntil { ShadowToast.getLatestToast() != null }
    }

    @Test
    fun aCancelledPick_restoresNothing_andStillContinues() {
        aBackupFileExists()
        val activity = launch().get()
        var continued = 0

        BackupRestoreOffer.pickAndRestore(activity) { continued++ }
        activity.pickerAnswers(pickerRequest(activity), null)

        assertEquals(1, continued)
        assertEquals(0, learnedRows())
    }

    @Test
    fun aFileThatIsNotABackup_isRefused_withAMessage() {
        aBackupFileExists(content = """{"name":"something else"}""")
        val activity = launch().get()

        BackupRestoreOffer.pickAndRestore(activity)
        activity.pickerAnswers(pickerRequest(activity), backupUri)

        drainUntil { ShadowToast.getTextOfLatestToast() == app.getString(R.string.backup_pick_not_a_backup) }
        assertEquals(0, learnedRows())
    }

    @Test
    fun pickingTwiceInARow_restoresEachTime() {
        aBackupFileExists()
        val activity = launch().get()

        BackupRestoreOffer.pickAndRestore(activity)
        activity.pickerAnswers(pickerRequest(activity), null)
        BackupRestoreOffer.pickAndRestore(activity)
        activity.pickerAnswers(pickerRequest(activity), backupUri)

        drainUntil { learnedRows() == 1 }
    }

    // -------------------- whose backup is it --------------------

    /** A backup written before the owner was recorded: it could be anybody's. */
    private fun aBackupWithoutAnOwnerExists() =
        aBackupFileExists(content = """{"version":1,"merchantMappings":[$oneMapping],"extractionExamples":[]}""")

    @Test
    fun aBackupOfThisAccount_isRestoredWithoutAnyQuestion() {
        aBackupFileExists()
        val activity = launch().get()
        ShadowDialog.reset()

        BackupRestoreOffer.pickAndRestore(activity)
        activity.pickerAnswers(pickerRequest(activity), backupUri)

        drainUntil { learnedRows() == 1 }
        assertNull(ShadowDialog.getLatestDialog())
    }

    @Test
    fun aBackupOfAnotherAccount_isRefused() {
        aBackupFileExists(content = """{"version":1,"whooingUserId":"somebody-else","merchantMappings":[$oneMapping],"extractionExamples":[]}""")
        val activity = launch().get()
        ShadowDialog.reset()

        BackupRestoreOffer.pickAndRestore(activity)
        activity.pickerAnswers(pickerRequest(activity), backupUri)

        drainUntil { ShadowToast.getTextOfLatestToast() == app.getString(R.string.bank_noti_backup_restore_other_user) }
        assertEquals(0, learnedRows())
        assertNull("refused outright, nothing to ask", ShadowDialog.getLatestDialog())
    }

    /** It used to be merged into whoever was logged in, without a word. */
    @Test
    fun aBackupWithoutAnOwner_isRestoredOnlyAfterTheUserSaysItIsTheirs() {
        aBackupWithoutAnOwnerExists()
        val activity = launch().get()
        ShadowDialog.reset()
        var continued = 0

        BackupRestoreOffer.pickAndRestore(activity) { continued++ }
        activity.pickerAnswers(pickerRequest(activity), backupUri)

        drainUntil { ShadowDialog.getLatestDialog()?.isShowing == true }
        assertEquals("nothing is restored before the answer", 0, learnedRows())
        assertEquals(0, continued)

        latestDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        drainUntil { learnedRows() == 1 }
        drainUntil { continued == 1 }
    }

    @Test
    fun aBackupWithoutAnOwner_isLeftAlone_whenTheUserDeclines_andTheFlowGoesOn() {
        aBackupWithoutAnOwnerExists()
        val activity = launch().get()
        ShadowDialog.reset()
        var continued = 0

        BackupRestoreOffer.pickAndRestore(activity) { continued++ }
        activity.pickerAnswers(pickerRequest(activity), backupUri)
        drainUntil { ShadowDialog.getLatestDialog()?.isShowing == true }

        latestDialog().getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idleMain()

        assertEquals(1, continued)
        assertEquals(0, learnedRows())
    }

    // -------------------- the screen is recreated while the picker is in front --------------------

    @Test
    fun aChosenBackup_isRestored_evenWhenTheScreenWasRecreatedMeanwhile() {
        aBackupFileExists()
        val controller = launch()
        BackupRestoreOffer.pickAndRestore(controller.get())
        val request = pickerRequest(controller.get())

        controller.recreate()
        controller.get().pickerAnswers(request, backupUri)

        drainUntil { learnedRows() == 1 }
    }

    /** Turning automatic entry on: the pick is one step, and the bank-app picker comes after it. */
    @Test
    fun theEnableFlow_continuesToTheBankAppPicker_afterARecreation() {
        aBackupFileExists()
        val controller = launch()
        BackupRestoreOffer.offerOnEnable(controller.get()) { }
        drainUntil { ShadowDialog.getLatestDialog()?.isShowing == true }
        latestDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleMain()
        val request = pickerRequest(controller.get())

        controller.recreate()
        val fresh = controller.get()
        fresh.pickerAnswers(request, backupUri)

        drainUntil { learnedRows() == 1 }
        drainUntil { appPickerOpened(fresh) }
    }

    @Test
    fun theEnableFlow_continues_afterARecreation_evenWhenThePickWasCancelled() {
        val controller = launch()
        BackupRestoreOffer.offerOnEnable(controller.get()) { }
        drainUntil { ShadowDialog.getLatestDialog()?.isShowing == true }
        latestDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleMain()
        val request = pickerRequest(controller.get())

        controller.recreate()
        val fresh = controller.get()
        fresh.pickerAnswers(request, null)

        drainUntil { appPickerOpened(fresh) }
        assertEquals(0, learnedRows())
    }

    /** With bank apps already chosen there is nothing left to continue to. */
    @Test
    fun theEnableFlow_afterARecreation_doesNotReopenTheBankAppPicker_whenAppsAreChosen() {
        aBackupFileExists()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putStringSet(BankNotificationListener.KEY_BANK_NOTI_APPS, setOf("com.kbcard.cxh.appcard")).commit()
        val controller = launch()
        BackupRestoreOffer.offerOnEnable(controller.get()) { }
        drainUntil { ShadowDialog.getLatestDialog()?.isShowing == true }
        latestDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleMain()
        val request = pickerRequest(controller.get())

        controller.recreate()
        val fresh = controller.get()
        fresh.pickerAnswers(request, backupUri)

        drainUntil { learnedRows() == 1 }
        idleMain()
        assertFalse(appPickerOpened(fresh))
    }

    /** A plain restore from the settings has nothing after it: no bank-app picker. */
    @Test
    fun aPlainPick_afterARecreation_restores_andOpensNothingElse() {
        aBackupFileExists()
        val controller = launch()
        BackupRestoreOffer.pickAndRestore(controller.get())
        val request = pickerRequest(controller.get())

        controller.recreate()
        val fresh = controller.get()
        fresh.pickerAnswers(request, backupUri)

        drainUntil { learnedRows() == 1 }
        idleMain()
        assertFalse(appPickerOpened(fresh))
    }

    /** The app was closed with the picker open: the next start owes nobody an answer. */
    @Test
    fun aPickLeftOpenWhenTheAppWasClosed_isForgottenOnTheNextStart() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(app)
        val first = launch()
        BackupRestoreOffer.pickAndRestore(first.get(), enableFlow = true)
        assertEquals("enable", prefs.getString("pref_backupPickPending", null))
        first.pause().stop().destroy()

        val second = launch().get()
        idleMain()

        assertNull(prefs.getString("pref_backupPickPending", null))
        assertFalse(appPickerOpened(second))
    }

    @Test
    fun anAnsweredPick_leavesNoNoteBehind() {
        aBackupFileExists()
        val prefs = PreferenceManager.getDefaultSharedPreferences(app)
        val activity = launch().get()

        BackupRestoreOffer.pickAndRestore(activity)
        activity.pickerAnswers(pickerRequest(activity), backupUri)

        assertNull(prefs.getString("pref_backupPickPending", null))
    }

    @Test
    fun theEnableFlow_inTheSameScreen_continuesOnce_andOffersOnlyOnce() {
        aBackupFileExists()
        val activity = launch().get()
        var continued = 0
        BackupRestoreOffer.offerOnEnable(activity) { continued++ }
        drainUntil { ShadowDialog.getLatestDialog()?.isShowing == true }
        latestDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleMain()

        activity.pickerAnswers(pickerRequest(activity), backupUri)
        drainUntil { continued == 1 }
        drainUntil { learnedRows() == 1 }
        assertFalse("the caller's own next step ran; no second one on top", appPickerOpened(activity))

        // Turning the feature off and on again does not ask about a backup a second time.
        clearLearned()
        ShadowDialog.reset()
        BackupRestoreOffer.offerOnEnable(activity) { continued++ }
        drainUntil { continued == 2 }
        assertNull(ShadowDialog.getLatestDialog())
    }

    @Test
    fun skippingThePickPrompt_continuesWithoutOpeningThePicker() {
        val activity = launch().get()
        var continued = 0
        BackupRestoreOffer.offerOnEnable(activity) { continued++ }
        drainUntil { ShadowDialog.getLatestDialog()?.isShowing == true }

        latestDialog().getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idleMain()

        assertEquals(1, continued)
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test
    fun learnedDataAlreadyThere_skipsTheOffer() {
        MerchantMappingDBHandler(app).upsert("스타벅스", "expense", "expenses", "x41", "assets", "x1")
        val activity = launch().get()
        var continued = 0

        BackupRestoreOffer.offerOnEnable(activity) { continued++ }
        drainUntil { continued == 1 }

        assertNull(ShadowDialog.getLatestDialog())
        assertTrue(learnedRows() == 1)
    }
}
