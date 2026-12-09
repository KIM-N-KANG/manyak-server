package com.knk.manyak.credit.service

import com.knk.manyak.credit.google.GooglePlayProductPurchase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import java.util.UUID

/** 4-1-18 구매 판정. 테스트 구매의 프로파일별 허용처럼 통합 테스트 프로파일로 재현할 수 없는 행을 여기서 본다. */
class GooglePlayPurchaseRulesTests {
    private val member = UUID.fromString("7c9e6679-7425-40de-944b-e07fc1f90ae7")
    private val account = googlePlayAccountId(member)

    private fun purchase(state: Int = 0, productId: String? = "if_5000", quantity: Int? = 1, type: Int? = null, account: String? = this.account) =
        GooglePlayProductPurchase(state, 0, productId, quantity, type, account)

    @Test fun `계정 식별값은 소문자 UUID 문자열의 SHA-256 16진수 64자다`() {
        assertThat(account).hasSize(64).matches("[0-9a-f]{64}")
        assertThat(account).isEqualTo(purchaseTokenHash("7c9e6679-7425-40de-944b-e07fc1f90ae7"))
    }

    @Test fun `일반 구매는 통과하고 판정마다 거절 사유를 분류한다`() {
        val cases = mapOf(
            purchase() to null,
            purchase(quantity = null) to null,
            purchase(state = 1) to GooglePlayRejection.NOT_PURCHASED,
            purchase(state = 2) to GooglePlayRejection.NOT_PURCHASED,
            purchase(productId = "if_2000") to GooglePlayRejection.PRODUCT_MISMATCH,
            purchase(quantity = 2) to GooglePlayRejection.QUANTITY,
            purchase(account = null) to GooglePlayRejection.ACCOUNT_MISMATCH,
            purchase(account = googlePlayAccountId(UUID.randomUUID())) to GooglePlayRejection.ACCOUNT_MISMATCH,
            purchase(type = 1) to GooglePlayRejection.PURCHASE_TYPE,
            purchase(type = 2) to GooglePlayRejection.PURCHASE_TYPE,
            purchase(type = 0) to GooglePlayRejection.TEST_PURCHASE,
        )
        for ((purchase, expected) in cases) {
            assertThat(googlePlayRejection(purchase, "if_5000", account, allowTestPurchases = false)).isEqualTo(expected)
        }
    }

    @Test fun `라이선스 테스트 구매는 개발 프로파일에서만 허용하고 프로모션과 리워드는 개발에서도 거절한다`() {
        assertThat(googlePlayRejection(purchase(type = 0), "if_5000", account, allowTestPurchases = true)).isNull()
        assertThat(googlePlayRejection(purchase(type = 1), "if_5000", account, allowTestPurchases = true)).isEqualTo(GooglePlayRejection.PURCHASE_TYPE)
        assertThat(allowsGooglePlayTestPurchases(MockEnvironment().apply { setActiveProfiles("dev") })).isTrue()
        assertThat(allowsGooglePlayTestPurchases(MockEnvironment().apply { setActiveProfiles("prod") })).isFalse()
        assertThat(allowsGooglePlayTestPurchases(MockEnvironment().apply { setActiveProfiles("test") })).isFalse()
        // 환경 변수나 속성으로 열 수 없다(5-1-4).
        val prodWithOverride = MockEnvironment().withProperty("manyak.payment.google-play.allow-test-purchases", "true")
            .apply { setActiveProfiles("prod") }
        assertThat(allowsGooglePlayTestPurchases(prodWithOverride)).isFalse()
    }

    @Test fun `테스트 구매는 개발 프로파일이면 모두, 그 밖은 계정 식별값이 허용 목록 회원의 것일 때만 연다`() {
        val other = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e")
        assertThat(googlePlayTestPurchaseAllowed(devProfile = true, account = null, testAccounts = emptySet())).isTrue()
        assertThat(googlePlayTestPurchaseAllowed(devProfile = false, account = account, testAccounts = setOf(member))).isTrue()
        assertThat(googlePlayTestPurchaseAllowed(devProfile = false, account = account, testAccounts = setOf(other, member))).isTrue()
        assertThat(googlePlayTestPurchaseAllowed(devProfile = false, account = account, testAccounts = emptySet())).isFalse()
        assertThat(googlePlayTestPurchaseAllowed(devProfile = false, account = googlePlayAccountId(other), testAccounts = setOf(member))).isFalse()
        assertThat(googlePlayTestPurchaseAllowed(devProfile = false, account = null, testAccounts = setOf(member))).isFalse()
        // 회원 공개 식별자 원문은 계정 식별값이 아니다.
        assertThat(googlePlayTestPurchaseAllowed(devProfile = false, account = member.toString(), testAccounts = setOf(member))).isFalse()
    }
}
