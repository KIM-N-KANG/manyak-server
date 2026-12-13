package com.knk.manyak.global.ratelimit

import com.knk.manyak.credit.port.ChatTurnPricing
import com.knk.manyak.credit.service.GuestTrialLimitService
import com.knk.manyak.credit.service.GuestTrialLimitService.Counter
import com.knk.manyak.global.observability.DeviceIdHasher
import com.knk.manyak.global.observability.StructuredLogger
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.redis.RedisSystemException
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A2로 센 뒤 체험 예약이 일어나지 않으면 그 기기를 주소의 새 기기 집합에서 뺀다(PAYMENT 5-1-6 "첫 예약", QA 지적).
 *
 * 실제 상한 저장소(임베디드 Redis)와 앱의 요청 제한기를 쓰고, 체험 카운터 예약 스크립트만 시험이 정한 때 실패하게 만든다.
 * 요청 주소는 요청 컨텍스트로 준다(체험 예약은 요청 스레드에서 일어난다).
 */
class GuestTrialNewDeviceReservationFailureTests : IntegrationTest() {
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var properties: GuestRequestLimitProperties
    @Autowired private lateinit var limiter: GuestRequestLimiter
    @Autowired private lateinit var redis: StringRedisTemplate
    @Autowired private lateinit var connectionFactory: RedisConnectionFactory
    @Autowired private lateinit var deviceIdHasher: DeviceIdHasher
    @Autowired private lateinit var structuredLogger: StructuredLogger
    @Autowired private lateinit var meterRegistry: MeterRegistry
    @Autowired private lateinit var transactions: TransactionTemplate

    private lateinit var originalMode: RequestLimitMode
    private var originalMax = 0L
    private val template by lazy { FailingReserveRedisTemplate(connectionFactory) }
    private val trials by lazy {
        GuestTrialLimitService(template, deviceIdHasher, mock(ChatTurnPricing::class.java), 5, 1, 5, 5, limiter)
    }

    @BeforeEach
    fun setUp() {
        cleaner.cleanAll()
        originalMode = properties.a2.mode
        originalMax = properties.a2.maxRequests
        properties.a2.mode = RequestLimitMode.BLOCK
        inRequest()
    }

    @AfterEach
    fun restore() {
        RequestContextHolder.resetRequestAttributes()
        properties.a2.mode = originalMode
        properties.a2.maxRequests = originalMax
        cleaner.cleanAll()
    }

    @Test
    fun `예약 스크립트가 실패하면 센 기기를 집합에서 빼고 예외는 그대로 낸다`() {
        template.failNext = true

        assertThatThrownBy { trials.reserve("fail-1", Counter.STORYLINE_GENERATION) }.isInstanceOf(RedisSystemException::class.java)

        assertThat(newDevices()).isEmpty()
        assertThat(trialKeys("fail-1")).isEmpty()
    }

    @Test
    fun `실패한 새 기기 10대 뒤에도 다음 새 기기는 예약한다`() {
        repeat(10) {
            template.failNext = true
            assertThatThrownBy { trials.reserve("fail-$it", Counter.STORYLINE_GENERATION) }.isInstanceOf(RedisSystemException::class.java)
        }

        assertThat(trials.reserve("fresh", Counter.STORYLINE_GENERATION)).isTrue()

        assertThat(newDevices()).containsExactly(deviceIdHasher.hash("fresh"))
    }

    @Test
    fun `성공한 예약은 집합에 남고 그 뒤 복원해도 남는다`() {
        assertThat(trials.reserve("ok", Counter.STORY_CREATION)).isTrue()
        trials.restore("ok", Counter.STORY_CREATION)

        assertThat(newDevices()).containsExactly(deviceIdHasher.hash("ok"))
        assertThat(redis.opsForValue().get(trialKey("ok", Counter.STORY_CREATION))).isEqualTo("0")
    }

    @Test
    fun `한도 0으로 예약이 거절되면 센 기기를 뺀다`() {
        val zeroLimit = GuestTrialLimitService(template, deviceIdHasher, mock(ChatTurnPricing::class.java), 5, 0, 5, 5, limiter)

        assertThat(zeroLimit.reserve("zero", Counter.STORY_CREATION)).isFalse()

        assertThat(newDevices()).isEmpty()
    }

    @Test
    fun `DB 트랜잭션이 롤백돼도 체험 카운터 예약은 남으므로 그 기기는 집합에 남는다`() {
        assertThatThrownBy {
            transactions.executeWithoutResult {
                assertThat(trials.reserve("rollback", Counter.STORYLINE_GENERATION)).isTrue()
                throw IllegalStateException("시험용 롤백")
            }
        }.isInstanceOf(IllegalStateException::class.java)

        // 체험 카운터는 Redis라 DB 롤백으로 되돌아가지 않는다. 키가 남은 기기를 집합에서 빼면 세지 않은 채 체험을 받게 된다.
        assertThat(trialKeys("rollback")).isNotEmpty()
        assertThat(newDevices()).containsExactly(deviceIdHasher.hash("rollback"))
    }

    @Test
    fun `관측 단계에서도 실패한 예약은 빼고 성공한 예약은 남긴다`() {
        properties.a2.mode = RequestLimitMode.OBSERVE
        template.failNext = true
        assertThatThrownBy { trials.reserve("observe-fail", Counter.STORYLINE_GENERATION) }.isInstanceOf(RedisSystemException::class.java)

        assertThat(trials.reserve("observe-ok", Counter.STORYLINE_GENERATION)).isTrue()

        assertThat(newDevices()).containsExactly(deviceIdHasher.hash("observe-ok"))
    }

    @Test
    fun `같은 기기의 동시 요청에서 먼저 센 요청이 실패해도 다른 요청이 예약했으면 기기는 남는다`() {
        val firstAtReserve = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        template.pauseNextThenFail(firstAtReserve, secondDone)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val first = pool.submit<Throwable?> {
                inRequest()
                runCatching { trials.reserve("same", Counter.STORYLINE_GENERATION) }.exceptionOrNull()
            }
            assertThat(firstAtReserve.await(10, TimeUnit.SECONDS)).isTrue()

            assertThat(trials.reserve("same", Counter.STORYLINE_GENERATION)).isTrue()
            secondDone.countDown()

            assertThat(first.get(10, TimeUnit.SECONDS)).isInstanceOf(RedisSystemException::class.java)
        } finally {
            pool.shutdownNow()
        }
        assertThat(newDevices()).containsExactly(deviceIdHasher.hash("same"))
        assertThat(redis.opsForValue().get(trialKey("same", Counter.STORYLINE_GENERATION))).isEqualTo("1")
    }

    @Test
    fun `같은 기기의 동시 요청이 모두 실패하면 기기는 빠진다`() {
        template.failNext = true
        assertThatThrownBy { trials.reserve("both", Counter.STORYLINE_GENERATION) }.isInstanceOf(RedisSystemException::class.java)
        template.failNext = true
        assertThatThrownBy { trials.reserve("both", Counter.STORYLINE_GENERATION) }.isInstanceOf(RedisSystemException::class.java)

        assertThat(newDevices()).isEmpty()
    }

    @Test
    fun `보상이 실패해도 원래 예외를 바꾸지 않고 경고와 저장소 장애 지표만 남긴다`() {
        val before = storeErrors()
        val brokenStore = object : RequestLimitStore by realStore() {
            override fun releaseDistinct(key: String, member: String, guardKeys: List<String>): Boolean =
                throw RedisSystemException("시험용 보상 실패", null)
        }
        val brokenLimiter = GuestRequestLimiter(
            properties = properties,
            resolver = RequesterAddressResolver(properties),
            store = brokenStore,
            hasher = RequesterAddressHasher(""),
            logger = structuredLogger,
            meterRegistry = meterRegistry,
            guestPolicy = { true },
        )
        val service = GuestTrialLimitService(template, deviceIdHasher, mock(ChatTurnPricing::class.java), 5, 1, 5, 5, brokenLimiter)
        template.failNext = true

        assertThatThrownBy { service.reserve("release-fail", Counter.STORYLINE_GENERATION) }
            .isInstanceOf(RedisSystemException::class.java).hasMessageNotContaining("보상")

        assertThat(storeErrors() - before).isEqualTo(1.0)
        assertThat(
            mockingDetails(structuredLogger).invocations.count {
                // 가변 인자 warn이 Map warn을 부르므로 Map 쪽 호출만 센다.
                it.method.name == "warn" && it.arguments.size == 2 && it.arguments[1] is Map<*, *> &&
                    it.arguments[0] == GuestRequestLimiter.EVENT_RELEASE_ERROR
            },
        ).isEqualTo(1)
    }

    private fun realStore(): RequestLimitStore = RedisRequestLimitStore(
        (connectionFactory as org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory).standaloneConfiguration,
        false,
        properties.storeTimeout,
    )

    private fun inRequest() {
        val request = MockHttpServletRequest("POST", "/api/v1/stories/simple/storylines").apply { remoteAddr = "203.0.113.9" }
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))
    }

    private fun trialKey(device: String, counter: Counter) = "guest_trial:${deviceIdHasher.hash(device)}:${counter.key}"

    private fun trialKeys(device: String): Set<String> = redis.keys("guest_trial:${deviceIdHasher.hash(device)}:*").orEmpty()

    /** 시험 주소 하나의 새 기기 집합. */
    private fun newDevices(): Set<String> =
        redis.keys("request_limit:A2:*").orEmpty().flatMap { redis.opsForHash<String, String>().keys(it) }.toSet()

    private fun storeErrors(): Double =
        meterRegistry.find(GuestRequestLimitMeters.DECISIONS).tags("limit", "A2", "mode", "block", "result", "store_error")
            .counter()?.count() ?: 0.0
}
