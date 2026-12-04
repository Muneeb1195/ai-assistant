package com.assistant.tools

import java.net.HttpURLConnection
import java.net.URL

/**
 * Shared lightweight HTTP GET helper for keyless Tier 0 web tools
 * (Open-Meteo weather/geocoding, Free Dictionary, Wikipedia, DuckDuckGo).
 */
internal object HttpFetcher {

    fun get(url: String, timeoutMs: Int = 10_000): String? = runCatching {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("User-Agent", "OfflineAssistant/1.0")
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()
}
