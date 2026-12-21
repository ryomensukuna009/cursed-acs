package com.tom.rv2ide.artificial.hermes

/**
 * Snapshot of live & final streaming token telemetry for a Hermes turn routed through [LocalAgentLlmProxy].
 */
data class TurnTelemetrySnapshot(
    val firstUpstreamTokenTtftMs: Long,
    val totalOutputTokens: Int,
    val liveOutputTokens: Int,
    val activeStreamMs: Long,
    val liveTokensPerSecond: Double,
    val finalTokensPerSecond: Double
)

/**
 * Thread-safe accumulator tracking active upstream LLM streaming windows (excluding idle tool-execution
 * gaps and TTFT wait time) to report accurate `liveTokensPerSecond` and `firstUpstreamTokenTtftMs`.
 */
internal class TurnTelemetryState {
    private val lock = Any()
    private var firstUpstreamTokenTtftMs: Long = 0L
    private var totalOutputTokens: Int = 0
    private var streamedOutputTokens: Int = 0
    private var streamedActiveMs: Long = 0L
    private var fallbackOutputTokens: Int = 0
    private var fallbackElapsedMs: Long = 0L
    private var activeCallStartMs: Long = 0L
    private var activeCallFirstTokenMs: Long = 0L
    private var activeCallLastChunkMs: Long = 0L
    private var activeCallStreamChars: Int = 0

    fun onCallStarted(startMs: Long) {
        synchronized(lock) {
            activeCallStartMs = startMs
            activeCallFirstTokenMs = 0L
            activeCallLastChunkMs = 0L
            activeCallStreamChars = 0
        }
    }

    fun onFirstToken(callStartMs: Long, firstTokenMs: Long) {
        synchronized(lock) {
            if (activeCallFirstTokenMs == 0L) {
                activeCallFirstTokenMs = firstTokenMs
            }
            activeCallLastChunkMs = firstTokenMs
            if (firstUpstreamTokenTtftMs == 0L) {
                firstUpstreamTokenTtftMs = (firstTokenMs - callStartMs).coerceAtLeast(1L)
            }
        }
    }

    fun onStreamChars(deltaChars: Int, chunkMs: Long = System.currentTimeMillis()) {
        if (deltaChars <= 0) return
        synchronized(lock) {
            activeCallStreamChars += deltaChars
            if (chunkMs > activeCallLastChunkMs) {
                activeCallLastChunkMs = chunkMs
            }
        }
    }

    fun onCallCompleted(
        callStartMs: Long,
        callFirstTokenMs: Long,
        callEndMs: Long,
        outTokens: Int
    ) {
        synchronized(lock) {
            if (firstUpstreamTokenTtftMs == 0L && outTokens > 0) {
                firstUpstreamTokenTtftMs = (callEndMs - callStartMs).coerceAtLeast(1L)
            }
            totalOutputTokens += outTokens
            if (callFirstTokenMs > 0L) {
                val effectiveEndMs = if (activeCallLastChunkMs >= callFirstTokenMs && (callEndMs - activeCallLastChunkMs) > 600L) {
                    activeCallLastChunkMs
                } else {
                    callEndMs
                }
                streamedOutputTokens += outTokens
                streamedActiveMs += (effectiveEndMs - callFirstTokenMs).coerceAtLeast(25L)
            } else if (outTokens > 0) {
                fallbackOutputTokens += outTokens
                fallbackElapsedMs += (callEndMs - callStartMs).coerceAtLeast(50L)
            }
            activeCallStartMs = 0L
            activeCallFirstTokenMs = 0L
            activeCallLastChunkMs = 0L
            activeCallStreamChars = 0
        }
    }

    fun snapshot(nowMs: Long = System.currentTimeMillis()): TurnTelemetrySnapshot {
        synchronized(lock) {
            val activeEstTokens = if (activeCallStreamChars > 0) ((activeCallStreamChars + 3) / 4).coerceAtLeast(1) else 0
            val liveOut = totalOutputTokens + activeEstTokens
            // Only compute live tok/s from active upstream LLM streaming windows (never from
            // TTFT-polluted fallbackElapsedMs or idle tool-execution wall-clock gaps).
            val (rateTokens, rateMs) = if (streamedActiveMs > 0L || activeCallFirstTokenMs > 0L) {
                val liveStreamMs = if (activeCallFirstTokenMs > 0L) {
                    val effectiveEnd = if (activeCallLastChunkMs >= activeCallFirstTokenMs && (nowMs - activeCallLastChunkMs) > 600L) {
                        activeCallLastChunkMs
                    } else {
                        nowMs
                    }
                    (effectiveEnd - activeCallFirstTokenMs).coerceAtLeast(25L)
                } else 0L
                (streamedOutputTokens + activeEstTokens) to (streamedActiveMs + liveStreamMs)
            } else {
                0 to 0L
            }
            val liveRate = if (rateTokens > 0 && rateMs > 0L) {
                rateTokens / (rateMs.coerceAtLeast(100L) / 1000.0)
            } else 0.0

            val (finalTokens, finalMs) = if (streamedActiveMs > 0L) {
                streamedOutputTokens to streamedActiveMs
            } else {
                fallbackOutputTokens to fallbackElapsedMs
            }
            val finalRate = if (finalTokens > 0 && finalMs > 0L) {
                finalTokens / (finalMs.coerceAtLeast(100L) / 1000.0)
            } else 0.0

            return TurnTelemetrySnapshot(
                firstUpstreamTokenTtftMs = firstUpstreamTokenTtftMs,
                totalOutputTokens = totalOutputTokens,
                liveOutputTokens = liveOut,
                activeStreamMs = finalMs,
                liveTokensPerSecond = liveRate,
                finalTokensPerSecond = finalRate
            )
        }
    }
}
