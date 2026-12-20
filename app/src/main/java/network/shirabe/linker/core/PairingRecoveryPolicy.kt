package network.shirabe.linker.core

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.ceil

/**
 * Pure rate-limit & auth-failure backoff policy aligned with Kirika Gateway's
 * `backoff_base_ms = 1000 ms` pre-auth rate limiter and `HTTP 429` `Retry-After` responses.
 */
object CompanionRateLimitPolicy {
    /** Safe fallback when a `429` response omits or sends an unparseable `Retry-After` header. */
    const val DEFAULT_RETRY_AFTER_SECONDS: Int = 2

    /** Minimum clamped `Retry-After` delay in seconds. */
    const val MIN_RETRY_AFTER_SECONDS: Int = 1

    /** Maximum clamped `Retry-After` delay in seconds. */
    const val MAX_RETRY_AFTER_SECONDS: Int = 60

    /** Minimum delay after `HTTP 401` before re-running the P-256 handshake (`> 1000 ms` Gateway `backoff_base_ms`). */
    const val AUTH_FAILURE_RETRY_DELAY_MS: Long = 1_200L

    /** Minimum backoff for background SSE / `/health` recovery loops on `HTTP 429`. */
    const val MIN_BACKGROUND_RATE_LIMIT_BACKOFF_MS: Long = 5_000L

    /** Bounded transparent retries for `HTTP 429` during interactive pairing (`beginPairing` / `pollPairingOnce`). */
    const val MAX_PAIRING_RATE_LIMIT_RETRIES: Int = 3

    /** Bounded transparent retries for `HTTP 429` during `SelfRegisterCompanionDevice`. */
    const val MAX_SYNC_RATE_LIMIT_RETRIES: Int = 2

    fun clampRetryAfterSeconds(seconds: Int): Int =
        seconds.coerceIn(MIN_RETRY_AFTER_SECONDS, MAX_RETRY_AFTER_SECONDS)

    /**
     * Parses an HTTP `Retry-After` header (delta-seconds or RFC 9110 IMF-fixdate) and clamps it
     * safely to `1..=60` seconds, returning [DEFAULT_RETRY_AFTER_SECONDS] (`2`) when absent or invalid.
     */
    fun parseRetryAfterSeconds(
        headerValue: String?,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Int = parseOptionalRetryAfterSeconds(headerValue, nowEpochMs) ?: DEFAULT_RETRY_AFTER_SECONDS

    /**
     * Parses an optional HTTP `Retry-After` header, returning `null` if absent/blank/invalid,
     * or a safely clamped `1..=60` second delay when valid.
     */
    fun parseOptionalRetryAfterSeconds(
        headerValue: String?,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Int? {
        val raw = headerValue?.trim().orEmpty()
        if (raw.isEmpty()) return null

        raw.toIntOrNull()?.let { parsed ->
            return clampRetryAfterSeconds(parsed)
        }

        val parsedDateMs = runCatching {
            ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }.getOrNull()
        if (parsedDateMs != null) {
            val deltaSeconds = ceil((parsedDateMs - nowEpochMs) / 1000.0).toInt()
            return clampRetryAfterSeconds(deltaSeconds)
        }

        return null
    }

    /**
     * Computes the safe delay in milliseconds after an `HTTP 401` before re-running the P-256 handshake.
     * Always waits at least `1,200 ms` so retries never collide with Kirika Gateway's `1,000 ms` `backoff_base_ms`.
     */
    fun authRetryDelayMs(retryAfterSeconds: Int?): Long {
        val headerMs = retryAfterSeconds?.let { clampRetryAfterSeconds(it).toLong() * 1_000L } ?: 0L
        return maxOf(AUTH_FAILURE_RETRY_DELAY_MS, headerMs)
    }

    /**
     * Computes the safe backoff in milliseconds for background SSE / `/health` recovery loops on `HTTP 429`.
     * Always waits at least `max(retryAfterSeconds, 5s)` so background loops never hammer a rate-limited gateway.
     */
    fun backgroundRateLimitBackoffMs(retryAfterSeconds: Int): Long {
        val retryMs = clampRetryAfterSeconds(retryAfterSeconds).toLong() * 1_000L
        return maxOf(retryMs, MIN_BACKGROUND_RATE_LIMIT_BACKOFF_MS)
    }
}

/** High-level actionable classification of pairing / gateway RPC errors for UX rendering. */
sealed class PairingErrorKind {
    /** Mac pairing window closed or expired (`error.pairing_window_closed`). Replaying the same `wid` cannot succeed. */
    data object PairingWindowClosed : PairingErrorKind()

    /** Gateway edge rate limiter returned `HTTP 429`. */
    data class RateLimited(val retryAfterSeconds: Int?) : PairingErrorKind()

    /** Any other network, TLS, crypto, or RPC error. */
    data object Generic : PairingErrorKind()

    val requiresNewQrScan: Boolean
        get() = this == PairingWindowClosed

    val canRetrySameLink: Boolean
        get() = this != PairingWindowClosed

    val localizedExplanationKey: L10nKey?
        get() = when (this) {
            PairingWindowClosed -> L10nKey.PAIR_WINDOW_CLOSED_ERROR
            is RateLimited -> L10nKey.PAIR_RATE_LIMITED_ERROR
            Generic -> null
        }
}

/** Pure classifier for raw pairing / RPC error text and optional HTTP metadata. */
object PairingErrorClassifier {
    private val STATUS_429_TOKENS = listOf(
        "http 429",
        "status 429",
        "status=429",
        "code 429",
        "code=429",
    )

    private val RATE_LIMIT_SEMANTIC_TOKENS = listOf(
        "rate_limited",
        "ratelimited",
        "rate limited",
        "rate-limited",
        "too many requests",
        "resource_exhausted",
    )

    private val RETRY_AFTER_PREFIXES = listOf(
        "retry-after:",
        "retry-after=",
        "retry after ",
        "retry_after=",
    )

    fun classify(
        rawMessage: String,
        httpStatusCode: Int? = null,
        retryAfterSeconds: Int? = null,
    ): PairingErrorKind {
        val lower = rawMessage.lowercase()

        if (isPairingWindowClosed(lower)) {
            return PairingErrorKind.PairingWindowClosed
        }

        if (httpStatusCode == 429 || isRateLimitedMessage(lower)) {
            val resolvedRetryAfter = retryAfterSeconds?.let(CompanionRateLimitPolicy::clampRetryAfterSeconds)
                ?: extractRetryAfterSeconds(lower)
            return PairingErrorKind.RateLimited(retryAfterSeconds = resolvedRetryAfter)
        }

        return PairingErrorKind.Generic
    }

    private fun isPairingWindowClosed(lower: String): Boolean =
        lower.contains("error.pairing_window_closed") ||
            lower.contains("pairing_window_closed") ||
            lower.contains("pairing window closed") ||
            lower.contains("pairing window has closed") ||
            lower.contains("pairing window expired")

    private fun isRateLimitedMessage(lower: String): Boolean =
        STATUS_429_TOKENS.any { lower.contains(it) } ||
            RATE_LIMIT_SEMANTIC_TOKENS.any { lower.contains(it) }

    private fun extractRetryAfterSeconds(lower: String): Int? {
        for (prefix in RETRY_AFTER_PREFIXES) {
            val idx = lower.indexOf(prefix)
            if (idx < 0) continue
            val start = idx + prefix.length
            var cursor = start
            while (cursor < lower.length && lower[cursor] == ' ') {
                cursor++
            }
            val digitStart = cursor
            while (cursor < lower.length && lower[cursor].isDigit()) {
                cursor++
            }
            if (cursor > digitStart) {
                lower.substring(digitStart, cursor).toIntOrNull()?.let { seconds ->
                    return CompanionRateLimitPolicy.clampRetryAfterSeconds(seconds)
                }
            }
        }
        return null
    }
}
