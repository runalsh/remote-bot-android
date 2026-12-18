package com.remotebot.channels.telegram.api

import com.remotebot.domain.model.BotConfig
import com.remotebot.domain.model.InlineKeyboardMarkup
import com.remotebot.domain.model.TgResponse
import com.remotebot.domain.model.TgUpdate
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.forms.ChannelProvider
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.util.cio.readChannel
import io.ktor.util.cio.writeChannel
import io.ktor.utils.io.copyAndClose
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class TelegramApiClient(
    private val httpClient: HttpClient,
    private val configProvider: () -> BotConfig,
    private val logger: com.remotebot.core.common.logger.AppLogger? = null,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    // Multi-Endpoint Failover & Balancing state
    @Volatile
    private var currentEndpointIndex = 0

    @Volatile
    var lastActiveEndpointUrl: String = "https://api.telegram.org"
        private set

    private val endpointLatencyMs = ConcurrentHashMap<String, Long>()

    private fun fileChannelProvider(file: File): ChannelProvider =
        ChannelProvider(size = file.length()) { file.readChannel() }

    /**
     * Returns ordered list of base URLs (API root) according to chosen strategy:
     * FAILOVER, ROUND_ROBIN, or LOWEST_LATENCY.
     */
    fun getCandidateRoots(): List<String> {
        val cfg = configProvider()
        val roots = mutableListOf<String>()
        val customRoot = cfg.customApiRoot
        if (!customRoot.isNullOrBlank()) {
            roots.add(customRoot.trim().trimEnd('/'))
        }
        for (ep in cfg.apiEndpoints) {
            val clean = ep.trim().trimEnd('/')
            if (clean.isNotBlank() && !roots.contains(clean)) {
                roots.add(clean)
            }
        }
        if (!roots.contains("https://api.telegram.org")) {
            roots.add("https://api.telegram.org")
        }

        return when (cfg.endpointSelectionStrategy) {
            com.remotebot.domain.model.EndpointSelectionStrategy.FAILOVER -> {
                // If working index is recorded, place it first, others as fallback
                if (currentEndpointIndex in roots.indices && currentEndpointIndex > 0) {
                    val active = roots[currentEndpointIndex]
                    listOf(active) + roots.filter { it != active }
                } else {
                    roots
                }
            }
            com.remotebot.domain.model.EndpointSelectionStrategy.ROUND_ROBIN -> {
                val idx = ((currentEndpointIndex + 1) % roots.size).also { currentEndpointIndex = it }
                val active = roots[idx]
                listOf(active) + roots.filter { it != active }
            }
            com.remotebot.domain.model.EndpointSelectionStrategy.LOWEST_LATENCY -> {
                roots.sortedBy { endpointLatencyMs[it] ?: Long.MAX_VALUE }
            }
        }
    }

    /**
     * Performs a lightweight GET health-check through the configured (proxy-aware) HttpClient.
     */
    suspend fun pingEndpoint(url: String): Result<Int> =
        try {
            val status =
                httpClient
                    .get(url) {
                        headers.append(HttpHeaders.UserAgent, "RemoteBot/1.0-HealthCheck")
                    }.status.value
            Result.success(status)
        } catch (e: Exception) {
            Result.failure(e)
        }

    private fun getBaseUrlForRoot(root: String): String {
        val cfg = configProvider()
        lastActiveEndpointUrl = root
        return "$root/bot${cfg.botToken}"
    }

    private val baseUrl: String
        get() = getBaseUrlForRoot(getCandidateRoots().first())

    /**
     * Execute network request to Telegram API with automatic endpoint failover
     */
    suspend fun <T> executeWithFailover(block: suspend (baseUrl: String) -> T): T {
        val roots = getCandidateRoots()
        var lastException: Exception? = null

        for ((index, root) in roots.withIndex()) {
            try {
                val fullUrl = getBaseUrlForRoot(root)
                val startMs = System.currentTimeMillis()
                val result = block(fullUrl)
                endpointLatencyMs[root] = System.currentTimeMillis() - startMs
                currentEndpointIndex = index
                com.remotebot.core.common.diagnostics.AppDiagnosticsTracker.recordConnection(
                    serverId = root,
                    serverName = root.removePrefix("https://").removePrefix("http://"),
                    serverType = com.remotebot.domain.model.ServerType.TELEGRAM_API,
                    outcome = com.remotebot.domain.model.ConnectionOutcome.SUCCESS,
                )
                return result
            } catch (e: Exception) {
                lastException = e
                val isTimeout =
                    e is java.net.SocketTimeoutException ||
                        (e.message?.contains("timeout", ignoreCase = true) == true) ||
                        (e.message?.contains("timed out", ignoreCase = true) == true)
                val outcome =
                    if (isTimeout) {
                        com.remotebot.domain.model.ConnectionOutcome.TIMEOUT
                    } else {
                        com.remotebot.domain.model.ConnectionOutcome.FAILURE
                    }
                com.remotebot.core.common.diagnostics.AppDiagnosticsTracker.recordConnection(
                    serverId = root,
                    serverName = root.removePrefix("https://").removePrefix("http://"),
                    serverType = com.remotebot.domain.model.ServerType.TELEGRAM_API,
                    outcome = outcome,
                )
                logger?.w("TelegramApi", "Endpoint failure $root: ${e.message}. Trying the next one...")
            }
        }
        throw lastException ?: RuntimeException("All Telegram API endpoints are unavailable")
    }

    suspend fun getUpdates(
        offset: Long,
        timeoutSeconds: Int = 30,
        limit: Int = 50,
    ): List<TgUpdate> =
        executeWithFailover { targetBaseUrl ->
            val response =
                httpClient
                    .get("$targetBaseUrl/getUpdates") {
                        parameter("offset", offset)
                        parameter("timeout", timeoutSeconds)
                        parameter("limit", limit)
                        parameter("allowed_updates", "[\"message\", \"callback_query\"]")
                    }.body<TgResponse<List<TgUpdate>>>()

            if (!response.ok) {
                val err = "Telegram API Error: ${response.description} (code ${response.errorCode})"
                logger?.e("TelegramApi", err)
                throw RuntimeException(err)
            }
            response.result ?: emptyList()
        }

    suspend fun sendMessage(
        chatId: Long,
        text: String,
        parseMode: String = "HTML",
        replyMarkup: InlineKeyboardMarkup? = null,
        forceReply: Boolean = false,
        inputPlaceholder: String? = null,
        disableWebPagePreview: Boolean = true,
    ): Boolean {
        val serializedMarkup =
            when {
                replyMarkup != null -> json.encodeToString(replyMarkup)
                forceReply -> {
                    val placeholderField =
                        if (!inputPlaceholder.isNullOrBlank()) {
                            val escaped = inputPlaceholder.replace("\"", "\\\"")
                            ",\"input_field_placeholder\":\"$escaped\""
                        } else {
                            ""
                        }
                    """{"force_reply":true,"selective":true$placeholderField}"""
                }
                else -> null
            }
        try {
            if (text.length <= 4000) {
                val response =
                    executeWithFailover { targetBaseUrl ->
                        httpClient
                            .post("$targetBaseUrl/sendMessage") {
                                parameter("chat_id", chatId)
                                parameter("text", text)
                                parameter("parse_mode", parseMode)
                                if (disableWebPagePreview) {
                                    parameter("disable_web_page_preview", true)
                                    parameter("link_preview_options", """{"is_disabled":true}""")
                                }
                                if (serializedMarkup != null) {
                                    parameter("reply_markup", serializedMarkup)
                                }
                            }.body<TgResponse<Unit>>()
                    }
                if (!response.ok) {
                    if (response.description?.contains("can't parse entities", ignoreCase = true) == true) {
                        logger?.w("TelegramApi", "HTML parse failed, retrying plain text for chat $chatId")
                        val cleanText = text.replace(Regex("<[^>]*>"), "")
                        val retryResponse =
                            executeWithFailover { targetBaseUrl ->
                                httpClient
                                    .post("$targetBaseUrl/sendMessage") {
                                        parameter("chat_id", chatId)
                                        parameter("text", cleanText)
                                        if (disableWebPagePreview) {
                                            parameter("disable_web_page_preview", true)
                                            parameter("link_preview_options", """{"is_disabled":true}""")
                                        }
                                        if (serializedMarkup != null) {
                                            parameter("reply_markup", serializedMarkup)
                                        }
                                    }.body<TgResponse<Unit>>()
                            }
                        return retryResponse.ok
                    }
                    logger?.e("TelegramApi", "sendMessage error: ${response.description} (code ${response.errorCode})")
                }
                return response.ok
            }

            // If text exceeds 4000 characters, split along line breaks
            val chunks = splitTextIntoChunks(text, 4000)
            var allOk = true
            for ((index, chunk) in chunks.withIndex()) {
                val markup = if (index == chunks.size - 1) serializedMarkup else null
                val response =
                    executeWithFailover { targetBaseUrl ->
                        httpClient
                            .post("$targetBaseUrl/sendMessage") {
                                parameter("chat_id", chatId)
                                parameter("text", chunk)
                                parameter("parse_mode", parseMode)
                                if (disableWebPagePreview) {
                                    parameter("disable_web_page_preview", true)
                                    parameter("link_preview_options", """{"is_disabled":true}""")
                                }
                                if (markup != null) {
                                    parameter("reply_markup", markup)
                                }
                            }.body<TgResponse<Unit>>()
                    }
                if (!response.ok) {
                    if (response.description?.contains("can't parse entities", ignoreCase = true) == true) {
                        logger?.w("TelegramApi", "HTML parse failed in chunk $index, retrying plain text")
                        val cleanChunk = chunk.replace(Regex("<[^>]*>"), "")
                        val retryResponse =
                            executeWithFailover { targetBaseUrl ->
                                httpClient
                                    .post("$targetBaseUrl/sendMessage") {
                                        parameter("chat_id", chatId)
                                        parameter("text", cleanChunk)
                                        if (disableWebPagePreview) {
                                            parameter("disable_web_page_preview", true)
                                            parameter("link_preview_options", """{"is_disabled":true}""")
                                        }
                                        if (markup != null) {
                                            parameter("reply_markup", markup)
                                        }
                                    }.body<TgResponse<Unit>>()
                            }
                        if (!retryResponse.ok) allOk = false
                    } else {
                        logger?.e("TelegramApi", "sendMessage chunk error: ${response.description} (code ${response.errorCode})")
                        allOk = false
                    }
                }
            }
            return allOk
        } catch (e: Exception) {
            logger?.e("TelegramApi", "sendMessage HTTP request failed: ${e.message}", e)
            throw e
        }
    }

    private fun splitTextIntoChunks(
        text: String,
        maxChunkSize: Int,
    ): List<String> {
        if (text.length <= maxChunkSize) return listOf(text)

        val result = mutableListOf<String>()
        val lines = text.split("\n")
        val currentChunk = StringBuilder()

        for (line in lines) {
            if (currentChunk.isNotEmpty() && currentChunk.length + line.length + 1 > maxChunkSize) {
                result.add(balanceHtmlTags(currentChunk.toString().trimEnd()))
                currentChunk.clear()
            }
            if (line.length > maxChunkSize) {
                var start = 0
                while (start < line.length) {
                    val end = minOf(start + maxChunkSize, line.length)
                    result.add(balanceHtmlTags(line.substring(start, end)))
                    start = end
                }
            } else {
                if (currentChunk.isNotEmpty()) currentChunk.append("\n")
                currentChunk.append(line)
            }
        }
        if (currentChunk.isNotEmpty()) {
            result.add(balanceHtmlTags(currentChunk.toString().trimEnd()))
        }
        return if (result.isEmpty()) listOf(text) else result
    }

    private fun balanceHtmlTags(chunk: String): String {
        val tags = listOf("b", "i", "code", "pre", "u", "s")
        val sb = StringBuilder(chunk)
        for (tag in tags) {
            val openCount = Regex("<" + tag + ">", RegexOption.IGNORE_CASE).findAll(chunk).count()
            val closeCount = Regex("</" + tag + ">", RegexOption.IGNORE_CASE).findAll(chunk).count()
            if (openCount > closeCount) {
                repeat(openCount - closeCount) {
                    sb.append("</").append(tag).append(">")
                }
            }
        }
        return sb.toString()
    }

    suspend fun editMessageText(
        chatId: Long,
        messageId: Long,
        text: String,
        parseMode: String = "HTML",
        replyMarkup: InlineKeyboardMarkup? = null,
        disableWebPagePreview: Boolean = true,
    ): Boolean {
        return try {
            val response =
                executeWithFailover { targetBaseUrl ->
                    httpClient
                        .post("$targetBaseUrl/editMessageText") {
                            parameter("chat_id", chatId)
                            parameter("message_id", messageId)
                            parameter("text", text)
                            parameter("parse_mode", parseMode)
                            if (disableWebPagePreview) {
                                parameter("disable_web_page_preview", true)
                                parameter("link_preview_options", """{"is_disabled":true}""")
                            }
                            if (replyMarkup != null) {
                                parameter("reply_markup", json.encodeToString(replyMarkup))
                            }
                        }.body<TgResponse<Unit>>()
                }
            if (!response.ok) {
                if (response.description?.contains("message is not modified", ignoreCase = true) == true) {
                    logger?.d("TelegramApi", "editMessageText: message not modified")
                    return true
                }
                logger?.e("TelegramApi", "editMessageText error: ${response.description} (code ${response.errorCode})")
            }
            response.ok
        } catch (e: Exception) {
            if (e.message?.contains("message is not modified", ignoreCase = true) == true) {
                logger?.d("TelegramApi", "editMessageText: message not modified")
                true
            } else {
                logger?.e("TelegramApi", "editMessageText HTTP request failed: ${e.message}", e)
                throw e
            }
        }
    }

    suspend fun answerCallbackQuery(
        callbackQueryId: String,
        text: String? = null,
        showAlert: Boolean = false,
    ): Boolean {
        val safeText = if (text != null && text.length > 195) text.take(190) + "…" else text
        return try {
            val response =
                executeWithFailover { targetBaseUrl ->
                    httpClient
                        .post("$targetBaseUrl/answerCallbackQuery") {
                            parameter("callback_query_id", callbackQueryId)
                            if (safeText != null) {
                                parameter("text", safeText)
                                parameter("show_alert", showAlert)
                            }
                        }.body<TgResponse<Boolean>>()
                }
            if (!response.ok) {
                logger?.w("TelegramApi", "answerCallbackQuery error: ${response.description}")
            }
            response.ok
        } catch (e: Exception) {
            logger?.w("TelegramApi", "answerCallbackQuery failed: ${e.message}")
            false
        }
    }

    suspend fun sendDocument(
        chatId: Long,
        file: File,
        caption: String? = null,
    ): Boolean {
        val response =
            executeWithFailover { targetBaseUrl ->
                httpClient
                    .post("$targetBaseUrl/sendDocument") {
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append("chat_id", chatId.toString())
                                    caption?.let {
                                        append("caption", it)
                                        append("parse_mode", "HTML")
                                    }
                                    append(
                                        "document",
                                        fileChannelProvider(file),
                                        Headers.build {
                                            append(HttpHeaders.ContentDisposition, "filename=\"${file.name}\"")
                                        },
                                    )
                                },
                            ),
                        )
                    }.body<TgResponse<Unit>>()
            }
        return response.ok
    }

    suspend fun sendPhoto(
        chatId: Long,
        file: File,
        caption: String? = null,
    ): Boolean {
        val response =
            executeWithFailover { targetBaseUrl ->
                httpClient
                    .post("$targetBaseUrl/sendPhoto") {
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append("chat_id", chatId.toString())
                                    caption?.let {
                                        append("caption", it)
                                        append("parse_mode", "HTML")
                                    }
                                    append(
                                        "photo",
                                        fileChannelProvider(file),
                                        Headers.build {
                                            append(HttpHeaders.ContentDisposition, "filename=\"${file.name}\"")
                                        },
                                    )
                                },
                            ),
                        )
                    }.body<TgResponse<Unit>>()
            }
        return response.ok
    }

    suspend fun sendLocation(
        chatId: Long,
        latitude: Double,
        longitude: Double,
    ): Boolean =
        try {
            val response =
                executeWithFailover { targetBaseUrl ->
                    httpClient
                        .post("$targetBaseUrl/sendLocation") {
                            parameter("chat_id", chatId)
                            parameter("latitude", latitude)
                            parameter("longitude", longitude)
                        }.body<TgResponse<Unit>>()
                }
            response.ok
        } catch (e: Exception) {
            logger?.d("TelegramApi", "sendLocation failed: ${e.message}")
            false
        }

    suspend fun sendPhotoBytes(
        chatId: Long,
        bytes: ByteArray,
        fileName: String,
        caption: String? = null,
    ): Boolean {
        val response =
            executeWithFailover { targetBaseUrl ->
                httpClient
                    .post("$targetBaseUrl/sendPhoto") {
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append("chat_id", chatId.toString())
                                    caption?.let {
                                        append("caption", it)
                                        append("parse_mode", "HTML")
                                    }
                                    append(
                                        "photo",
                                        bytes,
                                        Headers.build {
                                            append(HttpHeaders.ContentDisposition, "filename=\"$fileName\"")
                                        },
                                    )
                                },
                            ),
                        )
                    }.body<TgResponse<Unit>>()
            }
        return response.ok
    }

    suspend fun sendVideo(
        chatId: Long,
        file: File,
        caption: String? = null,
        durationSeconds: Int? = null,
    ): Boolean {
        val response =
            executeWithFailover { targetBaseUrl ->
                httpClient
                    .post("$targetBaseUrl/sendVideo") {
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append("chat_id", chatId.toString())
                                    caption?.let {
                                        append("caption", it)
                                        append("parse_mode", "HTML")
                                    }
                                    durationSeconds?.let { append("duration", it.toString()) }
                                    append("supports_streaming", "true")
                                    append(
                                        "video",
                                        fileChannelProvider(file),
                                        Headers.build {
                                            append(HttpHeaders.ContentDisposition, "filename=\"${file.name}\"")
                                        },
                                    )
                                },
                            ),
                        )
                    }.body<TgResponse<Unit>>()
            }
        return response.ok
    }

    suspend fun sendVoice(
        chatId: Long,
        file: File,
        caption: String? = null,
        durationSeconds: Int? = null,
    ): Boolean {
        val response =
            executeWithFailover { targetBaseUrl ->
                httpClient
                    .post("$targetBaseUrl/sendVoice") {
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append("chat_id", chatId.toString())
                                    caption?.let {
                                        append("caption", it)
                                        append("parse_mode", "HTML")
                                    }
                                    durationSeconds?.let { append("duration", it.toString()) }
                                    append(
                                        "voice",
                                        fileChannelProvider(file),
                                        Headers.build {
                                            append(HttpHeaders.ContentDisposition, "filename=\"${file.name}\"")
                                        },
                                    )
                                },
                            ),
                        )
                    }.body<TgResponse<Unit>>()
            }
        return response.ok
    }

    suspend fun sendAudio(
        chatId: Long,
        file: File,
        caption: String? = null,
        durationSeconds: Int? = null,
        title: String? = null,
        performer: String? = null,
    ): Boolean {
        val response =
            executeWithFailover { targetBaseUrl ->
                httpClient
                    .post("$targetBaseUrl/sendAudio") {
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append("chat_id", chatId.toString())
                                    caption?.let {
                                        append("caption", it)
                                        append("parse_mode", "HTML")
                                    }
                                    durationSeconds?.let { append("duration", it.toString()) }
                                    title?.let { append("title", it) }
                                    performer?.let { append("performer", it) }
                                    append(
                                        "audio",
                                        fileChannelProvider(file),
                                        Headers.build {
                                            append(HttpHeaders.ContentDisposition, "filename=\"${file.name}\"")
                                        },
                                    )
                                },
                            ),
                        )
                    }.body<TgResponse<Unit>>()
            }
        return response.ok
    }

    suspend fun sendMediaGroupPhotos(
        chatId: Long,
        files: List<File>,
        caption: String? = null,
    ): Boolean {
        if (files.isEmpty()) return false
        if (files.size == 1) return sendPhoto(chatId, files.first(), caption)

        val mediaArray =
            files.mapIndexed { index, _ ->
                val isFirst = index == 0
                val obj =
                    mutableMapOf<String, String>(
                        "type" to "photo",
                        "media" to "attach://photo$index",
                    )
                if (isFirst && caption != null) {
                    obj["caption"] = caption
                    obj["parse_mode"] = "HTML"
                }
                obj
            }

        val response =
            executeWithFailover { targetBaseUrl ->
                httpClient
                    .post("$targetBaseUrl/sendMediaGroup") {
                        setBody(
                            MultiPartFormDataContent(
                                formData {
                                    append("chat_id", chatId.toString())
                                    append("media", json.encodeToString(mediaArray))
                                    files.forEachIndexed { index, file ->
                                        append(
                                            "photo$index",
                                            fileChannelProvider(file),
                                            Headers.build {
                                                append(HttpHeaders.ContentDisposition, "filename=\"${file.name}\"")
                                            },
                                        )
                                    }
                                },
                            ),
                        )
                    }.body<TgResponse<Unit>>()
            }
        return response.ok
    }

    suspend fun getMe(): com.remotebot.domain.model.TgUser {
        val response =
            executeWithFailover { targetBaseUrl ->
                httpClient.get("$targetBaseUrl/getMe").body<TgResponse<com.remotebot.domain.model.TgUser>>()
            }
        val user = response.result
        if (!response.ok || user == null) {
            val desc = response.description ?: "Invalid token"
            if (desc.equals("Not Found", ignoreCase = true)) {
                throw RuntimeException(
                    "Telegram API: Not Found (404). Check the bot token (without the 'bot' prefix) and the 'Custom API Root' field (leave it empty).",
                )
            }
            throw RuntimeException("Telegram API: $desc (code ${response.errorCode ?: 400})")
        }
        return user
    }

    suspend fun getFile(fileId: String): com.remotebot.domain.model.TgFile {
        val response =
            executeWithFailover { targetBaseUrl ->
                httpClient
                    .get("$targetBaseUrl/getFile") {
                        parameter("file_id", fileId)
                    }.body<TgResponse<com.remotebot.domain.model.TgFile>>()
            }
        val file = response.result
        if (!response.ok || file == null) {
            throw RuntimeException("Telegram getFile error: ${response.description ?: "Unknown"}")
        }
        return file
    }

    suspend fun downloadFileBytes(filePath: String): ByteArray =
        executeWithFailover { targetBaseUrl ->
            val downloadUrl = targetBaseUrl.replace("/bot", "/file/bot") + "/$filePath"
            httpClient.get(downloadUrl).body<ByteArray>()
        }

    /**
     * Streams a file from Telegram Bot API directly to disk without buffering the entire payload in RAM.
     */
    suspend fun downloadFileTo(
        filePath: String,
        destination: File,
    ) {
        executeWithFailover { targetBaseUrl ->
            val downloadUrl = targetBaseUrl.replace("/bot", "/file/bot") + "/$filePath"
            httpClient.prepareGet(downloadUrl).execute { response ->
                val writeChannel = destination.writeChannel()
                response.bodyAsChannel().copyAndClose(writeChannel)
            }
        }
    }

    suspend fun setWebhook(webhookUrl: String): Boolean {
        val response =
            executeWithFailover { targetBaseUrl ->
                httpClient
                    .post("$targetBaseUrl/setWebhook") {
                        parameter("url", webhookUrl)
                        parameter("allowed_updates", "[\"message\", \"callback_query\"]")
                    }.body<TgResponse<Boolean>>()
            }
        if (!response.ok) {
            throw RuntimeException("setWebhook error: ${response.description ?: "Unknown error"}")
        }
        return response.ok
    }

    suspend fun deleteWebhook(): Boolean {
        val response =
            executeWithFailover { targetBaseUrl ->
                httpClient
                    .post("$targetBaseUrl/deleteWebhook") {
                        parameter("drop_pending_updates", false)
                    }.body<TgResponse<Boolean>>()
            }
        return response.ok
    }
}
