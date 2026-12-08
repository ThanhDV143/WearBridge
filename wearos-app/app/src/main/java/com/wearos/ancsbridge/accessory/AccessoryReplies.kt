package com.wearos.ancsbridge.accessory

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.ParcelUuid
import android.util.Base64
import android.util.LruCache
import com.wearos.ancsbridge.ble.BleConnectionManager
import java.security.KeyPair
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.util.Locale
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal data class ReplyNotification(
    val session: String, val source: String, val id: String, val app: String,
    val title: String, val body: String, val action: String
)

internal object AccessoryReplyState {
    val status = MutableStateFlow("App replies off")
    private val items = MutableStateFlow<List<ReplyNotification>>(emptyList())
    val notifications = items.asStateFlow()
    var transport: AccessoryReplies? = null

    fun update(notification: ReplyNotification) {
        val otherNotifications = items.value.filterNot {
            it.session == notification.session && it.source == notification.source && it.id == notification.id
        }
        items.value = (listOf(notification) + otherNotifications).take(32)
    }

    fun remove(session: String, source: String? = null, id: String? = null) {
        items.value = items.value.filterNot { item ->
            item.session == session && (source == null || item.source == source) && (id == null || item.id == id)
        }
    }

    fun clear() { items.value = emptyList() }
}

/** The watch is the bonded BLE peripheral for the iOS AccessorySetupKit extensions. */
@SuppressLint("MissingPermission")
internal class AccessoryReplies(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onSourceIcon: (source: String, bitmap: Bitmap) -> Unit,
) {
    private data class SourceIcon(val encoded: String, val bitmap: Bitmap)

    private companion object {
        const val MAX_ICON_BYTES = 3_072
        const val MAX_ICON_SIZE = 48
        val bundleIdPattern = Regex("[A-Za-z0-9.-]{1,255}")
    }

    private val serviceId = UUID.fromString("33197a10-2d77-49d6-96c4-b722515f30a1")
    private val keyId = UUID.fromString("33197a11-2d77-49d6-96c4-b722515f30a1")
    private val inputId = UUID.fromString("33197a12-2d77-49d6-96c4-b722515f30a1")
    private val outputId = UUID.fromString("33197a13-2d77-49d6-96c4-b722515f30a1")
    private val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val pairing = AccessoryPairingStore(context)
    private val random = SecureRandom()
    private val frames = AccessoryFrames()
    private val sourceIcons = LruCache<String, SourceIcon>(48)
    private var advertiser: BluetoothLeAdvertiser? = null
    private var server: android.bluetooth.BluetoothGattServer? = null
    private var output: BluetoothGattCharacteristic? = null
    private var peer: BluetoothDevice? = null
    private var notificationResult: CompletableDeferred<Int>? = null
    private var keyPair: KeyPair? = null
    private var hpke: AccessoryHpke? = null
    private var info = ""
    private var phoneAddress: String? = null
    private val sessionContexts = mutableMapOf<String, String>()
    private val processed = LinkedHashSet<String>()
    private val pending = mutableMapOf<String, CompletableDeferred<Boolean>>()

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            scope.launch {
                if (server != null) AccessoryReplyState.status.value = if (hpke == null) "Ready for setup on iPhone" else "iPhone app replies linked"
            }
        }

        override fun onStartFailure(errorCode: Int) {
            scope.launch { stop("Bluetooth advertising failed ($errorCode)") }
        }
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            scope.launch {
                if (server == null) return@launch
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    stop("Could not open app replies service")
                    return@launch
                }
                try {
                    advertiser?.startAdvertising(
                        AdvertiseSettings.Builder().setConnectable(true).build(),
                        AdvertiseData.Builder().addServiceUuid(ParcelUuid(serviceId)).build(),
                        AdvertiseData.Builder().setIncludeDeviceName(true).build(), advertiseCallback
                    )
                } catch (_: SecurityException) {
                    stop("Bluetooth advertising permission is required")
                }
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            scope.launch {
                if (newState == BluetoothProfile.STATE_DISCONNECTED && isIPhone(device)) {
                    frames.reset()
                    peer = null
                    notificationResult?.complete(BluetoothGatt.GATT_FAILURE)
                }
            }
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
            scope.launch {
                val key = keyPair
                if (!isIPhone(device) || characteristic.uuid != keyId || key == null) {
                    server?.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                    return@launch
                }
                val value = AccessoryHpke.publicBytes(key.public as ECPublicKey)
                if (offset !in 0..value.size) server?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                else server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value.copyOfRange(offset, value.size))
            }
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            scope.launch {
                var status = BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                if (isIPhone(device) && characteristic.uuid == inputId && !preparedWrite && offset == 0) {
                    status = try {
                        frames.consume(value)?.let { receive(JSONObject(it.toString(Charsets.UTF_8))) }
                        BluetoothGatt.GATT_SUCCESS
                    } catch (_: Exception) {
                        frames.reset()
                        BluetoothGatt.GATT_FAILURE
                    }
                }
                if (responseNeeded) server?.sendResponse(device, requestId, status, offset, null)
            }
        }

        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            scope.launch {
                val allowed = isIPhone(device) && descriptor.uuid == cccd && !preparedWrite && offset == 0 &&
                    (value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) ||
                        value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE))
                if (allowed) peer = device.takeIf { value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) }
                if (responseNeeded) server?.sendResponse(device, requestId,
                    if (allowed) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null)
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            scope.launch {
                val allowed = isIPhone(device) && descriptor.uuid == cccd && offset == 0
                val value = if (peer == device) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                server?.sendResponse(device, requestId,
                    if (allowed) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_READ_NOT_PERMITTED, offset,
                    value.takeIf { allowed })
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            scope.launch { if (isIPhone(device)) notificationResult?.complete(status) }
        }
    }

    fun enable() {
        pairing.enable()
        resume()
    }

    fun disable() {
        stop()
        runCatching { pairing.unpair() }
    }

    fun resume() {
        if (!pairing.enabled) return
        try {
            if (server != null && phoneAddress != BleConnectionManager.savedIPhone(context)?.address) stop()
            start()
        } catch (_: Exception) {
            stop("Could not enable app replies")
        }
    }

    private fun start() {
        if (server != null) return
        phoneAddress = BleConnectionManager.savedIPhone(context)?.address
        if (phoneAddress == null) {
            AccessoryReplyState.status.value = "Connect iPhone notifications first"
            return
        }
        advertiser = manager.adapter?.bluetoothLeAdvertiser
        if (advertiser == null) {
            stop("Bluetooth LE peripheral mode is unavailable")
            return
        }
        val keys = pairing.keyPair(checkNotNull(phoneAddress))
        keyPair = keys
        pairing.savedAgreement()?.let { (protocolInfo, encapsulated) ->
            runCatching { installAgreement(keys, protocolInfo, encapsulated) }
        }
        val service = BluetoothGattService(serviceId, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(BluetoothGattCharacteristic(keyId,
            BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED))
        service.addCharacteristic(BluetoothGattCharacteristic(inputId,
            BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED))
        output = BluetoothGattCharacteristic(outputId, BluetoothGattCharacteristic.PROPERTY_INDICATE, 0).also { tx ->
            tx.addDescriptor(BluetoothGattDescriptor(cccd,
                BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED))
            service.addCharacteristic(tx)
        }
        server = manager.openGattServer(context, callback)
        AccessoryReplyState.transport = this
        AccessoryReplyState.status.value = "Starting app replies"
        if (server?.addService(service) != true) stop("Could not open app replies service")
    }

    fun stop(reason: String = "App replies off") {
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        advertiser = null
        runCatching { server?.close() }
        server = null
        peer = null
        output = null
        phoneAddress = null
        keyPair = null
        hpke = null
        sessionContexts.clear()
        processed.clear()
        sourceIcons.evictAll()
        frames.reset()
        pending.values.forEach { it.complete(false) }
        pending.clear()
        notificationResult?.complete(BluetoothGatt.GATT_FAILURE)
        AccessoryReplyState.clear()
        AccessoryReplyState.transport = null
        AccessoryReplyState.status.value = reason
    }

    suspend fun send(notification: ReplyNotification, text: String): Boolean? {
        if (text.isBlank() || text.length > 1000 || notification !in AccessoryReplyState.notifications.value) return false
        val target = peer?.takeIf(::isIPhone) ?: return false
        val characteristic = output ?: return false
        val link = server ?: return false
        val crypto = hpke ?: return false
        val prefix = sessionContexts[notification.session] ?: return false
        if (pending.isNotEmpty()) return false
        val requestId = UUID.randomUUID().toString()
        val response = JSONObject().put("source", notification.source).put("id", notification.id)
            .put("action", notification.action).put("text", text).put("request", requestId)
        val iv = ByteArray(12).also(random::nextBytes)
        val key = crypto.export("$prefix-AccessoryToHost-${notification.session}".toByteArray())
        val encrypted = iv + cipher(Cipher.ENCRYPT_MODE, key, iv).doFinal(response.toString().toByteArray())
        val frame = JSONObject().put("session", notification.session).put("data", encode(encrypted)).toString().toByteArray()
        val result = CompletableDeferred<Boolean>()
        pending[requestId] = result
        try {
            for (chunk in AccessoryFrames.split(frame, 20)) {
                if (peer != target || !isIPhone(target)) return null
                val sent = CompletableDeferred<Int>()
                notificationResult = sent
                if (link.notifyCharacteristicChanged(target, characteristic, true, chunk) != BluetoothStatusCodes.SUCCESS ||
                    withTimeoutOrNull(3_000L) { sent.await() } != BluetoothGatt.GATT_SUCCESS
                ) return null
            }
            return withTimeoutOrNull(10_000L) { result.await() }
        } finally {
            notificationResult = null
            pending.remove(requestId)
        }
    }

    private fun isIPhone(device: BluetoothDevice): Boolean = device.address == phoneAddress &&
        device.bondState == BluetoothDevice.BOND_BONDED && device.address == BleConnectionManager.savedIPhone(context)?.address

    private fun receive(frame: JSONObject) {
        if (frame.optString("kind") == "key") {
            val pair = checkNotNull(keyPair)
            val nextInfo = frame.getString("info")
            require(nextInfo.startsWith("p256-Version1-") && nextInfo.length <= 128)
            val encapsulated = decode(frame.getString("data"))
            installAgreement(pair, nextInfo, encapsulated)
            pairing.saveAgreement(nextInfo, encapsulated)
            sessionContexts.clear()
            processed.clear()
            sourceIcons.evictAll()
            AccessoryReplyState.clear()
            AccessoryReplyState.status.value = "iPhone app replies linked"
            return
        }
        val crypto = checkNotNull(hpke)
        val session = frame.getString("session")
        require(UUID.fromString(session).toString().equals(session, ignoreCase = true))
        val bytes = decode(frame.getString("data"))
        require(bytes.size >= 28)
        val replayId = session + encode(bytes.copyOfRange(0, 12))
        if (replayId in processed) return
        // Apple's sample shows both a textual prefix and interpolation of Swift Data.
        // Accept a context only after its AES-GCM authentication tag validates.
        val candidates = sessionContexts[session]?.let(::listOf) ?: listOf(info, "${info.toByteArray().size} bytes")
        val plaintext = candidates.firstNotNullOfOrNull { prefix ->
            val key = crypto.export("$prefix-HostToAccessory-$session".toByteArray())
            try {
                cipher(Cipher.DECRYPT_MODE, key, bytes.copyOfRange(0, 12)).doFinal(bytes, 12, bytes.size - 12)
                    .also { sessionContexts[session] = prefix }
            } catch (_: AEADBadTagException) { null }
        } ?: error("Accessory message authentication failed")
        processed.add(replayId)
        if (processed.size > 256) processed.remove(processed.first())
        val message = JSONObject(plaintext.toString(Charsets.UTF_8))
        when (message.getString("kind")) {
            "notification" -> AccessoryReplyState.update(ReplyNotification(session, message.getString("source"),
                message.getString("id"), message.getString("app"), message.optString("title"), message.optString("body"),
                message.getString("action")))
            "remove" -> AccessoryReplyState.remove(session, message.getString("source"), message.getString("id"))
            "clear" -> AccessoryReplyState.remove(session)
            "result" -> pending[message.getString("request")]?.complete(message.getBoolean("accepted"))
            "icon" -> receiveSourceIcon(message.getString("source"), message.getString("image"))
            "icon_status" -> receiveSourceIconStatus(message.getString("source"), message.getString("status"))
        }
    }

    fun sourceIcon(source: String): Bitmap? = sourceIcons.get(source.lowercase(Locale.ROOT))?.bitmap

    fun logSourceIconFallback(source: String) = logSourceIcon(source, "fallback")

    fun receiveSourceIconStatus(source: String, status: String) {
        if (status == "missing" || status == "unusable") logSourceIcon(source, status)
    }

    fun receiveSourceIcon(source: String, encoded: String) {
        if (!bundleIdPattern.matches(source)) return
        val key = source.lowercase(Locale.ROOT)
        if (sourceIcons.get(key)?.encoded == encoded) {
            logSourceIcon(source, "received")
            return
        }
        val bitmap = decodeSourceIcon(encoded)
        if (bitmap == null) {
            logSourceIcon(source, "invalid_image")
            return
        }
        sourceIcons.put(key, SourceIcon(encoded, bitmap))
        logSourceIcon(source, "received")
        onSourceIcon(key, bitmap)
    }

    private fun logSourceIcon(source: String, status: String) {
        if (bundleIdPattern.matches(source)) SourceIconLog.record(context, source, status)
    }

    private fun decodeSourceIcon(encoded: String): Bitmap? {
        if (encoded.length !in 1..(4 * ((MAX_ICON_BYTES + 2) / 3))) return null
        val bytes = try { decode(encoded) } catch (_: IllegalArgumentException) { return null }
        if (bytes.size !in 1..MAX_ICON_BYTES) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outMimeType != "image/png" || bounds.outWidth !in 1..MAX_ICON_SIZE ||
            bounds.outHeight !in 1..MAX_ICON_SIZE) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    }

    private fun installAgreement(keys: KeyPair, protocolInfo: String, encapsulated: ByteArray) {
        hpke = AccessoryHpke.setup(keys.private, keys.public as ECPublicKey, encapsulated, protocolInfo.toByteArray())
        info = protocolInfo
    }

    private fun encode(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)
    private fun decode(value: String): ByteArray = Base64.decode(value, Base64.NO_WRAP)
}
