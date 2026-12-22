package com.rubeacon.bot

import com.rubeacon.common.redis.RedisNamespaces
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GuildTenantResolverTest : BaseBotIntegrationTest() {

    private lateinit var resolver: GuildTenantResolver

    @BeforeEach
    fun setUp() {
        jedis.flushAll()
        execWriteSql("DELETE FROM discord_panels; DELETE FROM chat_relay_configs; DELETE FROM tenants;")
        resolver = GuildTenantResolver(jedis, readRepository)
    }

    @Test
    fun `등록된 길드는 DB에서 해석 후 Redis 캐싱되고 미등록 길드는 null과 네거티브 캐시가 적용되어야 한다`() = runBlocking {
        val sampleGuild = "111222333444555666"
        val unknownGuild = "999888777666555444"
        execWriteSql("INSERT INTO tenants(id, name, discord_guild_id) VALUES ('tenant_g1', 'G1', '$sampleGuild');")

        assertEquals("tenant_g1", resolver.resolveTenantId(sampleGuild))
        assertEquals("tenant_g1", jedis.get(GuildTenantResolver.guildTenantKey(sampleGuild)))
        assertEquals(sampleGuild, resolver.resolveGuildId("tenant_g1"))

        assertNull(resolver.resolveTenantId(unknownGuild))
        assertEquals("__NONE__", jedis.get(GuildTenantResolver.guildTenantKey(unknownGuild)))
        assertTrue(jedis.ttl(GuildTenantResolver.guildTenantKey(unknownGuild)) in 1..30L)

        // 잘못된 Snowflake 형식 -> 즉시 null
        assertNull(resolver.resolveTenantId("not-a-snowflake"))
        assertNull(resolver.resolveTenantId(null))
    }

    @Test
    fun `채팅 릴레이 설정 및 패널 모달은 테넌트 격리를 준수해 조회되고 캐싱되어야 한다`() = runBlocking {
        val sampleGuildA = "222333444555666777"
        val sampleGuildB = "333444555666777888"
        val sampleChannel = "444555666777888999"
        execWriteSql(
            """
            INSERT INTO tenants(id, name, discord_guild_id) VALUES ('tenant_a', 'A', '$sampleGuildA');
            INSERT INTO tenants(id, name, discord_guild_id) VALUES ('tenant_b', 'B', '$sampleGuildB');
            INSERT INTO chat_relay_configs(tenant_id, enabled, discord_channel_id) VALUES ('tenant_a', true, '$sampleChannel');
            INSERT INTO discord_panels(id, tenant_id, channel_id, message_id, title, buttons, modal_schema)
            VALUES (
                'pnl_1', 'tenant_a', '$sampleChannel', 'msg_100', '신청 패널',
                '[{"customId":"btn_apply","label":"신청","style":"PRIMARY"}]'::jsonb,
                '{"customId":"modal_apply","title":"가입 신청","fields":[{"customId":"nick","label":"닉네임","style":"SHORT","required":true}]}'::jsonb
            );
            """.trimIndent()
        )

        val relay = resolver.resolveChatRelayConfig("tenant_a")
        assertNotNull(relay)
        assertTrue(relay.enabled)
        assertEquals(sampleChannel, relay.discordChannelId)
        assertNotNull(jedis.get(RedisNamespaces.chatRelayConfigKey("tenant_a")))
        assertNull(resolver.resolveChatRelayConfig("tenant_b"))

        val modalA = resolver.resolveModalSchema("tenant_a", "btn_apply", "msg_100")
        assertNotNull(modalA)
        assertEquals("modal_apply", modalA.customId)

        // 타 테넌트는 동일 customId로 접근 불가 (IDOR 차단)
        assertNull(resolver.resolveModalSchema("tenant_b", "btn_apply", "msg_100"))
    }
}
