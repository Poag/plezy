package com.edde746.plezy.presentation.settings

import com.edde746.plezy.data.settings.DeviceSettingsRepository
import com.edde746.plezy.model.MediaLibrary
import com.edde746.plezy.settings.AppSettings
import com.edde746.plezy.strings.T
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * Settings → Downloads → Continue Watching libraries: one switch per movie or show library, grouped by server, for the
 * libraries the Continue Watching auto-download covers. All are on until switched off, so a library added later is
 * covered too ([AppSettings.autoDownloadContinueWatchingExcludedLibraries]).
 */
internal class ContinueWatchingLibrariesPage(
    settings: DeviceSettingsRepository,
    libraries: Flow<List<MediaLibrary>>,
    parentScope: CoroutineScope,
) : RowPageStore(settings, parentScope, { T.settings.continueWatchingLibraries }) {
    private var all: List<MediaLibrary> = emptyList()

    init {
        follow(libraries) { all = it }
        start(listOf(AppSettings.autoDownloadContinueWatching, AppSettings.autoDownloadContinueWatchingExcludedLibraries))
    }

    override fun header(): String = T.settings.continueWatchingLibrariesDescription

    override fun build(rows: Rows): List<SettingsGroup> {
        val on = value(AppSettings.autoDownloadContinueWatching)
        val excluded = value(AppSettings.autoDownloadContinueWatchingExcludedLibraries).toSet()
        return all.groupBy { it.serverId to it.serverName }.map { (server, libraries) ->
            SettingsGroup(
                "server:${server.first}",
                server.second,
                libraries.map { library ->
                    rows.toggle(
                        "library:${library.globalKey}", library.globalKey !in excluded, library.title, null, SettingIcon.VIDEO_LIBRARY, enabled = on,
                    ) { included ->
                        val next = value(AppSettings.autoDownloadContinueWatchingExcludedLibraries).filter { it != library.globalKey }
                        write(AppSettings.autoDownloadContinueWatchingExcludedLibraries, if (included) next else next + library.globalKey)
                    }
                },
            )
        }
    }
}
