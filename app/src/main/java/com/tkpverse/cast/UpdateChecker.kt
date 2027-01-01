package com.tkpverse.cast

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val versionName: String,
    val tagName: String,
    val downloadUrl: String,
)

/**
 * Comprobador silencioso de actualizaciones contra GitHub Releases.
 * No añade dependencias externas y nunca muestra errores ni bloquea la UI.
 */
object UpdateChecker {
    private const val LATEST_RELEASE_ENDPOINT =
        "https://api.github.com/repos/Tkpobaquini/tkp-cast/releases/latest"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 5_000
    private const val ACCEPT_HEADER = "application/vnd.github+json"
    private const val USER_AGENT = "TKP-Cast-Android"

    suspend fun checkForUpdate(
        currentVersion: String = BuildConfig.VERSION_NAME,
    ): UpdateInfo? = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val endpoint = URL(LATEST_RELEASE_ENDPOINT)
            connection = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                instanceFollowRedirects = true
                setRequestProperty("Accept", ACCEPT_HEADER)
                setRequestProperty("User-Agent", USER_AGENT)
            }

            val statusCode = connection.responseCode
            if (statusCode !in 200..299) {
                return@withContext null
            }

            val body = connection.inputStream
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            if (body.isBlank()) {
                return@withContext null
            }

            parseReleaseJson(body, currentVersion)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun parseReleaseJson(
        body: String,
        currentVersion: String,
    ): UpdateInfo? {
        val json = JSONObject(body)
        if (json.optBoolean("draft") || json.optBoolean("prerelease")) {
            return null
        }

        val rawTag = json.optString("tag_name").trim()
        val remoteVersion = normalizeVersion(rawTag)
        if (remoteVersion.isEmpty() || !isNewerVersion(remoteVersion, currentVersion)) {
            return null
        }

        val downloadUrl = extractApkOrReleaseUrl(json) ?: return null
        val displayTag = if (rawTag.startsWith("v", ignoreCase = true)) {
            rawTag
        } else {
            "v$remoteVersion"
        }

        return UpdateInfo(
            versionName = remoteVersion,
            tagName = displayTag,
            downloadUrl = downloadUrl,
        )
    }

    private fun extractApkOrReleaseUrl(json: JSONObject): String? {
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (index in 0 until assets.length()) {
                val asset = assets.optJSONObject(index) ?: continue
                val assetName = asset.optString("name").trim()
                val browserUrl = asset.optString("browser_download_url").trim()
                if (assetName.endsWith(".apk", ignoreCase = true) && isHttpsUrl(browserUrl)) {
                    return browserUrl
                }
            }
        }

        val htmlUrl = json.optString("html_url").trim()
        return htmlUrl.takeIf { isHttpsUrl(it) }
    }

    private fun isHttpsUrl(rawUrl: String): Boolean {
        if (rawUrl.isBlank()) return false
        return Uri.parse(rawUrl).scheme.equals("https", ignoreCase = true)
    }

    private fun normalizeVersion(raw: String): String {
        return raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .trim()
    }

    internal fun isNewerVersion(
        remoteRaw: String,
        currentRaw: String,
    ): Boolean {
        val remote = parseSemVer(remoteRaw) ?: return false
        val current = parseSemVer(currentRaw) ?: return false

        if (remote.first != current.first) return remote.first > current.first
        if (remote.second != current.second) return remote.second > current.second
        return remote.third > current.third
    }

    private fun parseSemVer(raw: String): Triple<Int, Int, Int>? {
        val cleaned = normalizeVersion(raw)
            .substringBefore('-')
            .substringBefore('+')
        if (cleaned.isEmpty()) return null

        val parts = cleaned.split('.')
        if (parts.isEmpty() || parts.size > 4) return null

        val major = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val minor = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it >= 0 } ?: if (parts.size > 1) return null else 0
        val patch = parts.getOrNull(2)?.toIntOrNull()?.takeIf { it >= 0 } ?: if (parts.size > 2) return null else 0

        return Triple(major, minor, patch)
    }
}
