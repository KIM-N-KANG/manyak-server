package com.knk.manyak.global.ratelimit

import com.knk.manyak.global.observability.StructuredLogger
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.MeterBinder
import jakarta.servlet.http.HttpServletRequest
import java.util.concurrent.atomic.AtomicBoolean
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.servlet.HandlerMapping

sealed interface GuestRequestLimitVerdict {
    data object Pass : GuestRequestLimitVerdict

    /** 막기 단계의 초과. [retryAfterSeconds]는 창이 끝날 때까지 남은 초를 올림한 값이다(최소 1). */
    data class Reject(val limitId: GuestRequestLimitId, val retryAfterSeconds: Long) : GuestRequestLimitVerdict
}

/**
 * A2(BACKEND 1-8, PAYMENT 5-1-6): 새 기기의 게스트 체험 첫 예약을 요청자 주소별로 센다. 체험 예약 처리가 예약 직전에 부른다.
 * 도메인(credit)이 이 인터페이스만 알도록 global에 둔다.
 */
fun interface NewDeviceTrialLimit {
    /**
     * 지금 처리 중인 요청에서 기기 [deviceHash]의 게스트 체험 예약을 해도 되는지 판정한다.
     * [isNewDevice]는 그 기기에 게스트 체험 카운터가 하나도 없는지다. 상한이 꺼져 있거나 회원 요청이면 부르지 않는다.
     * [deviceKeys]는 그 기기의 게스트 체험 카운터 키 전부다. 예약이 일어나지 않아 [NewDeviceAdmission.release]할 때 지킴 키로 쓴다.
     */
    fun admit(deviceHash: String, deviceKeys: List<String>, isNewDevice: () -> Boolean): NewDeviceAdmission

    /**
     * 허가 토큰이 연달아 만료돼 재허가 횟수를 다 썼을 때 부른다. 호출부는 A2 판정 없이 일반 체험 예약으로 진행하고,
     * 이 상한은 상한 저장소 장애와 같게 기록만 한다.
     */
    fun admissionExpired() {}

    companion object {
        val UNLIMITED = NewDeviceTrialLimit { _, _, _ -> NewDeviceAdmission.PASS }
    }
}

/**
 * A2 판정 결과. [allowed]가 false면 예약하지 않는다(막기 단계의 초과).
 *
 * 허용되면 호출부는 체험 예약이 성공하든 실패하든 끝난 뒤 [release]를 한 번 부른다(finally). 허가 때 넣은 이 요청의 토큰을 빼고,
 * 만료되지 않은 같은 기기의 토큰이 더 없고 그 기기에 체험 카운터가 없을 때만 기기를 집합에서 뺀다. "새 기기의 첫 예약"만 세기 위한 보상이다.
 *
 * [inflightKey]가 있으면 호출부는 체험 예약 스크립트 안에서 [token]이 그 키에 있고 만료되지 않았는지 함께 확인하고, 아니면 예약하지 않고
 * 허가부터 다시 받는다. 토큰이 만료돼 다른 요청의 정리가 기기를 뺀 뒤 늦게 예약해 집계 밖 기기가 생기는 일을 막는다.
 * 두 키는 같은 Redis 서버에 있다(요청 제한 저장소는 앱 Redis의 standalone 설정을 그대로 쓴다).
 */
class NewDeviceAdmission(
    val allowed: Boolean,
    /** 이 요청의 진행 중 토큰 ZSET 키와 토큰. 체험 예약 스크립트가 예약 순간에 토큰이 살아 있는지 함께 확인할 때 쓴다. 세지 않은 요청은 null. */
    val inflightKey: String? = null,
    val token: String? = null,
    private val onRelease: (() -> Unit)? = null,
) {
    private val released = AtomicBoolean(false)

    fun release() {
        if (onRelease != null && released.compareAndSet(false, true)) onRelease.invoke()
    }

    companion object {
        val PASS = NewDeviceAdmission(true)
        val REJECT = NewDeviceAdmission(false)
    }
}

/** A4 판정 하나. [maxBytes]를 넘는 본문이면 초과다. */
data class BodyLimit(val mode: RequestLimitMode, val maxBytes: Long)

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
    private val inflightTtl: java.time.Duration = INFLIGHT_TTL,
) : NewDeviceTrialLimit {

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
    fun evaluate(
        id: GuestRequestLimitId,
        route: String,
        address: RequesterAddress,
        member: String? = null,
    ): GuestRequestLimitVerdict = evaluateHit(id, route, address, member).first

    /** [evaluate]와 같고 저장소 결과도 돌려준다. 꺼져 있거나 저장소가 실패하면 결과는 null이다. */
    private fun evaluateHit(
        id: GuestRequestLimitId,
        route: String,
        address: RequesterAddress,
        member: String?,
        inflightKey: String? = null,
        inflightToken: String? = null,
    ): Pair<GuestRequestLimitVerdict, RequestLimitHit?> {
        val settings = properties.settings(id)
        val mode = settings.mode
        if (mode == RequestLimitMode.OFF) return GuestRequestLimitVerdict.Pass to null

        val requesterHash = hasher.hash(address)
        val limit = settings.maxRequestsFor(address)
        val key = "$KEY_PREFIX${id.name}:$requesterHash"
        val hit = try {
            // member가 있으면 요청 수가 아니라 서로 다른 member의 수를 센다(A2: 같은 기기는 한 번만).
            if (member == null) {
                store.hit(key, settings.window)
            } else {
                store.hitDistinct(key, member, settings.window, limit, inflightKey, inflightTtl, inflightToken)
            }
        } catch (failure: Exception) {
            decisionCounter(id, mode, RESULT_STORE_ERROR).increment()
            logger.warn(
                EVENT_STORE_ERROR,
                "limit_id" to id.name,
                "mode" to mode.tag,
                "route" to route,
                "error" to failure.javaClass.simpleName,
            )
            return GuestRequestLimitVerdict.Pass to null
        }

        if (hit.count <= limit) {
            decisionCounter(id, mode, RESULT_ALLOWED).increment()
            return GuestRequestLimitVerdict.Pass to hit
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
        if (!blocked) return GuestRequestLimitVerdict.Pass to hit
        val retryAfter = ((hit.remainingMillis + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).coerceAtLeast(1)
        return GuestRequestLimitVerdict.Reject(id, retryAfter) to hit
    }

    /**
     * A2. 게스트 요청이고 새 기기일 때만 요청자 주소의 새 기기 집합에 [deviceHash]를 넣어 센다. 같은 기기는 동시에 와도 한 번만 세고
     * 같은 판정을 받는다. 상한 저장소 장애는 [evaluate]처럼 통과다. 주소 불명 BFF의 기록은 같은 요청에서 [check]가 이미 남겼다.
     * 이 요청이 기기를 넣었으면 돌려주는 판정의 [NewDeviceAdmission.release]가 그 기기를 뺀다(관측 단계도 같음).
     */
    override fun admit(deviceHash: String, deviceKeys: List<String>, isNewDevice: () -> Boolean): NewDeviceAdmission {
        val mode = properties.a2.mode
        if (mode == RequestLimitMode.OFF) return NewDeviceAdmission.PASS
        val request = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request
        if (request == null) {
            // 체험 예약은 요청 스레드에서만 일어난다. 요청 밖이면 주소를 알 수 없어 세지 않고 남긴다.
            logger.warn(EVENT_NO_REQUEST, "limit_id" to GuestRequestLimitId.A2.name)
            return NewDeviceAdmission.PASS
        }
        if (!guestPolicy.isGuest(request) || !isNewDevice()) return NewDeviceAdmission.PASS
        val route = routeOf(request)
        val address = resolver.resolve(request)
        val requesterHash = hasher.hash(address)
        val inflightKey = "$KEY_PREFIX${GuestRequestLimitId.A2.name}$INFLIGHT_INFIX$requesterHash:$deviceHash"
        // 요청마다 다른 토큰이라 늦게 온 정리도 자기 몫만 뺀다.
        val token = java.util.UUID.randomUUID().toString()
        val key = "$KEY_PREFIX${GuestRequestLimitId.A2.name}:$requesterHash"
        val (verdict, hit) = evaluateHit(GuestRequestLimitId.A2, route, address, deviceHash, inflightKey, token)
        if (verdict is GuestRequestLimitVerdict.Reject) return NewDeviceAdmission.REJECT
        if (hit == null) {
            // 저장소 오류(응답 시간 초과 포함). 스크립트가 실제로는 기기와 토큰을 기록했을 수 있으므로 판정 없이 예약하게 하되
            // 예약이 끝나면 같은 정리를 부른다. 기록이 없었으면 없는 토큰의 정리라 아무것도 바뀌지 않는다.
            return NewDeviceAdmission(allowed = true) {
                releaseNewDevice(key, inflightKey, token, deviceHash, deviceKeys, mode, route, countFailure = false)
            }
        }
        if (!hit.tracked) return NewDeviceAdmission.PASS
        return NewDeviceAdmission(allowed = true, inflightKey = inflightKey, token = token) {
            releaseNewDevice(key, inflightKey, token, deviceHash, deviceKeys, mode, route)
        }
    }

    override fun admissionExpired() {
        val mode = properties.a2.mode
        if (mode == RequestLimitMode.OFF) return
        val request = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request
        decisionCounter(GuestRequestLimitId.A2, mode, RESULT_STORE_ERROR).increment()
        logger.warn(
            EVENT_ADMISSION_EXPIRED,
            "limit_id" to GuestRequestLimitId.A2.name,
            "mode" to mode.tag,
            "route" to (request?.let(::routeOf) ?: ROUTE_OTHER),
        )
    }

    /** 보상이 실패해도 요청 결과는 바꾸지 않고 경고와 저장소 장애 지표만 남긴다. */
    private fun releaseNewDevice(
        key: String,
        inflightKey: String,
        token: String,
        deviceHash: String,
        deviceKeys: List<String>,
        mode: RequestLimitMode,
        route: String,
        countFailure: Boolean = true,
    ) {
        try {
            store.releaseDistinct(key, deviceHash, inflightKey, token, deviceKeys)
        } catch (failure: Exception) {
            // 허가가 이미 저장소 오류로 기록된 요청의 정리 실패는 지표를 두 번 올리지 않고 경고만 남긴다.
            if (countFailure) decisionCounter(GuestRequestLimitId.A2, mode, RESULT_STORE_ERROR).increment()
            logger.warn(
                EVENT_RELEASE_ERROR,
                "limit_id" to GuestRequestLimitId.A2.name,
                "mode" to mode.tag,
                "route" to route,
                "error" to failure.javaClass.simpleName,
            )
        }
    }

    /** A4 판정 대상이면 단계와 상한을 돌려준다. 끔이거나 게스트가 아니면 null이다. 대상 경로는 호출하는 필터가 정한다. */
    fun bodyLimitFor(request: HttpServletRequest): BodyLimit? {
        val settings = properties.a4
        if (settings.mode == RequestLimitMode.OFF || !guestPolicy.isGuest(request)) return null
        return BodyLimit(settings.mode, settings.maxSize.toBytes())
    }

    /**
     * A4 판정 하나를 기록한다. [bytes]는 길이 헤더의 값이거나 읽다가 멈춘 바이트 수다. 막아야 하면 true.
     * 초과 기록은 다른 상한과 같은 경고 로그와 지표다.
     */
    fun recordBody(request: HttpServletRequest, limit: BodyLimit, bytes: Long): Boolean {
        val id = GuestRequestLimitId.A4
        if (bytes <= limit.maxBytes) {
            decisionCounter(id, limit.mode, RESULT_ALLOWED).increment()
            return false
        }
        val blocked = limit.mode == RequestLimitMode.BLOCK
        decisionCounter(id, limit.mode, if (blocked) RESULT_BLOCKED else RESULT_OBSERVED).increment()
        val address = resolver.resolve(request)
        logger.warn(
            EVENT_EXCEEDED,
            "limit_id" to id.name,
            "mode" to limit.mode.tag,
            "route" to routeOf(request),
            "requester_hash" to hasher.hash(address),
            "requester_source" to address.source.tag,
            "count" to bytes,
            "limit" to limit.maxBytes,
        )
        return blocked
    }

    /**
     * 로그에 남길 경로 패턴. 컨트롤러가 정해졌으면 그 매핑 패턴, 아니면 상한 대상 경로의 패턴이다.
     * 경로 변수 값은 사용자 입력이라 쓰지 않고 어느 패턴에도 맞지 않으면 [ROUTE_OTHER]다.
     */
    private fun routeOf(request: HttpServletRequest): String =
        request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) as? String
            ?: (rules.asSequence().map { it.routes } + sequenceOf(GuestRequestLimitRule.BODY_ROUTES))
                .flatten().firstOrNull { it.matches(request) }?.pattern
            ?: ROUTE_OTHER

    private fun decisionCounter(id: GuestRequestLimitId, mode: RequestLimitMode, result: String): Counter =
        GuestRequestLimitMeters.decision(meterRegistry, id, mode, result)

    private fun unknownBffCounter(reason: String): Counter =
        GuestRequestLimitMeters.unknownBff(meterRegistry, reason)

    companion object {
        const val EVENT_EXCEEDED = "guest_request_limit_exceeded"
        const val EVENT_UNKNOWN_BFF = "guest_request_limit_unknown_bff_address"
        const val EVENT_STORE_ERROR = "guest_request_limit_store_error"
        const val EVENT_NO_REQUEST = "guest_request_limit_no_request"
        const val EVENT_RELEASE_ERROR = "guest_request_limit_release_error"
        const val EVENT_ADMISSION_EXPIRED = "guest_request_limit_admission_expired"
        const val ROUTE_OTHER = "other"

        /** A2 진행 중 요청 토큰 키(ZSET). 새 기기 집합 키(`request_limit:A2:<주소>`)와 겹치지 않게 다른 접두를 쓴다. */
        const val INFLIGHT_INFIX = "_inflight:"

        /**
         * A2 진행 중 요청 토큰의 만료. 허가부터 정리까지는 체험 카운터 예약 한 번(Redis 명령, 운영 명령 제한 시간 2초)뿐이라
         * 그보다 훨씬 넉넉하게 5분으로 둔다. 서버가 그 사이에 죽어 정리가 오지 않아도 토큰은 5분 뒤 다른 요청의 정리가 치운다.
         * 5분 넘게 멈춘 요청의 늦은 정리는 자기 토큰만 빼므로 다른 요청의 몫을 지우지 않는다. 키 자체는 이 값의 두 배로 만료된다.
         */
        val INFLIGHT_TTL: java.time.Duration = java.time.Duration.ofMinutes(5)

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
                // A4는 저장소를 쓰지 않아 저장소 장애 판정이 없다.
                listOfNotNull(GuestRequestLimiter.RESULT_ALLOWED, overLimit, GuestRequestLimiter.RESULT_STORE_ERROR.takeIf { id != GuestRequestLimitId.A4 })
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
