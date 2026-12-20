package com.github.mihanizzm.ultistats.offline

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.BigIntegerNode
import com.fasterxml.jackson.databind.node.BinaryNode
import com.fasterxml.jackson.databind.node.DecimalNode
import com.fasterxml.jackson.databind.node.DoubleNode
import com.fasterxml.jackson.databind.node.LongNode
import com.fasterxml.jackson.databind.node.MissingNode
import com.fasterxml.jackson.databind.node.TextNode
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreparedCanonicalJsonTest {
    private val mapper = ObjectMapper()

    @Test
    fun `canonical subset matches shared ECMAScript bytes and hashes`() {
        val vectors = javaClass.getResourceAsStream("/prepared-canonical-v1-vectors.json").use {
            mapper.readTree(requireNotNull(it))
        }
        for (vector in vectors) {
            val label = vector["id"].textValue()
            val input = vector["input"].textValue().toByteArray(Charsets.UTF_8)
            val expected = vector["expectedCanonical"].textValue().toByteArray(Charsets.UTF_8)
            val tree = PreparedCanonicalJson.parse(input)
            val encoded = PreparedCanonicalJson.encode(tree)
            assertContentEquals(expected, encoded, label)
            assertEquals(vector["sha256"].textValue(), sha256(encoded), label)
            assertContentEquals(encoded, PreparedCanonicalJson.encode(PreparedCanonicalJson.parse(encoded)), label)
        }
    }

    @Test
    fun `strings and safe integers preserve their types and exact data`() {
        val parsed = PreparedCanonicalJson.parse(
            """{"counter":9007199254740991,"counterText":"9007199254740993","instant":"2026-12-20T10:00:00.123456789Z","unicode":"e\u0301","zero":0}"""
                .toByteArray(Charsets.UTF_8),
        )
        assertTrue(parsed["counter"].isIntegralNumber)
        assertEquals(9007199254740991L, parsed["counter"].longValue())
        assertTrue(parsed["counterText"].isTextual)
        assertEquals("9007199254740993", parsed["counterText"].textValue())
        assertEquals("2026-12-20T10:00:00.123456789Z", parsed["instant"].textValue())
        assertEquals("e\u0301", parsed["unicode"].textValue())
        assertFalse(PreparedCanonicalJson.encode(TextNode("é")).contentEquals(PreparedCanonicalJson.encode(TextNode("e\u0301"))))
        assertEquals("9007199254740991", PreparedCanonicalJson.encode(LongNode(9007199254740991L)).toString(Charsets.UTF_8))
    }

    @Test
    fun `strict parser rejects ambiguous and malformed JSON documents`() {
        for (raw in listOf(
            """{"a":1,"a":2}""",
            """{"a":1,"\u0061":2}""",
            """{"nested":[{"a":1,"a":2}]}""",
            """{"\ud83d\ude00":0,"😀":1}""",
            """{"v":1} {"v":2}""",
            "null true",
            "",
            " ",
            """{"value":1,}""",
            """{'value':1}""",
            """{"value":/*comment*/1}""",
        )) {
            assertFailsWith<IllegalArgumentException>(raw) { PreparedCanonicalJson.parse(raw.toByteArray(Charsets.UTF_8)) }
        }
    }

    @Test
    fun `raw numeric tokens must be nonnegative safe integer values without alternate spellings`() {
        for (token in listOf(
            "-0", "-1", "1.0", "0.0", "1e0", "1E+0", "9007199254740992", "18446744073709551615",
            "1e9999", "NaN", "Infinity", "-Infinity", "+1", "01",
        )) {
            val raw = """{"values":[0,$token]}"""
            assertFailsWith<IllegalArgumentException>(token) { PreparedCanonicalJson.parse(raw.toByteArray(Charsets.UTF_8)) }
        }
    }

    @Test
    fun `strict parser rejects lone escaped surrogates and malformed UTF8`() {
        for (raw in listOf(
            """{"value":"\ud800"}""",
            """{"value":"\udc00"}""",
            """{"value":"\ud800a"}""",
            """{"value":"\ud800\ud800"}""",
            """{"\udfff":0}""",
            """{"value":"\udc00\ud800"}""",
        )) {
            assertFailsWith<IllegalArgumentException>(raw) { PreparedCanonicalJson.parse(raw.toByteArray(Charsets.UTF_8)) }
        }
        val invalidUtf8 = listOf(
            byteArrayOf(0x80.toByte()),
            byteArrayOf(0xc0.toByte(), 0xaf.toByte()),
            byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
            byteArrayOf(0xf0.toByte(), 0x9f.toByte(), 0x98.toByte()),
        )
        for (bytes in invalidUtf8) {
            val raw = "{\"value\":\"".toByteArray() + bytes + "\"}".toByteArray()
            assertFailsWith<IllegalArgumentException> { PreparedCanonicalJson.parse(raw) }
        }
    }

    @Test
    fun `programmatically supplied trees cannot encode unsupported data or invalid Unicode`() {
        val invalid = listOf(
            LongNode(-1),
            LongNode(9007199254740992L),
            BigIntegerNode(BigInteger("9223372036854775808")),
            DecimalNode(BigDecimal("1")),
            DoubleNode(-0.0),
            DoubleNode(Double.NaN),
            DoubleNode(Double.POSITIVE_INFINITY),
            BinaryNode(byteArrayOf(1, 2)),
            MissingNode.getInstance(),
            TextNode("\uD800"),
            TextNode("\uDC00"),
            mapper.createObjectNode().put("\uDFFF", 0),
            mapper.createArrayNode().add(TextNode("\uD800a")),
        )
        for (node in invalid) {
            assertFailsWith<IllegalArgumentException>(node.nodeType.name) { PreparedCanonicalJson.encode(node) }
        }
    }

    @Test
    fun `malformed private input does not appear in the codec exception`() {
        val marker = "PRIVATE_TEST_TEXT"
        val error = assertFailsWith<IllegalArgumentException> {
            PreparedCanonicalJson.parse("""{"$marker":}""".toByteArray(Charsets.UTF_8))
        }
        assertFalse(error.message.orEmpty().contains(marker))
        assertFalse(error.stackTraceToString().contains(marker))
    }

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
