package com.edde746.plezy.cloudbackup

import com.edde746.plezy.crypto.cryptoProvider
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.algorithms.HMAC
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

/**
 * Seals the cloud backup under a key made from the user's backup PIN, so what the cloud provider holds isn't readable
 * without it: AES-256-GCM, the key PBKDF2-HMAC-SHA256 of the PIN with a random salt. The sealed blob is JSON,
 * `{"sealed":1,"kdf":"pbkdf2-sha256","iter","salt","nonce","ct"}` with the binary fields in Base64.
 *
 * A numeric PIN has few values, so this keeps the backup from being read by chance or casually, not from someone who
 * holds the blob and tries them all; that's why the backup carries no secret ([CloudDocument]).
 */
@OptIn(DelicateCryptographyApi::class)
internal object BackupSeal {
    const val ITERATIONS = 100_000
    const val MIN_PIN_DIGITS = 6
    private const val SALT_BYTES = 16
    private const val KEY_BYTES = 32
    private const val NONCE_BYTES = 12
    private const val VERSION = 1

    /** A PIN of at least [MIN_PIN_DIGITS] digits. */
    fun isAcceptablePin(pin: String): Boolean = pin.length >= MIN_PIN_DIGITS && pin.all { it in '0'..'9' }

    class Key(val salt: ByteArray, val iterations: Int, val bytes: ByteArray)

    fun newSalt(): ByteArray = CryptographyRandom.nextBytes(SALT_BYTES)

    fun deriveKey(pin: String, salt: ByteArray, iterations: Int = ITERATIONS): Key =
        Key(salt, iterations, pbkdf2(pin.encodeToByteArray(), salt, iterations))

    fun seal(plain: ByteArray, key: Key): ByteArray {
        val nonce = CryptographyRandom.nextBytes(NONCE_BYTES)
        val ciphertext = aes(key.bytes).cipher().encryptWithIvBlocking(nonce, plain)
        return buildJsonObject {
            put("sealed", VERSION)
            put("kdf", "pbkdf2-sha256")
            put("iter", key.iterations)
            put("salt", Base64.encode(key.salt))
            put("nonce", Base64.encode(nonce))
            put("ct", Base64.encode(ciphertext))
        }.toString().encodeToByteArray()
    }

    /** The header of a sealed blob (its salt and cost), or null when [blob] isn't one. */
    fun header(blob: ByteArray): Header? = try {
        val o = Json.parseToJsonElement(blob.decodeToString()) as? JsonObject
        if (o == null || o.int("sealed") == null) null else Header(Base64.decode(o.str("salt") ?: return null), o.int("iter") ?: return null, o.int("sealed")!!)
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    class Header(val salt: ByteArray, val iterations: Int, val version: Int)

    /** The plain bytes, or null when [key] isn't the one that sealed [blob] (a wrong PIN) or [blob] is damaged. */
    fun open(blob: ByteArray, key: Key): ByteArray? = try {
        val o = Json.parseToJsonElement(blob.decodeToString()) as JsonObject
        aes(key.bytes).cipher().decryptWithIvBlocking(Base64.decode(o.str("nonce")!!), Base64.decode(o.str("ct")!!))
    } catch (_: Exception) {
        null
    }

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.int

    private fun aes(key: ByteArray) = cryptoProvider.get(AES.GCM).keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, key)

    /** RFC 8018 PBKDF2 with HMAC-SHA256, one 32-byte block (what [KEY_BYTES] needs). Checked against RFC 7914's vectors. */
    internal fun pbkdf2(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
        val mac = cryptoProvider.get(HMAC).keyDecoder(SHA256).decodeFromByteArrayBlocking(HMAC.Key.Format.RAW, password).signatureGenerator()
        var u = mac.generateSignatureBlocking(salt + byteArrayOf(0, 0, 0, 1))
        val out = u.copyOf()
        repeat(iterations - 1) {
            u = mac.generateSignatureBlocking(u)
            for (i in out.indices) out[i] = (out[i].toInt() xor u[i].toInt()).toByte()
        }
        return out
    }
}
