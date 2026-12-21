package kr.blogspot.charlie0301.wimple

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A file picked in the system file picker is restored only when it is a Wimple backup. */
@RunWith(RobolectricTestRunner::class)
class BackupRestoreOfferTest {

    @Test
    fun backupJson_isAccepted() {
        assertTrue(BackupRestoreOffer.isBackupJson("""{"version":1,"merchantMappings":[],"extractionExamples":[]}"""))
        assertTrue(BackupRestoreOffer.isBackupJson("""{"merchantMappings":[]}"""))
    }

    @Test
    fun otherFiles_areRejected() {
        assertFalse(BackupRestoreOffer.isBackupJson("""{"name":"something else"}"""))
        assertFalse(BackupRestoreOffer.isBackupJson("[1,2,3]"))
        assertFalse(BackupRestoreOffer.isBackupJson("not json at all"))
        assertFalse(BackupRestoreOffer.isBackupJson(""))
    }
}
