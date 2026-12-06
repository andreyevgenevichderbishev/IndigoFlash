package com.example.indigoflash

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import java.util.Locale

private val Configuration.primaryLocale: Locale
    get() = locales[0] ?: Locale.ENGLISH

internal val Resources.displayLanguage: String
    get() = if (configuration.primaryLocale.language == "ru") "ru" else "en"

internal fun Context.indigoLocalized(): Context {
    val current = resources.configuration
    // App resources can move a supported secondary locale to the front.
    val primary = Resources.getSystem().configuration.primaryLocale
    val locale = if (primary.language == "ru" || primary.language == "en") primary else Locale.ENGLISH
    return createConfigurationContext(Configuration(current).apply { setLocale(locale) })
}
