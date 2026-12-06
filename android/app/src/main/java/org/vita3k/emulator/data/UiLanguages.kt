package org.vita3k.emulator.data

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Resources
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

data class UiLanguageOption(
    val tag: String,
    val label: String
)

object UiLanguages {
    private const val PREFS_NAME = "vita3k_frontend"
    private const val PREF_UI_LANGUAGE = "ui_language"

    var revision by mutableStateOf(0)
        private set

    val options: List<UiLanguageOption> = listOf(
        UiLanguageOption("", ""), // The system option uses a translated string resource.
        UiLanguageOption("en", "English"),
        UiLanguageOption("ja", "日本語"),
        UiLanguageOption("zh-Hans", "简体中文"),
        UiLanguageOption("zh-Hant", "繁體中文"),
        UiLanguageOption("ko", "한국어"),
        UiLanguageOption("it", "Italiano"),
        UiLanguageOption("de", "Deutsch"),
        UiLanguageOption("fr", "Français"),
        UiLanguageOption("pt", "Português"),
        UiLanguageOption("es", "Español")
    )

    fun currentTag(context: Context): String {
        val tag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android persists this value and also exposes it in system app settings.
            context.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags()
        } else {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_UI_LANGUAGE, "") ?: ""
        }
        val locale = LocaleListCompat.forLanguageTags(tag)[0] ?: return ""
        return when (locale.language) {
            "zh" -> if (locale.script == "Hant" || locale.country in listOf("TW", "HK", "MO")) "zh-Hant" else "zh-Hans"
            else -> options.firstOrNull { it.tag == locale.language }?.tag ?: ""
        }
    }

    fun applyStored(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            apply(currentTag(context))
        }
    }

    fun applyAndPersist(context: Context, tag: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_UI_LANGUAGE, tag)
            .apply()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(tag)
        } else {
            apply(tag)
        }
        revision++
    }

    // SDLActivity is not an AppCompatActivity, so it needs the same locale explicitly.
    fun localizedContext(context: Context): Context {
        val tag = currentTag(context)
        val locales = if (tag.isNotBlank()) {
            LocaleList.forLanguageTags(tag)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java).systemLocales
        } else {
            Resources.getSystem().configuration.locales
        }
        val configuration = Configuration(context.resources.configuration)
        configuration.setLocales(locales)
        val localized = context.createConfigurationContext(configuration)
        // Keep the host Activity in the wrapper chain for navigation, pickers, and IME.
        return object : ContextWrapper(context) {
            override fun getResources(): Resources = localized.resources
            override fun getAssets(): AssetManager = localized.assets
        }
    }

    fun apply(tag: String) {
        val locales = if (tag.isBlank()) {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(tag)
        }
        AppCompatDelegate.setApplicationLocales(locales)
    }
}

/** Finds the host even when Compose is using a context with localized resources. */
tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}
