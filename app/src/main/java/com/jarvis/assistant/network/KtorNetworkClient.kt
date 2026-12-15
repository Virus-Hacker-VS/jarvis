package com.jarvis.assistant.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import java.util.concurrent.TimeUnit

/**
 * Shared Ktor + OkHttp + Kotlinx Serialization HTTP/WebSocket client for JARVIS.
 */
object KtorNetworkClient {

    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        explicitNulls = false
    }

    val httpClient: HttpClient by lazy {
        HttpClient(OkHttp) {
            engine {
                config {
                    connectTimeout(15, TimeUnit.SECONDS)
                    readTimeout(45, TimeUnit.SECONDS)
                    writeTimeout(30, TimeUnit.SECONDS)
                }
            }
            install(ContentNegotiation) {
                json(json)
            }
            install(HttpTimeout) {
                requestTimeoutMillis = 45_000L
                connectTimeoutMillis = 15_000L
                socketTimeoutMillis = 45_000L
            }
            install(WebSockets)
        }
    }

    suspend fun postJson(
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap()
    ): Result<String> = runCatching {
        val response = httpClient.post(url) {
            contentType(ContentType.Application.Json)
            headers.forEach { (k, v) -> header(k, v) }
            setBody(body)
        }
        response.bodyAsText()
    }

    suspend fun getText(
        url: String,
        headers: Map<String, String> = emptyMap()
    ): Result<String> = runCatching {
        val response = httpClient.get(url) {
            headers.forEach { (k, v) -> header(k, v) }
        }
        response.bodyAsText()
    }
}
