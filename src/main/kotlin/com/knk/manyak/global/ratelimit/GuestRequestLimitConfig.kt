package com.knk.manyak.global.ratelimit

import com.knk.manyak.global.observability.StructuredLogger
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory

/**
 * 게스트 요청 제한(BACKEND 1-8)의 구성. 필터 자체는 빈으로 두지 않고 앱 보안 체인이 만든다(서블릿 필터로 두 번 등록되지 않게).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GuestRequestLimitProperties::class)
class GuestRequestLimitConfig {

    @Bean
    fun guestRequestPolicy(): GuestRequestPolicy = MemberTokenAbsentGuestPolicy()

    @Bean(destroyMethod = "destroy")
    fun redisRequestLimitStore(
        connectionFactory: RedisConnectionFactory,
        properties: GuestRequestLimitProperties,
    ): RedisRequestLimitStore {
        // 공용 연결과 같은 Redis 서버를 쓴다. 운영과 개발은 단일 Redis라 standalone 설정만 옮긴다.
        val lettuce = connectionFactory as? LettuceConnectionFactory
        val server = lettuce?.standaloneConfiguration ?: RedisStandaloneConfiguration()
        return RedisRequestLimitStore(server, lettuce?.isUseSsl ?: false, properties.storeTimeout)
    }

    @Bean
    fun guestRequestLimiter(
        properties: GuestRequestLimitProperties,
        store: RedisRequestLimitStore,
        logger: StructuredLogger,
        meterRegistry: MeterRegistry,
        guestPolicy: GuestRequestPolicy,
        @Value("\${manyak.analytics.device-id-pepper:}") pepper: String,
    ): GuestRequestLimiter = properties.validate().let { GuestRequestLimiter(
        properties = properties,
        resolver = RequesterAddressResolver(properties),
        store = store,
        hasher = RequesterAddressHasher(pepper),
        logger = logger,
        meterRegistry = meterRegistry,
        guestPolicy = guestPolicy,
    ) }

    @Bean
    fun guestRequestLimitMeters(): GuestRequestLimitMeters = GuestRequestLimitMeters()
}
