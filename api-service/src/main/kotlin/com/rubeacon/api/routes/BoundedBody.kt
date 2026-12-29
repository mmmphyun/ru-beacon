package com.rubeacon.api.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream

class PayloadTooLargeException(val maxBytes: Int) : RuntimeException("Payload exceeds $maxBytes bytes")

@PublishedApi
internal val sharedBoundedJson = Json { ignoreUnknownKeys = true }

/**
 * chunked 인코딩을 포함해 요청 본문을 maxBytes 상한까지 스트리밍으로 읽음 (H-02).
 * 상한 초과 시 즉시 PayloadTooLargeException을 던져 힙 OOM을 차단함.
 */
suspend fun ApplicationCall.readUtf8BoundedOrThrow(maxBytes: Int): String {
    val channel = receiveChannel()
    val buffer = ByteArray(4096)
    val out = ByteArrayOutputStream(minOf(maxBytes, 8192))
    var total = 0
    while (true) {
        val read = channel.readAvailable(buffer, 0, buffer.size)
        if (read == -1) break
        total += read
        if (total > maxBytes) {
            throw PayloadTooLargeException(maxBytes)
        }
        out.write(buffer, 0, read)
    }
    return out.toString(Charsets.UTF_8.name())
}

/**
 * 본문 바이트 상한 검증을 포함한 JSON 역직렬화 헬퍼.
 * 초과 시 413, 파싱 실패 시 400 응답 후 null 반환.
 */
suspend inline fun <reified T> ApplicationCall.receiveJsonBounded(maxBytes: Int = 131_072): T? {
    val raw = try {
        readUtf8BoundedOrThrow(maxBytes)
    } catch (_: PayloadTooLargeException) {
        respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to "요청 본문 크기 상한(${maxBytes}B)을 초과했습니다."))
        return null
    }
    if (raw.isBlank()) {
        respond(HttpStatusCode.BadRequest, mapOf("error" to "요청 본문이 비어 있습니다."))
        return null
    }
    return try {
        sharedBoundedJson.decodeFromString<T>(raw)
    } catch (_: Exception) {
        respond(HttpStatusCode.BadRequest, mapOf("error" to "유효하지 않은 JSON 요청 형식입니다."))
        null
    }
}
