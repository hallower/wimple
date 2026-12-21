package kr.blogspot.charlie0301.wimple.impl

import android.app.Application
import android.util.Base64
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.impl.util.DrawableBitmapCache
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/** The picture in the side menu. */
@RunWith(RobolectricTestRunner::class)
class ProfilePictureTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private val wimple = WimpleImpl.getInstance()

    @After
    fun tearDown() = wimple.resetForTest()

    @Test
    fun aUserWithoutAPicture_seesTheDefaultAvatar() {
        freshInstall(app)
        seedSession(app)
        wimple.setApplicationContext(app)

        assertNotNull(wimple.profilePicture)
    }

    @Test
    fun aPictureWrittenAnew_isReadAnew() {
        val file = File(app.filesDir, "picture_test.bin")
        val png = Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
            Base64.DEFAULT
        )
        file.writeBytes(png)
        val first = DrawableBitmapCache.getBitmap(file.absolutePath, 80, 80)
        assertNotNull(first)
        assertSame("read once, then kept", first, DrawableBitmapCache.getBitmap(file.absolutePath, 80, 80))

        file.writeBytes(png)
        DrawableBitmapCache.forget(file.absolutePath)

        assertNotSame(first, DrawableBitmapCache.getBitmap(file.absolutePath, 80, 80))
    }
}
