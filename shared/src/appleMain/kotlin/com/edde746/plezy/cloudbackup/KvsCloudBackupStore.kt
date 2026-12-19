package com.edde746.plezy.cloudbackup

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSUbiquitousKeyValueStore
import platform.Foundation.create
import platform.posix.memcpy

/**
 * [CloudBackupStore] over the iCloud key-value store (`NSUbiquitousKeyValueStore`): the sealed blob is one data value
 * under one short key, so it arrives whole or not at all. The store holds 1 MB in all and a value at most 1 MB; a blob
 * is a few tens of KB, and one over [MAX_BLOB_BYTES] is refused as [CloudBackupStoreException.Kind.QUOTA] instead of
 * being dropped silently by the system.
 *
 * Needs the iCloud capability on the App ID (`com.apple.developer.ubiquity-kvstore-identifier`, in both Apple apps'
 * entitlements files). iCloud syncs on its own schedule: a value written here reaches the other devices later, and a
 * simulator signed in to no account keeps it on the device alone, so a real round trip needs two devices
 * (see the manual test plan beside the design notes).
 *
 * The values are readable by Apple: the blob is sealed by [BackupSeal] before it gets here, and nothing in this class
 * logs it or its key.
 */
@OptIn(ExperimentalForeignApi::class)
class KvsCloudBackupStore : CloudBackupStore {
    private val kvs get() = NSUbiquitousKeyValueStore.defaultStore

    /** No iCloud account on this device: the store works, but only on the device and never reaches another. */
    override suspend fun availability(): CloudAvailability =
        if (NSFileManager.defaultManager.ubiquityIdentityToken != null) CloudAvailability.AVAILABLE else CloudAvailability.DISABLED_BY_ACCOUNT

    override suspend fun read(): ByteArray? = withContext(Dispatchers.Default) {
        kvs.synchronize()
        kvs.dataForKey(KEY)?.toByteArray()
    }

    override suspend fun write(blob: ByteArray) {
        if (blob.size > MAX_BLOB_BYTES) throw CloudBackupStoreException(CloudBackupStoreException.Kind.QUOTA)
        withContext(Dispatchers.Default) {
            kvs.setData(blob.toNSData(), KEY)
            kvs.synchronize()
        }
    }

    override suspend fun delete() {
        withContext(Dispatchers.Default) {
            kvs.removeObjectForKey(KEY)
            kvs.synchronize()
        }
    }

    private companion object {
        /** Short: the limit on a key is 64 bytes in the older guide. */
        const val KEY = "plezy.cb1"
        const val MAX_BLOB_BYTES = 900_000
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    val out = ByteArray(size)
    if (size > 0) out.usePinned { memcpy(it.addressOf(0), bytes, length) }
    return out
}

@OptIn(ExperimentalForeignApi::class)
private fun ByteArray.toNSData(): NSData =
    if (isEmpty()) NSData() else usePinned { NSData.create(bytes = it.addressOf(0), length = size.convert()) }
