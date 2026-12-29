package com.rubeacon.api.service

import com.rubeacon.api.db.MinecraftInstances
import com.rubeacon.common.redis.RedisNamespaces
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import redis.clients.jedis.JedisPooled
import java.security.MessageDigest
import java.time.OffsetDateTime

/**
 * 마인크래프트 인스턴스의 SHA-256 토큰 인증 및 실시간 상태(ONLINE/OFFLINE/STALE) 라이프사이클 관리 서비스.
 */
class InstanceAuthService {

    /**
     * 원문 토큰을 SHA-256 16진수 소문자 문자열로 해싱함.
     * DB 유출 시에도 원문 토큰이 노출되지 않도록 단방향 암호화하여 저장/비교함.
     */
    fun hashToken(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(token.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * WSS 핸드셰이크 시 인스턴스 인증을 수행함.
     *
     * @param tenantId 요청 헤더의 X-Tenant-Id
     * @param instanceId 요청 헤더의 X-Instance-Id
     * @param token 요청 헤더의 X-Instance-Token (원문)
     * @return DB에 등록된 token_hash와 일치하고 테넌트가 부합하면 true
     */
    fun authenticate(tenantId: String, instanceId: String, token: String): Boolean = transaction {
        val expectedHash = hashToken(token)
        val actualHash = MinecraftInstances
            .select(MinecraftInstances.tokenHash)
            .where { (MinecraftInstances.id eq instanceId) and (MinecraftInstances.tenantId eq tenantId) }
            .singleOrNull()
            ?.get(MinecraftInstances.tokenHash) ?: return@transaction false
        MessageDigest.isEqual(actualHash.toByteArray(Charsets.UTF_8), expectedHash.toByteArray(Charsets.UTF_8))
    }

    /**
     * 인스턴스의 온라인 상태 및 하트비트 시각을 갱신함.
     */
    fun updateStatus(instanceId: String, status: String, updateHeartbeat: Boolean = false): Unit = transaction {
        val now = OffsetDateTime.now()
        MinecraftInstances.update({ MinecraftInstances.id eq instanceId }) {
            it[MinecraftInstances.status] = status
            it[MinecraftInstances.updatedAt] = now
            if (updateHeartbeat) {
                it[MinecraftInstances.lastHeartbeatAt] = now
            }
        }
    }

    /**
     * Redis Presence 키가 만료되었으나 RDB에 여전히 ONLINE으로 남아있는 고아 세션을 STALE로 일괄 정리함.
     * 분산 락 + Redis mget 배치 조회로 다중 파드 중복 실행 및 N+1 RTT를 제거함 (H-09).
     *
     * @return STALE로 전이된 고아 인스턴스 수
     */
    fun reapStaleInstances(jedis: JedisPooled): Int {
        val lockToken = java.util.UUID.randomUUID().toString()
        val locked = runCatching {
            jedis.set(
                RedisNamespaces.LOCK_STALE_INSTANCE_REAPER,
                lockToken,
                redis.clients.jedis.params.SetParams.setParams().nx().ex(50L)
            ) == "OK"
        }.getOrDefault(false)
        if (!locked) return 0

        try {
            val onlineIds = transaction {
                MinecraftInstances.select(MinecraftInstances.id)
                    .where { MinecraftInstances.status eq "ONLINE" }
                    .map { it[MinecraftInstances.id] }
            }
            if (onlineIds.isEmpty()) return 0

            val keys = onlineIds.map { RedisNamespaces.instanceHeartbeatKey(it) }.toTypedArray()
            val presenceValues = jedis.mget(*keys)
            val staleIds = onlineIds.filterIndexed { idx, _ ->
                presenceValues.getOrNull(idx) == null
            }
            if (staleIds.isEmpty()) return 0

            val now = OffsetDateTime.now()
            val staleCutoff = now.minusSeconds(RedisNamespaces.HEARTBEAT_TTL_SECONDS)
            return transaction {
                // 리퍼 도중 재연결된 인스턴스를 STALE로 덮어쓰지 않도록 lastHeartbeatAt 유예 조건 추가
                MinecraftInstances.update({
                    (MinecraftInstances.id inList staleIds) and
                        (MinecraftInstances.status eq "ONLINE") and
                        (MinecraftInstances.lastHeartbeatAt.isNull() or (MinecraftInstances.lastHeartbeatAt less staleCutoff))
                }) {
                    it[status] = "STALE"
                    it[updatedAt] = now
                }
            }
        } finally {
            runCatching {
                val releaseLua = "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end"
                jedis.eval(releaseLua, listOf(RedisNamespaces.LOCK_STALE_INSTANCE_REAPER), listOf(lockToken))
            }
        }
    }
}
