package com.edde746.plezy.cloudbackup

import com.edde746.plezy.settings.export.SettingsBackup
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlin.time.Instant

/** A local profile as the backup keeps it: the name and the place in the picker, nothing that identifies the install. */
data class CloudProfile(val name: String, val order: Int)

/**
 * A server or account to sign in to again. [label] is the Jellyfin or Emby server's name; a Plex account has none, as
 * its label can be an email address. No address, user, id or token.
 */
data class CloudConnection(val kind: String, val label: String?)

data class CloudLayout(val profiles: List<CloudProfile>, val connections: List<CloudConnection>)

/**
 * What the cloud backup holds, before it is sealed: a settings file ([settings], the exact bytes
 * [SettingsBackup.export] makes, format 1) and the layout to sign in again by. Only the fields below are ever written,
 * from an allowlist (see [CloudLayout]); a newer build's extra fields are ignored on reading ([schema] above
 * [CURRENT_SCHEMA] is read as far as it is understood).
 */
class CloudDocument(
    val schema: Int,
    val deviceId: String,
    val formFactor: String,
    val writtenAt: Instant,
    val appVersion: String,
    val layout: CloudLayout,
    val settings: ByteArray,
) {
    fun encode(): ByteArray {
        val settingsJson = Json.parseToJsonElement(settings.decodeToString())
        return buildJsonObject {
            put("cloudSchema", schema)
            put("deviceId", deviceId)
            put("formFactor", formFactor)
            put("writtenAt", writtenAt.toString())
            put("appVersion", appVersion)
            put(
                "profiles",
                buildJsonArray {
                    layout.profiles.forEach { add(buildJsonObject { put("name", it.name); put("order", it.order) }) }
                },
            )
            put(
                "connections",
                buildJsonArray {
                    layout.connections.forEach { c ->
                        add(buildJsonObject { put("kind", c.kind); c.label?.let { put("label", it) } })
                    }
                },
            )
            put("settings", settingsJson)
        }.toString().encodeToByteArray()
    }

    companion object {
        const val CURRENT_SCHEMA = 1

        /** The document in [bytes], or null when it isn't one (a damaged copy). */
        fun decode(bytes: ByteArray): CloudDocument? = try {
            val o = Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
            val settings = o?.get("settings") as? JsonObject
            if (o == null || settings == null) {
                null
            } else {
                CloudDocument(
                    schema = o.int("cloudSchema") ?: return null,
                    deviceId = o.str("deviceId") ?: return null,
                    formFactor = o.str("formFactor") ?: "",
                    writtenAt = Instant.parse(o.str("writtenAt") ?: return null),
                    appVersion = o.str("appVersion") ?: "",
                    layout = CloudLayout(
                        profiles = (o["profiles"] as? JsonArray).orEmpty().mapNotNull {
                            val p = it as? JsonObject ?: return@mapNotNull null
                            CloudProfile(p.str("name") ?: return@mapNotNull null, p.int("order") ?: 0)
                        },
                        connections = (o["connections"] as? JsonArray).orEmpty().mapNotNull {
                            val c = it as? JsonObject ?: return@mapNotNull null
                            CloudConnection(c.str("kind") ?: return@mapNotNull null, c.str("label"))
                        },
                    ),
                    settings = settings.toString().encodeToByteArray(),
                )
            }
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    }
}
