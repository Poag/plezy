package com.edde746.plezy.presentation.settings

import com.edde746.plezy.cloudbackup.CloudBackupController
import com.edde746.plezy.cloudbackup.CloudBackupService
import com.edde746.plezy.cloudbackup.CloudLayoutReader
import com.edde746.plezy.cloudbackup.MemoryCloudBackupStore
import com.edde746.plezy.model.FormFactor
import com.edde746.plezy.presentation.settings.HubPage.Companion as Hub
import com.edde746.plezy.profiles.LocalProfile
import com.edde746.plezy.secrets.MemorySecretStore
import com.edde746.plezy.settings.AppSettings
import com.edde746.plezy.strings.T
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** Installs a cloud backup over this fixture's data and [store]; the rows read it when the hub opens. */
internal fun SettingsFixture.installCloud(store: MemoryCloudBackupStore, formFactor: FormFactor): CloudBackupController {
    val service = CloudBackupService(
        store, data.settingsBackup, { CloudLayoutReader(data.db, data.profiles).read() }, data.deviceSettings, MemorySecretStore(),
        "3.0.0", "test", formFactor, { Instant.fromEpochSeconds(1_000) }, { "fake-device" }, iterations = 2,
    )
    return CloudBackupController(service, scope.backgroundScope, { "fake-scope" }, emptyFlow(), emptyFlow()).also { session.cloud = it }
}

class CloudBackupRowsTest {
    private val pin = "123456"

    @Test
    fun itIsOffUntilAPinIsGivenAndTheRowNeverShowsIt() = runTest {
        val store = MemoryCloudBackupStore()
        val fixture = settingsFixture()
        val controller = fixture.installCloud(store, FormFactor.HANDHELD)
        val hub = fixture.page(SettingsPageId.HUB)
        runCurrent()
        assertEquals(listOf(Hub.CLOUD_ENABLE, Hub.CLOUD_RESTORE), hub.state.groups.single { it.id == "backup" }.rows.map { it.id }.filter { it.startsWith("cloud") })
        assertEquals(0, store.writes, "nothing is written until the user turns it on")

        assertEquals(T.settings.cloudBackupPinInvalid, hub.store.submitText(Hub.CLOUD_ENABLE, "1234"))
        assertEquals(T.settings.cloudBackupPinInvalid, hub.store.submitText(Hub.CLOUD_ENABLE, "12345a"))
        assertEquals(0, store.writes)

        assertNull(hub.store.submitText(Hub.CLOUD_ENABLE, pin))
        runCurrent()
        fixture.checkFailures()
        assertEquals(1, store.writes)
        assertTrue(hub.has(Hub.CLOUD_BACKUP_NOW))
        assertTrue(hub.has(Hub.CLOUD_TURN_OFF))
        // The PIN is nowhere on the screen or in the blob.
        val shown = hub.state.groups.flatMap { it.rows }.joinToString { it.toString() }
        assertFalse(pin in shown)
        assertFalse(pin in (store.blob ?: ByteArray(0)).decodeToString())
    }

    @Test
    fun restoreAsksFirstAndAppliesOnlyAfterTheConfirm() = runTest {
        val store = MemoryCloudBackupStore()
        val fixture = settingsFixture()
        fixture.data.deviceSettings.set(AppSettings.appLocale, "fake-a")
        fixture.installCloud(store, FormFactor.HANDHELD)
        fixture.data.profiles.let { }
        val hub = fixture.page(SettingsPageId.HUB)
        runCurrent()
        hub.store.submitText(Hub.CLOUD_ENABLE, pin)
        runCurrent()
        fixture.data.deviceSettings.set(AppSettings.appLocale, "fake-b")

        assertNull(hub.store.submitText(Hub.CLOUD_RESTORE, ""))
        runCurrent()
        val confirm = hub.events.filterIsInstance<SettingsEvent.Confirm>().last()
        assertEquals("fake-b", fixture.data.deviceSettings.value(AppSettings.appLocale), "the preview writes nothing")

        hub.store.confirm(confirm.id)
        runCurrent()
        assertEquals("fake-a", fixture.data.deviceSettings.value(AppSettings.appLocale))
        assertEquals(T.settings.cloudBackupRestoreDone, hub.messages.last().text)
    }

    @Test
    fun aWrongPinRestoresNothing() = runTest {
        val store = MemoryCloudBackupStore()
        val fixture = settingsFixture()
        fixture.installCloud(store, FormFactor.HANDHELD)
        val hub = fixture.page(SettingsPageId.HUB)
        runCurrent()
        hub.store.submitText(Hub.CLOUD_ENABLE, pin)
        runCurrent()
        assertNull(hub.store.submitText(Hub.CLOUD_RESTORE, "654321"))
        runCurrent()
        assertEquals(T.settings.cloudBackupRestoreWrongPin, hub.messages.last().text)
        assertTrue(hub.events.none { it is SettingsEvent.Confirm })
    }

    @Test
    fun turningOffAndDeletingAsksFirstAndRemovesTheCopy() = runTest {
        val store = MemoryCloudBackupStore()
        val fixture = settingsFixture()
        fixture.installCloud(store, FormFactor.HANDHELD)
        val hub = fixture.page(SettingsPageId.HUB)
        runCurrent()
        hub.store.submitText(Hub.CLOUD_ENABLE, pin)
        runCurrent()
        assertNotNull(store.blob)

        hub.store.activate(Hub.CLOUD_TURN_OFF_DELETE)
        runCurrent()
        assertNotNull(store.blob, "nothing is deleted before the confirm")
        hub.store.confirm(hub.events.filterIsInstance<SettingsEvent.Confirm>().last().id)
        runCurrent()
        assertNull(store.blob)
        assertTrue(hub.has(Hub.CLOUD_ENABLE))
        assertFalse(fixture.data.deviceSettings.value(AppSettings.cloudBackupEnabled))
    }
}
