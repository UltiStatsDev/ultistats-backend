package com.github.mihanizzm.ultistats.offline.key

import org.bouncycastle.asn1.ASN1Encoding
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Fixed P-256 and RFC7518 ES256 (IEEE P1363 R || S). No general algorithm negotiation. */
internal object OfflineEs256 {
    const val PRIVATE_LIMIT = 4096
    const val PUBLIC_LIMIT = 512
    private const val COORDINATE_BYTES = 32
    private const val SIGNATURE_BYTES = 64
    private const val SIGNATURE_ALGORITHM = "SHA256withECDSAinP1363Format"
    private val base64 = Base64.getUrlEncoder().withoutPadding()

    val parameters: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
    }

    /** Reject BER, trailing data, explicit/other curves and non-EC encodings. */
    fun publicKey(spki: ByteArray): ECPublicKey = try {
        require(spki.size in 1..PUBLIC_LIMIT)
        val info = SubjectPublicKeyInfo.getInstance(canonicalDer(spki))
        requireP256Algorithm(info.algorithm)
        val raw = info.publicKeyData
        require(raw.padBits == 0 && raw.bytes.size == 65 && raw.bytes[0] == 4.toByte())
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki)) as ECPublicKey
        requireP256(key.params)
        requirePoint(key)
        require(raw.bytes.contentEquals(publicPoint(key)) && key.encoded.contentEquals(spki))
        key
    } catch (_: Exception) {
        invalidKey()
    }

    fun privateKey(pkcs8: ByteArray, expectedPublic: ECPublicKey): ECPrivateKey = try {
        require(pkcs8.size in 1..PRIVATE_LIMIT)
        val info = PrivateKeyInfo.getInstance(canonicalDer(pkcs8))
        require(info.version.intValueExact() == 0 && info.attributes == null && !info.hasPublicKey())
        requireP256Algorithm(info.privateKeyAlgorithm)
        val inner = info.privateKey.octets
        try {
            val parsed = org.bouncycastle.asn1.sec.ECPrivateKey.getInstance(canonicalDer(inner))
            parsed.parametersObject?.let { require(it.toASN1Primitive() == X9ObjectIdentifiers.prime256v1) }
            parsed.publicKey?.let { require(it.padBits == 0 && it.bytes.contentEquals(publicPoint(expectedPublic))) }
            val scalar = parsed.privateKey.octets
            try {
                require(scalar.size == COORDINATE_BYTES)
            } finally {
                scalar.fill(0)
            }
        } finally {
            inner.fill(0)
        }
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8)) as ECPrivateKey
        requireP256(key.params)
        require(key.s.signum() > 0 && key.s < parameters.order)
        key
    } catch (_: Exception) {
        invalidKey()
    }

    fun publicJwk(key: ECPublicKey): OfflinePermitPublicJwk {
        requireP256(key.params)
        requirePoint(key)
        return OfflinePermitPublicJwk(x = base64.encodeToString(coordinate(key.w.affineX)), y = base64.encodeToString(coordinate(key.w.affineY)))
    }

    fun sign(key: ECPrivateKey, input: ByteArray): ByteArray = try {
        val signature = Signature.getInstance(SIGNATURE_ALGORITHM).apply {
            initSign(key)
            update(input)
        }.sign()
        require(validSignature(signature))
        signature
    } catch (_: Exception) {
        unavailableKey()
    }

    fun verify(key: ECPublicKey, input: ByteArray, signature: ByteArray): Boolean {
        if (!validSignature(signature)) return false
        return try {
            Signature.getInstance(SIGNATURE_ALGORITHM).apply {
                initVerify(key)
                update(input)
            }.verify(signature)
        } catch (_: Exception) {
            false
        }
    }

    private fun validSignature(signature: ByteArray): Boolean =
        signature.size == SIGNATURE_BYTES &&
            listOf(signature.copyOfRange(0, COORDINATE_BYTES), signature.copyOfRange(COORDINATE_BYTES, SIGNATURE_BYTES))
                .map { BigInteger(1, it) }.all { it.signum() > 0 && it < parameters.order }

    private fun canonicalDer(bytes: ByteArray): ASN1Primitive {
        val parsed = ASN1Primitive.fromByteArray(bytes)
        val canonical = parsed.getEncoded(ASN1Encoding.DER)
        try {
            require(canonical.contentEquals(bytes))
        } finally {
            canonical.fill(0)
        }
        return parsed
    }

    private fun requireP256Algorithm(algorithm: AlgorithmIdentifier) {
        require(algorithm.algorithm == X9ObjectIdentifiers.id_ecPublicKey &&
            algorithm.parameters?.toASN1Primitive() == X9ObjectIdentifiers.prime256v1)
    }

    private fun requireP256(actual: ECParameterSpec) {
        val expected = parameters
        require(actual.curve.field == expected.curve.field && actual.curve.a == expected.curve.a &&
            actual.curve.b == expected.curve.b && actual.generator == expected.generator &&
            actual.order == expected.order && actual.cofactor == expected.cofactor)
    }

    private fun requirePoint(key: ECPublicKey) {
        val p = (parameters.curve.field as ECFieldFp).p
        val x = key.w.affineX
        val y = key.w.affineY
        require(x.signum() >= 0 && x < p && y.signum() >= 0 && y < p)
        require(y.multiply(y).mod(p) == x.pow(3).add(parameters.curve.a.multiply(x)).add(parameters.curve.b).mod(p))
    }

    private fun publicPoint(key: ECPublicKey): ByteArray =
        byteArrayOf(4) + coordinate(key.w.affineX) + coordinate(key.w.affineY)

    private fun coordinate(value: BigInteger): ByteArray {
        val encoded = value.toByteArray()
        val unsigned = if (encoded.size == COORDINATE_BYTES + 1 && encoded[0] == 0.toByte()) encoded.copyOfRange(1, encoded.size) else encoded
        require(unsigned.size <= COORDINATE_BYTES)
        return ByteArray(COORDINATE_BYTES).also { unsigned.copyInto(it, COORDINATE_BYTES - unsigned.size) }
    }
}
