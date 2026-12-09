package com.wearos.ancsbridge.ui

import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.text.format.DateFormat
import android.util.AtomicFile
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.Text
import com.wearos.ancsbridge.R
import com.wearos.ancsbridge.ancs.AncsService
import com.wearos.ancsbridge.ancs.BridgeDiagnostics
import com.wearos.ancsbridge.ancs.NotificationPreferences
import com.wearos.ancsbridge.ui.theme.AncsBridgeTheme
import java.io.IOException
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BridgeSettingsActivity : ComponentActivity() {
    private var revision by mutableIntStateOf(0)
    private var exporting = false
    private fun exportDiagnostics() {
        if (exporting) return
        exporting = true
        val report = BridgeDiagnostics.state.value.report()
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                try {
                    val documents = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: return@withContext false
                    val directory = File(documents, "WearBridgeLogs")
                    if (!directory.isDirectory && !directory.mkdirs()) return@withContext false
                    val file = AtomicFile(File(directory, "wearbridge-diagnostics.txt"))
                    val stream = file.startWrite()
                    try {
                        stream.write(report.encodeToByteArray())
                        file.finishWrite(stream)
                    } catch (error: IOException) {
                        file.failWrite(stream)
                        throw error
                    }
                    true
                } catch (_: IOException) {
                    false
                } catch (_: SecurityException) {
                    false
                }
            }
            exporting = false
            Toast.makeText(this@BridgeSettingsActivity, if (saved) R.string.diagnostics_saved else R.string.diagnostics_failed,
                Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AncsBridgeTheme { Screen() } }
    }

    @Composable
    private fun Screen() {
        val apps by NotificationPreferences.apps.collectAsStateWithLifecycle()
        val history by NotificationPreferences.history.collectAsStateWithLifecycle()
        val diagnostics by BridgeDiagnostics.state.collectAsStateWithLifecycle()
        val flags = listOf(NotificationPreferences.ENABLED to R.string.mirror_notifications,
            NotificationPreferences.PREVIEWS to R.string.show_previews, NotificationPreferences.MEDIA to R.string.iphone_media,
            NotificationPreferences.HISTORY to R.string.notification_history)
        val categories = listOf(NotificationPreferences.CALLS to R.string.category_calls, NotificationPreferences.SOCIAL to R.string.category_social,
            NotificationPreferences.EMAIL to R.string.category_email, NotificationPreferences.SCHEDULE to R.string.category_schedule,
            NotificationPreferences.OTHER to R.string.category_other)
        ScalingLazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item { ListHeader { Text(stringResource(R.string.settings)) } }
            items(flags) { (key, label) -> FlagButton(key, label) }
            item { ListHeader { Text(stringResource(R.string.diagnostics)) } }
            item { SettingButton(stringResource(R.string.export_diagnostics), ::exportDiagnostics) }
            item { Text(diagnostics.report()) }
            item { ListHeader { Text(stringResource(R.string.notification_categories)) } }
            items(categories) { (key, label) -> FlagButton(key, label) }
            item { ListHeader { Text(stringResource(R.string.per_app_rules)) } }
            item { Text(stringResource(R.string.per_app_help)) }
            items((apps.keys + NotificationPreferences.configuredApps(this@BridgeSettingsActivity)).sortedBy { apps[it] ?: it }) { app ->
                androidx.compose.runtime.key(revision) {
                    val rule = NotificationPreferences.rule(this@BridgeSettingsActivity, app)
                    val label = when (rule) {
                        NotificationPreferences.Rule.DEFAULT -> R.string.rule_default
                        NotificationPreferences.Rule.SILENT -> R.string.rule_silent
                        NotificationPreferences.Rule.VIBRATE -> R.string.rule_vibrate
                        NotificationPreferences.Rule.PRIVATE -> R.string.rule_private
                        NotificationPreferences.Rule.OFF -> R.string.setting_off
                    }
                    SettingButton(stringResource(R.string.setting_state, apps[app] ?: app, stringResource(label))) {
                        NotificationPreferences.setRule(this@BridgeSettingsActivity, app,
                            NotificationPreferences.Rule.entries[(rule.ordinal + 1) % NotificationPreferences.Rule.entries.size])
                        changed(clearNotifications = true, app = app)
                    }
                }
            }
            if (history.isNotEmpty()) {
                item { ListHeader { Text(stringResource(R.string.notification_history)) } }
                item { SettingButton(stringResource(R.string.clear_history), NotificationPreferences::clearHistory) }
                items(history, key = { it.uid }) { entry ->
                    Text(stringResource(R.string.setting_state, entry.app, DateFormat.getTimeFormat(this@BridgeSettingsActivity).format(entry.time)))
                }
            }
        }
    }

    @Composable
    private fun FlagButton(key: String, label: Int) {
        androidx.compose.runtime.key(revision) {
            val enabled = NotificationPreferences.flag(this, key)
            SettingButton(stringResource(R.string.setting_state, stringResource(label), stringResource(if (enabled) R.string.setting_on else R.string.setting_off))) {
                NotificationPreferences.setFlag(this, key, !enabled)
                if (key == NotificationPreferences.HISTORY) revision++ else changed(clearNotifications = key != NotificationPreferences.MEDIA)
            }
        }
    }

    private fun changed(clearNotifications: Boolean, app: String? = null) {
        revision++
        if (AncsService.canStart(this)) {
            startForegroundService(Intent(this, AncsService::class.java)
                .setAction(AncsService.ACTION_NOTIFICATION_SETTINGS)
                .putExtra(AncsService.EXTRA_CLEAR_NOTIFICATION_SETTINGS, clearNotifications)
                .putExtra(AncsService.EXTRA_CHANGED_APP_RULE, app))
        }
    }

    @Composable
    private fun SettingButton(label: String, onClick: () -> Unit) {
        Button(onClick = onClick, modifier = Modifier.fillMaxWidth()) { Text(label) }
    }
}
