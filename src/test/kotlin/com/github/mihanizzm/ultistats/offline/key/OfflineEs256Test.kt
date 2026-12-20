package com.github.mihanizzm.ultistats.offline.key

import java.math.BigInteger
import java.security.KeyFactory
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

class OfflineEs256Test {
    @Test
    fun `RFC7515 A3 public example verifies exact signing input and P1363 signature`() {
        // Published ES256 verification vector, RFC 7515 Appendix A.3.
        val decode = Base64.getUrlDecoder()
        val x = BigInteger(1, decode.decode("f83OJ3D2xF1Bg8vub9tLe1gHMzV76e8Tus9uPHvRVEU"))
        val y = BigInteger(1, decode.decode("x_FEzRu9m36HLN_tue659LNpXW6pCyStikYjKIWI5a0"))
        val public = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), OfflineEs256.parameters))
        val input = ("eyJhbGciOiJFUzI1NiJ9." +
            "eyJpc3MiOiJqb2UiLA0KICJleHAiOjEzMDA4MTkzODAsDQogImh0dHA6Ly9leGFtcGxlLmNvbS9pc19yb290Ijp0cnVlfQ")
        val signature = decode.decode("DtEhU3ljbEg8L38VWAfUAqOyKAM6-Xx-F4GawxaepmXFCgfTjDxw5djxLa8ISlSApmWQxfKTUJqPP3-Kg6NU1Q")
        assertTrue(OfflineEs256.verify(OfflineEs256.publicKey(public.encoded), input.toByteArray(Charsets.US_ASCII), signature))
    }
}
