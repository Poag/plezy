package com.edde746.plezy.settings.export

import com.edde746.plezy.data.TestClock
import com.edde746.plezy.data.db.Device_setting
import com.edde746.plezy.data.testData
import com.edde746.plezy.settings.AppSettings
import com.edde746.plezy.settings.Portability
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class SettingsBackupPortabilityTest {
    private val data = testData(TestClock())
    private val backup = data.settingsBackup

    @AfterTest
    fun close() = data.close()

    private suspend fun seed(vararg rows: Pair<String, String>) =
        data.db.write { rows.forEach { (k, v) -> q.deviceSettingQueries.upsert(Device_setting(k, v)) } }

    private suspend fun stored(key: String) = data.db.read { deviceSettingQueries.selectByKey(key).executeAsOneOrNull() }

    private suspend fun file(vararg rows: Pair<String, String>): ByteArray {
        seed(*rows)
        return backup.export("alice", "3.0.0", "android", Instant.fromEpochSeconds(0))
    }

    @Test
    fun everyTaggedKeyIsARealExportableSetting() {
        val byKey = AppSettings.all.associateBy { it.key }
        for (key in AppSettings.SAME_FORM_FACTOR_KEYS) {
            val setting = byKey[key] ?: error("$key is not a setting")
            assertTrue(setting.policy.export, "$key is tagged but never exported")
            assertEquals(Portability.SAME_FORM_FACTOR, setting.portability, key)
        }
        assertEquals(Portability.ANYWHERE, AppSettings.themeMode.portability)
    }

    @Test
    fun keepsDeviceClassKeysWhenAskedAndWritesTheRest() = runTest {
        val bytes = file("force_tv_mode" to "true", "enable_hdr" to "false", "hide_spoilers" to "true")
        data.db.write {
            q.deviceSettingQueries.upsert(Device_setting("force_tv_mode", "false"))
            q.deviceSettingQueries.upsert(Device_setting("enable_hdr", "true"))
            q.deviceSettingQueries.upsert(Device_setting("hide_spoilers", "false"))
        }
        val result = backup.import(bytes, "alice", keepOtherFormFactor = true)
        assertEquals(2, result.keysKeptForDevice)
        assertEquals("false", stored("force_tv_mode"))
        assertEquals("true", stored("enable_hdr"))
        assertEquals("true", stored("hide_spoilers"))
        assertEquals(0, result.keysSkipped)
    }

    @Test
    fun importsEverythingWhenTheDeviceClassMatches() = runTest {
        val bytes = file("force_tv_mode" to "true")
        data.db.write { q.deviceSettingQueries.upsert(Device_setting("force_tv_mode", "false")) }
        val result = backup.import(bytes, "alice")
        assertEquals(0, result.keysKeptForDevice)
        assertEquals("true", stored("force_tv_mode"))
    }

    @Test
    fun previewCountsWithoutWriting() = runTest {
        val bytes = file("force_tv_mode" to "true", "hide_spoilers" to "true", "startup_section" to JsonPrimitive("bogus-name").toString())
        data.db.write {
            q.deviceSettingQueries.upsert(Device_setting("force_tv_mode", "false"))
            q.deviceSettingQueries.upsert(Device_setting("hide_spoilers", "true"))
        }
        val preview = backup.preview(bytes, "alice", keepOtherFormFactor = true)
        assertEquals(0, preview.willChange)
        assertEquals(1, preview.unchanged)
        assertEquals(1, preview.keptForDevice)
        assertEquals(1, preview.skipped)
        assertEquals("false", stored("force_tv_mode"))
        val full = backup.preview(bytes, "alice", keepOtherFormFactor = false)
        assertEquals(listOf("force_tv_mode"), full.willChangeKeys)
        assertEquals("false", stored("force_tv_mode"))
    }
}
