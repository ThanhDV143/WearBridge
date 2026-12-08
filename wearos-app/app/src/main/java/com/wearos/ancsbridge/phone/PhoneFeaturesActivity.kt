package com.wearos.ancsbridge.phone

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.telecom.Call
import android.telecom.TelecomManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.wearos.ancsbridge.accessory.AccessoryReplyState
import com.wearos.ancsbridge.accessory.ReplyNotification
import com.wearos.ancsbridge.ancs.AncsService
import com.wearos.ancsbridge.ui.theme.AncsBridgeTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch

@SuppressLint("MissingPermission")
class PhoneFeaturesActivity : ComponentActivity() {
    private var devices by mutableStateOf<List<BluetoothDevice>>(emptyList())
    private var selectedPhone by mutableStateOf<BluetoothDevice?>(null)
    private var view by mutableStateOf(HOME)
    private var status by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var inbox by mutableStateOf<List<MapSms>>(emptyList())
    private var sms by mutableStateOf<MapSms?>(null)
    private var appReply by mutableStateOf<ReplyNotification?>(null)
    private var draft by mutableStateOf("")

    private val associationLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        status = if (it.resultCode == RESULT_OK) "Bluetooth call access requested" else "Bluetooth call setup cancelled"
    }

    private val advertisePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) setReplyService(true) else status = "Bluetooth advertising permission is required"
    }

    private val phonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openSystemCallScreen() else status = "Phone state permission is required to open the system call screen"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        view = intent.getStringExtra(EXTRA_VIEW) ?: HOME
        setContent { AncsBridgeTheme { Screen() } }
    }

    override fun onResume() {
        super.onResume()
        devices = PhoneFeatures.pairedDevices(this)
        selectedPhone = PhoneFeatures.selectedIPhone(this)
        if (view == SMS && selectedPhone != null && inbox.isEmpty() && !busy) loadInbox()
    }

    @Composable
    private fun Screen() {
        val calls by IPhoneInCallService.iphoneCalls.collectAsStateWithLifecycle()
        val forwarded by AccessoryReplyState.notifications.collectAsStateWithLifecycle()
        val linkStatus by AccessoryReplyState.status.collectAsStateWithLifecycle()
        val recipient = sms?.number ?: appReply?.app
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item { ListHeader { Text(if (recipient != null) "Reply" else "iPhone features") } }
            if (status.isNotBlank()) item { Text(status, textAlign = TextAlign.Center) }
            if (recipient != null) {
                item { Text("To $recipient", textAlign = TextAlign.Center) }
                item {
                    BasicTextField(
                        value = draft,
                        onValueChange = { if (it.length <= 1000) draft = it },
                        enabled = !busy,
                        textStyle = TextStyle(color = MaterialTheme.colorScheme.onBackground),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth().padding(8.dp),
                        decorationBox = { field ->
                            if (draft.isEmpty()) Text("Type a reply")
                            field()
                        }
                    )
                }
                item { FeatureButton("Send", enabled = draft.isNotBlank() && !busy, onClick = ::sendReply) }
                item { FeatureButton("Back", enabled = !busy, onClick = ::clearDraft) }
                return@ScalingLazyColumn
            }

            when (view) {
                CALLS -> {
                    if (calls.isEmpty()) item { Text("No selected iPhone call in Telecom", textAlign = TextAlign.Center) }
                    items(calls) { remote ->
                        Text(remote.caller ?: "iPhone call", maxLines = 2, textAlign = TextAlign.Center)
                        if (remote.state == Call.STATE_RINGING) {
                            FeatureButton("Answer on watch") { IPhoneInCallService.answer(this@PhoneFeaturesActivity, remote) }
                        }
                        FeatureButton(if (remote.state == Call.STATE_RINGING) "Decline iPhone call" else "End iPhone call") {
                            IPhoneInCallService.end(this@PhoneFeaturesActivity, remote)
                        }
                    }
                    item { FeatureButton("Open system call screen", onClick = ::openSystemCallScreen) }
                    item { FeatureButton("Grant Bluetooth call access", enabled = selectedPhone != null, onClick = ::associateIPhone) }
                }
                SMS -> {
                    item { FeatureButton(if (busy) "Reading messages…" else "Refresh SMS inbox", selectedPhone != null && !busy, ::loadInbox) }
                    if (inbox.isEmpty() && !busy) item { Text("Choose a paired iPhone and load its SMS inbox", textAlign = TextAlign.Center) }
                    items(inbox, key = { it.handle }) { message ->
                        val label = listOfNotNull(message.name?.takeIf { it.isNotBlank() }, message.number, message.date).joinToString(" · ")
                        FeatureButton(label) { sms = message; status = "" }
                    }
                }
                REPLIES -> {
                    item { Text(linkStatus, textAlign = TextAlign.Center) }
                    item {
                        FeatureButton(if (AccessoryReplyState.transport == null) "Enable app replies" else "Turn off app replies") {
                            if (AccessoryReplyState.transport != null) setReplyService(false)
                            else if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED) {
                                setReplyService(true)
                            } else advertisePermission.launch(Manifest.permission.BLUETOOTH_ADVERTISE)
                        }
                    }
                    items(forwarded, key = { "${it.session}/${it.source}/${it.id}" }) { notification ->
                        val summary = listOf(notification.app, notification.title, notification.body).filter { it.isNotBlank() }.joinToString(" · ")
                        FeatureButton(summary) { appReply = notification; status = "" }
                    }
                }
                HOME -> {
                    item { FeatureButton("Bluetooth calls") { show(CALLS) } }
                    item { FeatureButton("SMS inbox") { show(SMS); if (selectedPhone != null) loadInbox() } }
                    item { FeatureButton("App replies") { show(REPLIES) } }
                    item { FeatureButton("Paired iPhone") { show(SETUP) } }
                }
            }
            if (view == SETUP) {
                item { Text("Choose the iPhone you paired in Bluetooth Settings", textAlign = TextAlign.Center) }
                items(devices, key = { it.address }) { device ->
                    FeatureButton((device.name ?: "Bluetooth device") + if (selectedPhone == device) " (selected)" else "") {
                        PhoneFeatures.selectIPhone(this@PhoneFeaturesActivity, device)
                        selectedPhone = device
                        inbox = emptyList()
                        status = "Bluetooth device selected"
                    }
                }
                item { FeatureButton("Bluetooth settings") { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } }
            }
            if (view != HOME) item { FeatureButton("Back", enabled = !busy) { show(HOME) } }
        }
    }

    @Composable
    private fun FeatureButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
        Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth(0.92f)) {
            Text(label, maxLines = 3)
        }
    }

    private fun show(section: String) {
        view = section
        status = ""
    }

    private fun clearDraft() {
        sms = null
        appReply = null
        draft = ""
    }

    private fun loadInbox() {
        val phone = selectedPhone ?: return
        if (busy) return
        busy = true
        status = "Reading SMS from iPhone…"
        lifecycleScope.launch {
            try {
                inbox = MapSmsClient(phone).inbox()
                status = if (inbox.isEmpty()) "No SMS with a reply number" else "Select a message sender"
            } catch (error: CancellationException) {
                if (error !is TimeoutCancellationException) throw error
                status = "iPhone SMS connection timed out"
            } catch (_: Exception) {
                status = "iPhone SMS inbox unavailable. Check Bluetooth message sharing."
            } finally { busy = false }
        }
    }

    private fun sendReply() {
        val text = draft.trim()
        val message = sms
        val notification = appReply
        val phone = selectedPhone
        if (busy || text.isBlank()) return
        busy = true
        status = "Sending…"
        lifecycleScope.launch {
            try {
                val accepted = when {
                    message != null && phone != null -> {
                        MapSmsClient(phone).reply(message, text)
                        true
                    }
                    notification != null -> AccessoryReplyState.transport?.send(notification, text)
                    else -> false
                }
                status = when (accepted) {
                    true -> "Accepted by iPhone"
                    false -> "iPhone did not accept the reply"
                    null -> "Reply unconfirmed. Check iPhone before retrying."
                }
                if (accepted == true) clearDraft()
            } catch (error: CancellationException) {
                if (error !is TimeoutCancellationException) throw error
                status = "Reply unconfirmed. Check iPhone before retrying."
            } catch (_: Exception) {
                status = "Reply unconfirmed. Check iPhone before retrying."
            } finally { busy = false }
        }
    }

    private fun associateIPhone() {
        val phone = selectedPhone ?: return
        val manager = getSystemService(CompanionDeviceManager::class.java) ?: return
        val request = AssociationRequest.Builder().setSingleDevice(true)
            .setDeviceProfile(AssociationRequest.DEVICE_PROFILE_WATCH)
            .addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(phone.address).build()).build()
        try {
            manager.associate(request, mainExecutor, object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) {
                    associationLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
                }
                override fun onAssociationCreated(associationInfo: AssociationInfo) { status = "iPhone linked for Bluetooth calls" }
                override fun onFailure(error: CharSequence?) { status = "Could not link Bluetooth calls" }
            })
        } catch (_: RuntimeException) {
            status = "Bluetooth call setup is unavailable on this watch"
        }
    }

    private fun openSystemCallScreen() {
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            phonePermission.launch(Manifest.permission.READ_PHONE_STATE)
            return
        }
        val telecom = getSystemService(TelecomManager::class.java)
        if (telecom?.isInManagedCall == true) telecom.showInCallScreen(false)
        else status = "No ongoing system call"
    }

    private fun setReplyService(enabled: Boolean) {
        startForegroundService(Intent(this, AncsService::class.java).setAction(AncsService.ACTION_ACCESSORY_REPLIES)
            .putExtra(AncsService.EXTRA_ACCESSORY_ENABLED, enabled))
    }

    companion object {
        private const val EXTRA_VIEW = "view"
        private const val HOME = "home"
        private const val SETUP = "setup"
        internal const val CALLS = "calls"
        internal const val SMS = "sms"
        private const val REPLIES = "replies"

        internal fun intent(context: Context, view: String = HOME) = Intent(context, PhoneFeaturesActivity::class.java)
            .putExtra(EXTRA_VIEW, view)
    }
}
