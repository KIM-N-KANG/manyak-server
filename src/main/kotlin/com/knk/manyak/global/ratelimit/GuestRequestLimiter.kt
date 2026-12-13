package com.knk.manyak.global.ratelimit

import com.knk.manyak.global.observability.StructuredLogger
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.MeterBinder
import jakarta.servlet.http.HttpServletRequest

sealed interface GuestRequestLimitVerdict {
    data object Pass : GuestRequestLimitVerdict

    /** 막기 단계의 초과. [retryAfterSeconds]는 창이 끝날 때까지 남은 초를 올림한 값이다(최소 1). */
    data class Reject(val limitId: GuestRequestLimitId, val retryAfterSeconds: Long) : GuestRequestLimitVerdict
}

/**
 * 게스트 요청의 주소별 상한 판정(BACKEND 1-8).
 *
 * - 대상 경로의 게스트 요청만 센다. 회원 요청은 같은 주소에서 와도 세지 않는다.
 * - 끔은 세지 않는다. 관측은 세고 초과를 기록만 한다. 막기는 초과 요청을 거절한다.
 * - 상한 저장소가 실패하거나 느리면 판정을 건너뛰고 요청을 처리한다(경고 로그와 지표).
 * - 로그에는 주소 원문 대신 해시를 남긴다.
 */
class GuestRequestLimiter(
    private val properties: GuestRequestLimitProperties,
    private val resolver: RequesterAddressResolver,
    private val store: RequestLimitStore,
    private val hasher: RequesterAddressHasher,
    private val logger: StructuredLogger,
    private val meterRegistry: MeterRegistry,
    private val guestPolicy: GuestRequestPolicy,
    private val rules: List<GuestRequestLimitRule> = GuestRequestLimitRule.DEFAULTS,
) {

    fun check(request: HttpServletRequest): GuestRequestLimitVerdict {
        val matched = rules.mapNotNull { rule -> rule.routeFor(request)?.let { rule to it } }
        if (matched.isEmpty() || !guestPolicy.isGuest(request)) return GuestRequestLimitVerdict.Pass

        val address = resolver.resolve(request)
        if (address.source == RequesterAddress.Source.UNKNOWN_BFF) {
            // BFF 결함 신호라 단계와 관계없이 요청마다 남긴다.
            logger.warn(
                EVENT_UNKNOWN_BFF,
                "route" to matched.first().second.pattern,
                "reason" to address.unknownReason,
            )
            unknownBffCounter(address.unknownReason.orEmpty()).increment()
        }

        var verdict: GuestRequestLimitVerdict = GuestRequestLimitVerdict.Pass
        for ((rule, route) in matched) {
            val result = evaluate(rule.id, route.pattern, address)
            if (verdict == GuestRequestLimitVerdict.Pass && result is GuestRequestLimitVerdict.Reject) verdict = result
        }
        return verdict
    }

    /**
     * 요청자 [address]의 상한 [id]를 한 번 센다. 다음 상한(A2 등)이 본 처리 안에서 같은 규칙으로 판정할 때도 쓴다.
     * 끔이거나 저장소가 실패하면 [GuestRequestLimitVerdict.Pass]다.
     */
    fun evaluate(id: GuestRequestLimitId, route: String, address: RequesterAddress): GuestRequestLimitVerdict {
        val settings = properties.settings(id)
        val mode = settings.mode
        if (mode == RequestLimitMode.OFF) return GuestRequestLimitVerdict.Pass

        val requesterHash = hasher.hash(address)
        val hit = try {
            store.hit("$KEY_PREFIX${id.name}:$requesterHash", settings.window)
        } catch (failure: Exception) {
            decisionCounter(id, mode, RESULT_STORE_ERROR).increment()
            logger.warn(
                EVENT_STORE_ERROR,
                "limit_id" to id.name,
                "mode" to mode.tag,
                "route" to route,
                "error" to failure.javaClass.simpleName,
            )
            return GuestRequestLimitVerdict.Pass
        }

        val limit = settings.maxRequestsFor(address)
        if (hit.count <= limit) {
            decisionCounter(id, mode, RESULT_ALLOWED).increment()
            return GuestRequestLimitVerdict.Pass
        }

        val blocked = mode == RequestLimitMode.BLOCK
        decisionCounter(id, mode, if (blocked) RESULT_BLOCKED else RESULT_OBSERVED).increment()
        logger.warn(
            EVENT_EXCEEDED,
            "limit_id" to id.name,
            "mode" to mode.tag,
            "route" to route,
            "requester_hash" to requesterHash,
            "requester_source" to address.source.tag,
            "count" to hit.count,
            "limit" to limit,
        )
        if (!blocked) return GuestRequestLimitVerdict.Pass
        val retryAfter = ((hit.remainingMillis + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).coerceAtLeast(1)
        return GuestRequestLimitVerdict.Reject(id, retryAfter)
    }

    private fun decisionCounter(id: GuestRequestLimitId, mode: RequestLimitMode, result: String): Counter =
        GuestRequestLimitMeters.decision(meterRegistry, id, mode, result)

    private fun unknownBffCounter(reason: String): Counter =
        GuestRequestLimitMeters.unknownBff(meterRegistry, reason)

    companion object {
        const val EVENT_EXCEEDED = "guest_request_limit_exceeded"
        const val EVENT_UNKNOWN_BFF = "guest_request_limit_unknown_bff_address"
        const val EVENT_STORE_ERROR = "guest_request_limit_store_error"

        const val RESULT_ALLOWED = "allowed"
        const val RESULT_OBSERVED = "observed"
        const val RESULT_BLOCKED = "blocked"
        const val RESULT_STORE_ERROR = "store_error"

        const val KEY_PREFIX = "request_limit:"
        private const val MILLIS_PER_SECOND = 1000L
    }
}

/**
 * 요청 제한 지표(BACKEND 1-8 5). 주소는 태그에 넣지 않는다.
 *
 * - `manyak.request.limit`: 상한 ID(`limit`), 단계(`mode`), 결과(`result`: allowed, observed, blocked, store_error)별 판정 횟수
 * - `manyak.request.limit.unknown.bff`: 주소 불명 BFF 요청 횟수(`reason`: missing, invalid)
 *
 * 알림 규칙이 첫 한 건을 놓치지 않도록 기동 때 0으로 등록해 둔다([com.knk.manyak.chat.service.ChatTurnRefundMeters]와 같은 이유).
 */
class GuestRequestLimitMeters : MeterBinder {
    override fun bindTo(registry: MeterRegistry) {
        GuestRequestLimitId.entries.forEach { id ->
            listOf(RequestLimitMode.OBSERVE, RequestLimitMode.BLOCK).forEach { mode ->
                val overLimit = if (mode == RequestLimitMode.BLOCK) GuestRequestLimiter.RESULT_BLOCKED else GuestRequestLimiter.RESULT_OBSERVED
                listOf(GuestRequestLimiter.RESULT_ALLOWED, overLimit, GuestRequestLimiter.RESULT_STORE_ERROR)
                    .forEach { decision(registry, id, mode, it) }
            }
        }
        UNKNOWN_BFF_REASONS.forEach { unknownBff(registry, it) }
    }

    companion object {
        const val DECISIONS = "manyak.request.limit"
        const val UNKNOWN_BFF = "manyak.request.limit.unknown.bff"
        private val UNKNOWN_BFF_REASONS = listOf("missing", "invalid")

        fun decision(registry: MeterRegistry, id: GuestRequestLimitId, mode: RequestLimitMode, result: String): Counter =
            Counter.builder(DECISIONS)
                .description("게스트 요청 제한 판정")
                .tag("limit", id.name)
                .tag("mode", mode.tag)
                .tag("result", result)
                .register(registry)

        fun unknownBff(registry: MeterRegistry, reason: String): Counter =
            Counter.builder(UNKNOWN_BFF)
                .description("주소 헤더가 없거나 IP 형식이 아닌 웹 BFF 요청")
                .tag("reason", reason)
                .register(registry)
    }
}
