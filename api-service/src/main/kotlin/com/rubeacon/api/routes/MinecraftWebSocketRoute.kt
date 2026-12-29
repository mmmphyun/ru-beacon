package com.rubeacon.api.routes

import com.rubeacon.api.redis.RedisEventPublisher
import com.rubeacon.api.service.InstanceAuthService
import com.rubeacon.api.service.SessionRegistry
import com.rubeacon.api.service.TokenBucketRateLimiter
import com.rubeacon.common.event.EventEnvelope
import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.common.transport.ChatRelayPayload
import com.rubeacon.common.transport.CommandResponsePayload
import com.rubeacon.common.transport.Opcode
import com.rubeacon.common.transport.TransportConstants
import com.rubeacon.common.transport.WebSocketFrame
import io.ktor.server.routing.Route
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory

private val wsLog = LoggerFactory.getLogger("MinecraftWebSocketRoute")

private fun sanitizeDiscordMentions(text: String): String =
    text.replace("@everyone", "@\u200Beveryone")
        .replace("@here", "@\u200Bhere")

/**
 * 마인크래프트 플러그인용 외부 WSS 인그레스 엔드포인트 라우트.
 *
 * docs/specs/EVENT_CONTRACTS.md §9.2 규격을 준수함:
 * 1. 핸드셰이크 시 인스턴스 토큰 SHA-256 해시 검증 및 실패 시 Close Code 4003 반환
 * 2. 세션 수명주기 동안 온라인 상태 갱신 및 메모리 레지스트리 등록
 * 3. 전 프레임(PING/EVENT/CHAT_RELAY/COMMAND_RES) 20/s 레이트리밋 적용
 * 4. EVENT 프레임은 EventEnvelope·테넌트 일치 검증 후 공유 스트림(`stream:events:all`)으로 발행
 */
fun Route.minecraftWebSocketRoutes(
    authService: InstanceAuthService,
    sessionRegistry: SessionRegistry,
    redisPublisher: RedisEventPublisher,
    rateLimiter: TokenBucketRateLimiter? = null,
    wsFrameRateLimitCapacity: Long = 20L,
    wsFrameRateLimitRefillRate: Double = 20.0,
    dailyEventQuotaLimit: Long = 5_000L,
    onWsRateLimited: () -> Unit = {},
    onDailyQuotaBlocked: () -> Unit = {}
) {
    webSocket(TransportConstants.WS_PATH_MINECRAFT_V1) {
        val tenantId = call.request.headers[TransportConstants.HEADER_TENANT_ID]
            ?: call.parameters["tenant_id"]
        val instanceId = call.request.headers[TransportConstants.HEADER_INSTANCE_ID]
            ?: call.parameters["instance_id"]
        val token = call.request.headers[TransportConstants.HEADER_INSTANCE_TOKEN]

        // 1. 필수 헤더 누락 또는 인증 실패 시 즉시 세션 종료 (Close Code 4003)
        val authenticated = !tenantId.isNullOrBlank() && !instanceId.isNullOrBlank() && !token.isNullOrBlank() &&
            withContext(Dispatchers.IO) { authService.authenticate(tenantId, instanceId, token) }
        if (!authenticated) {
            close(CloseReason(TransportConstants.CLOSE_CODE_FORBIDDEN.toShort(), "인증 실패: 유효하지 않은 인스턴스 토큰"))
            return@webSocket
        }
        val safeTenantId = tenantId!!
        val safeInstanceId = instanceId!!

        // 2. 인증 성공: 세션 등록 및 상태를 ONLINE으로 전이
        sessionRegistry.register(safeInstanceId, safeTenantId, this)
        withContext(Dispatchers.IO) { authService.updateStatus(safeInstanceId, "ONLINE", updateHeartbeat = true) }
        try {
            redisPublisher.recordHeartbeat(safeInstanceId)
        } catch (_: Exception) {
            // Redis 일시 장애 격리
        }

        try {
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                val text = frame.readText()
                val wsFrame = try {
                    RuBeaconJson.default.decodeFromString<WebSocketFrame>(text).also { it.validate() }
                } catch (_: Exception) {
                    continue // 잘못된 프레임 무시
                }

                // 제어 프레임(PING/COMMAND_RES)과 데이터 프레임(EVENT/CHAT_RELAY) 레이트리밋 버킷 분리 (C-06)
                when (wsFrame.op) {
                    Opcode.PING, Opcode.COMMAND_RES -> {
                        val ctrlAllowed = rateLimiter?.check(
                            key = RedisNamespaces.wsControlRateLimitKey(safeTenantId, safeInstanceId),
                            capacity = 30L,
                            refillRatePerSec = 10.0
                        )?.allowed ?: true
                        if (!ctrlAllowed) {
                            onWsRateLimited()
                            wsLog.warn("WSS 제어 프레임 레이트리밋 초과 드롭: op={}, tenantId={}, instanceId={}", wsFrame.op, safeTenantId, safeInstanceId)
                            continue
                        }
                    }
                    Opcode.EVENT, Opcode.CHAT_RELAY -> {
                        val dataAllowed = rateLimiter?.check(
                            key = "ratelimit:ws:$safeTenantId",
                            capacity = wsFrameRateLimitCapacity,
                            refillRatePerSec = wsFrameRateLimitRefillRate
                        )?.allowed ?: true
                        if (!dataAllowed) {
                            onWsRateLimited()
                            wsLog.warn("WSS 데이터 프레임 레이트리밋 초과 드롭: op={}, tenantId={}, instanceId={}", wsFrame.op, safeTenantId, safeInstanceId)
                            continue
                        }
                    }
                    else -> Unit
                }

                when (wsFrame.op) {
                    Opcode.PING -> {
                        try {
                            redisPublisher.recordHeartbeat(instanceId)
                        } catch (_: Exception) {
                            // 장애 격리
                        }
                        val pong = WebSocketFrame.pong(wsFrame.traceId)
                        send(Frame.Text(RuBeaconJson.default.encodeToString(pong)))
                    }

                    Opcode.EVENT -> {
                        try {
                            val envelope = wsFrame.decodePayload<EventEnvelope>()
                            envelope.validate()
                            if (envelope.tenantId != tenantId ||
                                envelope.sourceInstanceId != instanceId ||
                                envelope.source != EventEnvelope.SOURCE_MINECRAFT
                            ) {
                                wsLog.warn(
                                    "[Security] 크로스 테넌트/위조 EVENT 드롭: authTenant={}, payloadTenant={}, authInst={}, payloadInst={}, source={}",
                                    tenantId, envelope.tenantId, instanceId, envelope.sourceInstanceId, envelope.source
                                )
                                continue
                            }
                            if (!redisPublisher.tryConsumeDailyEventQuota(tenantId, dailyEventQuotaLimit)) {
                                onDailyQuotaBlocked()
                                wsLog.warn("테넌트 일일 이벤트 쿼터 초과 드롭: tenantId={}, limit={}", tenantId, dailyEventQuotaLimit)
                                continue
                            }
                            val normalizedIdemp = "$tenantId:${envelope.idempotencyKey.removePrefix("$tenantId:")}"
                            val verifiedEnvelope = envelope.copy(idempotencyKey = normalizedIdemp)
                            redisPublisher.publishEvent(tenantId, RuBeaconJson.default.encodeToString(verifiedEnvelope))
                        } catch (e: Exception) {
                            wsLog.warn("잘못된 EVENT 프레임 드롭: tenantId={}, instanceId={}, reason={}", tenantId, instanceId, e.message)
                        }
                    }

                    Opcode.CHAT_RELAY -> {
                        try {
                            val chatPayload = wsFrame.decodePayload<ChatRelayPayload>()
                            val sanitized = chatPayload.copy(
                                direction = "MC_TO_DISCORD",
                                instanceId = instanceId,
                                channelId = null,
                                avatarUrl = null,
                                author = sanitizeDiscordMentions(chatPayload.author).take(64),
                                message = sanitizeDiscordMentions(chatPayload.message).take(1000)
                            )
                            redisPublisher.publishChatRelay(tenantId, instanceId, sanitized)
                        } catch (_: Exception) {
                            // 장애 격리: 세션 파괴 방지
                        }
                    }

                    Opcode.COMMAND_RES -> {
                        // 수신된 명령어 실행 결과를 stream:commands:result 스트림으로 발행
                        try {
                            val resPayload = wsFrame.decodePayload<CommandResponsePayload>()
                            if (resPayload.requestId.isBlank() || resPayload.requestId.length > 128) {
                                continue
                            }
                            redisPublisher.publishCommandResult(
                                requestId = resPayload.requestId,
                                success = resPayload.success,
                                output = resPayload.output.take(4_000),
                                traceId = wsFrame.traceId,
                                instanceId = safeInstanceId
                            )
                        } catch (_: Exception) {
                            // 장애 격리: 세션 파괴 방지
                        }
                    }

                    else -> {
                        // 기타 미지원 프레임 무시
                    }
                }
            }
        } finally {
            // 3. 세션 종료 시 레지스트리에서 제거하고, 현재 세션이 마지막 활성 세션이었을 때만 OFFLINE으로 갱신
            // 재연결 시 이전 세션의 종료 처리가 신규 세션의 ONLINE 상태를 덮어쓰는 레이스 컨디션을 방지함.
            val removed = sessionRegistry.unregister(safeInstanceId, this)
            if (removed) {
                withContext(Dispatchers.IO) { authService.updateStatus(safeInstanceId, "OFFLINE") }
                try {
                    redisPublisher.clearHeartbeat(safeInstanceId)
                } catch (_: Exception) {
                    // 장애 격리
                }
            }
        }
    }
}
