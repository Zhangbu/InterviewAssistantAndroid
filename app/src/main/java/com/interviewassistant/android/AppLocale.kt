package com.interviewassistant.android

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

internal enum class AppLanguage(val tag: String) {
    SYSTEM(""),
    ZH_CN("zh-CN"),
    EN("en");

    companion object {
        fun fromTag(tag: String?): AppLanguage = when (tag?.trim()?.lowercase(Locale.ROOT)) {
            "zh", "zh-cn", "zh-hans", "zh-hans-cn" -> ZH_CN
            "en", "en-us", "en-gb" -> EN
            else -> SYSTEM
        }

        fun fromTags(tags: String?): AppLanguage = tags.orEmpty()
            .split(',')
            .asSequence()
            .map(::fromTag)
            .firstOrNull { it != SYSTEM }
            ?: SYSTEM
    }
}

internal object AppLocale {
    private const val PREFS_NAME = "app_locale"
    private const val KEY_LANGUAGE = "ui_language"

    fun load(context: Context): AppLanguage {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val locales = context.getSystemService(LocaleManager::class.java).applicationLocales
            return AppLanguage.fromTags(locales.toLanguageTags())
        }
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE, null)
        return AppLanguage.fromTag(raw)
    }

    fun save(context: Context, language: AppLanguage) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java).applicationLocales =
                LocaleList.forLanguageTags(language.tag)
            return
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE, language.tag)
            .apply()
    }

    fun wrap(base: Context): Context {
        val language = load(base)
        val locale = localeFor(language) ?: return base
        val config = Configuration(base.resources.configuration)
        config.setLocales(LocaleList(locale))
        return base.createConfigurationContext(config)
    }

    internal fun localeFor(language: AppLanguage): Locale? = when (language) {
        AppLanguage.SYSTEM -> null
        AppLanguage.ZH_CN -> Locale.SIMPLIFIED_CHINESE
        AppLanguage.EN -> Locale.ENGLISH
    }
}
