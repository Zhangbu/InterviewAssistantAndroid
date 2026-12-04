package com.interviewassistant.android

/** Conservative offline spelling fixes for common spoken technical terms. */
internal fun normalizeTechnicalTerms(text: String, contextHints: String = ""): String {
    val hasMySqlContext = Regex("(?i)(?<![A-Za-z0-9_])mysql(?![A-Za-z0-9_])")
        .containsMatchIn(contextHints)
    val hasSpringBootContext = Regex("(?i)(?<![A-Za-z0-9_])spring[ -]?boot(?![A-Za-z0-9_])")
        .containsMatchIn(contextHints)
    val technicalCue = Regex(
        "(?i)(?<![A-Za-z0-9_])(?:redis|jwt|spring[ -]?boot|sql|database|数据库|查询)(?![A-Za-z0-9_])",
    )
    val termPattern = Regex(
        "(?i)(?<![A-Za-z0-9_])(?:my[ -]+sequel|my[ -]+sql|spring[ -]?boot|mysql|redis|jwt)(?![A-Za-z0-9_])",
    )

    return termPattern.replace(text) { match ->
        val sentenceStart = text.lastIndexOfAny(
            charArrayOf('。', '.', '!', '?', '！', '？', ';', '；', '\n'),
            match.range.first - 1,
        ) + 1
        val sentenceEnd = text.indexOfAny(
            charArrayOf('。', '.', '!', '?', '！', '？', ';', '；', '\n'),
            match.range.last + 1,
        ).let { if (it < 0) text.length else it }
        val hasTechnicalCueNearby = technicalCue.containsMatchIn(text.substring(sentenceStart, sentenceEnd))
        when (match.value.lowercase()) {
            "my sequel", "my-sequel", "my sql", "my-sql" ->
                if (hasMySqlContext && hasTechnicalCueNearby) "MySQL" else match.value
            "springboot", "spring boot", "spring-boot" -> if (hasSpringBootContext) "Spring Boot" else match.value
            "mysql" -> "MySQL"
            "redis" -> "Redis"
            "jwt" -> "JWT"
            else -> match.value
        }
    }
}
