package com.tkpverse.cast

import android.net.Uri
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

sealed interface CastExchangeResult {
    data class Success(val session: PendingCastSession) : CastExchangeResult
    data class Error(val httpCode: Int?, val message: String) : CastExchangeResult
}

/**
 * Cliente HTTP mínimo (sin dependencias extra) para canjear el código efímero
 * de un solo uso contra TKPverse. No reintenta ni registra código ni token.
 *
 * Contrato actual preservado sin cambios rompientes:
 * - Request POST JSON: `{"code": "<code>"}`
 * - Response JSON requerido: `token`, `url` (wss/https), `roomName`, `identity`
 * - Response JSON opcional ya soportado: `roomTitle`, `role`, `mode`, `metadata`
 *
 * Nota para Fase 1 (backend TKPverse / OBS):
 * No se envía ningún campo adicional en el request para evitar errores 400 si el
 * endpoint valida el esquema de forma estricta. Si el backend desea emitir roles
 * diferenciados, puede incluir `role`/`mode`/`metadata` en la respuesta y generar
 * el JWT de LiveKit con:
 * - Jugador: `canPublishSources: ["screen_share"]`, metadata `{"role":"player"}`
 * - Caster: `canSubscribe: true`, `canPublishSources: ["camera","microphone"]`, metadata `{"role":"caster"}`
 * - Co-Caster: `canSubscribe: true`, `canPublishSources: ["microphone"]`, metadata `{"role":"co_caster"}`
 */
object CastExchangeClient {
    private const val EXCHANGE_ENDPOINT = "https://tkpverse.com/api/livekit/cast-exchange"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    fun exchangeCode(
        rawCode: String,
        selectedMode: CastMode = CastMode.PLAYER,
    ): CastExchangeResult {
        val code = rawCode.trim()
        if (code.isEmpty()) {
            return CastExchangeResult.Error(
                httpCode = null,
                message = "Pega o abre un código válido desde TKPverse.",
            )
        }

        var connection: HttpURLConnection? = null
        return try {
            val endpoint = URL(EXCHANGE_ENDPOINT)
            connection = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
            }

            val payload = JSONObject().put("code", code).toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { output ->
                output.write(payload)
            }

            val statusCode = connection.responseCode
            val stream = if (statusCode in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val bodyText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (statusCode in 200..299) {
                parseSuccessBody(bodyText, selectedMode)
            } else {
                val serverError = extractErrorMessage(bodyText)
                CastExchangeResult.Error(
                    httpCode = statusCode,
                    message = mapErrorMessage(statusCode, serverError),
                )
            }
        } catch (_: IOException) {
            CastExchangeResult.Error(
                httpCode = null,
                message = "No se pudo conectar con TKPverse. Revisa tu conexión e inténtalo con un código nuevo.",
            )
        } catch (_: Exception) {
            CastExchangeResult.Error(
                httpCode = null,
                message = "No se pudo completar la verificación del código.",
            )
        } finally {
            connection?.disconnect()
        }
    }

    private fun parseSuccessBody(
        bodyText: String,
        selectedMode: CastMode,
    ): CastExchangeResult {
        val json = try {
            JSONObject(bodyText)
        } catch (_: Exception) {
            return CastExchangeResult.Error(
                httpCode = null,
                message = "Respuesta inválida del servidor de TKPverse.",
            )
        }

        val token = json.optString("token").trim()
        val url = json.optString("url").trim()
        val roomName = json.optString("roomName").trim()
        val identity = json.optString("identity").trim()
        val roomTitle = json.optString("roomTitle").trim().ifEmpty { "Sala TKP Live" }
        val role = json.optString("role").trim().ifEmpty { null }
        val mode = json.optString("mode").trim().ifEmpty { null }
        val metadata = json.optString("metadata").trim().ifEmpty { null }

        val scheme = Uri.parse(url).scheme?.lowercase()
        val isSecureUrl = scheme == "wss" || scheme == "https"

        if (token.isEmpty() || !isSecureUrl || roomName.isEmpty() || identity.isEmpty()) {
            return CastExchangeResult.Error(
                httpCode = null,
                message = "El servidor devolvió datos incompletos para conectar a TKP Live.",
            )
        }

        return CastExchangeResult.Success(
            PendingCastSession(
                token = token,
                url = url,
                roomName = roomName,
                identity = identity,
                roomTitle = roomTitle,
                selectedMode = selectedMode,
                role = role,
                mode = mode,
                metadata = metadata,
            ),
        )
    }

    private fun extractErrorMessage(bodyText: String): String? {
        if (bodyText.isBlank()) return null
        return try {
            val raw = JSONObject(bodyText).optString("error").trim()
            raw.ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun mapErrorMessage(statusCode: Int, serverError: String?): String {
        return when (statusCode) {
            401 -> "Código inválido, ya usado o expirado (dura 60 s). Vuelve a TKPverse para generar uno nuevo."
            403 -> serverError ?: "El anfitrión debe asignarte a un slot para conectar."
            400 -> serverError ?: "El código ingresado no tiene un formato válido."
            503 -> serverError ?: "TKP Live no está disponible en este momento."
            else -> serverError ?: "No se pudo validar el código (error $statusCode)."
        }
    }
}
