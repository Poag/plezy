package com.edde746.plezy.presentation.settings

import com.edde746.plezy.model.BackendKind
import com.edde746.plezy.model.MediaKind
import com.edde746.plezy.model.MediaLibrary
import com.edde746.plezy.settings.AppSettings
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Settings → Downloads → Continue Watching libraries. */
class ContinueWatchingLibrariesPageTest {
    private fun library(id: String, title: String, server: String, name: String, kind: MediaKind = MediaKind.MOVIE) =
        MediaLibrary(id, BackendKind.PLEX, title, kind, serverId = server, serverName = name)

    private val movies = library("1", "Movies", "srv-a", "Home")
    private val shows = library("2", "TV Shows", "srv-a", "Home", MediaKind.SHOW)
    private val other = library("7", "Films", "srv-b", "Cabin")

    @Test
    fun listsEveryLibraryByServerAllOnByDefault() = runTest {
        val fixture = settingsFixture()
        fixture.session.downloadableLibraries.value = listOf(movies, shows, other)
        fixture.data.deviceSettings.set(AppSettings.autoDownloadContinueWatching, true)
        val page = fixture.page(SettingsPageId.CONTINUE_WATCHING_LIBRARIES)
        runCurrent()
        assertEquals(listOf("Home", "Cabin"), page.state.groups.map { it.header })
        for (library in listOf(movies, shows, other)) {
            val row = page.rowOf<SettingToggleRow>("library:${library.globalKey}")
            assertTrue(row.checked, library.title)
            assertTrue(row.enabled, "switchable while the auto-download is on")
        }
    }

    @Test
    fun switchingALibraryOffStoresItAndOnRemovesIt() = runTest {
        val fixture = settingsFixture()
        fixture.session.downloadableLibraries.value = listOf(movies, shows)
        fixture.data.deviceSettings.set(AppSettings.autoDownloadContinueWatching, true)
        val page = fixture.page(SettingsPageId.CONTINUE_WATCHING_LIBRARIES)
        runCurrent()
        page.store.toggle("library:${movies.globalKey}", false)
        runCurrent()
        assertEquals(listOf(movies.globalKey), fixture.data.deviceSettings.value(AppSettings.autoDownloadContinueWatchingExcludedLibraries))
        assertFalse(page.rowOf<SettingToggleRow>("library:${movies.globalKey}").checked)
        assertTrue(page.rowOf<SettingToggleRow>("library:${shows.globalKey}").checked)
        page.store.toggle("library:${movies.globalKey}", true)
        runCurrent()
        assertEquals(emptyList(), fixture.data.deviceSettings.value(AppSettings.autoDownloadContinueWatchingExcludedLibraries))
    }

    @Test
    fun theSwitchesAreDisabledWhileTheAutoDownloadIsOff() = runTest {
        val fixture = settingsFixture()
        fixture.session.downloadableLibraries.value = listOf(movies)
        val page = fixture.page(SettingsPageId.CONTINUE_WATCHING_LIBRARIES)
        runCurrent()
        assertFalse(page.rowOf<SettingToggleRow>("library:${movies.globalKey}").enabled)
    }

    @Test
    fun theHubLinksToThePageOnlyWhileTheAutoDownloadIsOn() = runTest {
        val fixture = settingsFixture()
        val hub = fixture.page(SettingsPageId.HUB)
        runCurrent()
        assertFalse(hub.has(HubPage.CONTINUE_WATCHING_LIBRARIES))
        fixture.data.deviceSettings.set(AppSettings.autoDownloadContinueWatching, true)
        runCurrent()
        assertTrue(hub.has(HubPage.CONTINUE_WATCHING_LIBRARIES))
    }
}
