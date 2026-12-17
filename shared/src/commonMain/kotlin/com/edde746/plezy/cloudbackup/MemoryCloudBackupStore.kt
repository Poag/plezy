package com.edde746.plezy.cloudbackup

/** A [CloudBackupStore] in memory: the dev session's, and the tests', with switches to make it fail. */
internal class MemoryCloudBackupStore(
    var availability: CloudAvailability = CloudAvailability.AVAILABLE,
    var failWith: CloudBackupStoreException.Kind? = null,
) : CloudBackupStore {
    var blob: ByteArray? = null
    var writes = 0
        private set

    override suspend fun availability(): CloudAvailability = availability

    override suspend fun read(): ByteArray? {
        failWith?.let { throw CloudBackupStoreException(it) }
        return blob
    }

    override suspend fun write(blob: ByteArray) {
        failWith?.let { throw CloudBackupStoreException(it) }
        this.blob = blob
        writes++
    }

    override suspend fun delete() {
        failWith?.let { throw CloudBackupStoreException(it) }
        blob = null
    }
}
