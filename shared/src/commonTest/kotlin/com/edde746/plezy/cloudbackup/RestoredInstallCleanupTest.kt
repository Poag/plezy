package com.edde746.plezy.cloudbackup

import com.edde746.plezy.data.LocalData
import com.edde746.plezy.data.TestClock
import com.edde746.plezy.data.testData
import com.edde746.plezy.model.FormFactor
import com.edde746.plezy.settings.AppSettings
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RestoredInstallCleanupTest {
    private val data: LocalData = testData(TestClock())

    @AfterTest
    fun close() = data.close()

    private suspend fun seed(installedAs: String?) {
        val s = data.deviceSettings
        installedAs?.let { s.set(AppSettings.installFormFactor, it) }
        s.set(AppSettings.customDownloadPath, "/fake/path")
        s.set(AppSettings.customDownloadPathType, "file")
        s.set(AppSettings.focusGlow, false)
        s.set(AppSettings.enableHdr, false)
        s.set(AppSettings.appLocale, "fake-locale")
    }

    @Test
    fun anUpdateOrFreshInstallChangesNothingButRecordsTheFormFactor() = runTest {
        seed(installedAs = null)
        val result = RestoredInstallCleanup(data.deviceSettings, FormFactor.TV).run(restored = false)
        assertEquals(RestoredInstallCleanup.Result(false, 0), result)
        assertEquals("/fake/path", data.deviceSettings.value(AppSettings.customDownloadPath))
        assertEquals(false, data.deviceSettings.value(AppSettings.focusGlow))
        assertEquals("TV", data.deviceSettings.value(AppSettings.installFormFactor))
    }

    @Test
    fun aRestoreFromAnOlderBuildIsTreatedLikeAnUpdate() = runTest {
        seed(installedAs = null)
        val result = RestoredInstallCleanup(data.deviceSettings, FormFactor.TV).run(restored = true)
        assertEquals(RestoredInstallCleanup.Result(false, 0), result)
        assertEquals("/fake/path", data.deviceSettings.value(AppSettings.customDownloadPath))
    }

    @Test
    fun aRestoreOntoTheSameFormFactorDropsOnlyTheDownloadPath() = runTest {
        seed(installedAs = "HANDHELD")
        val result = RestoredInstallCleanup(data.deviceSettings, FormFactor.HANDHELD).run(restored = true)
        assertEquals(RestoredInstallCleanup.Result(true, 0), result)
        assertNull(data.deviceSettings.value(AppSettings.customDownloadPath))
        assertNull(data.deviceSettings.value(AppSettings.customDownloadPathType))
        assertFalse(data.deviceSettings.value(AppSettings.focusGlow))
        assertEquals("fake-locale", data.deviceSettings.value(AppSettings.appLocale))
    }

    @Test
    fun aRestoreOntoAnotherFormFactorAlsoResetsTheDeviceClassKeys() = runTest {
        seed(installedAs = "HANDHELD")
        val result = RestoredInstallCleanup(data.deviceSettings, FormFactor.TV).run(restored = true)
        assertTrue(result.droppedDownloadPath)
        assertTrue(result.resetDeviceClass > 0)
        assertEquals(AppSettings.focusGlow.default, data.deviceSettings.value(AppSettings.focusGlow))
        assertEquals(AppSettings.enableHdr.default, data.deviceSettings.value(AppSettings.enableHdr))
        assertEquals("fake-locale", data.deviceSettings.value(AppSettings.appLocale))
        assertEquals("TV", data.deviceSettings.value(AppSettings.installFormFactor))
    }

    @Test
    fun anOrdinaryStartAfterTheCleanupChangesNothing() = runTest {
        seed(installedAs = "HANDHELD")
        val cleanup = RestoredInstallCleanup(data.deviceSettings, FormFactor.TV)
        cleanup.run(restored = true)
        data.deviceSettings.set(AppSettings.focusGlow, !AppSettings.focusGlow.default)
        assertEquals(RestoredInstallCleanup.Result(false, 0), cleanup.run(restored = false))
        assertEquals(!AppSettings.focusGlow.default, data.deviceSettings.value(AppSettings.focusGlow))
    }
}
