package com.edde746.plezy.cloudbackup

import com.edde746.plezy.data.settings.DeviceSettingsRepository
import com.edde746.plezy.model.FormFactor
import com.edde746.plezy.settings.AppSettings
import com.edde746.plezy.settings.Portability

/**
 * Whether this start is the first of an install whose data came from a backup, kept outside the backup set. The cleanup
 * marks it handled only after it ran, so a start that dies before then is cleaned up at the next one.
 */
interface RestoreMarker {
    fun isRestored(): Boolean
    fun markHandled()
}

/**
 * The first start after Android's Auto Backup restored the app's database onto a device. The database carries the old
 * device's settings, so this drops what only made sense there: the custom download folder, and, when the form factor
 * differs, every setting of [Portability.SAME_FORM_FACTOR]. Nothing here reads or writes the cloud backup.
 */
class RestoredInstallCleanup(private val settings: DeviceSettingsRepository, private val formFactor: FormFactor) {
    /**
     * @param restored the platform saw this install start without the marker it keeps outside backups, so the data in
     * it came from somewhere else. A database from before this feature records no form factor and is left alone (it
     * can't be told from an app update).
     * @return what was changed, for a log line.
     */
    suspend fun run(restored: Boolean): Result {
        val before = settings.value(AppSettings.installFormFactor)
        var result = Result(droppedDownloadPath = false, resetDeviceClass = 0)
        if (restored && before != null) {
            if (settings.value(AppSettings.customDownloadPath) != null || settings.value(AppSettings.customDownloadPathType) != null) {
                settings.reset(AppSettings.customDownloadPath)
                settings.reset(AppSettings.customDownloadPathType)
                result = result.copy(droppedDownloadPath = true)
            }
            if (before != formFactor.name) {
                val tagged = AppSettings.all.filter { it.portability == Portability.SAME_FORM_FACTOR }
                tagged.forEach { settings.reset(it) }
                result = result.copy(resetDeviceClass = tagged.size)
            }
        }
        if (before != formFactor.name) settings.set(AppSettings.installFormFactor, formFactor.name)
        return result
    }

    data class Result(val droppedDownloadPath: Boolean, val resetDeviceClass: Int)
}
