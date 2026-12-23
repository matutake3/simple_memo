package jp.simplist.memo.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoBackupPruneTest {

    private fun name(day: Int) = "simple_memo_auto_202612%02d_0300.json".format(day)

    @Test
    fun keepsNewestSeven() {
        val names = (1..9).map(::name)
        assertEquals(listOf(name(2), name(1)), BackupManager.autoBackupsToDelete(names, 7, null))
    }

    @Test
    fun protectedOldFileSurvives() {
        // 1 日目が元のメモの入った最後のバックアップ。その後 DB が作り直されて毎日少ない件数で書かれた。
        val names = (1..12).map(::name)
        val doomed = BackupManager.autoBackupsToDelete(names, 7, name(1))
        assertFalse(name(1) in doomed)
        assertEquals((2..5).map(::name).sortedDescending(), doomed)
    }

    @Test
    fun healthyCount() {
        assertTrue(BackupManager.isHealthyMemoCount(10, 0))
        assertTrue(BackupManager.isHealthyMemoCount(50, 100))
        assertTrue(BackupManager.isHealthyMemoCount(120, 100))
        assertFalse(BackupManager.isHealthyMemoCount(1, 100))
        assertFalse(BackupManager.isHealthyMemoCount(49, 100))
    }
}
