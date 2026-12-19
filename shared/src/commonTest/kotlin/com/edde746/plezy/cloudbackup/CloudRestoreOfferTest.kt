package com.edde746.plezy.cloudbackup

import com.edde746.plezy.data.LocalData
import com.edde746.plezy.data.TestClock
import com.edde746.plezy.data.testData
import com.edde746.plezy.model.FormFactor
import com.edde746.plezy.secrets.MemorySecretStore
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant

class CloudRestoreOfferTest {
    private val cloud = MemoryCloudBackupStore()
    private val datas = mutableListOf<LocalData>()

    private fun device(id: String): CloudBackupService {
        val data = testData(TestClock()).also(datas::add)
        return CloudBackupService(
            cloud, data.settingsBackup, { CloudLayoutReader(data.db, data.profiles).read() }, data.deviceSettings, MemorySecretStore(),
            "3.0.0", "test", FormFactor.HANDHELD, { Instant.fromEpochSeconds(1_000) }, { id }, iterations = 2,
        )
    }

    @AfterTest
    fun close() = datas.forEach { it.close() }

    @Test
    fun nothingInTheCloudIsNoOffer() = runTest {
        assertNull(device("b").pendingOffer())
    }

    @Test
    fun aCopyFromAnotherDeviceIsOfferedUntilDeclined() = runTest {
        val a = device("a")
        a.enable("123456")
        a.backupNow("alice")
        val b = device("b")
        val id = assertNotNull(b.pendingOffer())
        assertEquals(id, b.pendingOffer(), "asking again changes nothing")
        b.dismissOffer(id)
        assertNull(b.pendingOffer())
    }

    @Test
    fun aNewerCopyOfTheSameLineageIsNotOfferedAgainButAnotherPinsIs() = runTest {
        val a = device("a")
        a.enable("123456")
        a.backupNow("alice")
        val b = device("b")
        b.dismissOffer(assertNotNull(b.pendingOffer()))
        a.backupNow("alice")
        assertNull(b.pendingOffer(), "same key, same lineage")
        val c = device("c")
        c.enable("654321")
        c.backupNow("carol", overwrite = true)
        assertNotNull(b.pendingOffer(), "a copy under another PIN is news")
    }

    @Test
    fun aDeviceThatBacksUpOrTurnedItOffIsNotOffered() = runTest {
        val a = device("a")
        a.enable("123456")
        a.backupNow("alice")
        assertNull(a.pendingOffer(), "it is on here")
        a.disable(deleteCloudCopy = false)
        assertNull(a.pendingOffer(), "it turned it off itself")
    }

    @Test
    fun noOfferWhenTheStoreIsUnavailableOrFails() = runTest {
        val a = device("a")
        a.enable("123456")
        a.backupNow("alice")
        val b = device("b")
        cloud.availability = CloudAvailability.DISABLED_BY_ACCOUNT
        assertNull(b.pendingOffer())
        cloud.availability = CloudAvailability.AVAILABLE
        cloud.failWith = CloudBackupStoreException.Kind.FAILED
        assertNull(b.pendingOffer())
    }
}
