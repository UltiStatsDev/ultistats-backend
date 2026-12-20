package com.github.mihanizzm.ultistats.offline

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.core.json.JsonWriteFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeType
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * RFC 8785 bytes for the prepared v1 JSON subset: nonnegative safe integers,
 * strings, booleans, null, arrays and objects. Floating-point JSON is unsupported.
 * Callers validate the typed snapshot/claims schema (including UUIDs and Instants).
 * These bytes are for snapshot/claims canonicalization, separate from raw request fingerprints.
 */
internal object PreparedCanonicalJson {
    private const val MAX_SAFE_INTEGER = 9007199254740991L

    private val factory = JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
        .disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
        .disable(JsonWriteFeature.ESCAPE_NON_ASCII)
        .disable(JsonWriteFeature.ESCAPE_FORWARD_SLASHES)
        .build()

    private val mapper = ObjectMapper(factory)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    /** Parse validated wire values without coercion so the caller can check the typed schema. */
    fun parse(raw: ByteArray): JsonNode {
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw)).toString()
        } catch (_: CharacterCodingException) {
            invalid()
        }

        return try {
            // Validate raw numeric spelling before readTree can erase it (for example -0).
            factory.createParser(text).use { parser ->
                while (true) {
                    when (parser.nextToken() ?: break) {
                        JsonToken.VALUE_NUMBER_INT -> validateIntegerToken(parser.text)
                        JsonToken.VALUE_NUMBER_FLOAT -> invalid()
                        JsonToken.FIELD_NAME, JsonToken.VALUE_STRING -> validUnicode(parser.text)
                        else -> Unit
                    }
                }
            }
            val value = mapper.readTree(text) ?: invalid()
            if (value.isMissingNode) invalid()
            value
        } catch (_: JsonProcessingException) {
            invalid()
        }
    }

    /** Serialize the caller's typed and validated tree using RFC 8785 property order and escaping. */
    fun encode(value: JsonNode): ByteArray = try {
        // The character writer preserves valid supplementary Unicode before UTF-8 encoding.
        val output = StringWriter()
        factory.createGenerator(output).use { generator -> write(generator, value) }
        output.toString().toByteArray(Charsets.UTF_8)
    } catch (_: JsonProcessingException) {
        invalid()
    }

    private fun validateIntegerToken(token: String) {
        if (token.isEmpty() || token.any { it !in '0'..'9' }) invalid()
        val number = token.toLongOrNull() ?: invalid()
        if (number > MAX_SAFE_INTEGER) invalid()
    }

    private fun validUnicode(value: String): String {
        if (value.codePoints().anyMatch { it in 0xd800..0xdfff }) invalid()
        return value
    }

    private fun write(generator: JsonGenerator, value: JsonNode) {
        when (value.nodeType) {
            JsonNodeType.OBJECT -> {
                generator.writeStartObject()
                // String's natural order compares unsigned UTF-16 code units, independent of locale.
                for ((name, child) in value.properties().sortedBy { it.key }) {
                    generator.writeFieldName(validUnicode(name))
                    write(generator, child)
                }
                generator.writeEndObject()
            }
            JsonNodeType.ARRAY -> {
                generator.writeStartArray()
                for (child in value) write(generator, child)
                generator.writeEndArray()
            }
            JsonNodeType.STRING -> generator.writeString(validUnicode(value.textValue() ?: invalid()))
            JsonNodeType.NUMBER -> {
                if (!value.isIntegralNumber || !value.canConvertToLong()) invalid()
                val number = value.longValue()
                if (number !in 0..MAX_SAFE_INTEGER) invalid()
                generator.writeNumber(number)
            }
            JsonNodeType.BOOLEAN -> generator.writeBoolean(value.booleanValue())
            JsonNodeType.NULL -> generator.writeNull()
            else -> invalid()
        }
    }

    // Parsing exceptions can contain private journal text; do not propagate their details or cause.
    private fun invalid(): Nothing = throw IllegalArgumentException("Invalid prepared canonical JSON")
}
