package com.github.mihanizzm.ultistats.offline.key

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.ByteBuffer
import java.security.interfaces.ECPrivateKey
import java.util.Base64
import java.util.UUID

/** Compact ES256 signing/verification framing. No JWT or HTTP credential parsing. */
internal class OfflinePermitJws(private val mapper: ObjectMapper) {
    class Parsed(val keyId: UUID, val signingInput: ByteArray, val payload: ByteArray, val signature: ByteArray)

    fun sign(keyId: UUID, privateKey: ECPrivateKey, canonicalClaims: ByteArray): OfflinePermitProof {
        validateClaimsFrame(canonicalClaims)
        val header = """{"alg":"ES256","kid":"$keyId","typ":"ultistats-offline-permit+jwt"}"""
        val input = "${encode(header.toByteArray(Charsets.UTF_8))}.${encode(canonicalClaims)}"
        val signature = OfflineEs256.sign(privateKey, input.toByteArray(Charsets.US_ASCII))
        return OfflinePermitProof(keyId, "$input.${encode(signature)}")
    }

    fun parse(compact: String): Parsed = try {
        require(compact.length in 1..MAX_COMPACT_LENGTH)
        val segments = compact.split('.')
        require(segments.size == 3)
        val headerBytes = decode(segments[0], MAX_HEADER_BYTES)
        val payload = decode(segments[1], MAX_PAYLOAD_BYTES)
        utf8(payload)
        val signature = decode(segments[2], 64)
        require(signature.size == 64)
        val header = readObject(headerBytes)
        require(header.isObject && header.fieldNames().asSequence().toSet() == setOf("alg", "kid", "typ"))
        require(header.path("alg").textValue() == "ES256" && header.path("typ").textValue() == "ultistats-offline-permit+jwt")
        val key = header.path("kid").textValue()
        val keyId = UUID.fromString(key)
        require(keyId.toString() == key)
        Parsed(keyId, "${segments[0]}.${segments[1]}".toByteArray(Charsets.US_ASCII), payload, signature)
    } catch (_: Exception) {
        invalidKey()
    }

    /** Strict JSON object framing only; canonicalization and typed claim validation remain separate. */
    fun validateClaimsFrame(payload: ByteArray) {
        if (payload.size !in 1..MAX_PAYLOAD_BYTES) invalidKey()
        readObject(payload)
    }

    private fun readObject(bytes: ByteArray): JsonNode = try {
        val node = mapper.readerFor(JsonNode::class.java)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .readValue<JsonNode>(utf8(bytes))
        require(node.isObject)
        node
    } catch (_: Exception) {
        invalidKey()
    }

    private fun utf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) {
        invalidKey()
    }

    companion object {
        const val MAX_PAYLOAD_BYTES = 16 * 1024
        private const val MAX_HEADER_BYTES = 512
        private const val MAX_COMPACT_LENGTH = (MAX_PAYLOAD_BYTES + MAX_HEADER_BYTES + 64) * 2
        private val alphabet = Regex("[A-Za-z0-9_-]+")
        private val encoder = Base64.getUrlEncoder().withoutPadding()
        private val decoder = Base64.getUrlDecoder()

        fun encode(bytes: ByteArray): String = encoder.encodeToString(bytes)

        fun decode(encoded: String, limit: Int): ByteArray {
            require(encoded.length in 1..limit * 2 && alphabet.matches(encoded))
            val decoded = decoder.decode(encoded)
            require(decoded.size in 1..limit && encode(decoded) == encoded)
            return decoded
        }
    }
}
