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
import androidx.compose.ui.res.stringResource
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
import com.wearos.ancsbridge.BuildConfig
import com.wearos.ancsbridge.R
import com.wearos.ancsbridge.accessory.AccessoryReplyState
import com.wearos.ancsbridge.accessory.ReplyNotification
import com.wearos.ancsbridge.ancs.AncsService
import com.wearos.ancsbridge.ancs.BridgeDiagnostics
import com.wearos.ancsbridge.ui.theme.AncsBridgeTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch

@SuppressLint("MissingPermission")
class PhoneFeaturesActivity : ComponentActivity() {
    private var devices by mutableStateOf<List<BluetoothDevice>>(emptyList())
    private var selectedPhone by mutableStateOf<BluetoothDevice?>(null)
    private var classicCandidate by mutableStateOf<BluetoothDevice?>(null)
    private var view by mutableStateOf(HOME)
    private var status by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var inbox by mutableStateOf<List<MessageRef>>(emptyList())
    private var sms by mutableStateOf<MessageRef?>(null)
    private var appReply by mutableStateOf<ReplyNotification?>(null)
    private var draft by mutableStateOf("")
    private var smsBody by mutableStateOf<String?>(null)
    private var classicOperation: Job? = null
    private var sendingSms = false
    private var pbapConsent by mutableStateOf(false)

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
        if (!BuildConfig.LEGACY_COMPANION && view == REPLIES) view = HOME
        lifecycleScope.launch {
            var generation = PhoneFeatures.generation.value
            PhoneFeatures.generation.collect { current ->
                if (current != generation) {
                    generation = current
                    val changedWhileSending = sendingSms
                    classicOperation?.cancel()
                    inbox = emptyList()
                    clearDraft()
                    selectedPhone = PhoneFeatures.selectedIPhone(this@PhoneFeaturesActivity)
                    status = getString(if (changedWhileSending) R.string.sms_unconfirmed else R.string.classic_peer_changed)
                }
            }
        }
        setContent { AncsBridgeTheme { Screen() } }
    }

    override fun onResume() {
        super.onResume()
        devices = PhoneFeatures.pairedDevices(this)
        val current = PhoneFeatures.selectedIPhone(this)
        if (current != selectedPhone) {
            inbox = emptyList()
            clearDraft()
            selectedPhone = current
        }
    }

    @Composable
    private fun Screen() {
        val observedCalls by IPhoneInCallService.matchedCalls.collectAsStateWithLifecycle()
        val forwarded = if (BuildConfig.LEGACY_COMPANION) {
            AccessoryReplyState.notifications.collectAsStateWithLifecycle().value
        } else emptyList()
        val recipient = sms?.sms?.number ?: appReply?.app
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item { ListHeader { Text(if (recipient != null) "Reply" else "iPhone features") } }
            if (status.isNotBlank()) item { Text(status, textAlign = TextAlign.Center) }
            if (recipient != null) {
                item { Text(if (sms != null) stringResource(R.string.sms_recipient, recipient) else "To $recipient", textAlign = TextAlign.Center) }
                if (sms != null) {
                    item { FeatureButton(stringResource(R.string.sms_read), !busy, ::readSms) }
                    smsBody?.let { body -> item { Text(body) } }
                }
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
                    item {
                        Text(if (observedCalls == 0 || selectedPhone == null) "No selected iPhone call in Telecom"
                        else stringResource(R.string.hfp_observation, observedCalls), textAlign = TextAlign.Center)
                    }
                    item { FeatureButton("Open system call screen", onClick = ::openSystemCallScreen) }
                    item { FeatureButton("Grant Bluetooth call access", enabled = selectedPhone != null, onClick = ::associateIPhone) }
                }
                SMS -> {
                    item { Text(stringResource(R.string.sms_experimental), textAlign = TextAlign.Center) }
                    item { FeatureButton(if (busy) "Reading messages…" else "Refresh SMS inbox", selectedPhone != null && !busy, ::loadInbox) }
                    if (inbox.isEmpty() && !busy) item { Text("Choose a paired iPhone and load its SMS inbox", textAlign = TextAlign.Center) }
                    items(inbox, key = { it.sms.handle }) { ref ->
                        val message = ref.sms
                        val label = listOfNotNull(message.name?.takeIf { it.isNotBlank() }, message.number, message.date).joinToString(" · ")
                        FeatureButton(label, enabled = !busy) { sms = ref; status = "" }
                    }
                }
                PROBES -> {
                    item { Text(stringResource(R.string.classic_probe_help), textAlign = TextAlign.Center) }
                    item { FeatureButton(stringResource(R.string.classic_scan), selectedPhone != null && !busy) { runProbe(false) } }
                    if (!pbapConsent) {
                        item { FeatureButton(stringResource(R.string.pbap_sample), selectedPhone != null && !busy) { pbapConsent = true } }
                    } else {
                        item { Text(stringResource(R.string.pbap_sample_consent), textAlign = TextAlign.Center) }
                        item { FeatureButton(stringResource(R.string.pbap_sample), selectedPhone != null && !busy) { runProbe(true) } }
                    }
                }
                REPLIES -> if (BuildConfig.LEGACY_COMPANION) {
                    item {
                        val linkStatus by AccessoryReplyState.status.collectAsStateWithLifecycle()
                        Text(linkStatus, textAlign = TextAlign.Center)
                    }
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
                    item { FeatureButton("SMS inbox") { show(SMS) } }
                    if (BuildConfig.LEGACY_COMPANION) item { FeatureButton("App replies") { show(REPLIES) } }
                    item { FeatureButton("Paired iPhone") { show(SETUP) } }
                    item { FeatureButton(stringResource(R.string.classic_probes)) { show(PROBES) } }
                }
            }
            if (view == SETUP) {
                val candidate = classicCandidate
                if (candidate == null) {
                    item { Text(stringResource(R.string.choose_classic_iphone), textAlign = TextAlign.Center) }
                    items(devices, key = { it.address }) { device ->
                        val name = device.name ?: stringResource(R.string.pair_unknown_device)
                        val label = if (selectedPhone == device) stringResource(R.string.selected_classic_iphone, name) else name
                        FeatureButton(label) { classicCandidate = device }
                    }
                    item { FeatureButton("Bluetooth settings") { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } }
                } else {
                    item {
                        val name = candidate.name ?: stringResource(R.string.pair_unknown_device)
                        Text(stringResource(R.string.confirm_classic_iphone, name), textAlign = TextAlign.Center)
                    }
                    item { FeatureButton(stringResource(R.string.pair_confirm)) { confirmClassicIPhone(candidate) } }
                    item { FeatureButton(stringResource(R.string.cancel)) { classicCandidate = null } }
                }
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
        classicCandidate = null
        pbapConsent = false
        status = ""
    }

    private fun confirmClassicIPhone(device: BluetoothDevice) {
        classicCandidate = null
        if (!PhoneFeatures.selectIPhone(this, device)) {
            status = getString(R.string.classic_pair_ancs_first)
            return
        }
        selectedPhone = device
        inbox = emptyList()
        clearDraft()
        status = ""
    }

    private fun clearDraft() {
        sms = null
        appReply = null
        draft = ""
        smsBody = null
    }

    private fun readSms() {
        val message = sms ?: return
        val peer = PhoneFeatures.activePeer(this) ?: return
        if (busy || message.peer != peer) return
        busy = true
        classicOperation = lifecycleScope.launch {
            try {
                val body = MapSmsClient(this@PhoneFeaturesActivity, peer).read(message)
                if (sms == message && PhoneFeatures.isCurrent(this@PhoneFeaturesActivity, peer)) smsBody = body
            } catch (error: CancellationException) {
                if (error !is TimeoutCancellationException) throw error
                status = getString(R.string.sms_read_failed)
            } catch (_: Exception) {
                status = getString(R.string.sms_read_failed)
            } finally { busy = false }
        }
    }

    private fun loadInbox() {
        val peer = PhoneFeatures.activePeer(this) ?: return
        if (busy || selectedPhone != peer.device) return
        busy = true
        status = "Reading SMS from iPhone…"
        classicOperation = lifecycleScope.launch {
            try {
                val messages = MapSmsClient(this@PhoneFeaturesActivity, peer).inbox()
                if (!PhoneFeatures.isCurrent(this@PhoneFeaturesActivity, peer)) return@launch
                inbox = messages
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
        val peer = PhoneFeatures.activePeer(this)
        if (busy || text.isBlank()) return
        if (message != null && message.peer != peer) {
            inbox = emptyList()
            clearDraft()
            status = getString(R.string.classic_peer_changed)
            return
        }
        busy = true
        status = "Sending…"
        sendingSms = message != null
        classicOperation = lifecycleScope.launch {
            try {
                if (message != null && peer != null) {
                    val result = MapSmsClient(this@PhoneFeaturesActivity, peer).reply(message, text)
                    status = getString(when (result) {
                        SmsSendResult.ACCEPTED_BY_PHONE -> R.string.sms_accepted
                        SmsSendResult.REJECTED -> R.string.sms_rejected
                        SmsSendResult.NOT_SENT -> R.string.sms_not_sent
                        SmsSendResult.UNCONFIRMED -> R.string.sms_unconfirmed
                    })
                    if (result == SmsSendResult.ACCEPTED_BY_PHONE || result == SmsSendResult.UNCONFIRMED) clearDraft()
                    return@launch
                }
                val accepted = when {
                    BuildConfig.LEGACY_COMPANION && notification != null -> AccessoryReplyState.transport?.send(notification, text)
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
            } finally {
                sendingSms = false
                busy = false
            }
        }
    }

    private fun runProbe(phonebook: Boolean) {
        val peer = PhoneFeatures.activePeer(this) ?: return
        if (busy || selectedPhone != peer.device) return
        pbapConsent = false
        busy = true
        status = getString(R.string.classic_probe_running)
        classicOperation = lifecycleScope.launch {
            try {
                if (phonebook) {
                    val count = PbapClient(this@PhoneFeaturesActivity, peer).sample().size
                    BridgeDiagnostics.pbap("parsed_contacts=$count")
                    status = getString(R.string.pbap_sample_result, count)
                } else {
                    val result = discoverClassicProfiles(this@PhoneFeaturesActivity, peer)
                    if (result == null) {
                        BridgeDiagnostics.classic("no_response")
                        status = getString(R.string.classic_probe_no_response)
                    } else {
                        BridgeDiagnostics.classic("hfp=${result.hfp},pbap=${result.pbap},map=${result.map},a2dp_source=${result.a2dpSource}")
                        status = getString(R.string.classic_probe_result, yesNo(result.hfp), yesNo(result.pbap), yesNo(result.map))
                    }
                }
            } catch (error: CancellationException) {
                if (error !is TimeoutCancellationException) throw error
                BridgeDiagnostics.pbap("timeout")
                status = getString(R.string.classic_probe_no_response)
            } catch (error: Exception) {
                val reason = if (error is ObexSession.Rejected) "rejected_${error.code}" else "transport_unavailable"
                if (phonebook) BridgeDiagnostics.pbap(reason) else BridgeDiagnostics.classic(reason)
                status = getString(R.string.classic_probe_unavailable)
            } finally { busy = false }
        }
    }

    private fun yesNo(value: Boolean) = getString(if (value) R.string.setting_on else R.string.setting_off)

    private fun associateIPhone() {
        val phone = selectedPhone ?: return
        if (PhoneFeatures.selectedIPhone(this) != phone) return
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
        if (!BuildConfig.LEGACY_COMPANION) return
        startForegroundService(Intent(this, AncsService::class.java).setAction(AncsService.ACTION_ACCESSORY_REPLIES)
            .putExtra(AncsService.EXTRA_ACCESSORY_ENABLED, enabled))
    }

    companion object {
        private const val EXTRA_VIEW = "view"
        private const val HOME = "home"
        private const val SETUP = "setup"
        private const val PROBES = "probes"
        internal const val CALLS = "calls"
        internal const val SMS = "sms"
        private const val REPLIES = "replies"

        internal fun intent(context: Context, view: String = HOME) = Intent(context, PhoneFeaturesActivity::class.java)
            .putExtra(EXTRA_VIEW, view)
    }
}
