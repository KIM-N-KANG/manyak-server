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
import java.time.Duration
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
    fun `R1이 넣고 R2가 허가된 뒤 R1이 실패하고 R2가 예약하면 기기는 남고 11번째 새 기기는 막힌다`() {
        (1..9).forEach { assertThat(trials.reserve("seed-$it", Counter.STORYLINE_GENERATION)).isTrue() }
        val r1AtReserve = CountDownLatch(1)
        val r2AtReserve = CountDownLatch(1)
        val r1Done = CountDownLatch(1)
        template.onReserve(
            {
                r1AtReserve.countDown()
                r2AtReserve.await(10, TimeUnit.SECONDS)
                throw RedisSystemException("시험용 예약 실패", null)
            },
            {
                r2AtReserve.countDown()
                r1Done.await(10, TimeUnit.SECONDS)
            },
        )

        val (r1, r2) = runConcurrently(
            first = { trials.reserve("D", Counter.STORYLINE_GENERATION).also { r1Done.countDown() } },
            firstReachedReserve = r1AtReserve,
            second = { trials.reserve("D", Counter.STORYLINE_GENERATION) },
            afterFirst = { r1Done.countDown() },
        )

        assertThat(r1.exceptionOrNull()).isInstanceOf(RedisSystemException::class.java)
        assertThat(r2.getOrThrow()).isTrue()
        assertThat(newDevices()).hasSize(10).contains(deviceIdHasher.hash("D"))
        assertThat(inflightKeys()).isEmpty()
        assertThat(trials.reserve("eleventh", Counter.STORYLINE_GENERATION)).isFalse()
        assertThat(newDevices()).hasSize(10)
    }

    @Test
    fun `R1 허가 뒤 토큰 만료가 지나 R2가 허가되고 R1의 늦은 정리가 와도 R2가 예약하면 기기는 남고 11번째 새 기기는 막힌다`() {
        val store = realStore()
        val shortLimiter = GuestRequestLimiter(
            properties = properties,
            resolver = RequesterAddressResolver(properties),
            store = store,
            hasher = RequesterAddressHasher("short-ttl"),
            logger = structuredLogger,
            meterRegistry = meterRegistry,
            guestPolicy = { true },
            inflightTtl = Duration.ofMillis(300),
        )
        val shortTrials = GuestTrialLimitService(template, deviceIdHasher, mock(ChatTurnPricing::class.java), 5, 1, 5, 5, shortLimiter)
        (1..9).forEach { assertThat(shortTrials.reserve("seed-$it", Counter.STORYLINE_GENERATION)).isTrue() }
        val r1AtReserve = CountDownLatch(1)
        val r1Go = CountDownLatch(1)
        val r2AtReserve = CountDownLatch(1)
        val r2Go = CountDownLatch(1)
        template.onReserve(
            {
                r1AtReserve.countDown()
                r1Go.await(10, TimeUnit.SECONDS)
                throw RedisSystemException("시험용 예약 실패", null)
            },
            {
                r2AtReserve.countDown()
                r2Go.await(10, TimeUnit.SECONDS)
            },
        )
        val pool = Executors.newFixedThreadPool(2)
        try {
            val r1 = pool.submit<Result<Boolean>> {
                inRequest()
                runCatching { shortTrials.reserve("D", Counter.STORYLINE_GENERATION) }
            }
            assertThat(r1AtReserve.await(10, TimeUnit.SECONDS)).isTrue()
            Thread.sleep(600)
            val r2 = pool.submit<Result<Boolean>> {
                inRequest()
                runCatching { shortTrials.reserve("D", Counter.STORYLINE_GENERATION) }
            }
            assertThat(r2AtReserve.await(10, TimeUnit.SECONDS)).isTrue()

            r1Go.countDown()
            assertThat(r1.get(10, TimeUnit.SECONDS).exceptionOrNull()).isInstanceOf(RedisSystemException::class.java)
            assertThat(newDevices()).contains(deviceIdHasher.hash("D"))
            r2Go.countDown()
            assertThat(r2.get(10, TimeUnit.SECONDS).getOrThrow()).isTrue()
            assertThat(newDevices()).hasSize(10).contains(deviceIdHasher.hash("D"))
            assertThat(inflightKeys()).isEmpty()
            assertThat(shortTrials.reserve("eleventh", Counter.STORYLINE_GENERATION)).isFalse()
            assertThat(newDevices()).hasSize(10)
        } finally {
            pool.shutdownNow()
            (store as RedisRequestLimitStore).destroy()
        }
    }

    @Test
    fun `만료된 토큰으로 멈췄던 R1은 R2의 정리로 D가 빠진 뒤 예약하지 않고 다시 허가받아 D를 세고 11번째 새 기기는 막힌다`() {
        withShortTokens { shortTrials ->
            (1..9).forEach { assertThat(shortTrials.reserve("seed-$it", Counter.STORYLINE_GENERATION)).isTrue() }
            val r1 = stallFirstThenExpire(shortTrials, "D")

            assertThat(r1.get(10, TimeUnit.SECONDS).getOrThrow()).isTrue()

            assertThat(newDevices()).hasSize(10).contains(deviceIdHasher.hash("D"))
            assertThat(redis.opsForValue().get(trialKey("D", Counter.STORYLINE_GENERATION))).isEqualTo("1")
            assertThat(shortTrials.reserve("eleventh", Counter.STORYLINE_GENERATION)).isFalse()
            assertThat(newDevices()).hasSize(10)
        }
    }

    @Test
    fun `만료된 토큰으로 멈췄던 R1이 깨어났을 때 다른 새 기기로 상한이 찼으면 다시 허가에서 막혀 예약하지 않는다`() {
        withShortTokens { shortTrials ->
            (1..9).forEach { assertThat(shortTrials.reserve("seed-$it", Counter.STORYLINE_GENERATION)).isTrue() }
            val r1 = stallFirstThenExpire(shortTrials, "D") {
                assertThat(shortTrials.reserve("E", Counter.STORYLINE_GENERATION)).isTrue()
            }

            assertThat(r1.get(10, TimeUnit.SECONDS).getOrThrow()).isFalse()

            assertThat(newDevices()).hasSize(10).doesNotContain(deviceIdHasher.hash("D"))
            assertThat(trialKeys("D")).isEmpty()
        }
    }

    @Test
    fun `관측 단계에서 허가 토큰이 두 번 연속 만료되면 A2 판정 없이 예약하고 저장소 장애로 남긴다`() {
        properties.a2.mode = RequestLimitMode.OBSERVE
        val before = storeErrors("observe")
        withShortTokens { shortTrials ->
            template.onReserve({ Thread.sleep(600) }, { Thread.sleep(600) })

            assertThat(shortTrials.reserve("slow", Counter.STORYLINE_GENERATION)).isTrue()

            assertThat(redis.opsForValue().get(trialKey("slow", Counter.STORYLINE_GENERATION))).isEqualTo("1")
        }
        assertThat(storeErrors("observe") - before).isEqualTo(1.0)
        assertThat(warnings(GuestRequestLimiter.EVENT_ADMISSION_EXPIRED)).isEqualTo(1)
    }

    @Test
    fun `막기 단계에서 허가 토큰이 두 번 연속 만료돼도 재허가가 상한 안이면 예약한다`() {
        val before = storeErrors("block")
        withShortTokens { shortTrials ->
            (1..9).forEach { assertThat(shortTrials.reserve("seed-$it", Counter.STORYLINE_GENERATION)).isTrue() }
            template.onReserve({ Thread.sleep(600) }, { Thread.sleep(600) })

            assertThat(shortTrials.reserve("slow", Counter.STORYLINE_GENERATION)).isTrue()

            assertThat(redis.opsForValue().get(trialKey("slow", Counter.STORYLINE_GENERATION))).isEqualTo("1")
        }
        assertThat(storeErrors("block") - before).isEqualTo(1.0)
    }

    @Test
    fun `A2 스크립트는 실행됐는데 응답이 시간 초과되고 예약도 실패하면 기기를 집합에서 뺀다`() {
        withTimingOutAdmission { trialsWithTimeout ->
            template.failNext = true

            assertThatThrownBy { trialsWithTimeout.reserve("timeout", Counter.STORYLINE_GENERATION) }
                .isInstanceOf(RedisSystemException::class.java)

            assertThat(newDevices()).isEmpty()
            assertThat(inflightKeys()).isEmpty()
            assertThat(trialKeys("timeout")).isEmpty()
        }
    }

    @Test
    fun `A2 스크립트는 실행됐는데 응답이 시간 초과되고 예약이 성공하면 기기는 남는다`() {
        withTimingOutAdmission { trialsWithTimeout ->
            assertThat(trialsWithTimeout.reserve("timeout-ok", Counter.STORYLINE_GENERATION)).isTrue()

            assertThat(newDevices()).containsExactly(deviceIdHasher.hash("timeout-ok"))
            assertThat(inflightKeys()).isEmpty()
        }
    }

    @Test
    fun `R1이 넣고 R2가 허가된 뒤 R2가 실패하고 R1이 예약해도 기기는 남는다`() {
        val r1AtReserve = CountDownLatch(1)
        val r2Done = CountDownLatch(1)
        template.onReserve(
            {
                r1AtReserve.countDown()
                r2Done.await(10, TimeUnit.SECONDS)
            },
            { throw RedisSystemException("시험용 예약 실패", null) },
        )

        val (r1, r2) = runConcurrently(
            first = { trials.reserve("D", Counter.STORYLINE_GENERATION) },
            firstReachedReserve = r1AtReserve,
            second = { trials.reserve("D", Counter.STORYLINE_GENERATION) },
            afterSecond = { r2Done.countDown() },
        )

        assertThat(r1.getOrThrow()).isTrue()
        assertThat(r2.exceptionOrNull()).isInstanceOf(RedisSystemException::class.java)
        assertThat(newDevices()).containsExactly(deviceIdHasher.hash("D"))
        assertThat(inflightKeys()).isEmpty()
    }

    @Test
    fun `R1과 R2가 동시에 허가된 뒤 둘 다 실패하면 기기는 빠진다`() {
        val r1AtReserve = CountDownLatch(1)
        val r2Done = CountDownLatch(1)
        template.onReserve(
            {
                r1AtReserve.countDown()
                r2Done.await(10, TimeUnit.SECONDS)
                throw RedisSystemException("시험용 예약 실패", null)
            },
            { throw RedisSystemException("시험용 예약 실패", null) },
        )

        val (r1, r2) = runConcurrently(
            first = { trials.reserve("D", Counter.STORYLINE_GENERATION) },
            firstReachedReserve = r1AtReserve,
            second = { trials.reserve("D", Counter.STORYLINE_GENERATION) },
            afterSecond = { r2Done.countDown() },
        )

        assertThat(r1.exceptionOrNull()).isInstanceOf(RedisSystemException::class.java)
        assertThat(r2.exceptionOrNull()).isInstanceOf(RedisSystemException::class.java)
        assertThat(newDevices()).isEmpty()
        assertThat(inflightKeys()).isEmpty()
    }

    @Test
    fun `예약 중인 기기의 진행 중 토큰 키는 10분 만료가 붙고 예약이 끝나면 지워진다`() {
        val atReserve = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        template.onReserve({
            atReserve.countDown()
            proceed.await(10, TimeUnit.SECONDS)
        })
        val pool = Executors.newSingleThreadExecutor()
        try {
            val pending = pool.submit<Boolean> {
                inRequest()
                trials.reserve("D", Counter.STORYLINE_GENERATION)
            }
            assertThat(atReserve.await(10, TimeUnit.SECONDS)).isTrue()

            val key = inflightKeys().single()
            assertThat(redis.opsForZSet().size(key)).isEqualTo(1)
            assertThat(redis.getExpire(key, TimeUnit.SECONDS)).isBetween(590L, 600L)
            proceed.countDown()
            assertThat(pending.get(10, TimeUnit.SECONDS)).isTrue()
        } finally {
            pool.shutdownNow()
        }
        assertThat(inflightKeys()).isEmpty()
        assertThat(newDevices()).containsExactly(deviceIdHasher.hash("D"))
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
            override fun releaseDistinct(key: String, member: String, inflightKey: String, inflightToken: String, guardKeys: List<String>): Boolean =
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

    /** 토큰 수명이 300 ms인 요청 제한기로 [block]을 돌린다. */
    private fun withShortTokens(block: (GuestTrialLimitService) -> Unit) {
        val store = realStore()
        val shortLimiter = GuestRequestLimiter(
            properties = properties,
            resolver = RequesterAddressResolver(properties),
            store = store,
            hasher = RequesterAddressHasher("short-ttl"),
            logger = structuredLogger,
            meterRegistry = meterRegistry,
            guestPolicy = { true },
            inflightTtl = Duration.ofMillis(300),
        )
        try {
            block(GuestTrialLimitService(template, deviceIdHasher, mock(ChatTurnPricing::class.java), 5, 1, 5, 5, shortLimiter))
        } finally {
            (store as RedisRequestLimitStore).destroy()
        }
    }

    /**
     * QA 순서. R1이 [device]를 허가받고 예약 직전에 멈춘다. 토큰 수명이 지난 뒤 R2가 같은 기기로 허가받고 예약에 실패해 정리하면
     * 만료된 R1 토큰까지 치워져 기기가 집합에서 빠진다. [beforeWake]를 돌린 뒤 R1을 깨운다. R1의 결과를 돌려준다.
     */
    private fun stallFirstThenExpire(
        shortTrials: GuestTrialLimitService,
        device: String,
        beforeWake: () -> Unit = {},
    ): java.util.concurrent.Future<Result<Boolean>> {
        val r1AtReserve = CountDownLatch(1)
        val r1Go = CountDownLatch(1)
        template.onReserve(
            {
                r1AtReserve.countDown()
                r1Go.await(10, TimeUnit.SECONDS)
            },
            { throw RedisSystemException("시험용 예약 실패", null) },
        )
        val pool = Executors.newSingleThreadExecutor()
        val r1 = pool.submit<Result<Boolean>> {
            inRequest()
            runCatching { shortTrials.reserve(device, Counter.STORYLINE_GENERATION) }
        }
        pool.shutdown()
        assertThat(r1AtReserve.await(10, TimeUnit.SECONDS)).isTrue()
        Thread.sleep(600)
        assertThatThrownBy { shortTrials.reserve(device, Counter.STORYLINE_GENERATION) }.isInstanceOf(RedisSystemException::class.java)
        assertThat(newDevices()).doesNotContain(deviceIdHasher.hash(device))
        beforeWake()
        r1Go.countDown()
        return r1
    }

    private fun inflightKeys(): Set<String> = redis.keys("request_limit:A2_inflight:*").orEmpty()

    /**
     * [first]를 다른 스레드에서 돌려 예약 직전([firstReachedReserve])까지 보낸 뒤 [second]를 또 다른 스레드에서 돌린다.
     * 각 결과가 나오면 [afterFirst], [afterSecond]를 부른다(상대를 멈춘 래치를 푸는 데 쓴다).
     */
    private fun runConcurrently(
        first: () -> Boolean,
        firstReachedReserve: CountDownLatch,
        second: () -> Boolean,
        afterFirst: () -> Unit = {},
        afterSecond: () -> Unit = {},
    ): Pair<Result<Boolean>, Result<Boolean>> {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val r1 = pool.submit<Result<Boolean>> {
                inRequest()
                runCatching(first).also { afterFirst() }
            }
            assertThat(firstReachedReserve.await(10, TimeUnit.SECONDS)).isTrue()
            val r2 = pool.submit<Result<Boolean>> {
                inRequest()
                runCatching(second).also { afterSecond() }
            }
            return r1.get(20, TimeUnit.SECONDS) to r2.get(20, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun storeErrors(mode: String = "block"): Double =
        meterRegistry.find(GuestRequestLimitMeters.DECISIONS).tags("limit", "A2", "mode", mode, "result", "store_error")
            .counter()?.count() ?: 0.0

    private fun warnings(event: String): Int =
        mockingDetails(structuredLogger).invocations.count {
            it.method.name == "warn" && it.arguments.size == 2 && it.arguments[1] is Map<*, *> && it.arguments[0] == event
        }

    /** A2 스크립트를 실제로 실행한 뒤 응답 시간 초과처럼 예외를 던지는 저장소로 [block]을 돌린다. */
    private fun withTimingOutAdmission(block: (GuestTrialLimitService) -> Unit) {
        val real = realStore()
        val timingOut = object : RequestLimitStore by real {
            override fun hitDistinct(
                key: String,
                member: String,
                window: Duration,
                cap: Long,
                inflightKey: String?,
                inflightTtl: Duration,
                inflightToken: String?,
            ): RequestLimitHit {
                real.hitDistinct(key, member, window, cap, inflightKey, inflightTtl, inflightToken)
                throw org.springframework.dao.QueryTimeoutException("시험용 응답 시간 초과")
            }
        }
        val timingOutLimiter = GuestRequestLimiter(
            properties = properties,
            resolver = RequesterAddressResolver(properties),
            store = timingOut,
            hasher = RequesterAddressHasher("timeout"),
            logger = structuredLogger,
            meterRegistry = meterRegistry,
            guestPolicy = { true },
        )
        try {
            block(GuestTrialLimitService(template, deviceIdHasher, mock(ChatTurnPricing::class.java), 5, 1, 5, 5, timingOutLimiter))
        } finally {
            (real as RedisRequestLimitStore).destroy()
        }
    }
}
