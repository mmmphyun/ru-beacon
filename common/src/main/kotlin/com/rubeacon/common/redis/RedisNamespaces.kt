package com.rubeacon.common.redis

/**
 * Ru-Beacon 백엔드 내부 서비스 간 통신용 Redis Streams 및 Pub/Sub 네임스페이스 정의.
 * docs/specs/EVENT_CONTRACTS.md §9 참조.
 */
object RedisNamespaces {
    const val STREAM_EVENTS_ALL = "stream:events:all"
    const val STREAM_EVENTS_ALL_MAX_LEN = 50_000L
    const val STREAM_EVENTS_DLQ = "stream:events:dlq"
    const val STREAM_COMMANDS_REQUEST = "stream:commands:request"
    const val STREAM_COMMANDS_RESULT = "stream:commands:result"
    const val STREAM_DISCORD_ACTIONS = "stream:discord:actions"

    const val PUBSUB_HEARTBEAT = "pubsub:heartbeat"
    const val PUBSUB_COMMANDS_BROADCAST = "pubsub:commands:broadcast"
    const val PUBSUB_DISCORD_DELIVERED = "pubsub:discord:delivered"
    const val PUBSUB_WORKFLOW_INVALIDATE = "pubsub:workflow:invalidate"
    const val PUBSUB_CHAT_RELAY = "pubsub:chat:relay"

    const val GROUP_WORKER = "worker-group"
    const val GROUP_API_INGRESS = "api-ingress-group"
    const val GROUP_BOT = "bot-group"

    const val STREAM_MAX_LEN = 10_000L
    const val DAILY_EVENT_QUOTA_TTL_SECONDS = 93_600L
    const val LOCK_STALE_INSTANCE_REAPER = "lock:rubeacon:stale-instance-reaper"

    val LUA_DAILY_QUOTA: String = """
        local current = redis.call('INCR', KEYS[1])
        if current == 1 then
            redis.call('EXPIRE', KEYS[1], ARGV[2])
        end
        if current > tonumber(ARGV[1]) then
            return 0
        end
        return 1
    """.trimIndent()

    /**
     * 특정 테넌트 전용 비즈니스 이벤트 스트림 키 반환.
     * 격리 수준을 테넌트 단위로 분리하여 다중 테넌트 간 이벤트 오염 및 경합을 방지함.
     */
    fun eventsStream(tenantId: String): String = "stream:events:$tenantId"

    /**
     * 무료 티어 일일 인입 이벤트 하드 쿼터 카운터 키 반환 (UTC yyyy-MM-dd 기준).
     */
    fun dailyEventQuotaKey(tenantId: String, date: String): String = "quota:events:$tenantId:$date"

    /**
     * 테넌트별 양방향 채팅 릴레이 설정 Redis 캐시 키 반환.
     */
    fun chatRelayConfigKey(tenantId: String): String = "rubeacon:chat-relay:config:$tenantId"

    /**
     * 길드별 텍스트 채널 ID 목록 캐시 키 반환.
     */
    fun discordGuildChannelsKey(guildId: String): String = "rubeacon:discord:guild:$guildId:channels"

    /**
     * 채널 ID -> 소속 길드 ID 역매핑 캐시 키 반환.
     */
    fun discordChannelGuildKey(channelId: String): String = "rubeacon:discord:channel-guild:$channelId"

    /**
     * 봇 인터랙션 유저별 쿨다운 키 반환.
     */
    fun botInteractionCooldownKey(tenantId: String, userId: String): String =
        "cooldown:bot:interaction:$tenantId:$userId"

    /**
     * WSS 제어 프레임(PING/COMMAND_RES) 전용 레이트리밋 버킷 키 반환.
     */
    fun wsControlRateLimitKey(tenantId: String, instanceId: String): String =
        "ratelimit:ws:ctrl:$tenantId:$instanceId"

    /**
     * 플레이어·워크플로우 단위 도배 방지 쿨타임 키 반환.
     */
    fun workflowCooldownKey(tenantId: String, workflowId: String, actorId: String): String =
        "cooldown:$tenantId:$workflowId:$actorId"

    const val HEARTBEAT_TTL_SECONDS = 60L

    /**
     * 마인크래프트 인스턴스의 실시간 생존 상태(Presence) 캐싱용 Redis Key 반환.
     * PING 하트비트 수신 시 TTL(60초)을 갱신하여 RDB 커넥션 부하를 차단함.
     */
    fun instanceHeartbeatKey(instanceId: String): String = "presence:instance:$instanceId"
}
