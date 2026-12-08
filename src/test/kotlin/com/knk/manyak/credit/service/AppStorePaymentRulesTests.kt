package com.knk.manyak.credit.service

import com.knk.manyak.credit.appstore.AppStoreTransaction
import com.knk.manyak.credit.config.AppStorePaymentProperties
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/** 4-1-19, 4-1-20 판정 중 통합 테스트 프로파일(운영과 같은 비개발)로 재현할 수 없는 개발 프로파일과 설정 행을 여기서 본다. */
class AppStorePaymentRulesTests {
    private val mapper = JsonMapper.builder().build()
    private val properties = AppStorePaymentProperties(bundleId = "app.manyak.ios", appAppleId = "1234567890")
    private val products = setOf("if_5000")

    private fun transaction(environment: String = "Production", revoked: Boolean = false) = AppStoreTransaction(
        transactionId = "2000000123456789", bundleId = "app.manyak.ios", productId = "if_5000", type = "Consumable", quantity = 1,
        appAccountToken = UUID.randomUUID().toString(), revocationDate = if (revoked) Instant.now() else null, environment = environment,
    )

    @Test fun `Sandbox 거래는 허용 판정이 참일 때만 통과하고 개발 프로파일 판정은 속성으로 열 수 없으며 환경은 대소문자를 구분하지 않는다`() {
        assertThat(appStoreRejection(transaction("Sandbox"), "app.manyak.ios", products, allowSandbox = true, checkRevocation = true)).isNull()
        assertThat(appStoreRejection(transaction("Sandbox"), "app.manyak.ios", products, allowSandbox = false, checkRevocation = true))
            .isEqualTo(AppStoreRejection.ENVIRONMENT)
        assertThat(appStoreRejection(transaction("production"), "app.manyak.ios", products, allowSandbox = false, checkRevocation = true)).isNull()
        assertThat(appStoreRejection(transaction("Xcode"), "app.manyak.ios", products, allowSandbox = true, checkRevocation = true))
            .isEqualTo(AppStoreRejection.ENVIRONMENT)
        assertThat(allowsAppStoreSandbox(MockEnvironment().apply { setActiveProfiles("dev") })).isTrue()
        assertThat(allowsAppStoreSandbox(MockEnvironment().apply { setActiveProfiles("prod") })).isFalse()
        assertThat(allowsAppStoreSandbox(MockEnvironment().apply { setActiveProfiles("test") })).isFalse()
        // 환경 변수나 속성으로 열 수 없다(5-1-4).
        val prodWithOverride = MockEnvironment().withProperty("manyak.payment.app-store.allow-sandbox", "true").apply { setActiveProfiles("prod") }
        assertThat(allowsAppStoreSandbox(prodWithOverride)).isFalse()
    }

    @Test fun `Sandbox는 개발 프로파일이면 모두, 그 밖은 계정 토큰이 요청 회원이고 허용 목록에 있을 때만 연다`() {
        val member = UUID.randomUUID()
        val other = UUID.randomUUID()

        assertThat(appStoreSandboxAllowed(devProfile = true, account = other, requester = member, sandboxAccounts = emptySet())).isTrue()
        assertThat(appStoreSandboxAllowed(devProfile = false, account = member, requester = member, sandboxAccounts = setOf(member))).isTrue()
        assertThat(appStoreSandboxAllowed(devProfile = false, account = member, requester = member, sandboxAccounts = emptySet())).isFalse()
        assertThat(appStoreSandboxAllowed(devProfile = false, account = other, requester = other, sandboxAccounts = setOf(member))).isFalse()
        // 허용 회원이 다른 회원 값을 넣었거나, 허용 회원의 거래를 다른 회원이 보냈다.
        assertThat(appStoreSandboxAllowed(devProfile = false, account = other, requester = member, sandboxAccounts = setOf(member))).isFalse()
        assertThat(appStoreSandboxAllowed(devProfile = false, account = member, requester = other, sandboxAccounts = setOf(member))).isFalse()
        assertThat(appStoreSandboxAllowed(devProfile = false, account = null, requester = member, sandboxAccounts = setOf(member))).isFalse()
    }

    @Test fun `주문 없는 환불과 환불 번복은 취소 시각을 보지 않는다`() {
        assertThat(appStoreRejection(transaction(revoked = true), "app.manyak.ios", products, allowSandbox = false, checkRevocation = false)).isNull()
        assertThat(appStoreRejection(transaction(revoked = true), "app.manyak.ios", products, allowSandbox = false, checkRevocation = true))
            .isEqualTo(AppStoreRejection.REVOKED)
    }

    @Test fun `운영 프로파일에서 앱 Apple ID가 비면 서버 알림은 미설정이고 개발 프로파일은 번들 ID만 본다`() {
        val noAppleId = AppStorePaymentProperties(bundleId = "app.manyak.ios")
        assertThat(appStoreNotificationsConfigured(noAppleId, devProfile = false)).isFalse()
        assertThat(appStoreNotificationsConfigured(noAppleId, devProfile = true)).isTrue()
        assertThat(appStoreNotificationsConfigured(properties, devProfile = false)).isTrue()
        assertThat(appStoreNotificationsConfigured(AppStorePaymentProperties(appAppleId = "1234567890"), devProfile = true)).isFalse()
    }

    @Test fun `개발 프로파일의 Sandbox 알림은 앱 Apple ID를 검사하지 않고 운영 환경 알림만 대조한다`() {
        fun data(json: String) = mapper.readTree(json)
        assertThat(appStoreNotificationIgnoreReason(data("""{"bundleId":"app.manyak.ios","environment":"Sandbox"}"""), properties, allowSandbox = true))
            .isNull()
        assertThat(appStoreNotificationIgnoreReason(data("""{"bundleId":"app.manyak.ios","environment":"Sandbox","appAppleId":1}"""), properties, true))
            .isNull()
        assertThat(appStoreNotificationIgnoreReason(data("""{"bundleId":"app.manyak.ios","environment":"Sandbox"}"""), properties, allowSandbox = false))
            .isEqualTo("환경")
        assertThat(appStoreNotificationIgnoreReason(data("""{"bundleId":"app.manyak.ios","environment":"PRODUCTION","appAppleId":1234567890}"""), properties, false))
            .isNull()
        assertThat(appStoreNotificationIgnoreReason(data("""{"bundleId":"app.manyak.ios","environment":"Production","appAppleId":"1234567890"}"""), properties, false))
            .isEqualTo("앱 Apple ID")
        assertThat(appStoreNotificationIgnoreReason(data("""{"bundleId":"app.other","environment":"Production","appAppleId":1234567890}"""), properties, false))
            .isEqualTo("번들")
    }

    @Test fun `앱 Apple ID가 비어 있는 개발 환경에 온 운영 환경 알림은 무시한다`() {
        val noAppleId = AppStorePaymentProperties(bundleId = "app.manyak.ios")
        val production = mapper.readTree("""{"bundleId":"app.manyak.ios","environment":"Production","appAppleId":1234567890}""")
        val sandbox = mapper.readTree("""{"bundleId":"app.manyak.ios","environment":"Sandbox"}""")

        assertThat(appStoreNotificationIgnoreReason(production, noAppleId, allowSandbox = true)).isEqualTo("앱 Apple ID")
        assertThat(appStoreNotificationIgnoreReason(sandbox, noAppleId, allowSandbox = true)).isNull()
    }

    @Test fun `계정 토큰은 UUID 문자열만 회원 공개 식별자로 읽는다`() {
        val id = UUID.fromString("7c9e6679-7425-40de-944b-e07fc1f90ae7")
        assertThat(appStoreAccount("7c9e6679-7425-40de-944b-e07fc1f90ae7")).isEqualTo(id)
        assertThat(appStoreAccount("7C9E6679-7425-40DE-944B-E07FC1F90AE7")).isEqualTo(id)
        assertThat(appStoreAccount("1-1-1-1-1")).isNull()
        assertThat(appStoreAccount("")).isNull()
        assertThat(appStoreAccount(null)).isNull()
    }
}
