package com.github.damontecres.wholphin.util

import timber.log.Timber
import java.util.Locale
import java.util.MissingResourceException

/**
 * ISO 639-2/B bibliographic codes that differ from the terminology codes used by [Locale].
 */
private val bibliographicToIso2 =
    mapOf(
        "alb" to "sq",
        "arm" to "hy",
        "baq" to "eu",
        "bur" to "my",
        "chi" to "zh",
        "cze" to "cs",
        "dut" to "nl",
        "fre" to "fr",
        "geo" to "ka",
        "ger" to "de",
        "gre" to "el",
        "ice" to "is",
        "mac" to "mk",
        "mao" to "mi",
        "may" to "ms",
        "per" to "fa",
        "rum" to "ro",
        "slo" to "sk",
        "tib" to "bo",
        "wel" to "cy",
    )

private val iso3ToIso2: Map<String, String> by lazy {
    Locale
        .getISOLanguages()
        .mapNotNull { iso2 ->
            iso3Language(Locale.Builder().setLanguage(iso2).build())?.let { iso3 -> iso3 to iso2 }
        }.toMap()
}

/**
 * True when a media language code is missing or a placeholder such as undetermined.
 */
val String?.isUnknownLanguage: Boolean
    get() =
        this.isNullOrBlank() ||
            this.equals("unknown", true) ||
            this.equals("und", true) ||
            this.equals("undetermined", true) ||
            this.equals("mul", true) ||
            this.equals("zxx", true)

/**
 * Display name for a Jellyfin/media language code, including ISO 639-2 and BCP 47 tags.
 */
fun languageName(code: String?): String =
    if (code == null || code.equals("und", ignoreCase = true)) {
        "Unknown"
    } else {
        try {
            val locale = localeForLanguageCode(code)
            displayLanguageName(locale)
                ?: canonicalLanguageKey(code)
                    ?.takeIf { it.length == 2 }
                    ?.let { displayLanguageName(Locale.forLanguageTag(it)) }
                ?: code
        } catch (ex: Exception) {
            Timber.w(ex, "Error in locale for '$code'")
            code.uppercase()
        }
    }

/**
 * Compare language codes after normalizing ISO 639-1, ISO 639-2, and BCP 47 tags.
 * `spa`, `es`, and `es-419` are treated as the same language.
 */
fun String?.sameLanguage(other: String?): Boolean {
    val left = canonicalLanguageKey(this) ?: return false
    val right = canonicalLanguageKey(other) ?: return false
    return left == right
}

/**
 * Canonical ISO 639-1 key when possible, otherwise the parsed language subtag.
 */
internal fun canonicalLanguageKey(code: String?): String? {
    if (code.isUnknownLanguage) return null
    val language = localeForLanguageCode(code!!).language.lowercase()
    if (language.length == 2) return language
    if (language.length == 3) {
        return bibliographicToIso2[language] ?: iso3ToIso2[language] ?: language
    }
    return language.ifBlank { code.lowercase() }
}

internal fun localeForLanguageCode(code: String): Locale {
    val tag = code.trim().replace('_', '-')
    val locale = Locale.forLanguageTag(tag)
    if (locale.language.isNotBlank()) {
        return locale
    }
    val language = tag.substringBefore('-')
    return Locale.forLanguageTag(language).takeIf { it.language.isNotBlank() } ?: locale
}

private fun displayLanguageName(locale: Locale): String? {
    val display = locale.displayLanguage
    return display.takeIf {
        it.isNotBlank() &&
            !it.equals(locale.language, ignoreCase = true) &&
            !it.equals(locale.toLanguageTag(), ignoreCase = true)
    }
}

private fun iso3Language(locale: Locale): String? =
    try {
        locale.isO3Language.takeIf { it.isNotBlank() }?.lowercase()
    } catch (_: MissingResourceException) {
        null
    }
