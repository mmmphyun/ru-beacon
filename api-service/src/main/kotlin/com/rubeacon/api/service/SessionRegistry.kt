package com.rubeacon.api.service

import com.rubeacon.common.redis.RedisNamespaces
import com.rubeacon.common.serialization.RuBeaconJson
import com.rubeacon.common.transport.ChatRelayBroadcastMessage
import com.rubeacon.common.transport.CommandBroadcastMessage
import com.rubeacon.common.transport.CommandRequestPayload
import com.rubeacon.common.transport.DiscordDeliveredBroadcastMessage
import com.rubeacon.common.transport.WebSocketFrame
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.JedisPubSub
import java.util.concurrent.ConcurrentHashMap

private data class RegisteredSession(
    val tenantId: String,
    val session: DefaultWebSocketServerSession
)

/**
 * 활성화된 마인크래프트 인스턴스 WebSocket 세션들을 원자적으로 관리하는 인메모리 레지스트리.
 */
class SessionRegistry {
    private val log = LoggerFactory.getLogger(SessionRegistry::class.java)
    private val sessions = ConcurrentHashMap<String, RegisteredSession>()

    @Volatile
    private var pubSub: JedisPubSub? = null
    @Volatile
    private var stopped: Boolean = false
    private var subscriberJob: Job? = null

    /**
     * 신규 인스턴스 세션을 등록함. 동일 인스턴스 ID의 기존 연결은 덮어쓰고 종료함.
     */
    fun register(instanceId: String, tenantId: String, session: DefaultWebSocketServerSession) {
        val old = sessions.put(instanceId, RegisteredSession(tenantId, session))
        if (old != null && old.session != session) {
            old.session.launch {
                runCatching {
                    old.session.close(CloseReason(4009.toShort(), "Superseded by new session"))
                }
            }
        }
    }

    fun hasSession(instanceId: String): Boolean = sessions.containsKey(instanceId)

    /**
     * 특정 인스턴스 세션이 로컬에 존재하며 지정 테넌트와 일치하는지 확인함 (Fail-Closed).
     */
    fun hasSessionForTenant(instanceId: String, tenantId: String?): Boolean {
        if (tenantId.isNullOrBlank()) return false
        return sessions[instanceId]?.tenantId == tenantId
    }

    fun getSession(instanceId: String): DefaultWebSocketServerSession? = sessions[instanceId]?.session

    /**
     * 연결이 끊긴 인스턴스 세션을 원자적으로 해제함.
     */
    fun unregister(instanceId: String, session: DefaultWebSocketServerSession? = null): Boolean {
        if (session == null) {
            return sessions.remove(instanceId) != null
        }
        var removed = false
        sessions.computeIfPresent(instanceId) { _, entry ->
            if (entry.session === session) {
                removed = true
                null
            } else {
                entry
            }
        }
        return removed
    }

    suspend fun send(instanceId: String, frame: WebSocketFrame): Boolean {
        val entry = sessions[instanceId] ?: return false
        val text = RuBeaconJson.default.encodeToString(frame)
        return try {
            entry.session.send(Frame.Text(text))
            true
        } catch (_: Exception) {
            unregister(instanceId, entry.session)
            false
        }
    }

    /**
     * 현재 활성화된 세션 수.
     */
    val activeCount: Int
        get() = sessions.size

    /**
     * 등록된 인스턴스 목록.
     */
    val connectedInstanceIds: Set<String>
        get() = sessions.keys

    /**
     * Redis Pub/Sub 브로드캐스트 채널을 구독하여 다른 Pod에서 전달된 명령·ACK·채팅을 로컬 세션으로 라우팅함.
     * 연결 단절 시 지수 백오프(1s - 30s)로 자동 재연결함.
     */
    fun startBroadcastSubscriber(jedis: JedisPooled, scope: CoroutineScope): Job {
        stopped = false
        val job = scope.launch(Dispatchers.IO) {
            var backoffMs = 1_000L
            while (isActive && !stopped) {
                val ps = object : JedisPubSub() {
                    override fun onSubscribe(channel: String?, subscribedChannels: Int) {
                        backoffMs = 1_000L
                    }

                    override fun onMessage(channel: String?, message: String?) {
                        if (message.isNullOrBlank()) return

                        when (channel) {
                            RedisNamespaces.PUBSUB_DISCORD_DELIVERED -> {
                                scope.launch {
                                    try {
                                        val deliveryMsg = RuBeaconJson.default.decodeFromString<DiscordDeliveredBroadcastMessage>(message)
                                        val frame = WebSocketFrame.discordDelivered(
                                            payload = deliveryMsg.payload,
                                            traceId = deliveryMsg.payload.eventId
                                        )
                                        val targetInstance = deliveryMsg.instanceId
                                        if (!targetInstance.isNullOrBlank()) {
                                            if (hasSessionForTenant(targetInstance, deliveryMsg.tenantId)) {
                                                send(targetInstance, frame)
                                            }
                                        } else {
                                            for ((id, entry) in sessions) {
                                                if (entry.tenantId == deliveryMsg.tenantId) {
                                                    send(id, frame)
                                                }
                                            }
                                        }
                                    } catch (e: Exception) {
                                        log.warn("DISCORD_DELIVERED 브로드캐스트 수신 처리 실패: {}", e.message)
                                    }
                                }
                            }

                            RedisNamespaces.PUBSUB_CHAT_RELAY -> {
                                scope.launch {
                                    try {
                                        val chatMsg = RuBeaconJson.default.decodeFromString<ChatRelayBroadcastMessage>(message)
                                        if (chatMsg.payload.direction == "DISCORD_TO_MC") {
                                            val frame = WebSocketFrame.chatRelay(
                                                payload = chatMsg.payload,
                                                traceId = "chat_${System.currentTimeMillis()}"
                                            )
                                            val targetInstance = chatMsg.instanceId
                                            if (!targetInstance.isNullOrBlank()) {
                                                if (hasSessionForTenant(targetInstance, chatMsg.tenantId)) {
                                                    send(targetInstance, frame)
                                                }
                                            } else {
                                                for ((id, entry) in sessions) {
                                                    if (entry.tenantId == chatMsg.tenantId) {
                                                        send(id, frame)
                                                    }
                                                }
                                            }
                                        }
                                    } catch (e: Exception) {
                                        log.warn("CHAT_RELAY 브로드캐스트 수신 처리 실패: {}", e.message)
                                    }
                                }
                            }

                            RedisNamespaces.PUBSUB_COMMANDS_BROADCAST -> {
                                scope.launch {
                                    try {
                                        val broadcast = RuBeaconJson.default.decodeFromString<CommandBroadcastMessage>(message)
                                        if (broadcast.tenantId.isNullOrBlank()) {
                                            log.warn("[Security] tenant_id 누락 브로드캐스트 명령 차단: instanceId={}, requestId={}", broadcast.instanceId, broadcast.requestId)
                                        } else {
                                            val frame = WebSocketFrame.commandReq(
                                                payload = CommandRequestPayload(
                                                    requestId = broadcast.requestId,
                                                    command = broadcast.command,
                                                    args = broadcast.args
                                                ),
                                                traceId = broadcast.correlationId ?: broadcast.requestId
                                            )
                                            if (broadcast.instanceId == "all") {
                                                for ((id, entry) in sessions) {
                                                    if (entry.tenantId == broadcast.tenantId) {
                                                        send(id, frame)
                                                    }
                                                }
                                            } else if (hasSessionForTenant(broadcast.instanceId, broadcast.tenantId)) {
                                                send(broadcast.instanceId, frame)
                                            }
                                        }
                                    } catch (e: Exception) {
                                        log.warn("브로드캐스트 명령 수신 처리 실패: {}", e.message)
                                    }
                                }
                            }
                        }
                    }
                }
                pubSub = ps
                try {
                    jedis.subscribe(
                        ps,
                        RedisNamespaces.PUBSUB_COMMANDS_BROADCAST,
                        RedisNamespaces.PUBSUB_DISCORD_DELIVERED,
                        RedisNamespaces.PUBSUB_CHAT_RELAY
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!stopped && isActive) {
                        log.warn("Pub/Sub 구독 단절, {}ms 후 재연결 시도: {}", backoffMs, e.message)
                    }
                }
                if (!stopped && isActive) {
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                }
            }
        }
        subscriberJob = job
        return job
    }

    /**
     * Pub/Sub 브로드캐스트 구독을 해제하고 백그라운드 작업을 중단함.
     */
    fun stopBroadcastSubscriber() {
        stopped = true
        try {
            pubSub?.unsubscribe()
        } catch (_: Exception) {}
        subscriberJob?.cancel()
    }

    /**
     * Pub/Sub 브로드캐스트 구독이 실제로 Redis에 확정되었는지 여부를 반환함.
     */
    fun isBroadcastSubscribed(): Boolean = pubSub?.isSubscribed == true
}

