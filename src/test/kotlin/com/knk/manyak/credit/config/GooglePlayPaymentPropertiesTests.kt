package com.knk.manyak.credit.config

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Duration
import java.util.UUID

/** PAYMENT 5-5-10 "대사 조회 구간 설정". Google Play는 시작 시각이 정확히 30일 전인 조회도 거절한다. */
class GooglePlayPaymentPropertiesTests {
    private fun runner(lookback: String) = ApplicationContextRunner()
        .withUserConfiguration(GooglePlayPaymentConfig::class.java)
        .withPropertyValues("manyak.payment.google-play.voided-reconcile.lookback=$lookback")

    @Test
    fun `조회 구간이 30일 이상이거나 0 이하면 기동에 실패한다`() {
        for (lookback in listOf("30d", "31d", "0s", "-1d")) {
            runner(lookback).run { context ->
                assertThat(context).`as`(lookback).hasFailed()
                assertThat(context.startupFailure).hasStackTraceContaining("무효 구매 대사 조회 구간은 0일 초과 30일 미만이어야 합니다.")
            }
        }
    }

    @Test
    fun `30일 미만의 조회 구간은 허용한다`() {
        for ((lookback, expected) in listOf("29d" to Duration.ofDays(29), "719h" to Duration.ofDays(29).plusHours(23))) {
            runner(lookback).run { context ->
                assertThat(context).`as`(lookback).hasNotFailed()
                assertThat(context.getBean(GooglePlayPaymentProperties::class.java).voidedReconcile.lookback).isEqualTo(expected)
            }
        }
    }

    @Test
    fun `조회 구간 기본값은 29일이다`() {
        assertThat(GooglePlayPaymentProperties.VoidedReconcile().lookback).isEqualTo(Duration.ofDays(29))
    }

    @Test
    fun `실시간 알림은 결제 설정과 대상, 푸시 서비스 계정이 모두 있어야 켜진다`() {
        fun properties(json: String = "{}", audience: String = "aud", email: String = "push@test") =
            GooglePlayPaymentProperties(serviceAccountJson = json, packageName = "app.manyak", rtdn = GooglePlayPaymentProperties.Rtdn(audience, email))

        assertThat(properties().rtdnConfigured).isTrue()
        assertThat(properties(json = "").rtdnConfigured).isFalse()
        assertThat(properties(audience = "").rtdnConfigured).isFalse()
        assertThat(properties(email = " ").rtdnConfigured).isFalse()
    }

    @Test
    fun `테스트 구매 허용 회원 목록은 표준 소문자 UUID만 읽고 하나라도 아니면 목록 전체를 비활성으로 둔다`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        fun properties(raw: String) = GooglePlayPaymentProperties(testAccounts = raw)

        assertThat(properties("$first").testAccountIds).containsExactly(first)
        assertThat(properties(" $first , $second ").testAccountIds).containsExactlyInAnyOrder(first, second)
        assertThat(GooglePlayPaymentProperties().testAccountIds).isEmpty()
        assertThat(GooglePlayPaymentProperties().testAccountsInvalid).isFalse()
        for (invalid in listOf("$first".uppercase(), "$first,not-a-uuid", "$first,,$second", "$first,", "${first}x", "1-1-1-1-1")) {
            assertThat(properties(invalid).testAccountIds).`as`(invalid).isEmpty()
            assertThat(properties(invalid).testAccountsInvalid).`as`(invalid).isTrue()
        }
        assertThat(properties("   ").testAccountsInvalid).isFalse()
    }

    @Test
    fun `잘못된 테스트 구매 허용 회원 목록도 기동은 정상이다`() {
        ApplicationContextRunner().withUserConfiguration(GooglePlayPaymentConfig::class.java)
            .withPropertyValues("manyak.payment.google-play.test-accounts=not-a-uuid").run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context.getBean(GooglePlayPaymentProperties::class.java).testAccountIds).isEmpty()
            }
    }
}
