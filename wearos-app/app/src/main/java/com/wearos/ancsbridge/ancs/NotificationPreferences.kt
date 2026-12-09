package com.wearos.ancsbridge.ancs

import android.content.Context
import com.wearos.ancsbridge.ble.AncsConstants
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal object NotificationPreferences {
    enum class Rule { DEFAULT, SILENT, VIBRATE, PRIVATE, OFF }

    private fun prefs(context: Context) = context.getSharedPreferences("notification_rules", Context.MODE_PRIVATE)

    const val ENABLED = "enabled"
    const val PREVIEWS = "previews"
    const val MEDIA = "media"
    const val HISTORY = "history"
    const val CALLS = "category_calls"
    const val SOCIAL = "category_social"
    const val EMAIL = "category_email"
    const val SCHEDULE = "category_schedule"
    const val OTHER = "category_other"
    private const val APP = "app:"

    fun flag(context: Context, key: String) = prefs(context).getBoolean(key, key != HISTORY)

    fun setFlag(context: Context, key: String, enabled: Boolean) {
        prefs(context).edit().putBoolean(key, enabled).apply()
        if (key == HISTORY && !enabled) clearHistory()
    }

    fun categoryAllowed(context: Context, category: Int): Boolean = flag(context, when (category) {
        AncsConstants.CATEGORY_INCOMING_CALL, AncsConstants.CATEGORY_ACTIVE_CALL,
        AncsConstants.CATEGORY_MISSED_CALL, AncsConstants.CATEGORY_VOICEMAIL -> CALLS
        AncsConstants.CATEGORY_SOCIAL -> SOCIAL
        AncsConstants.CATEGORY_EMAIL -> EMAIL
        AncsConstants.CATEGORY_SCHEDULE -> SCHEDULE
        else -> OTHER
    })

    fun rule(context: Context, app: String): Rule {
        val stored = prefs(context).getString("$APP$app", null)
        return Rule.entries.firstOrNull { it.name == stored } ?: Rule.DEFAULT
    }

    fun setRule(context: Context, app: String, rule: Rule) {
        val editor = prefs(context).edit()
        if (rule == Rule.DEFAULT) editor.remove("$APP$app") else editor.putString("$APP$app", rule.name)
        editor.apply()
    }

    fun configuredApps(context: Context) = prefs(context).all.keys.filter { it.startsWith(APP) }.map { it.removePrefix(APP) }

    private val _apps = MutableStateFlow<Map<String, String>>(emptyMap())
    val apps = _apps.asStateFlow()

    fun observeApp(app: String, label: String) {
        if (AppAttributesAssembler.validIdentifier(app)) {
            _apps.update { current -> (current + (app to label)).entries.toList().takeLast(100).associate { it.toPair() } }
        }
    }

    data class HistoryEntry(val uid: Long, val app: String, val time: Long)
    private val _history = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val history = _history.asStateFlow()
    fun recordHistory(entry: HistoryEntry) = _history.update { entries ->
        (listOf(entry) + entries.filter { it.uid != entry.uid }).take(100)
    }
    fun clearHistory() { _history.value = emptyList() }
    fun clearPeer() {
        clearHistory()
        _apps.value = emptyMap()
    }
}
