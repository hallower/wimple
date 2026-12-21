package kr.blogspot.charlie0301.wimple

import android.app.Application
import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Notification access, and the listener asked back when the system dropped it. */
@RunWith(RobolectricTestRunner::class)
class BankNotificationListenerAccessTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val me get() = "${app.packageName}/${BankNotificationListener::class.java.name}"

    @After
    fun tearDown() {
        Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", "")
        BankNotificationListener.setConnectedForTest(false)
    }

    @Test
    fun access_isOursOnlyForOurOwnPackage() {
        val pkg = "com.blogspot.charlie0301"
        assertTrue(BankNotificationListener.grants("$pkg/kr.blogspot.charlie0301.wimple.BankNotificationListener", pkg))
        assertTrue(BankNotificationListener.grants("other.app/x.Listener:$pkg/a.B", pkg))
        // Another app whose name only starts with ours used to count as access granted.
        assertFalse(BankNotificationListener.grants("$pkg.copy/a.Listener", pkg))
        assertFalse(BankNotificationListener.grants("", pkg))
    }

    @Test
    fun aDroppedListener_isAskedBack_onlyWhenAccessIsGranted() {
        assertFalse(BankNotificationListener.rebindIfDropped(app))

        Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", me)
        BankNotificationListener.setConnectedForTest(true)
        assertFalse(BankNotificationListener.rebindIfDropped(app))

        BankNotificationListener.setConnectedForTest(false)
        assertTrue(BankNotificationListener.rebindIfDropped(app))
    }
}
