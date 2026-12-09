package com.knk.manyak.credit.entity

import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.dto.CreditOrderStatus
import com.knk.manyak.global.observability.slack.OpsRequestContext
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

/** 주문 생성 시 가격·총량을 고정한다. 설정이 바뀌어도 결제 대기 중인 주문의 금액은 바꾸지 않는다. */
@Entity
@Table(name = "credit_orders", indexes = [Index(name = "idx_credit_orders_user_created_at", columnList = "user_id, created_at DESC")])
class CreditOrder(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    @Column(name = "public_id", nullable = false, unique = true, updatable = false)
    val publicId: UUID = UUID.randomUUID(),

    @Column(name = "user_id", nullable = false)
    val userId: Long,

    @Column(name = "product_id", nullable = false, length = 32)
    val productId: String,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    val provider: CreditOrderProvider,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    var status: CreditOrderStatus = CreditOrderStatus.PENDING,

    @Column(name = "price_krw", nullable = false)
    val priceKrw: Long,

    @Column(name = "credit_amount", nullable = false)
    val creditAmount: Long,

    @Column(name = "provider_ref", unique = true)
    var providerRef: String? = null,

    @Column(name = "credit_transaction_id")
    var creditTransactionId: Long? = null,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant = Instant.now(),

    @Column(name = "completed_at")
    var completedAt: Instant? = null,

    @Column(name = "reversal_shortfall")
    var reversalShortfall: Long? = null,

    @Column(name = "refunded_at")
    var refundedAt: Instant? = null,

    /** Google Play 구매 토큰 원문. 소비가 끝나거나 환불 상태가 되면 지운다. 로그와 응답에 넣지 않는다. */
    @Column(name = "consume_token", length = 4096)
    var consumeToken: String? = null,

    /** 마지막으로 본 App Store 환불(거래의 취소 시각)이나 환불 번복(알림의 서명 시각)의 기준 시각. 이하인 알림은 무시한다. */
    @Column(name = "provider_event_at")
    var providerEventAt: Instant? = null,

    /** 테스트 구매로 만든 주문(App Store Sandbox 거래, Google Play 라이선스 테스트 구매). 그 밖은 false다. */
    @Column(nullable = false, updatable = false)
    val sandbox: Boolean = false,

    /**
     * 주문을 만든 요청(그로블 주문 생성, 앱 구매 적립)의 플랫폼, 국가 코드, 언어 코드, 버전. 요청 없이 만든 주문은 NULL이다.
     * 웹훅과 스토어 알림의 결제, 환불, 환불 번복 Slack 알림이 3줄에 쓴다(PAYMENT 3-2, platform 2-2). IP 주소는 저장하지 않는다.
     */
    @Column(name = "request_platform", length = 16, updatable = false)
    val requestPlatform: String? = null,
    @Column(name = "request_country", length = 2, updatable = false)
    val requestCountry: String? = null,
    @Column(name = "request_language", length = 8, updatable = false)
    val requestLanguage: String? = null,
    @Column(name = "request_app_version", length = 50, updatable = false)
    val requestAppVersion: String? = null,
) {
    fun requestContext() = OpsRequestContext(requestPlatform, requestCountry, requestLanguage, requestAppVersion)
}
