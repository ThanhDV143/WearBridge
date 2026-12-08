package com.wearos.ancsbridge.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.wearos.ancsbridge.ams.AmsClient
import com.wearos.ancsbridge.ams.AmsConstants
import com.wearos.ancsbridge.model.ConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Manages the BLE GATT connection to an iPhone and the ANCS subscription lifecycle.
 *
 * Flow: connect → bond → discover services → subscribe DS → subscribe NS → active
 */
@SuppressLint("MissingPermission")
class BleConnectionManager(private val context: Context) {

    companion object {
        private const val TAG = "BleConnectionManager"
        private const val MAX_RECONNECT_DELAY_MS = 30_000L
        private const val INITIAL_RECONNECT_DELAY_MS = 3_000L
        private const val TARGET_MTU = 512
        private const val DIRECT_CONNECTION_TIMEOUT_MS = 30_000L
        private const val PAIRING_TIMEOUT_MS = 60_000L
        private const val MTU_TIMEOUT_MS = 2_000L
        private const val SERVICE_DISCOVERY_TIMEOUT_MS = 10_000L
        private const val DESCRIPTOR_TIMEOUT_MS = 5_000L
        private const val DESCRIPTOR_WRITE_ATTEMPTS = 5
        private const val DESCRIPTOR_RETRY_DELAY_MS = 200L
        private const val MAX_SERVICE_DISCOVERY_RETRIES = 2
        private const val CONTROL_POINT_TIMEOUT_MS = 3_000L
        private const val PREFS_NAME = "wearbridge"
        private const val KEY_PAIRED_IPHONE = "paired_iphone_address"

        /**
         * The bonded device that last gave us an ANCS session. Name matching alone misses
         * iPhones that were renamed, or that bonded without a name (paired from iPhone
         * Settings -> Bluetooth), so getBondedIPhone() returned null after a reboot.
         */
        fun savedIPhone(context: Context): BluetoothDevice? {
            val address = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_PAIRED_IPHONE, null) ?: return null
            val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            return adapter?.bondedDevices?.firstOrNull { it.address == address }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _notificationSourceEvents = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    val notificationSourceEvents: SharedFlow<ByteArray> = _notificationSourceEvents.asSharedFlow()

    private val _dataSourceEvents = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    val dataSourceEvents: SharedFlow<ByteArray> = _dataSourceEvents.asSharedFlow()

    private val _callStateEvents = MutableSharedFlow<ByteArray>(extraBufferCapacity = 16)
    val callStateEvents: SharedFlow<ByteArray> = _callStateEvents.asSharedFlow()

    private var gatt: BluetoothGatt? = null

    /** Apple Media Service client (music control), sharing this GATT connection. */
    val ams = AmsClient(scope) { gatt }
    private var targetDevice: BluetoothDevice? = null
    private var reconnectJob: Job? = null
    private var reconnectDelay = INITIAL_RECONNECT_DELAY_MS
    private var autoReconnect = true
    /** The user chose Disconnect: Bluetooth coming back on must not reconnect. */
    private var userDisconnected = false
    val isUserDisconnected: Boolean get() = userDisconnected

    /** Reconnect was asked for again (app opened, Reconnect tapped) without a connect() call. */
    fun allowReconnect() {
        userDisconnected = false
    }

    private var linkConnected = false
    private var directConnectTimeout: Job? = null
    private var serviceDiscoveryJob: Job? = null
    private var bondDiscoveryJob: Job? = null
    private var optionalServicesJob: Job? = null
    private var awaitingMtu: CompletableDeferred<Unit>? = null
    private var awaitingServices: CompletableDeferred<Int>? = null

    private val descriptorWriteQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private var descriptorWriteJob: Job? = null
    private var pendingDescriptorWrite: Pair<BluetoothGattDescriptor, CompletableDeferred<Int>>? = null

    private var serviceDiscoveryRetries = 0
    private var notificationSourceChar: BluetoothGattCharacteristic? = null
    private var controlPointChar: BluetoothGattCharacteristic? = null
    private val controlPointLock = Mutex()
    private var pendingControlPointWrite: CompletableDeferred<Boolean>? = null

    enum class ControlPointWrite { ACKNOWLEDGED, NOT_QUEUED, FAILED }

    // Bond events come for every device the watch pairs with (earbuds...): only the iPhone's matter.
    private fun isTarget(device: BluetoothDevice) = device.address == targetDevice?.address

    val bondStateReceiver = BondStateReceiver(
        onBonded = { device ->
            if (!isTarget(device)) return@BondStateReceiver
            val link = gatt ?: return@BondStateReceiver
            bondDiscoveryJob?.cancel()
            bondDiscoveryJob = scope.launch {
                delay(1000)
                serviceDiscoveryJob?.join()
                if (link === gatt && linkConnected) rediscoverServices(link)
            }
        },
        onBondFailed = { device ->
            if (!isTarget(device)) return@BondStateReceiver
            Log.e(TAG, "Bond failed")
            _connectionState.value = ConnectionState.Error("Pairing failed")
            disconnect()
        }
    )

    private val gattCallback = GattCallback(
        isCurrent = { it === gatt },
        onConnected = { gatt ->
            directConnectTimeout?.cancel()
            linkConnected = true
            _connectionState.value = ConnectionState.Connecting(displayName(gatt.device.name))

            // Request higher MTU for less fragmentation
            discoverServices(gatt, negotiateMtu = true)
        },
        onDisconnected = { gatt, status ->
            Log.i(TAG, "Disconnected, status=$status")
            closeGatt(gatt, disconnectLink = false)
            _connectionState.value = ConnectionState.Disconnected()
            if (autoReconnect && targetDevice != null) {
                scheduleReconnect()
            }
        },
        onServicesDiscoveredCallback = { _, status -> awaitingServices?.complete(status) },
        onServiceChangedCallback = { gatt ->
            if (linkConnected && serviceDiscoveryJob?.isActive != true &&
                _connectionState.value !is ConnectionState.Bonding
            ) rediscoverServices(gatt)
        },
        onNotificationSourceChanged = { data ->
            _notificationSourceEvents.tryEmit(data)
        },
        onDataSourceChanged = { data ->
            _dataSourceEvents.tryEmit(data)
        },
        onDescriptorWritten = { descriptor, status ->
            pendingDescriptorWrite?.let { (expected, result) ->
                if (descriptor === expected) result.complete(status)
            }
        },
        onCharacteristicWritten = { characteristic, status ->
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Characteristic write failed: $status for ${characteristic.uuid}")
            }
            if (characteristic === controlPointChar) {
                pendingControlPointWrite?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }
            ams.onCharacteristicWritten(characteristic, status)
        },
        onMtuChanged = { mtu, status ->
            Log.i(TAG, "MTU negotiated: $mtu (status=$status)")
            awaitingMtu?.complete(Unit)
        },
        onCharacteristicReadCallback = { characteristic, value ->
            onCharacteristicRead(characteristic.uuid, value)
        },
        onCallStateChanged = { data ->
            _callStateEvents.tryEmit(data)
        },
        onOtherCharacteristicChanged = { uuid, data ->
            ams.onCharacteristicChanged(uuid, data)
        }
    )

    private fun discoverServices(link: BluetoothGatt, negotiateMtu: Boolean = false) {
        if (serviceDiscoveryJob?.isActive == true) return
        serviceDiscoveryJob = scope.launch {
            if (negotiateMtu) {
                val result = CompletableDeferred<Unit>()
                awaitingMtu = result
                try {
                    // Discovery can proceed at the default MTU if the stack omits the callback.
                    if (link.requestMtu(TARGET_MTU)) withTimeoutOrNull(MTU_TIMEOUT_MS) { result.await() }
                } finally {
                    if (awaitingMtu === result) awaitingMtu = null
                }
            }

            val result = CompletableDeferred<Int>()
            awaitingServices = result
            val status = try {
                val timeout = pairingAwareTimeout(link, SERVICE_DISCOVERY_TIMEOUT_MS)
                if (link.discoverServices()) withTimeoutOrNull(timeout) { result.await() } else null
            } finally {
                if (awaitingServices === result) awaitingServices = null
            }
            if (status == BluetoothGatt.GATT_SUCCESS) onServicesDiscovered(link)
            else failGatt(link, "Service discovery failed (status=$status)")
        }
    }

    private fun rediscoverServices(link: BluetoothGatt) {
        // iOS can discard pre-bond subscriptions or move handles after a Service Changed event.
        // Invalidate the ANCS session before reusing any handles or notification UIDs.
        _connectionState.value = ConnectionState.Connecting(resolveDeviceName())
        clearCharacteristics()
        discoverServices(link)
    }

    private fun onServicesDiscovered(link: BluetoothGatt) {
        val service = link.getService(AncsConstants.ANCS_SERVICE_UUID)
        if (service == null) {
            val device = link.device
            val bondState = device.bondState
            if (bondState != BluetoothDevice.BOND_BONDED) {
                _connectionState.value = ConnectionState.Bonding(resolveDeviceName())
                if (bondState == BluetoothDevice.BOND_NONE && !device.createBond()) {
                    failGatt(link, "Could not start pairing")
                }
                return
            }

            autoReconnect = false
            closeGatt(link)
            if (++serviceDiscoveryRetries <= MAX_SERVICE_DISCOVERY_RETRIES) {
                Log.w(TAG, "Bonded but ANCS not found, retry $serviceDiscoveryRetries/$MAX_SERVICE_DISCOVERY_RETRIES")
                reconnectJob = scope.launch {
                    delay(2_000L)
                    connect(device, autoReconnect = false, retryDiscovery = true)
                }
            } else {
                _connectionState.value = ConnectionState.NotificationsUnavailable
            }
            return
        }

        serviceDiscoveryRetries = 0
        val dataSource = service.getCharacteristic(AncsConstants.DATA_SOURCE_UUID)
        notificationSourceChar = service.getCharacteristic(AncsConstants.NOTIFICATION_SOURCE_UUID)
        controlPointChar = service.getCharacteristic(AncsConstants.CONTROL_POINT_UUID)
        if (dataSource == null || notificationSourceChar == null || controlPointChar == null) {
            failGatt(link, "ANCS characteristics missing")
            return
        }
        // The iPhone can send events as soon as Notification Source is enabled.
        subscribeToCharacteristic(dataSource)
    }

    private fun onSubscribed(link: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        when (characteristic.uuid) {
            AncsConstants.DATA_SOURCE_UUID -> notificationSourceChar?.let(::subscribeToCharacteristic)
            AncsConstants.NOTIFICATION_SOURCE_UUID -> {
                val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val address = link.device.address
                if (preferences.getString(KEY_PAIRED_IPHONE, null) != address) {
                    preferences.edit().putString(KEY_PAIRED_IPHONE, address).apply()
                }
                autoReconnect = true
                reconnectDelay = INITIAL_RECONNECT_DELAY_MS
                val name = resolveDeviceName()
                _connectionState.value = ConnectionState.Connected(name)
                Log.i(TAG, "ANCS session active")
                if (name == "iPhone") readGapDeviceName()

                val hasCompanion = link.getService(AncsConstants.COMPANION_SERVICE_UUID) != null
                val hasAms = link.getService(AmsConstants.AMS_SERVICE_UUID) != null
                if (hasCompanion || hasAms) optionalServicesJob = scope.launch {
                    if (hasCompanion) {
                        delay(500)
                        readCompanionStatus()
                        subscribeToCallState()
                    }
                    if (hasAms) {
                        delay(1000)
                        ams.attach(link).forEach(::subscribeToCharacteristic)
                    }
                }
            }
            AmsConstants.ENTITY_UPDATE_UUID -> ams.onEntityUpdateSubscribed()
        }
    }

    private fun failGatt(link: BluetoothGatt, reason: String) {
        if (link !== gatt) return
        Log.w(TAG, reason)
        closeGatt(link)
        _connectionState.value = ConnectionState.Error(reason)
        if (autoReconnect && targetDevice != null) scheduleReconnect()
    }

    private fun closeGatt(link: BluetoothGatt, disconnectLink: Boolean = true) {
        gatt = null
        linkConnected = false
        cachedDeviceName = null
        directConnectTimeout?.cancel()
        bondDiscoveryJob?.cancel()
        clearCharacteristics()
        if (disconnectLink) link.disconnect()
        link.close()
    }

    /**
     * Connect to a BLE device (iPhone).
     */
    fun connect(device: BluetoothDevice, autoReconnect: Boolean = true) =
        connect(device, autoReconnect, retryDiscovery = false)

    private fun connect(device: BluetoothDevice, autoReconnect: Boolean, retryDiscovery: Boolean) {
        // Guard: skip if already connected or connecting to this device
        val currentState = _connectionState.value
        if (gatt != null && gatt?.device?.address == device.address &&
            currentState.isLinkInUse) {
            Log.d(TAG, "Already connected/connecting to ${device.address}, skipping")
            return
        }

        if (!retryDiscovery) reconnectJob?.cancel()
        this.autoReconnect = autoReconnect
        this.userDisconnected = false
        this.targetDevice = device
        if (!retryDiscovery) serviceDiscoveryRetries = 0

        _connectionState.value = ConnectionState.Connecting(displayName(device.name))

        // A new link starts from scratch: stale characteristics would make it skip the ANCS subscription.
        gatt?.let(::closeGatt)
        gatt = connectGatt(device, autoConnect = false) // faster initial connection
    }

    /**
     * Reconnect to a previously bonded device using autoConnect.
     */
    fun reconnect(device: BluetoothDevice) {
        // Guard: skip if already connected or connecting to this device
        val currentState = _connectionState.value
        if (gatt != null && gatt?.device?.address == device.address &&
            currentState.isLinkInUse) {
            Log.d(TAG, "Already connected/connecting to ${device.address}, skipping reconnect")
            return
        }

        reconnectJob?.cancel()
        this.targetDevice = device
        this.autoReconnect = true
        this.userDisconnected = false
        this.serviceDiscoveryRetries = 0

        _connectionState.value = ConnectionState.Connecting(displayName(device.name))

        gatt?.let(::closeGatt)
        gatt = connectGatt(device, autoConnect = true) // chipset whitelist, battery efficient
    }

    /**
     * GATT callbacks run on the main thread, like the coroutines that share this
     * class's state (characteristics, descriptor queue, reconnect job).
     * Null (Bluetooth off) is treated like a disconnect.
     */
    private fun connectGatt(device: BluetoothDevice, autoConnect: Boolean): BluetoothGatt? {
        val connection = device.connectGatt(
            context,
            autoConnect,
            gattCallback,
            BluetoothDevice.TRANSPORT_LE,
            BluetoothDevice.PHY_LE_1M_MASK,
            Handler(Looper.getMainLooper())
        )
        if (connection == null) {
            Log.w(TAG, "connectGatt failed (Bluetooth off?)")
            _connectionState.value = ConnectionState.Disconnected()
            if (autoReconnect) scheduleReconnect()
        } else if (!autoConnect) {
            directConnectTimeout = scope.launch {
                delay(pairingAwareTimeout(connection, DIRECT_CONNECTION_TIMEOUT_MS))
                if (!linkConnected) failGatt(connection, "Bluetooth connection timed out")
            }
        }
        return connection
    }

    /**
     * Bluetooth was turned back on: reconnect right away instead of waiting for the backoff.
     * Falls back to the bonded iPhone when there is no target yet: a service started with
     * Bluetooth off sees no bonded devices, so it never set one.
     */
    fun onBluetoothOn() {
        if (userDisconnected || reconnectsByAdvertising) return
        val device = targetDevice ?: getBondedIPhone() ?: return
        reconnectDelay = INITIAL_RECONNECT_DELAY_MS
        reconnect(device)
    }

    /** The stack is gone: our BluetoothGatt is dead and no disconnect callback will come. */
    fun onBluetoothOff() {
        reconnectJob?.cancel()
        gatt?.let { closeGatt(it, disconnectLink = false) }
        _connectionState.value = ConnectionState.Disconnected("Bluetooth off")
    }

    /**
     * Write to the ANCS Control Point characteristic.
     */
    suspend fun writeControlPoint(data: ByteArray): ControlPointWrite {
        val link = gatt ?: return ControlPointWrite.FAILED
        val char = controlPointChar ?: return ControlPointWrite.FAILED
        return controlPointLock.withLock {
            if (link !== gatt || char !== controlPointChar) return@withLock ControlPointWrite.FAILED
            val completion = CompletableDeferred<Boolean>()
            pendingControlPointWrite = completion
            try {
                when (link.writeCharacteristic(char, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)) {
                    BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> return@withLock ControlPointWrite.NOT_QUEUED
                    BluetoothStatusCodes.SUCCESS -> Unit
                    else -> return@withLock ControlPointWrite.FAILED
                }
                when (withTimeoutOrNull(CONTROL_POINT_TIMEOUT_MS) { completion.await() }) {
                    true -> ControlPointWrite.ACKNOWLEDGED
                    false -> ControlPointWrite.FAILED
                    null -> {
                        // The result is unknown. Close this session before accepting another write.
                        failGatt(link, "ANCS write timed out")
                        ControlPointWrite.FAILED
                    }
                }
            } finally {
                pendingControlPointWrite = null
            }
        }
    }

    /** Cached real device name read from GAP characteristic */
    private var cachedDeviceName: String? = null

    /**
     * Resolve a user-friendly device name from the bonded device list or GATT connection.
     * BLE advertised names are often truncated (e.g., "AncsBrid" instead of "iPhone").
     */
    private fun resolveDeviceName(): String {
        // Return cached GAP name if available
        cachedDeviceName?.let { return it }

        // Check bonded devices for a full name
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = bluetoothManager.adapter
        val bondedName = adapter?.bondedDevices?.firstOrNull { device ->
            device.address == gatt?.device?.address
        }?.name

        // Prefer the bonded name, fall back to GATT device name
        return displayName(bondedName ?: gatt?.device?.name)
    }

    private fun displayName(name: String?): String =
        if (name.isNullOrBlank() || isTruncatedBleName(name)) "iPhone" else name

    private fun isTruncatedBleName(name: String): Boolean {
        return name.startsWith("AncsBrid", ignoreCase = true) ||
            name.startsWith("AppleToWe", ignoreCase = true) ||
            name.startsWith("WearBrid", ignoreCase = true) ||
            name.startsWith("WearBridge", ignoreCase = true)
    }

    /**
     * Read the real device name from the GAP (Generic Access Profile) service.
     * The Device Name characteristic (0x2A00) contains the actual iPhone name
     * (e.g., "Karthik's iPhone Max") rather than the truncated BLE advertising name.
     */
    fun readGapDeviceName() {
        val gatt = this.gatt ?: return
        val gapServiceUuid = java.util.UUID.fromString("00001800-0000-1000-8000-00805f9b34fb")
        val deviceNameUuid = java.util.UUID.fromString("00002A00-0000-1000-8000-00805f9b34fb")
        val service = gatt.getService(gapServiceUuid) ?: return
        val char = service.getCharacteristic(deviceNameUuid) ?: return
        gatt.readCharacteristic(char)
        Log.i(TAG, "Reading GAP Device Name characteristic")
    }

    /**
     * Called from GattCallback when a characteristic read completes.
     * If it's the GAP Device Name, cache and broadcast it.
     */
    fun onCharacteristicRead(characteristicUuid: java.util.UUID, value: ByteArray) {
        val deviceNameUuid = java.util.UUID.fromString("00002A00-0000-1000-8000-00805f9b34fb")
        if (characteristicUuid == deviceNameUuid) {
            val name = String(value, Charsets.UTF_8)
            if (name.isNotBlank() && !isTruncatedBleName(name)) {
                cachedDeviceName = name
                Log.i(TAG, "GAP Device Name: $name")
                _connectionState.value = ConnectionState.Connected(name)
                onDeviceNameResolved?.invoke(name)
            }
        }
    }

    /** Callback to notify the UI when the real device name is resolved */
    var onDeviceNameResolved: ((String) -> Unit)? = null

    /**
     * Read the companion app's status characteristic to notify the iPhone app
     * that the watch has connected. This triggers didReceiveRead on the iOS side.
     */
    private fun readCompanionStatus() {
        val gatt = this.gatt ?: return
        val companionServiceUuid = java.util.UUID.fromString("A0E3D5B1-4C6F-4E8A-9B2D-7F1E3A5C8D0B")
        val statusCharUuid = java.util.UUID.fromString("A0E3D5B2-4C6F-4E8A-9B2D-7F1E3A5C8D0B")
        val service = gatt.getService(companionServiceUuid)
        if (service != null) {
            val char = service.getCharacteristic(statusCharUuid)
            if (char != null) {
                gatt.readCharacteristic(char)
                Log.i(TAG, "Reading companion status characteristic to notify iPhone app")
            } else {
                Log.d(TAG, "Companion status characteristic not found")
            }
        } else {
            Log.d(TAG, "Companion service not found — iPhone companion app may not be running")
        }
    }

    /**
     * Subscribe to the call state characteristic from the iOS companion app.
     * When enabled, the companion pushes real-time call state (ringing/active/ended).
     */
    fun subscribeToCallState() {
        val gatt = this.gatt ?: return
        val service = gatt.getService(AncsConstants.COMPANION_SERVICE_UUID) ?: run {
            Log.d(TAG, "subscribeToCallState: companion service not found")
            return
        }
        val char = service.getCharacteristic(AncsConstants.CALL_STATE_CHARACTERISTIC_UUID) ?: run {
            Log.d(TAG, "subscribeToCallState: call state characteristic not found")
            return
        }
        subscribeToCharacteristic(char)
        Log.i(TAG, "Subscribing to call state characteristic")
    }

    val canQuickReply: Boolean get() = gatt?.getService(AncsConstants.COMPANION_SERVICE_UUID)
        ?.getCharacteristic(AncsConstants.QUICK_REPLY_CHARACTERISTIC_UUID) != null

    /**
     * Write quick reply payload to the iPhone companion app via BLE.
     * Format: "callerName|replyMessage"
     */
    fun writeQuickReply(payload: String) {
        val gatt = this.gatt ?: run {
            Log.e(TAG, "writeQuickReply: no GATT connection")
            return
        }
        val service = gatt.getService(AncsConstants.COMPANION_SERVICE_UUID) ?: run {
            Log.e(TAG, "writeQuickReply: companion service not found")
            return
        }
        val char = service.getCharacteristic(AncsConstants.QUICK_REPLY_CHARACTERISTIC_UUID) ?: run {
            Log.e(TAG, "writeQuickReply: quick reply characteristic not found")
            return
        }
        val data = payload.toByteArray(Charsets.UTF_8)
        val success = gatt.writeCharacteristic(char, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
            BluetoothStatusCodes.SUCCESS
        Log.i(TAG, "writeQuickReply: wrote ${data.size} bytes, success=$success")
    }

    fun disconnect() {
        autoReconnect = false
        userDisconnected = true
        reconnectJob?.cancel()
        gatt?.let(::closeGatt)
        targetDevice = null
        _connectionState.value = ConnectionState.Idle
    }

    /**
     * Get the bonded iPhone device if one exists.
     */
    fun getBondedIPhone(): BluetoothDevice? {
        targetDevice?.takeIf { it.bondState == BluetoothDevice.BOND_BONDED }?.let { return it }
        savedIPhone(context)?.let { return it }
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = bluetoothManager.adapter ?: return null
        return adapter.bondedDevices?.firstOrNull { device ->
            val name = device.name ?: ""
            name.contains("iPhone", ignoreCase = true) ||
                name.contains("AncsBrid", ignoreCase = true) ||
                name.contains("AncsBridge", ignoreCase = true) ||
                name.contains("AppleToWe", ignoreCase = true) ||
                name.contains("AppleToWearOS", ignoreCase = true) ||
                name.contains("WearBridge", ignoreCase = true) ||
                name.contains("WearBrid", ignoreCase = true)
        }
    }

    private fun subscribeToCharacteristic(characteristic: BluetoothGattCharacteristic) {
        val link = gatt ?: return
        descriptorWriteQueue.addLast(characteristic)
        if (descriptorWriteJob?.isActive == true) return

        descriptorWriteJob = scope.launch {
            while (descriptorWriteQueue.isNotEmpty()) {
                val next = descriptorWriteQueue.removeFirst()
                val descriptor = next.getDescriptor(AncsConstants.CCCD_UUID)
                if (descriptor != null && link.setCharacteristicNotification(next, true) && writeDescriptor(link, descriptor)) {
                    onSubscribed(link, next)
                    continue
                }
                val reason = "Could not subscribe to ${next.uuid}"
                when (next.uuid) {
                    AncsConstants.DATA_SOURCE_UUID, AncsConstants.NOTIFICATION_SOURCE_UUID -> {
                        failGatt(link, "ANCS subscription failed ($reason)")
                        return@launch
                    }
                    else -> Log.w(TAG, reason)
                }
            }
        }
    }

    private suspend fun writeDescriptor(link: BluetoothGatt, descriptor: BluetoothGattDescriptor): Boolean {
        val result = CompletableDeferred<Int>()
        pendingDescriptorWrite = descriptor to result
        val timeout = pairingAwareTimeout(link, DESCRIPTOR_TIMEOUT_MS)
        try {
            repeat(DESCRIPTOR_WRITE_ATTEMPTS) { attempt ->
                val status = link.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                when (status) {
                    BluetoothStatusCodes.SUCCESS -> {
                        return withTimeoutOrNull(timeout) { result.await() } == BluetoothGatt.GATT_SUCCESS
                    }
                    BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> {
                        if (attempt < DESCRIPTOR_WRITE_ATTEMPTS - 1) delay(DESCRIPTOR_RETRY_DELAY_MS)
                    }
                    else -> return false
                }
            }
            return false
        } finally {
            if (pendingDescriptorWrite?.second === result) pendingDescriptorWrite = null
        }
    }

    private fun pairingAwareTimeout(link: BluetoothGatt, timeout: Long): Long =
        if (link.device.bondState == BluetoothDevice.BOND_BONDED) timeout else PAIRING_TIMEOUT_MS

    /** In [ReconnectMode.ADVERTISE] the iPhone reconnects to us; AncsService advertises for it. */
    private val reconnectsByAdvertising: Boolean
        get() = ReconnectMode.get(context) == ReconnectMode.ADVERTISE

    private fun scheduleReconnect() {
        if (reconnectsByAdvertising) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            Log.i(TAG, "Scheduling reconnect in ${reconnectDelay}ms")
            delay(reconnectDelay)
            reconnectDelay = (reconnectDelay * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
            targetDevice?.let { reconnect(it) }
        }
    }

    private fun clearCharacteristics() {
        serviceDiscoveryJob?.cancel()
        serviceDiscoveryJob = null
        descriptorWriteJob?.cancel()
        descriptorWriteJob = null
        optionalServicesJob?.cancel()
        pendingControlPointWrite?.complete(false)
        notificationSourceChar = null
        controlPointChar = null
        descriptorWriteQueue.clear()
        ams.reset()
    }

    fun destroy() {
        autoReconnect = false
        scope.cancel()
        gatt?.let(::closeGatt)
    }
}
