package com.edde746.plezy.downloads

import com.edde746.plezy.backend.HubFetchDiagnostics
import com.edde746.plezy.backend.MediaBackend
import com.edde746.plezy.backend.TranscodeQualityPreset
import com.edde746.plezy.data.downloads.DownloadedMediaStatus
import com.edde746.plezy.data.downloads.SyncRule
import com.edde746.plezy.data.downloads.SyncRuleFilter
import com.edde746.plezy.data.downloads.SyncRuleRepository
import com.edde746.plezy.data.downloads.SyncRuleTarget
import com.edde746.plezy.log.Log
import com.edde746.plezy.model.MediaItem
import com.edde746.plezy.model.MediaKind
import com.edde746.plezy.model.ServerId
import com.edde746.plezy.model.SpecialsOrdering
import com.edde746.plezy.model.buildGlobalKey
import com.edde746.plezy.model.collectEpisodes
import com.edde746.plezy.model.collectListLeaves
import com.edde746.plezy.model.drainPages
import com.edde746.plezy.model.isContinueWatchingHub
import com.edde746.plezy.servers.Connectivity
import com.edde746.plezy.servers.OfflineWatchActionType
import com.edde746.plezy.servers.OfflineWatchQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** Records that [rule] covers the existing download of a global key. */
typealias AssociateSyncRuleDownload = suspend (rule: SyncRule, downloadGlobalKey: String) -> Unit

/**
 * Queues and records a missing download at [config]'s version (its signature matched on the item, else its index) and
 * quality; whether a queue entry was created.
 */
typealias QueueSyncRuleDownload = suspend (item: MediaItem, client: MediaBackend, config: DownloadVersionConfig) -> Boolean

/**
 * Removes the download of [downloadGlobalKey] that [rule] queued and no longer covers. Only a Continue Watching rule
 * removes downloads: the other rules only ever top up.
 */
typealias RemoveSyncRuleDownload = suspend (rule: SyncRule, downloadGlobalKey: String) -> Unit

/** What one rule run queued: [queuedCount] downloads for the rule [globalKey], titled [title] when known. */
data class SyncRuleResult(val globalKey: String, val title: String?, val queuedCount: Int)

/** The servers a rule runs against: [client] is the active client of a server, [isServerOnline] its reachability. */
interface SyncRuleServers {
    fun client(serverId: ServerId): MediaBackend?

    fun isServerOnline(serverId: ServerId): Boolean
}

/**
 * Evaluates sync rules and queues downloads so the device matches each rule's target.
 *
 * Show and season rules keep N unwatched episodes queued (0 = every unwatched one). Collection and playlist rules mirror
 * the list's current contents, shows and seasons expanded to episodes, filtered by the rule's download filter. A
 * Continue Watching rule mirrors its server's Continue Watching rows, the global shelf and each library's own: items on
 * them are queued (a few per pass), items that left them are removed when the rule alone kept them.
 *
 * [connectivity] is read once per full run, for the Wi-Fi-only gate ([cellularBlocked]) and the cooldown pick.
 * [removesWatched] says whether watched movies and episodes are removed: a list rule then queues none of them, whatever
 * its filter, as the removal would delete them again. [clock] is epoch milliseconds.
 */
class SyncRuleExecutor(
    private val rules: SyncRuleRepository,
    private val watchQueue: OfflineWatchQueue,
    private val connectivity: suspend () -> Connectivity,
    private val cellularBlocked: suspend (Connectivity) -> Boolean,
    private val ordering: () -> SpecialsOrdering,
    private val removesWatched: () -> Boolean,
    private val clock: () -> Long,
    /** The ids of the libraries of [ServerId] the Continue Watching rules leave out: the profile's hidden ones and those switched off for them. */
    private val hiddenLibraryIds: suspend (ServerId) -> Set<String> = { emptySet() },
) {
    private val executing = Mutex()

    /** Per profile: one profile's background pass must not use up another profile's cooldown after a switch. */
    private val lastFullRunAtByProfile = mutableMapOf<String, Long>()

    private val _failures = MutableStateFlow<Map<String, Exception>>(emptyMap())

    /**
     * Why each rule's last run failed, by the rule's global key: a run that reached the rule's server and failed. The
     * rule's next run that gets through clears it.
     */
    val failures: StateFlow<Map<String, Exception>> = _failures.asStateFlow()

    val isExecuting: Boolean get() = executing.isLocked

    /**
     * Runs every enabled rule of [profileId]. The cooldown (30 min on Wi-Fi or Ethernet, 3 h on cellular) applies to
     * background passes only; user-initiated runs (a watch event, an offline-queue drain) pass [force] to bypass it.
     * [downloads] maps download global keys to their status. Only results that queued something are returned.
     */
    suspend fun executeSyncRules(
        profileId: String,
        servers: SyncRuleServers,
        downloads: Map<String, DownloadedMediaStatus>,
        metadata: Map<String, MediaItem>,
        associateDownload: AssociateSyncRuleDownload,
        queueSingleDownload: QueueSyncRuleDownload,
        removeDownload: RemoveSyncRuleDownload,
        isOffline: Boolean,
        force: Boolean = false,
    ): List<SyncRuleResult> {
        if (executing.isLocked || isOffline) return emptyList()
        val links = connectivity()
        if (cellularBlocked(links)) {
            Log.d(TAG) { "Skipping sync rules: cellular download blocked" }
            return emptyList()
        }
        val lastFullRunAt = lastFullRunAtByProfile[profileId]
        if (!force && lastFullRunAt != null) {
            val cooldown = if (links.hasWifiOrEthernet) COOLDOWN_WIFI else COOLDOWN_CELLULAR
            if ((clock() - lastFullRunAt).milliseconds < cooldown) return emptyList()
        }
        if (!executing.tryLock()) return emptyList()
        try {
            val all = rules.rules(profileId)
            if (all.isEmpty()) return emptyList()
            val results = mutableListOf<SyncRuleResult>()
            for (rule in all) {
                if (!rule.enabled) continue
                try {
                    val result = executeRule(rule, servers, downloads, metadata, associateDownload, queueSingleDownload, removeDownload)
                    if (result != null && result.queuedCount > 0) results += result
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, e) { "Failed to execute sync rule ${rule.globalKey}" }
                    _failures.update { it + (rule.globalKey to e) }
                }
            }
            lastFullRunAtByProfile[profileId] = clock()
            return results
        } finally {
            executing.unlock()
        }
    }

    /** Runs one rule (the eager run after adding to a list); not throttled by the cooldown. */
    suspend fun executeSingleRule(
        profileId: String,
        globalKey: String,
        servers: SyncRuleServers,
        downloads: Map<String, DownloadedMediaStatus>,
        metadata: Map<String, MediaItem>,
        associateDownload: AssociateSyncRuleDownload,
        queueSingleDownload: QueueSyncRuleDownload,
        removeDownload: RemoveSyncRuleDownload,
        isOffline: Boolean,
    ): SyncRuleResult? {
        if (executing.isLocked || isOffline) return null
        if (cellularBlocked(connectivity())) return null
        val rule = rules.rule(globalKey)
        if (rule == null || !rule.enabled || rule.profileId != profileId) return null
        if (!executing.tryLock()) return null
        return try {
            executeRule(rule, servers, downloads, metadata, associateDownload, queueSingleDownload, removeDownload)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, e) { "Failed to execute single sync rule $globalKey" }
            _failures.update { it + (globalKey to e) }
            null
        } finally {
            executing.unlock()
        }
    }

    /**
     * Records which existing downloads a list rule from before download links covers, queueing nothing. False when the
     * rule is not a list rule, its server is unavailable, or the list cannot be read.
     */
    suspend fun backfillListRuleDownloadLinks(
        rule: SyncRule,
        servers: SyncRuleServers,
        downloads: Map<String, DownloadedMediaStatus>,
        metadata: Map<String, MediaItem>,
        associateDownload: AssociateSyncRuleDownload,
    ): Boolean {
        if (rule.target != SyncRuleTarget.COLLECTION && rule.target != SyncRuleTarget.PLAYLIST) return false
        val serverId = ServerId(rule.serverId)
        val client = servers.client(serverId)?.takeIf { servers.isServerOnline(serverId) } ?: return false
        if (!executing.tryLock()) return false
        return try {
            for (item in resolveListRuleItems(rule, client, metadata)) {
                val key = buildGlobalKey(serverId, item.id)
                if (isActiveDownload(downloads[key])) associateDownload(rule, key)
            }
            rules.completeExecution(rule.globalKey)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, e) { "Failed to backfill sync rule ${rule.globalKey}" }
            false
        } finally {
            executing.unlock()
        }
    }

    private suspend fun executeRule(
        rule: SyncRule,
        servers: SyncRuleServers,
        downloads: Map<String, DownloadedMediaStatus>,
        metadata: Map<String, MediaItem>,
        associateDownload: AssociateSyncRuleDownload,
        queueSingleDownload: QueueSyncRuleDownload,
        removeDownload: RemoveSyncRuleDownload,
    ): SyncRuleResult? {
        val serverId = ServerId(rule.serverId)
        val client = servers.client(serverId)?.takeIf { servers.isServerOnline(serverId) } ?: return null
        if (rule.target == SyncRuleTarget.CONTINUE_WATCHING) {
            // No target item to title or fetch: the rule's rating key is a placeholder.
            val result = executeContinueWatchingRule(rule, client, downloads, associateDownload, queueSingleDownload, removeDownload)
            _failures.update { it - rule.globalKey }
            return result
        }
        // Rules made without the target's metadata fetch its title once, so the result is not untitled.
        var resolved = metadata
        if (metadata[rule.globalKey]?.title == null) {
            try {
                client.fetchItem(rule.ratingKey)?.let { resolved = metadata + (rule.globalKey to it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, e) { "Sync rule ${rule.globalKey}: title fetch failed" }
            }
        }
        val scope = client.cacheServerId.takeUnless { it == serverId.value || it.isEmpty() }
        val result = when (rule.target) {
            SyncRuleTarget.SHOW, SyncRuleTarget.SEASON ->
                executeEpisodeRule(rule, client, scope, downloads, resolved, associateDownload, queueSingleDownload)
            SyncRuleTarget.COLLECTION, SyncRuleTarget.PLAYLIST ->
                executeListRule(rule, client, scope, downloads, resolved, associateDownload, queueSingleDownload)
            SyncRuleTarget.CONTINUE_WATCHING -> error("Continue Watching rules run before the target's title is fetched")
        }
        _failures.update { it - rule.globalKey }
        return result
    }

    /** Keeps the rule's episode count of unwatched episodes queued (0 = all). */
    private suspend fun executeEpisodeRule(
        rule: SyncRule,
        client: MediaBackend,
        clientScopeId: String?,
        downloads: Map<String, DownloadedMediaStatus>,
        metadata: Map<String, MediaItem>,
        associateDownload: AssociateSyncRuleDownload,
        queueSingleDownload: QueueSyncRuleDownload,
    ): SyncRuleResult? {
        val serverId = ServerId(rule.serverId)
        val fromServer = collectEpisodes(
            client,
            rule.ratingKey,
            unwatchedOnly = true,
            ordering = ordering(),
            fallback = metadata[rule.globalKey],
            includeSpecials = rule.target != SyncRuleTarget.SHOW || rule.includeSpecials,
        )
        val unwatched = excludeLocallyWatched(fromServer, serverId, rule.profileId, clientScopeId)
        if (unwatched.isEmpty()) {
            rules.completeExecution(rule.globalKey)
            return null
        }
        var alreadyHave = 0
        for (episode in unwatched) {
            val key = buildGlobalKey(serverId, episode.id)
            if (isActiveDownload(downloads[key])) {
                alreadyHave++
                associateDownload(rule, key)
            }
        }
        val target = if (rule.episodeCount > 0) rule.episodeCount else unwatched.size
        val deficit = target - alreadyHave
        if (deficit <= 0) {
            rules.completeExecution(rule.globalKey)
            return null
        }
        var queued = 0
        for (episode in unwatched) {
            if (queued >= deficit) break
            val key = buildGlobalKey(serverId, episode.id)
            if (isActiveDownload(downloads[key])) continue
            val withServer = if (episode.serverId != null) episode else episode.copy(serverId = rule.serverId)
            val ok = queueSingleDownload(withServer, client, rule.versionConfig)
            associateDownload(rule, key)
            if (ok) queued++
        }
        rules.completeExecution(rule.globalKey)
        return SyncRuleResult(rule.globalKey, metadata[rule.globalKey]?.title, queued)
    }

    /**
     * Mirrors the server's Continue Watching shelf. Its membership shrinks, unlike an episode rule's deficit: an item
     * watched through, or replaced by the next episode of its show, leaves the shelf. So this is a set difference. New
     * shelf items are queued ([CONTINUE_WATCHING_MAX_QUEUE_PER_PASS] per pass); items the rule queued earlier that are no
     * longer on the shelf are removed, when no other rule of the profile covers them either.
     *
     * Only downloads the rule queued itself are linked to it: a download that already exists when its item shows up on
     * the shelf (a manual one, another rule's) is left alone, so it is never removed just because the item leaves.
     */
    private suspend fun executeContinueWatchingRule(
        rule: SyncRule,
        client: MediaBackend,
        downloads: Map<String, DownloadedMediaStatus>,
        associateDownload: AssociateSyncRuleDownload,
        queueSingleDownload: QueueSyncRuleDownload,
        removeDownload: RemoveSyncRuleDownload,
    ): SyncRuleResult {
        val serverId = ServerId(rule.serverId)
        val clientScopeId = client.cacheServerId.takeUnless { it == serverId.value || it.isEmpty() }
        // Throws before anything is queued or removed: a failed fetch must not read as an empty shelf.
        val shelf = fetchContinueWatchingShelf(client, serverId, hiddenLibraryIds(serverId))
        val shelfKeys = shelf.mapTo(mutableSetOf()) { buildGlobalKey(serverId, it.id) }

        // Items marked watched on this device are still on the server's shelf until the offline queue replays.
        val candidates = excludeLocallyWatched(shelf, serverId, rule.profileId, clientScopeId)
        val config = rule.versionConfig
        var queued = 0
        for (item in candidates) {
            if (queued >= CONTINUE_WATCHING_MAX_QUEUE_PER_PASS) break
            val key = buildGlobalKey(serverId, item.id)
            if (isActiveDownload(downloads[key])) continue
            val withServer = if (item.serverId != null) item else item.copy(serverId = rule.serverId)
            val ok = queueSingleDownload(withServer, client, config)
            associateDownload(rule, key)
            if (ok) {
                queued++
                Log.i(TAG) { "Sync rule ${rule.globalKey}: queued ${item.title ?: item.id}" }
            }
        }

        val dropped = rules.linkedDownloadKeys(rule).filter { it !in shelfKeys }
        var removed = 0
        if (dropped.isNotEmpty()) {
            val exclusive = rules.exclusiveDownloadKeys(rule).toSet()
            for (key in dropped) {
                if (key in exclusive) {
                    removeDownload(rule, key)
                    removed++
                    Log.i(TAG) { "Sync rule ${rule.globalKey}: removed $key, left Continue Watching" }
                }
                // Removed or kept for another rule, it is no longer this rule's.
                rules.unlinkDownload(rule, key)
            }
        }
        rules.completeExecution(rule.globalKey)
        Log.d(TAG) { "Sync rule ${rule.globalKey}: queued $queued, removed $removed, shelf of ${shelf.size}" }
        return SyncRuleResult(rule.globalKey, null, queued)
    }

    /**
     * What a Continue Watching rule mirrors: the server's global shelf and the Continue Watching row of each library
     * that has one of its own (a library left off Home's shelf shows its row on its own page), movies and episodes, the
     * libraries in [excludedLibraryIds] (hidden, or switched off for this feature) left out. The global shelf comes
     * first; an item on both rows counts once, and only one episode of a show is kept. A fetch that failed throws, so a
     * failure never reads as an emptied row.
     */
    private suspend fun fetchContinueWatchingShelf(client: MediaBackend, serverId: ServerId, excludedLibraryIds: Set<String>): List<MediaItem> {
        fun playable(items: List<MediaItem>) = items.filter {
            (it.kind == MediaKind.MOVIE || it.kind == MediaKind.EPISODE) && (it.libraryId == null || it.libraryId !in excludedLibraryIds)
        }
        val result = LinkedHashMap<String, MediaItem>()
        val shows = HashSet<String>()
        fun add(items: List<MediaItem>) {
            for (item in items) {
                if (item.id in result) continue
                val show = item.grandparentId.takeIf { item.kind == MediaKind.EPISODE }
                if (show != null && !shows.add(show)) continue
                result[item.id] = item
            }
        }
        add(playable(client.fetchContinueWatching(CONTINUE_WATCHING_LIMIT, excludedLibraryIds)))
        val libraries = client.fetchLibraries().filter {
            it.id !in excludedLibraryIds && (it.kind == MediaKind.MOVIE || it.kind == MediaKind.SHOW || it.kind == MediaKind.UNKNOWN)
        }
        for (library in libraries) {
            val diagnostics = HubFetchDiagnostics()
            val hubs = client.fetchLibraryHubs(
                library.id, library.title, CONTINUE_WATCHING_LIMIT, includePlaybackHubs = true, libraryKind = library.kind, diagnostics = diagnostics,
            )
            // A hub fetch that failed answers no hubs: stop the pass rather than read the row as emptied.
            check(!diagnostics.failed && !diagnostics.cancelled) { "Continue Watching row of ${library.title} could not be read" }
            add(playable(hubs.filter { it.isContinueWatchingHub }.flatMap { it.items }))
        }
        return result.values.toList()
    }

    /**
     * Mirrors a collection or playlist: every member not yet downloaded is queued, no cap (only the unwatched ones
     * under that filter, and of its movies and episodes while [removesWatched]); its movies and episodes at the rule's
     * version and quality, its tracks as their originals ([DownloadVersionConfig.forListMember]).
     */
    private suspend fun executeListRule(
        rule: SyncRule,
        client: MediaBackend,
        clientScopeId: String?,
        downloads: Map<String, DownloadedMediaStatus>,
        metadata: Map<String, MediaItem>,
        associateDownload: AssociateSyncRuleDownload,
        queueSingleDownload: QueueSyncRuleDownload,
    ): SyncRuleResult? {
        val serverId = ServerId(rule.serverId)
        val membership = resolveListRuleItems(rule, client, metadata)
        for (item in membership) {
            val key = buildGlobalKey(serverId, item.id)
            if (isActiveDownload(downloads[key])) associateDownload(rule, key)
        }
        val unwatchedOnly = rule.downloadFilter == SyncRuleFilter.UNWATCHED
        val removed = removesWatched()
        val judged = membership.filter { unwatchedOnly || removed && (it.isMovie || it.isEpisode) }
        val unwatched = excludeLocallyWatched(judged.filter { it.isUnwatchedOrInProgress }, serverId, rule.profileId, clientScopeId)
        val watched = judged.mapTo(mutableSetOf()) { it.id } - unwatched.mapTo(mutableSetOf()) { it.id }
        val candidates = membership.filterNot { it.id in watched }
        val ruleConfig = rule.versionConfig
        var queued = 0
        for (item in candidates) {
            val key = buildGlobalKey(serverId, item.id)
            if (isActiveDownload(downloads[key])) continue
            val withServer = if (item.serverId != null) item else item.copy(serverId = rule.serverId)
            val ok = queueSingleDownload(withServer, client, ruleConfig.forListMember(withServer))
            associateDownload(rule, key)
            if (ok) queued++
        }
        rules.completeExecution(rule.globalKey)
        return SyncRuleResult(rule.globalKey, metadata[rule.globalKey]?.title, queued)
    }

    /**
     * Every playable member of the rule's list, watched ones included: the unwatched filter applies to queueing only,
     * and watched downloads still belong to the list for cleanup.
     */
    private suspend fun resolveListRuleItems(rule: SyncRule, client: MediaBackend, metadata: Map<String, MediaItem>): List<MediaItem> {
        val roots = if (rule.target == SyncRuleTarget.COLLECTION) {
            val source = metadata[rule.globalKey]
            drainPages(COLLECTION_PAGE_SIZE, stopOnShortPage = true) { start, size ->
                client.fetchCollectionPage(rule.ratingKey, start, size, source?.libraryId, source?.libraryTitle)
            }
        } else {
            drainPages(PLAYLIST_PAGE_SIZE) { start, size -> client.fetchPlaylistPage(rule.ratingKey, start, size) }
        }
        if (roots.isEmpty()) return emptyList()
        return collectListLeaves(client, roots, unwatchedOnly = false, ordering = ordering())
    }

    /**
     * Drops items the profile marked watched here: the server still reports them unwatched until the offline queue
     * replays, and without this a rule would queue again an episode just marked watched.
     */
    private suspend fun excludeLocallyWatched(
        items: List<MediaItem>,
        serverId: ServerId,
        profileId: String,
        clientScopeId: String?,
    ): List<MediaItem> {
        if (items.isEmpty()) return items
        val keys = items.mapTo(mutableSetOf()) { buildGlobalKey(serverId, it.id) }
        val actions = watchQueue.actionsForKeys(keys, profileId, keys.associateWith { clientScopeId })
        if (actions.isEmpty()) return items
        return items.filter { item ->
            val latest = actions[buildGlobalKey(serverId, item.id)]?.firstOrNull() ?: return@filter true
            when (latest.type) {
                OfflineWatchActionType.WATCHED -> false
                OfflineWatchActionType.PROGRESS -> !latest.shouldMarkWatched
                OfflineWatchActionType.UNWATCHED -> true
            }
        }
    }

    /** The rule's version and quality for its downloads: its version signature matched per item, else its index. */
    private val SyncRule.versionConfig: DownloadVersionConfig
        get() = DownloadVersionConfig(mediaIndex, setOfNotNull(versionSignature), quality = transcodeQuality)

    companion object {
        private const val TAG = "SyncRuleExecutor"
        private val COOLDOWN_WIFI: Duration = 30.minutes
        private val COOLDOWN_CELLULAR: Duration = 3.hours
        const val PLAYLIST_PAGE_SIZE = 200
        const val COLLECTION_PAGE_SIZE = 100

        /** How much of a server's Continue Watching shelf a Continue Watching rule reads. */
        const val CONTINUE_WATCHING_LIMIT = 20

        /**
         * New downloads one Continue Watching pass queues. Queuing a download takes several round trips (metadata of the
         * item and its parents, artwork), so a freshly adopted shelf of a dozen shows queued at once would stall the pass
         * for most of a minute. What doesn't fit stays on the shelf and the next pass queues it.
         */
        const val CONTINUE_WATCHING_MAX_QUEUE_PER_PASS = 3

        /** A download a rule counts as present: completed, or on its way. */
        fun isActiveDownload(status: DownloadedMediaStatus?): Boolean = status == DownloadedMediaStatus.COMPLETED ||
            status == DownloadedMediaStatus.DOWNLOADING ||
            status == DownloadedMediaStatus.QUEUED ||
            status == DownloadedMediaStatus.PAUSED
    }
}
