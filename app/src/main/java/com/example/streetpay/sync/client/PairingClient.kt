package com.example.streetpay.sync.client

import com.example.streetpay.sync.PairingPayload
import com.example.streetpay.sync.SyncProtocol
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

/** Sends the pairing request to the Server phone and waits for its owner to allow it. */
object PairingClient {

    sealed class Result {
        data class Paired(val serverId: String, val serverName: String) : Result()
        /** Plain-language reason for the person holding the Standard phone. */
        data class Failed(val message: String) : Result()
    }

    fun pair(
        payload: PairingPayload,
        deviceId: String,
        deviceName: String,
        secret: ByteArray,
        http: OkHttpClient,
        scheme: String = "https"
    ): Result {
        val body = JSONObject()
            .put("code", payload.pairingCode)
            .put("deviceId", deviceId)
            .put("deviceName", deviceName)
            .put("secret", SyncProtocol.hex(secret))
            .toString()
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url("$scheme://${payload.host}:${payload.syncPort}/pair")
            .post(body)
            .build()

        return try {
            http.newCall(request).execute().use { response ->
                val json = response.body?.string()?.let(SyncProtocol::parse) ?: JSONObject()
                if (response.isSuccessful) {
                    val serverId = json.optString("serverId")
                    if (serverId != payload.serverId) {
                        Result.Failed("This is not the server phone in the QR code.")
                    } else {
                        Result.Paired(serverId, json.optString("serverName", payload.serverName))
                    }
                } else {
                    Result.Failed(messageFor(json.optString("error")))
                }
            }
        } catch (e: IOException) {
            Result.Failed(
                "Couldn't reach the server phone. Make sure both phones are on the same Wi-Fi " +
                    "and the server phone is in Server mode."
            )
        }
    }

    fun messageFor(error: String): String = when (error) {
        "already_paired" -> "The server phone is already paired with another phone. Unpair it there first."
        "code_expired" -> "The pairing code has expired. Show a new code on the server phone."
        "wrong_code" -> "The pairing code is not valid. Show a new code on the server phone."
        "too_many_attempts" -> "Too many attempts. Wait 5 minutes and try again."
        "declined" -> "Pairing was not allowed on the server phone."
        else -> "Pairing failed. Show a new code on the server phone and try again."
    }
}
