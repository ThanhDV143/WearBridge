package com.wearos.ancsbridge.accessory

import java.math.BigInteger
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** RFC 9180 base mode exporter for Apple's BLE P-256, HKDF-SHA256, AES-256-GCM suite. */
internal class AccessoryHpke(private val exporter: ByteArray) {
    fun export(context: ByteArray): ByteArray = expand(exporter, suite, "sec", context)

    companion object {
        private val kem = "KEM".toByteArray() + byteArrayOf(0, 0x10)
        private val suite = "HPKE".toByteArray() + byteArrayOf(0, 0x10, 0, 1, 0, 2)
        private val version = "HPKE-v1".toByteArray()
        private val empty = byteArrayOf()

        fun publicBytes(key: ECPublicKey): ByteArray = byteArrayOf(4) + coordinate(key.w.affineX) + coordinate(key.w.affineY)

        fun setup(privateKey: PrivateKey, publicKey: ECPublicKey, encapsulated: ByteArray, info: ByteArray): AccessoryHpke {
            require(encapsulated.size == 65 && encapsulated[0] == 4.toByte())
            val point = ECPoint(BigInteger(1, encapsulated.copyOfRange(1, 33)), BigInteger(1, encapsulated.copyOfRange(33, 65)))
            val sender = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, publicKey.params))
            val dh = KeyAgreement.getInstance("ECDH").run {
                init(privateKey)
                doPhase(sender, true)
                generateSecret()
            }
            val prk = extract(empty, kem, "eae_prk", dh)
            val shared = expand(prk, kem, "shared_secret", encapsulated + publicBytes(publicKey))
            val context = byteArrayOf(0) + extract(empty, suite, "psk_id_hash", empty) + extract(empty, suite, "info_hash", info)
            return AccessoryHpke(expand(extract(shared, suite, "secret", empty), suite, "exp", context))
        }

        private fun coordinate(value: BigInteger): ByteArray {
            val bytes = value.toByteArray()
            val start = if (bytes.size > 32) bytes.size - 32 else 0
            return ByteArray(32).also { bytes.copyInto(it, 32 - (bytes.size - start), start) }
        }

        private fun extract(salt: ByteArray, suite: ByteArray, label: String, data: ByteArray): ByteArray =
            hmac(if (salt.isEmpty()) ByteArray(32) else salt, version + suite + label.toByteArray() + data)

        // Every export in this suite is one SHA-256 block, so HKDF-Expand has one iteration.
        private fun expand(prk: ByteArray, suite: ByteArray, label: String, data: ByteArray): ByteArray =
            hmac(prk, byteArrayOf(0, 32) + version + suite + label.toByteArray() + data + byteArrayOf(1))

        private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }
    }
}
