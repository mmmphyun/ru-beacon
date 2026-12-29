package com.rubeacon.api.auth

import com.rubeacon.api.BaseIntegrationTest
import com.rubeacon.api.module
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DiscordOAuthCacheTest : BaseIntegrationTest() {

    @Test
    fun `invalidateGuildsCache는 전체 SCAN 없이 Hash 키와 길드 키를 O(1)로 삭제한다`() = runBlocking {
        val userId = "oauth_hash_u1"
        val guildsKey = "rubeacon:discord:user:$userId:guilds"
        val rolesHashKey = "rubeacon:discord:user:$userId:roles"
        jedis.setex(guildsKey, 300, "[]")
        jedis.hset(rolesHashKey, "111111111111111111", """["222222222222222222"]""")

        val service = DiscordOAuthService(jedis)
        service.invalidateGuildsCache(userId)

        assertNull(jedis.get(guildsKey))
        assertNull(jedis.hget(rolesHashKey, "111111111111111111"))
    }

    @Test
    fun `refresh-guilds 엔드포인트는 유저당 3회분 레이트리밋을 초과하면 429를 반환한다`() = testApplication {
        System.setProperty("DEV_MOCK_AUTH", "true")
        jedis.del("ratelimit:refresh-guilds:user:dev_admin_01")
        application {
            module(database = database, jedis = jedis, startRedisCommandConsumer = false, startStaleReaper = false)
        }
        val client = createClient {}
        repeat(3) {
            assertEquals(HttpStatusCode.OK, client.post("/api/v1/auth/refresh-guilds").status)
        }
        assertEquals(HttpStatusCode.TooManyRequests, client.post("/api/v1/auth/refresh-guilds").status)
    }
}
