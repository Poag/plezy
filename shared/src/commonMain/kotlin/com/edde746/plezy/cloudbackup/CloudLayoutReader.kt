package com.edde746.plezy.cloudbackup

import com.edde746.plezy.data.Db
import com.edde746.plezy.model.BackendKind
import com.edde746.plezy.profiles.ProfileRegistry
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Reads the layout the backup keeps from the local profiles and connections, by allowlist: a profile's name and order;
 * a connection's kind and, for Jellyfin and Emby, the server's name. Everything else in `profiles` and `connections`
 * (ids, avatar address, PIN hash, server addresses, user names and ids, tokens' versions) is never read into the layout.
 */
internal class CloudLayoutReader(private val db: Db, private val profiles: ProfileRegistry) {
    suspend fun read(): CloudLayout {
        val local = profiles.list().sortedBy { it.sortOrder }
        val rows = db.read { connectionQueries.selectAll().executeAsList() }
        return CloudLayout(
            profiles = local.mapIndexed { index, p -> CloudProfile(p.displayName, index) },
            connections = rows.mapNotNull { row ->
                val kind = BackendKind.entries.firstOrNull { it.id == row.kind } ?: return@mapNotNull null
                CloudConnection(kind.id, if (kind == BackendKind.PLEX) null else serverName(row.config_json))
            },
        )
    }

    private fun serverName(configJson: String): String? = try {
        ((Json.parseToJsonElement(configJson) as? JsonObject)?.get("serverName") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    } catch (_: SerializationException) {
        null
    }
}
