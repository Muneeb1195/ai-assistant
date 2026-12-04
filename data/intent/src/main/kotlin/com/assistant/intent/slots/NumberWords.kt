package com.assistant.intent.slots

/**
 * Spoken numbers → `Double`.
 *
 * "twenty minutes", "a minute" and "half an hour" are all things people say to
 * a phone, and none of them are digits. Kept in its own object so the word list
 * is a single place to extend when a locale or an awkward phrasing shows up in
 * the golden suite failures.
 */
internal object NumberWords {

    private val SIMPLE: Map<String, Double> = mapOf(
        "zero" to 0.0, "one" to 1.0, "two" to 2.0, "three" to 3.0, "four" to 4.0,
        "five" to 5.0, "six" to 6.0, "seven" to 7.0, "eight" to 8.0, "nine" to 9.0,
        "ten" to 10.0, "eleven" to 11.0, "twelve" to 12.0, "thirteen" to 13.0,
        "fourteen" to 14.0, "fifteen" to 15.0, "sixteen" to 16.0,
        "seventeen" to 17.0, "eighteen" to 18.0, "nineteen" to 19.0,
        "twenty" to 20.0, "thirty" to 30.0, "forty" to 40.0, "fifty" to 50.0,
        "sixty" to 60.0, "seventy" to 70.0, "eighty" to 80.0, "ninety" to 90.0,
        "hundred" to 100.0,
        // "a" and "an" as the indefinite article are overwhelmingly 1 here:
        // "set a timer for a minute", "an hour".
        "a" to 1.0, "an" to 1.0,
    )

    /** Returns the value, or `null` if the token isn't a number or article. */
    fun double(token: String): Double? = SIMPLE[token.trim().lowercase()]

    /** Whole-number variant for things like "half past seven". */
    fun int(token: String): Int? = double(token)?.toInt()?.takeIf { it.toDouble() == double(token) }
}
