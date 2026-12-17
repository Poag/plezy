package com.edde746.plezy.cloudbackup

import com.edde746.plezy.data.LocalData
import com.edde746.plezy.data.TestClock
import com.edde746.plezy.data.db.Connections
import com.edde746.plezy.data.db.Device_setting
import com.edde746.plezy.data.testData
import com.edde746.plezy.model.FormFactor
import com.edde746.plezy.profiles.LocalProfile
import com.edde746.plezy.secrets.MemorySecretStore
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class CloudBackupServiceTest {
    private val cloud = MemoryCloudBackupStore()

    /** One install: its own database and secret store, the shared cloud. */
    private inner class Device(val formFactor: FormFactor, val id: String, var clock: Long = 1_000) {
        val data: LocalData = testData(TestClock())
        val secrets = MemorySecretStore()
        val service = CloudBackupService.create(
            data, cloud, secrets, "3.0.0", "test", formFactor, { Instant.fromEpochSeconds(clock) }, { id },
        ).let { CloudBackupService(cloud, data.settingsBackup, { CloudLayoutReader(data.db, data.profiles).read() }, data.deviceSettings, secrets, "3.0.0", "test", formFactor, { Instant.fromEpochSeconds(clock) }, { id }, iterations = 2) }

        suspend fun seed(vararg rows: Pair<String, String>) =
            data.db.write { rows.forEach { (k, v) -> q.deviceSettingQueries.upsert(Device_setting(k, v)) } }

        suspend fun stored(key: String) = data.db.read { deviceSettingQueries.selectByKey(key).executeAsOneOrNull() }
    }

    private val devices = mutableListOf<Device>()
    private fun device(formFactor: FormFactor = FormFactor.HANDHELD, id: String = "dev-${devices.size}") = Device(formFactor, id).also(devices::add)

    @AfterTest
    fun close() = devices.forEach { it.data.close() }

    private val pin = "123456"

    @Test
    fun rejectsShortAndNonNumericPins() = runTest {
        val a = device()
        assertFalse(a.service.enable("1234"))
        assertFalse(a.service.enable("12345a"))
        assertFalse(a.service.isEnabled())
        assertTrue(a.service.enable(pin))
        assertTrue(a.service.isEnabled())
    }

    @Test
    fun doesNothingUntilEnabled() = runTest {
        val a = device()
        assertEquals(BackupOutcome.NotEnabled, a.service.backupNow("alice"))
        assertNull(cloud.blob)
    }

    @Test
    fun backsUpAndAnotherDeviceRestoresSettingsAndChecklist() = runTest {
        val a = device()
        a.seed("hide_spoilers" to "true", "startup_section" to "\"discover\"")
        a.data.profiles.upsert(LocalProfile("local-1", "Alice", avatarThumbUrl = "https://x/avatar?token=SECRET", pinHash = "deadbeef", createdAt = 1))
        a.data.db.write { q.connectionQueries.insertRow(Connections("srv/u", "jellyfin", """{"serverName":"Basement","baseUrl":"http://10.0.0.5:8096","userName":"alice","accessToken":"TOKEN"}""", 1, null, null)) }
        assertTrue(a.service.enable(pin))
        val saved = a.service.backupNow("alice")
        assertIs<BackupOutcome.Saved>(saved)

        val b = device()
        assertEquals(RemoteState.NeedsPin, b.service.peek(null))
        assertEquals(RemoteState.WrongPin, b.service.peek("000000"))
        val preview = b.service.previewRestore(pin, "bob")
        assertIs<RestoreOutcomeOrPreview.Ready>(preview)
        assertEquals(listOf("hide_spoilers"), preview.preview.settings.willChangeKeys.filter { it == "hide_spoilers" })
        assertNull(b.stored("hide_spoilers"), "a preview writes nothing")

        val restored = b.service.restore(pin, "bob")
        assertIs<RestoreOutcome.Restored>(restored)
        assertEquals("true", b.stored("hide_spoilers"))
        assertEquals(listOf(CloudProfile("Alice", 0)), restored.layout.profiles)
        assertEquals(listOf(CloudConnection("jellyfin", "Basement")), restored.layout.connections)
        // Joining keeps the key: b backs up, and a still reads b's copy.
        b.clock = 2_000
        assertTrue(b.service.enable(pin))
        assertIs<BackupOutcome.Saved>(b.service.backupNow("bob"))
        assertIs<RemoteState.Readable>(a.service.peek(null))
    }

    @Test
    fun aCopyUnderAnotherPinIsNeverOverwrittenWithoutSayingSo() = runTest {
        val a = device()
        a.service.enable(pin)
        a.service.backupNow("alice")
        val before = cloud.blob!!.copyOf()
        val b = device()
        assertTrue(b.service.enable("654321")) // a different PIN: a new key
        assertEquals(BackupOutcome.RemoteLocked, b.service.backupNow("bob"))
        assertTrue(before.contentEquals(cloud.blob!!))
        assertIs<BackupOutcome.Saved>(b.service.backupNow("bob", overwrite = true))
    }

    @Test
    fun theBlobHoldsNoTokenSecretPathOrAddress() = runTest {
        val a = device()
        a.seed("custom_download_path" to "\"/storage/emulated/0/SECRETPATH\"", "client_identifier" to "\"CLIENTID123\"", "hide_spoilers" to "true")
        a.data.profiles.upsert(LocalProfile("local-1", "Alice", avatarThumbUrl = "https://x/avatar?X-Plex-Token=SECRETTOKEN", pinHash = "PINHASH999", createdAt = 1))
        a.data.db.write {
            q.connectionQueries.insertRow(Connections("plex.uuid-1", "plex", """{"accountLabel":"alice@example.com","clientIdentifier":"CID","servers":[{"name":"S","connections":["http://192.168.1.9:32400"]}]}""", 1, null, null))
            q.connectionQueries.insertRow(Connections("MACHINEID/USERID", "jellyfin", """{"serverName":"Basement","baseUrl":"http://10.0.0.5:8096","userName":"alice","userId":"USERID","deviceId":"DEVID"}""", 2, null, null))
        }
        a.service.enable(pin)
        a.service.backupNow("alice")
        val plain = CloudDocument.decode(BackupSeal.open(cloud.blob!!, BackupSeal.deriveKey(pin, BackupSeal.header(cloud.blob!!)!!.salt, 2))!!)!!
        val text = plain.encode().decodeToString()
        for (forbidden in listOf("SECRETTOKEN", "PINHASH999", "SECRETPATH", "CLIENTID123", "alice@example.com", "192.168", "10.0.0.5", "USERID", "DEVID", "MACHINEID", "custom_download_path", "client_identifier", "pinHash", "accessToken", "X-Plex-Token", "plex.uuid-1", "local-1")) {
            assertFalse(text.contains(forbidden), "blob contains $forbidden")
        }
        assertTrue(text.contains("Basement") && text.contains("Alice") && text.contains("hide_spoilers"))
        // And what the provider holds, sealed, has none of the plain text.
        assertFalse(cloud.blob!!.decodeToString().contains("Alice"))
    }

    @Test
    fun aNewerCopyFromAnotherDeviceSeenWithTheSameKeyIsAConflict() = runTest {
        val a = device()
        a.service.enable(pin)
        a.service.backupNow("alice")
        val b = device()
        assertIs<RestoreOutcome.Restored>(b.service.restore(pin, "bob"))
        assertTrue(b.service.enable(pin)) // joins a's copy: same key
        b.clock = 5_000
        assertIs<BackupOutcome.Saved>(b.service.backupNow("bob")) // b's copy is newest
        a.clock = 6_000
        val conflict = a.service.backupNow("alice")
        assertIs<BackupOutcome.Conflict>(conflict)
        assertEquals(1, cloud.writes - 1, "nothing was written over b's copy") // a's first write, then b's
        assertIs<BackupOutcome.Saved>(a.service.backupNow("alice", overwrite = true))
    }

    @Test
    fun aDifferentFormFactorKeepsItsOwnDeviceSettings() = runTest {
        val phone = device(FormFactor.HANDHELD)
        phone.seed("force_tv_mode" to "false", "enable_hdr" to "false", "hide_spoilers" to "true")
        phone.service.enable(pin)
        phone.service.backupNow("alice")
        val tv = device(FormFactor.TV)
        tv.seed("force_tv_mode" to "true", "enable_hdr" to "true")
        val preview = tv.service.previewRestore(pin, "bob")
        assertIs<RestoreOutcomeOrPreview.Ready>(preview)
        assertTrue(preview.preview.keepsDeviceSettings)
        assertEquals(2, preview.preview.settings.keptForDevice)
        val restored = tv.service.restore(pin, "bob")
        assertIs<RestoreOutcome.Restored>(restored)
        assertEquals("true", tv.stored("force_tv_mode"))
        assertEquals("true", tv.stored("enable_hdr"))
        assertEquals("true", tv.stored("hide_spoilers"))
        assertEquals(2, restored.result.keysKeptForDevice)
    }

    @Test
    fun restoreNeedsAnActiveProfileAndNeverRunsWithoutOne() = runTest {
        val a = device()
        a.service.enable(pin)
        a.service.backupNow("alice")
        val b = device()
        assertEquals(RestoreOutcome.NoActiveProfile, b.service.restore(pin, null))
    }

    @Test
    fun aNewerSettingsFormatIsRefusedAndNothingApplied() = runTest {
        val a = device()
        a.service.enable(pin)
        val key = BackupSeal.deriveKey(pin, BackupSeal.newSalt(), 2)
        // A copy whose settings file is format 2.
        val doc = CloudDocument(1, "other", "HANDHELD", Instant.fromEpochSeconds(50), "9.0.0", CloudLayout(emptyList(), emptyList()),
            """{"formatVersion":2,"prefs":{"hide_spoilers":{"type":"bool","value":true}}}""".encodeToByteArray())
        cloud.blob = BackupSeal.seal(doc.encode(), key)
        val b = device()
        assertEquals(RestoreOutcome.NewerFormat, (b.service.previewRestore(pin, "bob") as RestoreOutcomeOrPreview.Not).reason)
        assertEquals(RestoreOutcome.NewerFormat, b.service.restore(pin, "bob"))
        assertNull(b.stored("hide_spoilers"))
    }

    @Test
    fun aNewerBackupSchemaIsReadAndUnknownKeysAreCountedSkipped() = runTest {
        val key = BackupSeal.deriveKey(pin, BackupSeal.newSalt(), 2)
        val doc = """{"cloudSchema":7,"deviceId":"x","formFactor":"HANDHELD","writtenAt":"1970-01-01T00:01:00Z","appVersion":"9","futureField":1,
            "profiles":[{"name":"A","order":0,"newThing":true}],"connections":[{"kind":"plex","extra":1}],
            "settings":{"formatVersion":1,"prefs":{"hide_spoilers":{"type":"bool","value":true},"from_the_future":{"type":"bool","value":true}}}}"""
        cloud.blob = BackupSeal.seal(doc.encodeToByteArray(), key)
        val b = device()
        val restored = b.service.restore(pin, "bob")
        assertIs<RestoreOutcome.Restored>(restored)
        assertEquals(1, restored.result.keysImported)
        assertEquals(1, restored.result.keysSkipped)
    }

    @Test
    fun storeFailuresAreQuietOutcomesNotCrashes() = runTest {
        val a = device()
        a.service.enable(pin)
        cloud.failWith = CloudBackupStoreException.Kind.QUOTA
        assertEquals(BackupOutcome.Failed(CloudBackupStoreException.Kind.QUOTA), a.service.backupNow("alice"))
    }

    @Test
    fun unavailableStoresAreReportedAndNothingIsWritten() = runTest {
        val a = device()
        a.service.enable(pin)
        cloud.availability = CloudAvailability.UNSUPPORTED
        assertEquals(BackupOutcome.Unavailable(CloudAvailability.UNSUPPORTED), a.service.backupNow("alice"))
        assertNull(cloud.blob)
    }

    @Test
    fun disablingCanDeleteTheCloudCopyAndStopsBackups() = runTest {
        val a = device()
        a.service.enable(pin)
        a.service.backupNow("alice")
        assertNotNull(cloud.blob)
        assertNull(a.service.disable(deleteCloudCopy = true))
        assertNull(cloud.blob)
        assertFalse(a.service.isEnabled())
        assertEquals(BackupOutcome.NotEnabled, a.service.backupNow("alice"))
    }

    @Test
    fun keepingTheCloudCopyOnDisableLeavesIt() = runTest {
        val a = device()
        a.service.enable(pin)
        a.service.backupNow("alice")
        a.service.disable(deleteCloudCopy = false)
        assertNotNull(cloud.blob)
    }

    @Test
    fun aDamagedBlobIsUnreadableNotACrash() = runTest {
        cloud.blob = "not a blob".encodeToByteArray()
        val a = device()
        assertEquals(RemoteState.Unreadable, a.service.peek(pin))
        assertEquals(RestoreOutcome.Unreadable, a.service.restore(pin, "alice"))
    }

    @Test
    fun pbkdf2MatchesTheRfcVector() {
        // RFC 7914 §11: PBKDF2-HMAC-SHA-256("passwd", "salt", c = 1), first 32 bytes.
        val out = BackupSeal.pbkdf2("passwd".encodeToByteArray(), "salt".encodeToByteArray(), 1)
        assertEquals("55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc", out.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') })
    }
}
