package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class AppLocaleTest {
    @Test
    fun parsesSupportedAndFallbackLanguageTags() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag(""))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag("fr-FR"))
        assertEquals(AppLanguage.ZH_CN, AppLanguage.fromTag("zh-CN"))
        assertEquals(AppLanguage.ZH_CN, AppLanguage.fromTag("zh-Hans-CN"))
        assertEquals(AppLanguage.ZH_CN, AppLanguage.fromTag("zh"))
        assertEquals(AppLanguage.EN, AppLanguage.fromTag("en"))
        assertEquals(AppLanguage.EN, AppLanguage.fromTag("en-US"))
    }

    @Test
    fun picksFirstSupportedLocaleFromPlatformLocaleList() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTags(""))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTags("fr-FR"))
        assertEquals(AppLanguage.EN, AppLanguage.fromTags("en-US,zh-Hans-CN"))
        assertEquals(AppLanguage.ZH_CN, AppLanguage.fromTags("fr-FR,zh-Hans-CN"))
    }

    @Test
    fun mapsAppLanguageToJavaLocale() {
        assertNull(AppLocale.localeFor(AppLanguage.SYSTEM))
        assertEquals(Locale.SIMPLIFIED_CHINESE, AppLocale.localeFor(AppLanguage.ZH_CN))
        assertEquals(Locale.ENGLISH, AppLocale.localeFor(AppLanguage.EN))
    }
}
