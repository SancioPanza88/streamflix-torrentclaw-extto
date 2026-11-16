package com.streamflixreborn.streamflix.extractors

import java.net.URI

/** Reads literal player sources only; never evaluates page JavaScript. */
internal object VidzySourceParser {
    private val directSource = Regex(
        """\bsources\s*:\s*\[\s*\{[^{}]*?\bsrc\s*:\s*(["'])(.*?)\1""",
        RegexOption.DOT_MATCHES_ALL,
    )

    fun findDirectSource(html: String): String? = directSource.findAll(html)
        .map { it.groupValues[2].replace("\\/", "/") }
        .firstOrNull { source ->
            runCatching {
                val uri = URI(source)
                (uri.scheme == "https" || uri.scheme == "http") &&
                    !uri.host.isNullOrBlank() && uri.rawUserInfo == null
            }.getOrDefault(false)
        }
}
