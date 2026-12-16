package com.knk.manyak.credit.service

import com.knk.manyak.credit.config.GuestTrialProperties
import com.knk.manyak.credit.port.ChatTurnPricing
import com.knk.manyak.global.error.ApiErrorCodes
import com.knk.manyak.global.error.CodedResponseStatusException
import com.knk.manyak.global.observability.DeviceIdHasher
import com.knk.manyak.global.ratelimit.NewDeviceAdmission
import com.knk.manyak.global.ratelimit.NewDeviceTrialLimit
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataAccessException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

/**
 * 게스트 체험 한도(스펙 §4-3-7, KNK-477): 회원 크레딧과 별개로 디바이스 ID별 Redis 카운터 4종을 관리한다.
 *
 * AI 호출·스트림 시작 **전에** [reserve]로 1회 예약하고(한도 소진이면 예약 없이 false → 호출부가 402로 변환),
 * 실패·미완료 트리거를 만나면 [restore]로 되돌린다(크레딧 환불과 대응되는 카운터 복원).
 * 카운터는 TTL·일일 리셋을 두지 않는다(스펙 명시, Phase 1).
 *
 * B13(스펙 §4-3-7): 회원도 잔여 체험을 크레딧보다 먼저 소진한다. 회원 카운터는 userId 기반([reserveMember]·
 * [restoreMember])이며, 가입 시 디바이스 사용량을 계정당 1회 스냅샷한다([snapshotTrialAtSignup]).
 */
@Service
class GuestTrialLimitService(
    private val redisTemplate: StringRedisTemplate,
    private val deviceIdHasher: DeviceIdHasher,
    private val chatTurnPricing: ChatTurnPricing,
    @param:Value("\${manyak.guest-trial.storyline-generation-limit:5}")
    private val storylineGenerationLimit: Long,
    @param:Value("\${manyak.guest-trial.story-creation-limit:1}")
    private val storyCreationLimit: Long,
    @param:Value("\${manyak.guest-trial.chat-turn-limit:5}")
    private val chatTurnLimit: Long,
    @param:Value("\${manyak.guest-trial.chat-image-limit:5}")
    private val chatImageLimit: Long = 5,
    private val newDeviceTrialLimit: NewDeviceTrialLimit = NewDeviceTrialLimit.UNLIMITED,
    private val properties: GuestTrialProperties = GuestTrialProperties(),
    private val meterRegistry: MeterRegistry = SimpleMeterRegistry(),
) {

    private val logger = LoggerFactory.getLogger(javaClass)

    init {
        // 알림 규칙이 첫 거절을 놓치지 않도록 기동 때 0으로 등록해 둔다(요청 제한 지표와 같은 이유).
        Counter.entries.forEach { closedRejections(it) }
    }

    enum class Counter(val key: String) {
        STORYLINE_GENERATION("storyline_generation"),
        STORY_CREATION("story_creation"),
        CHAT_TURN("chat_turn"),
        CHAT_IMAGE("chat_image"),
    }

    /**
     * 게스트 요청의 디바이스 헤더를 검증한다. 체험 한도 대상 엔드포인트는 게스트 요청에 device 헤더가
     * 필수다(스펙 §4-3-7 — 현행 best-effort에서 강화). 없거나 공백이면 400.
     */
    fun requireDeviceId(deviceId: String?): String =
        deviceId?.takeIf { it.isNotBlank() }
            ?: throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "게스트의 체험 한도 대상 요청은 X-Manyak-Device-Id 헤더가 필요합니다.",
            )

    /**
     * [counter]가 한도 미만이면 1을 예약하고 true를, 한도 소진이면 예약 없이 false를 반환한다
     * (호출부가 402로 변환). 조회+증가를 Lua 스크립트로 원자 실행해 동시 요청의 한도 초과 통과를 막는다.
     *
     * 게스트 체험 카운터가 하나도 없는 새 기기의 예약은 그 전에 요청자 주소별 새 기기 상한(A2, PAYMENT 5-1-6)을 거친다.
     * 막기 단계의 초과면 예약하지 않고 false다(체험 소진과 같은 402). 이미 체험을 시작한 기기는 세지 않는다.
     * 예약이 끝나면(성공, 실패, 거절 모두) 판정을 정리한다. 같은 기기의 진행 중 요청이 더 없고 체험 카운터도 없으면, 즉 예약이
     * 일어나지 않았으면 센 것을 되돌린다. 첫 예약이 실제로 일어난 기기만 센다.
     *
     * 게스트 체험이 닫혀 있으면([GuestTrialProperties.enabled]가 false) 카운터와 A2 판정을 건드리지 않고 false다(체험 소진과 같은 402).
     * 게스트 예약은 모두 이 함수를 거치므로 여기서 막는다.
     */
    fun reserve(deviceId: String, counter: Counter): Boolean {
        if (!properties.enabled) {
            // 일반 체험 소진(402)과 구분하는 기록. 기기 식별자와 주소는 남기지 않는다.
            logger.info("게스트 체험 닫힘으로 예약 거절: counter={}", counter.key)
            closedRejections(counter).increment()
            return false
        }
        val deviceHash = deviceIdHasher.hash(deviceId)
        val deviceKeys = Counter.entries.map { deviceKeyFor(deviceHash, it) }
        repeat(MAX_ADMISSIONS) {
            val admission = newDeviceTrialLimit.admit(deviceHash, deviceKeys) { isNewDevice(deviceKeys) }
            if (!admission.allowed) return false
            try {
                val result = reserveWith(admission, deviceKeyFor(deviceHash, counter), counter)
                if (result != TOKEN_EXPIRED) return result == 1L
            } finally {
                admission.release()
            }
            // 허가 토큰이 예약 전에 만료됐다. 그사이 다른 요청의 정리가 기기를 집합에서 뺐을 수 있으니 허가부터 다시 받는다.
        }
        // 허가 토큰이 연달아 만료됐다. 상한 저장소 장애와 같게 A2 판정 없이 일반 예약으로 진행하고 기록만 남긴다.
        // 402는 재허가가 실제로 상한(막기 단계)일 때만 위에서 난다.
        newDeviceTrialLimit.admissionExpired()
        return redisTemplate.execute(RESERVE_SCRIPT, listOf(deviceKeyFor(deviceHash, counter)), limitFor(counter).toString()) == 1L
    }

    /** A2 허가 토큰이 있으면 예약 스크립트가 같은 원자 실행 안에서 토큰이 살아 있는지 확인한다. 만료면 [TOKEN_EXPIRED]. */
    private fun reserveWith(admission: NewDeviceAdmission, counterKey: String, counter: Counter): Long? {
        val inflightKey = admission.inflightKey
        val token = admission.token
        return if (inflightKey != null && token != null) {
            redisTemplate.execute(GUARDED_RESERVE_SCRIPT, listOf(counterKey, inflightKey), limitFor(counter).toString(), token)
        } else {
            redisTemplate.execute(RESERVE_SCRIPT, listOf(counterKey), limitFor(counter).toString())
        }
    }

    /** 실패·미완료 트리거로 예약을 되돌린다. 0 아래로는 내려가지 않는다(중복 복원·경합 방지). */
    fun restore(deviceId: String, counter: Counter) {
        redisTemplate.execute(RESTORE_SCRIPT, listOf(keyFor(deviceId, counter)))
    }

    /**
     * 회원 체험 잔여를 1 예약한다(스펙 §4-3-7 B13). 회원도 잔여 체험을 크레딧보다 먼저 소진한다 — 성공(true)이면
     * 무료로 처리하고, 소진(false)이면 호출부가 크레딧으로 차감한다. 게스트 카운터와 같은 Lua로 원자 실행하되
     * 키는 userId 기반이라 디바이스 헤더 없이도 동작한다(가입 시 [snapshotTrialAtSignup]로 시드).
     *
     * **체험 카운터 Redis 장애는 예약 실패(false)로 폴백해 크레딧 결제 경로를 막지 않는다**: B13 이전 회원 흐름은
     * Redis에 의존하지 않았으므로, 잔여 조회 불가가 크레딧 보유 회원의 유료 사용을 5xx로 막으면 가용성 회귀다.
     */
    fun reserveMember(userId: Long, counter: Counter): Boolean = try {
        redisTemplate.execute(
            RESERVE_SCRIPT,
            listOf(memberKeyFor(userId, counter)),
            limitFor(counter).toString(),
        ) == 1L
    } catch (ex: DataAccessException) {
        logger.warn("회원 체험 예약 실패(Redis) — 크레딧 경로로 폴백: userId={}, counter={}", userId, counter, ex)
        false
    }

    /**
     * 회원 요청이 실패·미완료로 끝나면 예약한 체험 잔여를 되돌린다(크레딧 환불에 대응). 0 아래로 내려가지 않는다.
     * 복원은 best-effort다 — Redis 장애는 삼켜 SSE 종료·응답을 막지 않는다(예약이 성공했던 카운터라 사후 정합은 별개).
     *
     * **복원 여부를 반환한다**(KNK-811): 예외를 삼키므로 호출부가 성공/실패를 구분할 방법이 이 반환값뿐이다.
     * `false`면 사용자가 소진한 체험 1회가 되돌아가지 않은 것이라, 호출부는 이를 환불 실패로 관측해야 한다
     * — 삼킨 채 성공으로 세면 정산 신호가 거짓이 된다(Codex P2).
     */
    fun restoreMember(userId: Long, counter: Counter): Boolean = try {
        redisTemplate.execute(RESTORE_SCRIPT, listOf(memberKeyFor(userId, counter)))
        true
    } catch (ex: DataAccessException) {
        logger.warn("회원 체험 복원 실패(Redis) — 무시: userId={}, counter={}", userId, counter, ex)
        false
    }

    /**
     * 가입 시 게스트 시절 디바이스 사용량을 회원 카운터로 옮긴다(스펙 §4-3-7 B13 — 게스트로 소진 후 가입해 체험을
     * 초기화하는 파밍 차단). 회원이 소비하는 카운터([MEMBER_SHARED_COUNTERS] — 스토리라인 생성은 회원 무료라 제외)만 다룬다.
     *
     * - [deviceId]가 있으면 디바이스 사용량을 시드한다(사용 없던 카운터는 미설정=full 체험으로 남긴다).
     * - [deviceId]가 없으면(헤더 누락 — 우회 시도) 한도값으로 시드해 소진 상태로 만든다(무료 체험 미부여, B13 우회 차단).
     *
     * **미설정 시에만**(`SETNX`) 써서 동시 첫 로그인 경합에도 안전하다. 완료하면 `true`를 반환하고, 호출부는 이때만
     * 스냅샷 완료를 계정에 기록한다(1회성). Redis 장애면 시드하지 못하고 `false`를 반환하되 예외를 던지지 않아
     * **로그인을 막지 않는다** — 완료 미기록으로 다음 로그인이 재시도한다(스펙 §4-3-7 회원 흐름 가용성).
     */
    fun snapshotTrialAtSignup(userId: Long, deviceId: String?): Boolean = try {
        for (counter in MEMBER_SHARED_COUNTERS) {
            val seed = if (deviceId.isNullOrBlank()) {
                limitFor(counter).toString() // 디바이스 미증명 → 소진 시드(무료 체험 미부여)
            } else {
                redisTemplate.opsForValue().get(keyFor(deviceId, counter)) ?: continue // 사용 없던 카운터는 full로 남김
            }
            redisTemplate.opsForValue().setIfAbsent(memberKeyFor(userId, counter), seed)
        }
        true
    } catch (ex: DataAccessException) {
        logger.warn("회원 체험 가입 스냅샷 실패(Redis) — 로그인은 진행, 다음 로그인에서 재시도: userId={}", userId, ex)
        false
    }

    /**
     * [userId]가 없으면(게스트) [deviceId]를 검증하고([requireDeviceId]) [counter]를 예약한다.
     * 한도 소진이면 402. 예약에 성공하면 실패 시 [restore]에 쓸 디바이스 id를 반환하고,
     * 회원([userId] != null)이면 이 카운터를 쓰지 않으므로 아무것도 하지 않고 null을 반환한다.
     */
    fun reserveForGuestOrNull(userId: Long?, deviceId: String?, counter: Counter): String? {
        if (userId != null) return null
        val validDeviceId = requireDeviceId(deviceId)
        if (!reserve(validDeviceId, counter)) {
            // 크레딧 부족(INSUFFICIENT_CREDIT)과 같은 402지만 바디 code로 사유를 구분한다(프론트 분기, KNK-524).
            throw CodedResponseStatusException(
                HttpStatus.PAYMENT_REQUIRED,
                ApiErrorCodes.GUEST_TRIAL_LIMIT_EXCEEDED,
                "게스트 체험 한도를 모두 사용했습니다.",
            )
        }
        return validDeviceId
    }

    fun usage(userId: Long?, deviceId: String?, counter: Counter): com.knk.manyak.credit.dto.TrialUsage {
        if (userId != null && counter == Counter.STORYLINE_GENERATION) {
            return com.knk.manyak.credit.dto.TrialUsage(0, null)
        }
        if (userId == null && !properties.enabled) {
            // 닫혀 있으면 게스트를 소진 상태로 보여 준다. 웹은 이 모양을 보고 요청 없이 로그인으로 넘긴다. 카운터는 읽지도 바꾸지도 않는다.
            requireDeviceId(deviceId)
            val limit = limitFor(counter)
            return com.knk.manyak.credit.dto.TrialUsage(limit, limit)
        }
        val key = if (userId != null) memberKeyFor(userId, counter)
            else keyFor(requireDeviceId(deviceId), counter)
        // 조회 실패를 0으로 위장하면 이미 소진한 체험을 화면에 다시 제공하므로 오류를 전파한다.
        val used = redisTemplate.opsForValue().get(key)?.toLong() ?: 0L
        val limit = if (userId != null && counter == Counter.CHAT_TURN && chatTurnPricing.litePromotionFree()) null else limitFor(counter)
        return com.knk.manyak.credit.dto.TrialUsage(used, limit)
    }

    private fun closedRejections(counter: Counter): io.micrometer.core.instrument.Counter =
        io.micrometer.core.instrument.Counter.builder(METRIC_CLOSED)
            .description("게스트 체험이 닫혀 거절한 게스트 체험 예약")
            .tag("counter", counter.key)
            .register(meterRegistry)

    private fun limitFor(counter: Counter): Long = when (counter) {
        Counter.STORYLINE_GENERATION -> storylineGenerationLimit
        Counter.STORY_CREATION -> storyCreationLimit
        Counter.CHAT_TURN -> chatTurnLimit
        Counter.CHAT_IMAGE -> chatImageLimit
    }

    private fun keyFor(deviceId: String, counter: Counter): String = deviceKeyFor(deviceIdHasher.hash(deviceId), counter)

    private fun deviceKeyFor(deviceHash: String, counter: Counter): String = "guest_trial:$deviceHash:${counter.key}"

    /** 게스트 체험 카운터가 하나도 없는 기기. 복원은 키를 지우지 않으므로 한 번 예약한 기기는 다시 새 기기가 되지 않는다. */
    private fun isNewDevice(deviceKeys: List<String>): Boolean = (redisTemplate.countExistingKeys(deviceKeys) ?: 0L) == 0L

    // 회원 카운터는 userId 기반(디바이스 해시 아님) — 가입 시 디바이스에서 스냅샷된 계정 귀속 체험 잔여.
    private fun memberKeyFor(userId: Long, counter: Counter): String =
        "member_trial:$userId:${counter.key}"

    private companion object {
        /** 게스트 체험 닫힘 거절 횟수(`counter`: 체험 카운터 키). 일반 체험 소진 거절은 세지 않는다. */
        const val METRIC_CLOSED = "manyak.guest.trial.closed"

        // 회원이 크레딧 대신 소비하는 체험 카운터. 스토리라인 생성은 회원 무료라 제외한다.
        val MEMBER_SHARED_COUNTERS = listOf(Counter.STORY_CREATION, Counter.CHAT_TURN, Counter.CHAT_IMAGE)

        // 한도 미만이면 INCR 후 1(예약 성공), 이상이면 그대로 0(예약 거절). ARGV[1]=한도.
        val RESERVE_SCRIPT = DefaultRedisScript<Long>().apply {
            setResultType(Long::class.java)
            setScriptText(
                """
                local current = tonumber(redis.call('GET', KEYS[1]) or '0')
                local limit = tonumber(ARGV[1])
                if current >= limit then return 0 end
                redis.call('INCR', KEYS[1])
                return 1
                """.trimIndent(),
            )
        }

        // 예약 결과: 1 예약, 0 한도 소진, -1 A2 허가 토큰 만료(예약 안 함).
        const val TOKEN_EXPIRED = -1L

        // 토큰 만료로 허가를 받는 횟수의 상한. 다 쓰면 A2 판정 없이 예약한다(저장소 장애와 같게). 새 토큰은 몇 분 동안 살아 있어
        // 두 번째에서도 만료될 일은 사실상 없다.
        const val MAX_ADMISSIONS = 2

        // RESERVE_SCRIPT 앞에 A2 허가 토큰 확인을 붙인 것. KEYS[2]는 요청 제한 저장소의 진행 중 토큰 ZSET(같은 Redis 서버),
        // ARGV[2]는 이 요청의 토큰. 토큰이 없거나 만료 시각(점수)이 Redis 서버 시각 이하면 예약하지 않고 -1.
        val GUARDED_RESERVE_SCRIPT = DefaultRedisScript<Long>().apply {
            setResultType(Long::class.java)
            setScriptText(
                """
                local expiry = tonumber(redis.call('ZSCORE', KEYS[2], ARGV[2]))
                local now = redis.call('TIME')
                local nowMillis = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
                if not expiry or expiry <= nowMillis then return -1 end
                local current = tonumber(redis.call('GET', KEYS[1]) or '0')
                local limit = tonumber(ARGV[1])
                if current >= limit then return 0 end
                redis.call('INCR', KEYS[1])
                return 1
                """.trimIndent(),
            )
        }

        // 0 아래로 내려가지 않게 감소한다.
        val RESTORE_SCRIPT = DefaultRedisScript<Long>().apply {
            setResultType(Long::class.java)
            setScriptText(
                """
                local current = tonumber(redis.call('GET', KEYS[1]) or '0')
                if current > 0 then redis.call('DECR', KEYS[1]) end
                return 1
                """.trimIndent(),
            )
        }
    }
}
