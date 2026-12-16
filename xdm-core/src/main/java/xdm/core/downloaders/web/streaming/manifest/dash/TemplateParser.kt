// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core.downloaders.web.streaming.manifest.dash

import java.util.Locale

/**
 * Widest `$Number%0<width>d$` padding honoured. A Long has at most 19 digits; a manifest asking for
 * `%0999999999d` would otherwise build a gigabyte string for every segment.
 */
private const val MAX_DIGIT_WIDTH = 20

fun parseTemplate(
    matches: List<MatcherResult>,
    templateUrlIn: String,
    number: Long,
    time: Long,
    bandwidth: String,
    representationId: String
): String {
    var templateUrl = templateUrlIn
    for (match in matches) {
        val variable = match.group(1)
        if (variable?.startsWith("Number") == true) {
            if (variable == "Number") {
                templateUrl = templateUrl.replace("$$variable$", number.toString())
            } else {
                val num = formatDigit(number, match, true)
                templateUrl = templateUrl.replace("$$variable$", num)
            }
        } else if (variable?.startsWith("Time") == true) {
            if (variable == "Time") {
                templateUrl = templateUrl.replace("$$variable$", time.toString())
            } else {
                val num = formatDigit(time, match, false)
                templateUrl = templateUrl.replace("$$variable$", num)
            }
        } else if (variable == "RepresentationID") {
            templateUrl = templateUrl.replace("$$variable$", representationId)
        } else if (variable == "Bandwidth") {
            templateUrl = templateUrl.replace("$$variable$", bandwidth)
        }
    }
    return templateUrl
}

private fun formatDigit(digit: Long, match: MatcherResult, number: Boolean): String {
    val digitWidth = match.group(if (number) "numdigits" else "timedigits")
    var dx: String? = "d"
    if ((number && match.group("numdx") != null) || (!number && match.group("timedx") != null)) {
        dx = if (number) match.group("numdx") else match.group("timedx")
    }
    // A width too long to parse is as over the cap as any other.
    val width = if (digitWidth.isNullOrEmpty()) 0
    else digitWidth.toIntOrNull()?.coerceAtMost(MAX_DIGIT_WIDTH) ?: MAX_DIGIT_WIDTH
    return if (width > 0) {
        // Part of a URL: ASCII digits whatever the format locale (Persian or Nepali have their own).
        String.format(Locale.ROOT, "%0$width$dx", digit)
    } else {
        digit.toString()
    }
}
