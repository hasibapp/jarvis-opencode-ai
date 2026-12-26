package com.jarvis.assistant.opencode

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class OpenCodeMessage(
    val id: String,
    val role: String, // "user", "assistant", "system"
    val content: String,
    val isStreaming: Boolean = false
)

/**
 * HTTP/SSE client for a running `opencode serve` server (default http://127.0.0.1:4096).
 */
class OpenCodeClient {
    private val gson = Gson()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    suspend fun createSession(baseUrl: String, title: String = "Jarvis OpenCode Chat"): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = JsonObject().apply {
                    addProperty("title", title)
                }
                val req = Request.Builder()
                    .url("${baseUrl.trimEnd('/')}/session")
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .build()

                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        error("HTTP ${resp.code}: $body")
                    }
                    val json = JsonParser.parseString(body).asJsonObject
                    json.get("id")?.asString ?: error("No session id in response")
                }
            }
        }

    suspend fun sendMessage(
        baseUrl: String,
        sessionId: String,
        text: String,
        onChunk: (String) -> Unit,
        onError: (String) -> Unit,
        onDone: () -> Unit
    ) = withContext(Dispatchers.IO) {
        try {
            val part = JsonObject().apply {
                addProperty("type", "text")
                addProperty("text", text)
            }
            val payload = JsonObject().apply {
                add("parts", gson.toJsonTree(listOf(part)))
            }
            val req = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/session/$sessionId/message")
                .addHeader("Accept", "text/event-stream, application/json")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string().orEmpty()
                    onError("HTTP ${resp.code}: ${errBody.take(300)}")
                    return@withContext
                }

                val contentType = resp.header("Content-Type").orEmpty()
                val stream = resp.body?.byteStream()
                if (stream == null) {
                    onError("Empty response body")
                    return@withContext
                }

                if (contentType.contains("text/event-stream", ignoreCase = true)) {
                    BufferedReader(InputStreamReader(stream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val trimmed = line?.trim().orEmpty()
                            if (trimmed.startsWith("data:")) {
                                val data = trimmed.removePrefix("data:").trim()
                                if (data.isNotEmpty() && data != "[DONE]") {
                                    val chunk = extractTextFromJson(data)
                                    if (chunk.isNotEmpty()) {
                                        onChunk(chunk)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    val fullBody = resp.body?.string().orEmpty()
                    val textResult = extractTextFromJson(fullBody)
                    if (textResult.isNotEmpty()) {
                        onChunk(textResult)
                    } else if (fullBody.isNotBlank()) {
                        onChunk(fullBody)
                    }
                }
                onDone()
            }
        } catch (e: Exception) {
            onError(e.message ?: "Connection failed")
        }
    }

    private fun extractTextFromJson(raw: String): String {
        return runCatching {
            val el = JsonParser.parseString(raw)
            if (!el.isJsonObject) return raw
            val obj = el.asJsonObject

            // Direct delta / text fields
            obj.get("delta")?.takeIf { it.isJsonPrimitive }?.asString?.let { return it }
            obj.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.let { return it }

            // OpenCode message response with `parts`
            if (obj.has("parts") && obj.get("parts").isJsonArray) {
                val sb = StringBuilder()
                obj.getAsJsonArray("parts").forEach { partEl ->
                    if (partEl.isJsonObject) {
                        val partObj = partEl.asJsonObject
                        val type = partObj.get("type")?.asString.orEmpty()
                        if (type == "text") {
                            sb.append(partObj.get("text")?.asString.orEmpty())
                        }
                    }
                }
                if (sb.isNotEmpty()) return sb.toString()
            }

            // Event wrapper `{ properties: { part: { text } } }`
            obj.getAsJsonObject("properties")?.let { props ->
                props.getAsJsonObject("part")?.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.let {
                    return it
                }
                props.get("delta")?.takeIf { it.isJsonPrimitive }?.asString?.let {
                    return it
                }
            }

            ""
        }.getOrDefault("")
    }
}
