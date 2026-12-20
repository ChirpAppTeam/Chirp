package cn.youzifeile.chirp.ui

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.core.content.edit
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.LogEvent
import cn.youzifeile.chirp.data.LocalStorage
import java.util.Locale

internal object AppLanguage {
    fun displayContext(base: Context): Context {
        val locales = base.getSystemService(LocaleManager::class.java).applicationLocales
        return if (!locales.isEmpty && locales[0] != base.resources.configuration.locales[0]) {
            base.createConfigurationContext(Configuration().apply { setLocales(locales) })
        } else base
    }

    fun initialize(context: Context) {
        val prefs = context.getSharedPreferences(LocalStorage.LANGUAGE, Context.MODE_PRIVATE)
        if (prefs.contains("initialized")) return
        val info = context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
        prefs.edit { putBoolean("initialized", true) }
        if (selected(context).isEmpty() && info.firstInstallTime == info.lastUpdateTime) {
            context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("zh-CN")
        }
    }

    fun selected(context: Context): String =
        context.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags()

    // Android can report a regional preference such as en-GB or zh-Hans-SG.
    // Match it for display without rewriting the user's ordered locale list.
    fun option(tags: String): String {
        val locales = LocaleList.forLanguageTags(tags)
        if (locales.isEmpty) return ""
        for (i in 0 until locales.size()) {
            val locale = locales[i]
            if (LocaleList.matchesLanguageAndScript(Locale.SIMPLIFIED_CHINESE, locale)) return "zh-CN"
            if (LocaleList.matchesLanguageAndScript(Locale.ENGLISH, locale)) return "en"
        }
        return "en"
    }

    fun choose(activity: ComponentActivity, tag: String) {
        if (selected(activity) == tag) return
        LogEvent.changeLanguage.record()
        activity.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(tag)
    }
}

@Composable
internal fun LanguageSetting(activity: ComponentActivity) {
    var open by remember { mutableStateOf(false) }
    val current = AppLanguage.option(AppLanguage.selected(activity))
    val choices = listOf("" to stringResource(R.string.language_system), "zh-CN" to "简体中文", "en" to "English")
    SettingRow(R.drawable.ic_language, stringResource(R.string.language),
        supporting = choices.first { it.first == current }.second, onClick = { open = true })
    if (open) ChirpDialog(icon = R.drawable.ic_language, onDismissRequest = { open = false }, title = { Text(stringResource(R.string.language)) },
        text = { Column(Modifier.selectableGroup()) {
            choices.forEach { (tag, label) ->
                RadioSetting(label, current == tag, onSelect = {
                    open = false
                    if (current != tag) AppLanguage.choose(activity, tag)
                })
            }
        } }, confirmButton = { TextButton({ open = false }) { Text(stringResource(R.string.cancel)) } })
}
