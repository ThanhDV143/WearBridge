package com.wearos.ancsbridge.ui

import android.annotation.SuppressLint
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.PhoneIphone
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.wear.compose.material3.Icon
import com.wearos.ancsbridge.model.ConnectionState
import com.wearos.ancsbridge.model.PairingState
import com.wearos.ancsbridge.phone.PhoneFeaturesActivity
import com.wearos.ancsbridge.BuildConfig
import com.wearos.ancsbridge.R
import com.wearos.ancsbridge.viewmodel.MainViewModel
import kotlinx.coroutines.delay

@SuppressLint("MissingPermission")
@Composable
fun MainScreen(viewModel: MainViewModel, onPairWithoutApp: () -> Unit, onReconnect: () -> Unit) {
    var showPairScreen by rememberSaveable { mutableStateOf(false) }

    if (showPairScreen) {
        PairNewDeviceScreen(
            viewModel = viewModel,
            onDismiss = { showPairScreen = false },
            onPairWithoutApp = onPairWithoutApp
        )
    } else {
        HomeScreen(
            viewModel = viewModel,
            onPairNewDevice = { showPairScreen = true },
            onReconnect = onReconnect
        )
    }
}

@SuppressLint("MissingPermission")
@Composable
fun HomeScreen(viewModel: MainViewModel, onPairNewDevice: () -> Unit, onReconnect: () -> Unit) {
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val paused by viewModel.paused.collectAsStateWithLifecycle()
    val hasSavedIPhone by viewModel.hasSavedIPhone.collectAsStateWithLifecycle()
    var confirmForget by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current

    ScalingLazyColumn(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            ListHeader {
                Text("WearBridge")
            }
        }

        when (connectionState) {
            is ConnectionState.Connected -> {
                val deviceName = (connectionState as ConnectionState.Connected).deviceName ?: "iPhone"

                // Status
                item {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    ) {
                        Icon(
                            Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = Color(0xFF34D399),
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text("Connected", fontSize = 14.sp)
                            Text(
                                "Notifications active",
                                fontSize = 11.sp,
                                color = Color(0xFF34D399)
                            )
                        }
                    }
                }

                // iPhone info
                item {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth(0.9f)
                            .padding(vertical = 4.dp)
                    ) {
                        Icon(
                            Icons.Rounded.PhoneIphone,
                            contentDescription = null,
                            tint = Color(0xFF60A5FA),
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(deviceName, fontSize = 14.sp)
                            Text(
                                "via ANCS over BLE",
                                fontSize = 11.sp,
                                color = Color(0xFF9CA3AF)
                            )
                        }
                    }
                }

                item { Spacer(modifier = Modifier.height(8.dp)) }

                // Clear notifications
                item {
                    Button(
                        onClick = { viewModel.clearAllNotifications() },
                        modifier = Modifier.fillMaxWidth(0.9f)
                    ) {
                        Text("Clear Notifications", fontSize = 12.sp)
                    }
                }

                item { Spacer(modifier = Modifier.height(4.dp)) }

            }

            is ConnectionState.Connecting, is ConnectionState.Bonding -> {
                item {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(16.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            when (connectionState) {
                                is ConnectionState.Connecting ->
                                    "Connecting to ${(connectionState as ConnectionState.Connecting).deviceName ?: "iPhone"}…"
                                is ConnectionState.Bonding ->
                                    "Pairing with ${(connectionState as ConnectionState.Bonding).deviceName ?: "iPhone"}…"
                                else -> "Connecting…"
                            },
                            textAlign = TextAlign.Center,
                            fontSize = 13.sp
                        )
                    }
                }
            }

            else -> {
                // Idle / Disconnected / Error — show reconnect or pair

                if (connectionState is ConnectionState.NotificationsUnavailable || hasSavedIPhone) {
                    // Has a bonded device — show reconnecting state
                    item {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(16.dp)
                        ) {
                            Icon(
                                Icons.Rounded.PhoneIphone,
                                contentDescription = null,
                                tint = Color(0xFF9CA3AF),
                                modifier = Modifier.size(28.dp)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                if (paused) stringResource(R.string.connection_paused) else when (val state = connectionState) {
                                    is ConnectionState.Error -> state.message
                                    ConnectionState.NotificationsUnavailable -> "Paired · notifications unavailable"
                                    else -> "iPhone not in range"
                                },
                                textAlign = TextAlign.Center,
                                fontSize = 13.sp,
                                color = Color(0xFF9CA3AF)
                            )
                            if (connectionState is ConnectionState.NotificationsUnavailable) {
                                Text(
                                    ConnectionState.NotificationsUnavailable.HELP,
                                    textAlign = TextAlign.Center,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }

                    item {
                        Button(
                            onClick = onReconnect,
                            modifier = Modifier.fillMaxWidth(0.9f)
                        ) {
                            Text(stringResource(if (paused) R.string.resume else R.string.reconnect), fontSize = 12.sp)
                        }
                    }

                    item { Spacer(modifier = Modifier.height(4.dp)) }
                } else {
                    // No bonded device — prompt to pair
                    item {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(16.dp)
                        ) {
                            Icon(
                                Icons.Rounded.PhoneIphone,
                                contentDescription = null,
                                tint = Color(0xFF9CA3AF),
                                modifier = Modifier.size(32.dp)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                "No iPhone paired",
                                fontSize = 14.sp,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                "Pair your iPhone to start receiving notifications",
                                fontSize = 11.sp,
                                color = Color(0xFF9CA3AF),
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                // Always show Pair New Device button
                item {
                    Button(
                        onClick = onPairNewDevice,
                        modifier = Modifier.fillMaxWidth(0.9f),
                        colors = if (hasSavedIPhone)
                            ButtonDefaults.buttonColors(containerColor = Color(0xFF374151))
                        else ButtonDefaults.buttonColors()
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Rounded.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.pair_iphone), fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        if (hasSavedIPhone) {
            if (!paused) item {
                Button(
                    onClick = viewModel::disconnect,
                    modifier = Modifier.fillMaxWidth(0.9f),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                ) {
                    Text(stringResource(R.string.pause), fontSize = 12.sp, color = Color.White)
                }
            }
            if (confirmForget) item {
                Text(stringResource(R.string.forget_iphone_help), textAlign = TextAlign.Center)
            }
            item {
                Button(onClick = {
                    if (confirmForget) viewModel.forget()
                    confirmForget = !confirmForget
                }) {
                    Text(stringResource(if (confirmForget) R.string.confirm_forget else R.string.forget_iphone))
                }
            }
            if (confirmForget) item {
                Button(onClick = { confirmForget = false }) { Text(stringResource(R.string.cancel)) }
            }
        }
        item {
            Button(onClick = { context.startActivity(android.content.Intent(context, BridgeSettingsActivity::class.java)) }) {
                Text(stringResource(R.string.settings))
            }
        }
        item {
            Button(onClick = { context.startActivity(PhoneFeaturesActivity.intent(context)) }) {
                Text("iPhone features")
            }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
fun PairNewDeviceScreen(
    viewModel: MainViewModel,
    onDismiss: () -> Unit,
    onPairWithoutApp: () -> Unit
) {
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val pairingState by viewModel.pairingState.collectAsStateWithLifecycle()
    val isScanning by viewModel.isScanning.collectAsStateWithLifecycle()
    val scanStatus by viewModel.scanStatus.collectAsStateWithLifecycle()

    BackHandler {
        viewModel.cancelPairing()
        onDismiss()
    }

    LaunchedEffect(connectionState) {
        if (connectionState is ConnectionState.Connected) onDismiss()
    }

    ScalingLazyColumn(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            ListHeader {
                Text(stringResource(R.string.pair_iphone))
            }
        }

        // Instructions
        item {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text(
                    stringResource(R.string.pair_intro),
                    textAlign = TextAlign.Center,
                    fontSize = 12.sp,
                    color = Color(0xFF9CA3AF)
                )
            }
        }

        when (val pairing = pairingState) {
            is PairingState.Waiting -> item {
                var secondsLeft by remember(pairing) { mutableStateOf(0L) }
                LaunchedEffect(pairing) {
                    do {
                        secondsLeft = ((pairing.expiresAt - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0)
                        if (secondsLeft > 0) delay(1000)
                    } while (secondsLeft > 0)
                }
                Text(stringResource(R.string.pair_waiting, pairing.watchName, secondsLeft), textAlign = TextAlign.Center)
            }
            is PairingState.Confirm -> {
                item {
                    Text(
                        stringResource(R.string.pair_confirm_device, pairing.deviceName ?: stringResource(R.string.pair_unknown_device)),
                        textAlign = TextAlign.Center
                    )
                }
                item {
                    Button(onClick = viewModel::confirmPairing) { Text(stringResource(R.string.pair_confirm)) }
                }
            }
            is PairingState.Failed -> item {
                Text(stringResource(pairing.message), textAlign = TextAlign.Center)
            }
            else -> Unit
        }

        // Scanning state
        when (connectionState) {
            is ConnectionState.Connecting -> {
                item {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(16.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            "Connecting to ${(connectionState as ConnectionState.Connecting).deviceName ?: "iPhone"}…",
                            textAlign = TextAlign.Center,
                            fontSize = 13.sp
                        )
                    }
                }
            }

            is ConnectionState.Bonding -> {
                item {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(16.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.pair_notification_permission),
                            textAlign = TextAlign.Center,
                            fontSize = 13.sp
                        )
                    }
                }
            }

            else -> {
                // No companion app: the watch advertises and the iPhone pairs from Settings
                if (!isScanning && (pairingState is PairingState.Idle || pairingState is PairingState.Failed)) {
                    item {
                        Button(
                            onClick = onPairWithoutApp,
                            modifier = Modifier.fillMaxWidth(0.9f)
                        ) {
                            Text(stringResource(R.string.pair_without_app), fontSize = 12.sp)
                        }
                    }
                }

                if (BuildConfig.LEGACY_COMPANION && !isScanning &&
                    (pairingState is PairingState.Idle || pairingState is PairingState.Failed)
                ) {
                    item {
                        Button(onClick = viewModel::scanAndConnect, modifier = Modifier.fillMaxWidth(0.9f)) {
                            Text("Scan for iOS companion", fontSize = 12.sp)
                        }
                    }
                }

                // Scan status
                if (isScanning || scanStatus.isNotEmpty()) {
                    item {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(8.dp)
                        ) {
                            if (isScanning) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp))
                                Spacer(modifier = Modifier.height(4.dp))
                            }
                            if (scanStatus.isNotEmpty()) {
                                Text(
                                    scanStatus,
                                    textAlign = TextAlign.Center,
                                    fontSize = 11.sp,
                                    color = Color(0xFF9CA3AF)
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            Text(stringResource(R.string.pair_fallback), textAlign = TextAlign.Center, fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 12.dp))
        }

        item { Spacer(modifier = Modifier.height(8.dp)) }

        // Back button
        item {
            Button(
                onClick = {
                    viewModel.cancelPairing()
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth(0.9f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF374151)
                )
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    val active = isScanning || pairingState is PairingState.Waiting ||
                        pairingState is PairingState.Confirm || pairingState is PairingState.Connecting
                    Text(stringResource(if (active) R.string.cancel else R.string.pair_back), fontSize = 12.sp)
                }
            }
        }
    }
}
