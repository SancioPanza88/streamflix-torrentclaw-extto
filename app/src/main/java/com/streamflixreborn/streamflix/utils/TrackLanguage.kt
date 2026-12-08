package com.streamflixreborn.streamflix.utils

import java.util.Locale

/**
 * Turns the free-text labels that providers give to audio and subtitle tracks
 * ("English", "eng", "en-US", "Italiano", "Spanish (Latin America)", "ENG - Forced", ...)
 * into one ISO 639-1 code, so a language chosen once can be found again on any server.
 */
object TrackLanguage {

    private val UNDETERMINED = setOf("und", "mul", "mis", "zxx", "qaa")

    // Display names of every language in these locales: English, the language itself,
    // and the languages the app is translated into.
    private val NAME_LOCALES = listOf("it", "es", "fr", "de", "pl", "ar").map { Locale(it) }

    // Names and codes that Locale does not produce but that providers use.
    private val ALIASES = mapOf(
        "latino" to "es",
        "latin american" to "es",
        "latin america" to "es",
        "castellano" to "es",
        "castilian" to "es",
        "brazilian" to "pt",
        "brasileiro" to "pt",
        "farsi" to "fa",
        "flemish" to "nl",
        "mandarin" to "zh",
        "cantonese" to "zh",
        "filipino" to "tl",
        // ISO 639-2/B codes, used by some containers instead of the 639-2/T ones.
        "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my", "chi" to "zh",
        "cze" to "cs", "dut" to "nl", "fre" to "fr", "geo" to "ka", "ger" to "de",
        "gre" to "el", "ice" to "is", "mac" to "mk", "mao" to "mi", "may" to "ms",
        "per" to "fa", "rum" to "ro", "slo" to "sk", "tib" to "bo", "wel" to "cy",
        // Legacy 639-1 codes still returned by older Java/Android versions.
        "iw" to "he", "in" to "id", "ji" to "yi",
    )

    private val codes: Map<String, String> by lazy {
        buildMap {
            putAll(ALIASES)
            for (iso1 in Locale.getISOLanguages()) {
                val code = ALIASES[iso1] ?: iso1
                putFirst(iso1, code)
                runCatching { Locale(iso1).isO3Language }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { putFirst(it, code) }
            }
        }
    }

    private val names: Map<String, String> by lazy {
        buildMap {
            putAll(ALIASES.filterKeys { it.length > 3 })
            val iso1Codes = Locale.getISOLanguages().map { ALIASES[it] ?: it }.distinct()
            val displayLocales = listOf(Locale.ENGLISH, null) + NAME_LOCALES
            for (displayLocale in displayLocales) {
                for (code in iso1Codes) {
                    val locale = Locale(code)
                    val name = locale.getDisplayLanguage(displayLocale ?: locale).lowercase()
                    if (name.length > 3 && name != code) putFirst(name, code)
                }
            }
        }
    }

    /**
     * Returns the ISO 639-1 code (or 639-2 when the language has no 639-1 code) of the language
     * named in [text], or null when no language can be recognised.
     */
    fun codeOf(text: String?): String? {
        val normalized = text?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null

        // A bare code, optionally with a region: "en", "eng", "pt-BR", "en_US".
        Regex("^([a-z]{2,3})(?:[-_][a-z0-9]+)*$").find(normalized)?.let { match ->
            return codes[match.groupValues[1]]?.takeUnless { it in UNDETERMINED }
        }

        names[normalized]?.let { return it }

        val words = normalized.split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
        for ((index, word) in words.withIndex()) {
            val code = when {
                word.length > 3 -> words.getOrNull(index + 1)?.let { names["$word $it"] }
                    ?: names[word]
                word.length == 3 -> codes[word]
                index == 0 && word.length == 2 -> codes[word]
                else -> null
            }
            if (code != null && code !in UNDETERMINED) return code
        }
        return null
    }

    /**
     * Audio languages in order of preference: the one the user picked last, then the
     * provider default (Spanish providers prefer Spanish audio).
     */
    fun preferredAudioLanguages(saved: String?, providerLanguage: String?): Array<String> =
        listOfNotNull(saved, "spa".takeIf { providerLanguage?.substringBefore("-") == "es" })
            .distinct()
            .toTypedArray()

    /** Name of the language [code] in [locale], capitalised: "Inglese" for "en" in Italian. */
    fun displayName(code: String, locale: Locale): String =
        Locale(code).getDisplayLanguage(locale).replaceFirstChar { it.titlecase(locale) }

    /** Numbers repeated names ("Inglese", "Inglese 2") so every entry of a menu can be told apart. */
    fun numberDuplicates(names: List<String>): List<String> {
        val seen = mutableMapOf<String, Int>()
        return names.map { name ->
            val count = (seen[name] ?: 0) + 1
            seen[name] = count
            if (count == 1) name else "$name $count"
        }
    }

    // Map.putIfAbsent needs API 24; minSdk is 21.
    private fun MutableMap<String, String>.putFirst(key: String, value: String) {
        if (key !in this) put(key, value)
    }

}
