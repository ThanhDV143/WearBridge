package com.wearos.ancsbridge.accessory

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec

/** Keep the accessory private key on the watch across service restarts. */
internal class AccessoryPairingStore(context: Context) {
    private val prefs = context.getSharedPreferences("wearbridge_accessory", Context.MODE_PRIVATE)
    private val alias = "wearbridge-notification-forwarding"

    val enabled: Boolean get() = prefs.getBoolean("enabled", false)

    fun enable() { prefs.edit().putBoolean("enabled", true).apply() }

    fun unpair() {
        prefs.edit().clear().apply()
        keyStore().deleteEntry(alias)
    }

    fun keyPair(phone: String): KeyPair {
        val store = keyStore()
        if (prefs.getString("peer", null) != phone) {
            store.deleteEntry(alias)
            prefs.edit().putString("peer", phone).remove("encapsulated").remove("info").apply()
        }
        val existing = store.getEntry(alias, null) as? KeyStore.PrivateKeyEntry
        if (existing != null) return KeyPair(existing.certificate.publicKey, existing.privateKey)
        return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
            initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_AGREE_KEY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).build())
            generateKeyPair()
        }
    }

    fun savedAgreement(): Pair<String, ByteArray>? {
        val info = prefs.getString("info", null) ?: return null
        val key = prefs.getString("encapsulated", null) ?: return null
        return info to Base64.decode(key, Base64.NO_WRAP)
    }

    fun saveAgreement(info: String, key: ByteArray) {
        prefs.edit().putString("info", info).putString("encapsulated", Base64.encodeToString(key, Base64.NO_WRAP)).apply()
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
}
