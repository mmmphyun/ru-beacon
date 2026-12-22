package com.rubeacon.common.redis

import kotlin.test.Test
import kotlin.test.assertEquals

class RedisNamespacesTest {

    @Test
    fun `instanceHeartbeatKey는 presence prefix를 가진 표준 키를 반환해야 한다`() {
        val instanceId = "inst_test_01"
        val expected = "presence:instance:inst_test_01"

        assertEquals(expected, RedisNamespaces.instanceHeartbeatKey(instanceId))
    }

    @Test
    fun `HEARTBEAT_TTL_SECONDS는 60초여야 한다`() {
        assertEquals(60L, RedisNamespaces.HEARTBEAT_TTL_SECONDS)
    }

    @Test
    fun `v0_2_0 공유 스트림 및 PubSub 상수가 SSOT 계약과 일치해야 한다`() {
        assertEquals("stream:events:all", RedisNamespaces.STREAM_EVENTS_ALL)
        assertEquals(50_000L, RedisNamespaces.STREAM_EVENTS_ALL_MAX_LEN)
        assertEquals("stream:events:dlq", RedisNamespaces.STREAM_EVENTS_DLQ)
        assertEquals("pubsub:workflow:invalidate", RedisNamespaces.PUBSUB_WORKFLOW_INVALIDATE)
        assertEquals("pubsub:chat:relay", RedisNamespaces.PUBSUB_CHAT_RELAY)
        assertEquals("worker-group", RedisNamespaces.GROUP_WORKER)
        assertEquals(93_600L, RedisNamespaces.DAILY_EVENT_QUOTA_TTL_SECONDS)
    }

    @Test
    fun `일일 이벤트 쿼터 및 쿨타임 키 헬퍼가 표준 형식을 반환해야 한다`() {
        assertEquals(
            "quota:events:tenant_01:2026-12-22",
            RedisNamespaces.dailyEventQuotaKey("tenant_01", "2026-12-22")
        )
        assertEquals(
            "cooldown:tenant_01:wf_01:player_01",
            RedisNamespaces.workflowCooldownKey("tenant_01", "wf_01", "player_01")
        )
        assertEquals(
            "rubeacon:chat-relay:config:tenant_01",
            RedisNamespaces.chatRelayConfigKey("tenant_01")
        )
    }
}
