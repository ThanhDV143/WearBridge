package com.wearos.ancsbridge.accessory

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import org.junit.Assert.*
import org.junit.Test

class AccessoryProtocolTest {
    @Test
    fun `HPKE exporter matches the RFC 9180 P-256 and AES-256-GCM vectors`() {
        val parameters = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        val factory = KeyFactory.getInstance("EC")
        val privateKey = factory.generatePrivate(ECPrivateKeySpec(
            BigInteger("317f915db7bc629c48fe765587897e01e282d3e8445f79f27f65d031a88082b2", 16), parameters)) as ECPrivateKey
        val publicKey = factory.generatePublic(ECPublicKeySpec(ECPoint(
            BigInteger("abc7e49a4c6b3566d77d0304addc6ed0e98512ffccf505e6a8e3eb25c685136f", 16),
            BigInteger("853148544876de76c0f2ef99cdc3a05ccf5ded7860c7c021238f9e2073d2356c", 16)
        ), parameters)) as ECPublicKey
        val encapsulated = ("04c06b4f6bebc7bb495cb797ab753f911aff80aefb86fd8b6fcc35525f3ab5f03e" +
            "0b21bd31a86c6048af3cb2d98e0d3bf01da5cc4c39ff5370d331a4f1f7d5a4e0").bytes()
        val hpke = AccessoryHpke.setup(privateKey, publicKey, encapsulated, "Ode on a Grecian Urn".toByteArray())
        assertArrayEquals("7a4c2b89e1909fb0e3ca42d5040f4c2d8346dc0643d787b8474e804f8f72798e".bytes(),
            hpke.export(byteArrayOf()))
        assertArrayEquals("76c6b4f404990ae362be3efe0d60d9669d87017f9dfe33b8c2ed9fd31d295182".bytes(),
            hpke.export("TestContext".toByteArray()))
    }

    @Test
    fun `a forwarded reply frame survives ATT fragmentation without early delivery`() {
        val frame = "{" + "\"text\":\"Đã nhận thông báo\"".repeat(10) + "}"
        val bytes = frame.toByteArray()
        val parts = AccessoryFrames.split(bytes, 20)
        val reader = AccessoryFrames()
        assertTrue(parts.all { it.size <= 20 })
        parts.dropLast(1).forEach { assertNull(reader.consume(it)) }
        assertArrayEquals(bytes, reader.consume(parts.last()))
    }

    private fun String.bytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
