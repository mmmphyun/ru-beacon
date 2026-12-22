package com.rubeacon.bot.consumer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * 채널당 고정 윈도우(기본 5초 4건) 초과 메시지를 버퍼링해 요약 1건으로 병합 발송하는 스로틀러.
 * OOM 방어를 위해 채널당 최대 20건, 전체 최대 1,000채널 상한을 강제함.
 */
class ChannelThrottleBuffer(
    private val windowMs: Long = 5_000L,
    private val maxImmediatePerWindow: Int = 4,
    private val maxLinesPerChannel: Int = 20,
    private val maxChannels: Int = 1_000,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private val log = LoggerFactory.getLogger(ChannelThrottleBuffer::class.java)

    private class ChannelState(var windowStartMs: Long, var sentCount: Int) {
        val pendingLines = mutableListOf<String>()
        var flushJob: Job? = null
    }

    private val states = ConcurrentHashMap<String, ChannelState>()

    private fun evictExpiredIfNeeded(now: Long) {
        if (states.size < maxChannels) return
        states.entries.removeIf { (_, st) ->
            synchronized(st) {
                st.pendingLines.isEmpty() && (now - st.windowStartMs >= windowMs) && st.flushJob?.isActive != true
            }
        }
    }

    /**
     * 즉시 발송 가능하면 true를 반환하고 카운트를 증가시킴.
     */
    fun tryAcquireImmediate(channelId: String): Boolean {
        val now = nowMs()
        evictExpiredIfNeeded(now)
        val state = states.compute(channelId) { _, existing ->
            if (existing == null) {
                if (states.size >= maxChannels) return@compute null
                ChannelState(now, 0)
            } else {
                if (now - existing.windowStartMs >= windowMs) {
                    existing.windowStartMs = now
                    existing.sentCount = 0
                }
                existing
            }
        } ?: return false

        synchronized(state) {
            if (state.sentCount < maxImmediatePerWindow) {
                state.sentCount++
                return true
            }
            return false
        }
    }

    /**
     * 초과 메시지를 채널 버퍼에 적재하고 윈도우 종료 시 단일 요약 발송을 예약함.
     */
    fun enqueueSummary(
        channelId: String,
        summaryLine: String,
        scope: CoroutineScope,
        onFlush: suspend (channelId: String, mergedSummary: String, count: Int) -> Unit
    ): Boolean {
        val now = nowMs()
        evictExpiredIfNeeded(now)
        val state = states.compute(channelId) { _, existing ->
            existing ?: if (states.size >= maxChannels) null else ChannelState(now, maxImmediatePerWindow)
        } ?: return false
        val cleanLine = summaryLine.replace("\r", "").replace("\n", " ").take(120)

        synchronized(state) {
            if (state.pendingLines.size >= maxLinesPerChannel) {
                return false
            }
            state.pendingLines.add(cleanLine)
            if (state.flushJob == null || state.flushJob?.isActive != true) {
                val remainingMs = (windowMs - (now - state.windowStartMs)).coerceAtLeast(10L)
                state.flushJob = scope.launch {
                    delay(remainingMs)
                    val batch: List<String>
                    synchronized(state) {
                        batch = state.pendingLines.toList()
                        state.pendingLines.clear()
                        state.windowStartMs = nowMs()
                        state.sentCount = if (batch.isNotEmpty()) 1 else 0
                    }
                    if (batch.isNotEmpty()) {
                        val merged = buildString {
                            append("**[요약 알림]** 최근 ${batch.size}건이 병합되었습니다:\n")
                            batch.forEach { append("- ").append(it).append('\n') }
                        }.trim().take(1900)
                        runCatching { onFlush(channelId, merged, batch.size) }
                            .onFailure { log.warn("채널 요약 병합 발송 실패: channelId={}, error={}", channelId, it.message) }
                    }
                }
            }
        }
        return true
    }

    fun close() {
        states.values.forEach { state ->
            synchronized(state) {
                state.flushJob?.cancel()
                state.pendingLines.clear()
            }
        }
        states.clear()
    }
}
