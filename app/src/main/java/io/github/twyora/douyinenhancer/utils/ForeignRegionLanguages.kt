package io.github.twyora.douyinenhancer.utils

/**
 * Supported Wikidata label languages for overseas IP attribution resolution.
 * The value is passed directly to `bd:serviceParam wikibase:language` in the SPARQL query.
 */
object ForeignRegionLanguages {
    const val DEFAULT = "zh-hans,zh,en"

    val VALUES = listOf(
        "zh-hans,zh,en",
        "zh-hant,zh,en",
        "en",
        "ja,en",
        "ko,en",
        "de,en",
        "fr,en",
        "es,en"
    )

    fun sanitize(value: String?): String =
        value?.takeIf { it.length <= 64 && it.all { c -> c.isLetterOrDigit() || c == ',' || c == '-' } }
            ?: DEFAULT
}
