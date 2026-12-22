package com.knk.manyak.credit.controller

import com.knk.manyak.support.OpsSlackCaptureConfig
import com.knk.manyak.support.SlackCapture
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.dto.CreditOrderStatus
import com.knk.manyak.credit.dto.CreditReason
import com.knk.manyak.credit.entity.CreditOrder
import com.knk.manyak.credit.google.GooglePlayClient
import com.knk.manyak.credit.google.GooglePlayProductPurchase
import com.knk.manyak.credit.google.GooglePlayUnavailableException
import com.knk.manyak.credit.google.GooglePlayVerificationException
import com.knk.manyak.credit.google.GooglePlayVoidedPurchase
import com.knk.manyak.credit.repository.CreditLotRepository
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.credit.repository.CreditTransactionRepository
import com.knk.manyak.credit.service.CreditDeduction
import com.knk.manyak.credit.service.CreditWalletService
import com.knk.manyak.credit.service.GooglePlayVoidedPurchaseReconciler
import com.knk.manyak.credit.service.googlePlayAccountId
import com.knk.manyak.credit.service.purchaseTokenHash
import com.knk.manyak.global.observability.StructuredLogger
import com.knk.manyak.credit.config.GroblePaymentProperties
import com.knk.manyak.support.AlternateConfigIntegrationTest
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import io.micrometer.core.instrument.MeterRegistry
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryOptions
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.ArgumentMatchers.isNull
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doCallRealMethod
import org.mockito.Mockito.doNothing
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val PACKAGE = IntegrationTest.GOOGLE_PLAY_PACKAGE_NAME
private const val PATH = "/api/v1/users/me/credits/purchases/google-play"

/** PAYMENT 5-5-10의 Google Play 행. Google Play 호출은 공용 목 [GooglePlayClient]로 바꾼다. */
@ExtendWith(OutputCaptureExtension::class)
class GooglePlayPurchaseIntegrationTests : IntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var jwt: JwtTokenProvider
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var orders: CreditOrderRepository
    @Autowired private lateinit var transactions: CreditTransactionRepository
    @Autowired private lateinit var lots: CreditLotRepository
    @Autowired private lateinit var walletService: CreditWalletService
    @Autowired private lateinit var analytics: PaymentAnalyticsCapture
    @Autowired private lateinit var meters: MeterRegistry
    @Autowired private lateinit var google: GooglePlayClient
    @Autowired private lateinit var reconciler: GooglePlayVoidedPurchaseReconciler
    @Autowired private lateinit var structuredLogger: StructuredLogger

    @Autowired private lateinit var slack: SlackCapture

    @BeforeEach fun clean() { cleaner.cleanAll(); analytics.events.clear(); slack.reset() }

    // --- Slack 알림(PAYMENT 5-5-11) ---

    @Test fun `구매 적립은 요청 값을 주문에 저장하고 커밋 뒤 regionCode를 결제 국가로 한 결제 알림을 한 번 보낸다`() {
        val user = user()
        stub(user, "token-slack", purchased(googlePlayAccountId(user.publicId), regionCode = "JP"))

        purchase(user, "token-slack", headers = APP_HEADERS)
        purchase(user, "token-slack", headers = APP_HEADERS)

        val order = orders.findAll().single()
        assertThat(listOf(order.requestPlatform, order.requestCountry, order.requestLanguage, order.requestAppVersion))
            .containsExactly("android", OpsSlackCaptureConfig.TEST_COUNTRY, "ko", "1.9.2")
        assertThat(slack.await("payment").single()).isEqualTo("*💳 결제 ₩6,700*\n상품: 4,800이프 +200보너스\n구매 회원 | Android 1.9.2 | JP | ko")
        assertThat(slack.quietly("payment")).hasSize(1)
    }

    @Test fun `무효 구매 대사의 회수는 저장한 요청 값으로 환불 알림을 한 번 보내고 재조회는 보내지 않는다`() {
        val user = user()
        stub(user, "token-slack-voided")
        purchase(user, "token-slack-voided", headers = APP_HEADERS)
        slack.await("payment")
        voided("token-slack-voided")

        reconciler.run()
        reconciler.run()

        val texts = slack.await("payment", 2)
        assertThat(slack.quietly("payment")).hasSize(2)
        assertThat(texts.last())
            .isEqualTo("*↩️ 환불 ₩6,700 5,000 이프 회수*\n구매 회원, Android, ${OpsSlackCaptureConfig.TEST_COUNTRY}, ko, 1.9.2")
    }

    @Test fun `Slack 전송이 실패해도 적립은 커밋된 그대로이고 WARN을 남긴다`(output: CapturedOutput) {
        val user = user()
        stub(user, "token-slack-fail")
        slack.failure = IllegalStateException("Slack 5xx")

        assertThat(purchase(user, "token-slack-fail")["balance"]).isEqualTo(5000)

        slack.await("payment")
        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.COMPLETED)
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
            .until { output.out.contains("결제 Slack 알림 발송에 실패했습니다.") }
    }

    @Test fun `본문에 이메일, 회원과 주문 공개 식별자, IP 주소가 없다`() {
        val user = user()
        stub(user, "token-slack-privacy")
        purchase(user, "token-slack-privacy", headers = APP_HEADERS)

        assertThat(slack.await("payment").single()).doesNotContain(user.publicId.toString()).doesNotContain(OpsSlackCaptureConfig.TEST_ADDRESS)
            .doesNotContain(orders.findAll().single().publicId.toString()).doesNotContain("@")
    }

    // --- 구매 적립 ---

    @Test fun `구매 적립은 앱 가격의 완료 주문과 5년 구매 로트를 만들고 커밋 뒤 한 번 소비해 토큰을 지운다`() {
        val user = user()
        stub(user, "token-ok")
        val before = metric("purchase", "completed")
        var committedAtConsume = false
        doAnswer { committedAtConsume = orders.findByProviderRef(purchaseTokenHash("token-ok")) != null; null }
            .`when`(google).consume(PACKAGE, "if_5000", "token-ok")

        val body = purchase(user, "token-ok")

        val order = orders.findAll().single()
        assertThat(body["orderId"]).isEqualTo(order.publicId.toString())
        assertThat(body["balance"]).isEqualTo(5000)
        assertThat(order.provider).isEqualTo(CreditOrderProvider.GOOGLE_PLAY)
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.priceKrw).isEqualTo(6700)
        assertThat(order.creditAmount).isEqualTo(5000)
        assertThat(order.providerRef).isEqualTo(purchaseTokenHash("token-ok")).hasSize(64)
        assertThat(order.completedAt).isNotNull()
        assertThat(order.consumeToken).isNull()
        val tx = transactions.findAll().single()
        assertThat(order.creditTransactionId).isEqualTo(tx.id)
        assertThat(tx.reason).isEqualTo(CreditReason.PURCHASE)
        assertThat(tx.idempotencyKey).isEqualTo("google-play:${purchaseTokenHash("token-ok")}")
        assertThat(tx.refType).isEqualTo("CREDIT_ORDER")
        assertThat(tx.refId).isEqualTo(order.id)
        val lot = lots.findAll().single()
        assertThat(lot.remaining).isEqualTo(5000)
        assertThat(lot.expiresAt).isEqualTo(lot.createdAt.atZone(ZoneOffset.UTC).plusYears(5).toInstant())
        verify(google, times(1)).consume(PACKAGE, "if_5000", "token-ok")
        assertThat(committedAtConsume).isTrue()
        assertThat(metric("purchase", "completed") - before).isEqualTo(1.0)
    }

    @Test fun `소비 호출이 실패해도 적립과 200을 유지하고 경고와 함께 소비 대기 토큰을 남긴다`(output: CapturedOutput) {
        val user = user()
        stub(user, "token-consume-fail")
        doThrow(GooglePlayUnavailableException()).`when`(google).consume(PACKAGE, "if_5000", "token-consume-fail")
        val before = metric("consume", "failed")

        val body = purchase(user, "token-consume-fail")

        assertThat(body["balance"]).isEqualTo(5000)
        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.consumeToken).isEqualTo("token-consume-fail")
        assertThat(output).contains("Google Play 소비 실패").contains("orderId=${order.id}")
            .contains("GooglePlayUnavailableException")
        assertThat(metric("consume", "failed") - before).isEqualTo(1.0)
    }

    @Test fun `같은 회원의 재요청은 조회 없이 같은 주문으로 응답하고 남은 토큰만 다시 소비한다`() {
        val user = user()
        stub(user, "token-retry")
        doThrow(GooglePlayUnavailableException()).doNothing().`when`(google).consume(PACKAGE, "if_5000", "token-retry")
        val first = purchase(user, "token-retry")
        val duplicates = metric("purchase", "duplicate")

        val second = purchase(user, "token-retry") // 토큰이 남아 있어 소비를 다시 요청한다.
        val third = purchase(user, "token-retry") // 토큰이 지워져 소비를 요청하지 않는다.

        assertThat(second["orderId"]).isEqualTo(first["orderId"])
        assertThat(third["orderId"]).isEqualTo(first["orderId"])
        assertThat(third["balance"]).isEqualTo(5000)
        assertThat(transactions.findAll()).hasSize(1)
        assertThat(orders.findAll().single().consumeToken).isNull()
        verify(google, times(1)).getProductPurchase(PACKAGE, "if_5000", "token-retry")
        verify(google, times(2)).consume(PACKAGE, "if_5000", "token-retry")
        assertThat(metric("purchase", "duplicate") - duplicates).isEqualTo(2.0)
    }

    @Test fun `환불된 주문의 토큰을 다시 보내면 적립과 소비 없이 같은 주문으로 응답한다`() {
        val user = user()
        stub(user, "token-refunded")
        val first = purchase(user, "token-refunded")
        voided("token-refunded")
        reconciler.run()

        val again = purchase(user, "token-refunded")

        assertThat(again["orderId"]).isEqualTo(first["orderId"])
        assertThat(again["balance"]).isEqualTo(0)
        assertThat(transactions.findAll().map { it.reason }).containsExactlyInAnyOrder(CreditReason.PURCHASE, CreditReason.PURCHASE_REVERSAL)
        verify(google, times(1)).consume(PACKAGE, "if_5000", "token-refunded")
    }

    @Test fun `이미 주문된 토큰을 다른 회원이나 다른 상품으로 보내면 400이고 적립하지 않는다`() {
        val owner = user()
        stub(owner, "token-taken")
        purchase(owner, "token-taken")
        val other = user()

        reject(other, "token-taken")
        reject(owner, "token-taken", productId = "if_2000")

        assertThat(transactions.findAll()).hasSize(1)
        assertThat(orders.findAll()).hasSize(1)
        verify(google, times(1)).getProductPurchase(anyString(), anyString(), anyString())
    }

    @Test fun `계정 식별값이 다른 회원의 값이거나 없으면 400이고 주문을 만들지 않는다`(output: CapturedOutput) {
        val user = user()
        val other = user()
        stub(user, "token-other-account", purchased(account = googlePlayAccountId(other.publicId)))
        stub(user, "token-no-account", purchased(account = null))
        val before = metric("purchase", "rejected")

        reject(user, "token-other-account")
        reject(user, "token-no-account")

        assertThat(orders.count()).isZero()
        assertThat(transactions.count()).isZero()
        assertThat(metric("purchase", "rejected") - before).isEqualTo(2.0)
        assertThat(output).contains("앱 구매 거절: provider=GOOGLE_PLAY, reason=ACCOUNT_MISMATCH")
            .doesNotContain("token-other-account").doesNotContain(googlePlayAccountId(other.publicId))
    }

    @Test fun `결제 대기와 취소, 상품 불일치, 수량 2는 400이고 수량 필드가 없으면 적립한다`() {
        val user = user()
        val account = googlePlayAccountId(user.publicId)
        stub(user, "token-pending", purchased(account, state = 2))
        stub(user, "token-canceled", purchased(account, state = 1))
        stub(user, "token-other-product", purchased(account, productId = "if_2000"))
        stub(user, "token-quantity-2", purchased(account, quantity = 2))
        stub(user, "token-quantity-1", purchased(account, quantity = 1))
        stub(user, "token-no-quantity", purchased(account, quantity = null))

        for (token in listOf("token-pending", "token-canceled", "token-other-product", "token-quantity-2")) reject(user, token)
        assertThat(orders.count()).isZero()
        purchase(user, "token-quantity-1")
        purchase(user, "token-no-quantity")
        assertThat(orders.count()).isEqualTo(2)
    }

    @Test fun `프로모션과 리워드 구매, 개발 외 프로파일의 테스트 구매는 400이다`() {
        val user = user()
        val account = googlePlayAccountId(user.publicId)
        for ((token, type) in listOf("token-promo" to 1, "token-reward" to 2, "token-test" to 0)) {
            stub(user, token, purchased(account, purchaseType = type))
            reject(user, token)
        }
        assertThat(orders.count()).isZero()
    }

    // --- 운영의 테스트 구매 허용 회원 ---

    @Test fun `허용 목록에 있는 회원 본인의 테스트 구매는 표식의 완료 주문과 구매 로트를 만들고 한 번 소비하며 구매 이벤트 없이 테스트 결제 알림을 보낸다`() {
        val tester = tester()
        stub(tester, "token-license-test", purchased(googlePlayAccountId(tester.publicId), purchaseType = 0))

        val body = purchase(tester, "token-license-test")

        val order = orders.findAll().single()
        assertThat(body["orderId"]).isEqualTo(order.publicId.toString())
        assertThat(body["balance"]).isEqualTo(5000)
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.sandbox).isTrue()
        assertThat(order.consumeToken).isNull()
        assertThat(lots.findAll().single().remaining).isEqualTo(5000)
        verify(google, times(1)).consume(PACKAGE, "if_5000", "token-license-test")
        assertThat(analytics.ofType("payment_purchase")).isEmpty()
        assertThat(slack.await("payment").single()).startsWith("*🧪 결제(테스트) ₩6,700*\n상품: ")
    }

    @Test fun `허용 목록 밖 회원의 테스트 구매와 허용 회원이 다른 회원 값이나 빈 계정 식별값을 넣은 테스트 구매는 400이다`() {
        val tester = tester()
        val other = user()
        stub(other, "token-test-outsider", purchased(googlePlayAccountId(other.publicId), purchaseType = 0))
        stub(tester, "token-test-other-account", purchased(googlePlayAccountId(other.publicId), purchaseType = 0))
        stub(tester, "token-test-no-account", purchased(null, purchaseType = 0))

        reject(other, "token-test-outsider")
        reject(tester, "token-test-other-account")
        reject(tester, "token-test-no-account")

        assertThat(orders.count()).isZero()
        assertThat(transactions.count()).isZero()
    }

    @Test fun `허용 회원의 테스트 구매 토큰을 다른 회원이 보내면 400이고 본인의 재요청은 같은 주문으로 적립 1회다`() {
        val tester = tester()
        val other = user()
        stub(tester, "token-test-replay", purchased(googlePlayAccountId(tester.publicId), purchaseType = 0))

        val first = purchase(tester, "token-test-replay")
        reject(other, "token-test-replay")
        val again = purchase(tester, "token-test-replay")

        assertThat(again["orderId"]).isEqualTo(first["orderId"])
        assertThat(orders.findAll().single().sandbox).isTrue()
        assertThat(transactions.findAll().filter { it.reason == CreditReason.PURCHASE }).hasSize(1)
        assertThat(walletService.balanceOf(tester.id)).isEqualTo(5000)
        assertThat(walletService.balanceOf(other.id)).isZero()
    }

    @Test fun `허용 회원이어도 프로모션과 리워드 구매는 400이다`() {
        val tester = tester()
        val account = googlePlayAccountId(tester.publicId)
        for ((token, type) in listOf("token-tester-promo" to 1, "token-tester-reward" to 2)) {
            stub(tester, token, purchased(account, purchaseType = type))
            reject(tester, token)
        }
        assertThat(orders.count()).isZero()
    }

    @Test fun `허용 목록이 설정된 운영 프로파일의 일반 구매는 표식 없이 적립하고 구매 이벤트를 한 번 발행한다`() {
        tester()
        val user = user()
        stub(user, "token-normal-with-testers")

        purchase(user, "token-normal-with-testers")

        assertThat(orders.findAll().single().sandbox).isFalse()
        assertThat(analytics.ofType("payment_purchase")).hasSize(1)
    }

    @Test fun `Google Play가 모르는 토큰은 400이고 없는 상품은 조회 없이 400이다`() {
        val user = user()
        `when`(google.getProductPurchase(PACKAGE, "if_5000", "token-unknown")).thenThrow(GooglePlayVerificationException())

        reject(user, "token-unknown")
        reject(user, "token-any", productId = "if_unknown")

        verify(google, never()).getProductPurchase(PACKAGE, "if_unknown", "token-any")
        assertThat(orders.count()).isZero()
    }

    @Test fun `조회 실패는 502이고 주문 없이 응답과 로그에 구매 토큰과 조회 주소를 남기지 않는다`(output: CapturedOutput) {
        val user = user()
        val token = "private-purchase-token-${System.nanoTime()}"
        `when`(google.getProductPurchase(PACKAGE, "if_5000", token)).thenThrow(GooglePlayUnavailableException())
        val before = metric("purchase", "error")

        lateinit var body: String
        val captured = sentryEvents {
            body = client.post().uri(PATH).header("Authorization", bearer(user)).contentType(MediaType.APPLICATION_JSON)
                .body(mapOf("productId" to "if_5000", "purchaseToken" to token))
                .exchange().expectStatus().isEqualTo(502).expectBody(String::class.java).returnResult().responseBody!!
        }
        // Google Play 조회 실패의 502는 Sentry로 보낸다(5-4-7). 토큰은 싣지 않는다.
        assertThat(captured).hasSize(1)
        assertThat(captured.single().toString()).doesNotContain(token)

        assertThat(body).contains("BAD_GATEWAY").doesNotContain(token).doesNotContain("androidpublisher")
        assertThat(output).doesNotContain(token).doesNotContain("androidpublisher")
        assertThat(orders.count()).isZero()
        assertThat(metric("purchase", "error") - before).isEqualTo(1.0)
    }

    @Test fun `정지 회원은 403이고 정지가 풀린 뒤 같은 토큰은 적립한다`() {
        val user = user(UserStatus.SUSPENDED)
        stub(user, "token-suspended")
        client.post().uri(PATH).header("Authorization", bearer(user)).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("productId" to "if_5000", "purchaseToken" to "token-suspended"))
            .exchange().expectStatus().isForbidden
        verify(google, never()).getProductPurchase(anyString(), anyString(), anyString())

        user.status = UserStatus.ACTIVE
        users.saveAndFlush(user)
        purchase(user, "token-suspended")
        assertThat(orders.findAll().single().userId).isEqualTo(user.id)
    }

    @Test fun `필드 검증 실패는 400이다`() {
        val user = user()
        for (body in listOf(
            mapOf("productId" to "", "purchaseToken" to "token"),
            mapOf("productId" to "if_5000", "purchaseToken" to ""),
            mapOf("productId" to "x".repeat(33), "purchaseToken" to "token"),
            mapOf("productId" to "if_5000", "purchaseToken" to "t".repeat(4097)),
        )) {
            client.post().uri(PATH).header("Authorization", bearer(user)).contentType(MediaType.APPLICATION_JSON).body(body)
                .exchange().expectStatus().isBadRequest
        }
        verify(google, never()).getProductPurchase(anyString(), anyString(), anyString())
    }

    @Test fun `같은 토큰의 동시 요청은 주문과 적립을 한 번만 만들고 둘 다 같은 주문으로 200이다`() {
        val user = user()
        val barrier = CyclicBarrier(2)
        `when`(google.getProductPurchase(PACKAGE, "if_5000", "token-race")).thenAnswer {
            barrier.await(10, TimeUnit.SECONDS)
            purchased(googlePlayAccountId(user.publicId))
        }
        val pool = Executors.newFixedThreadPool(2)
        val results = try {
            (1..2).map { pool.submit<Map<String, Any?>> { purchase(user, "token-race") } }.map { it.get(30, TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }

        assertThat(results.map { it["orderId"] }.distinct()).hasSize(1)
        assertThat(orders.findAll()).hasSize(1)
        assertThat(transactions.findAll()).hasSize(1)
        assertThat(lots.findAll()).hasSize(1)
    }

    @Test fun `주문 생성 뒤 적립이 실패하면 주문이 남지 않고 재요청이 적립한다`() {
        val user = user()
        stub(user, "token-reward-fail")
        doThrow(IllegalStateException("적립 실패")).doCallRealMethod().`when`(walletService)
            .reward(anyLong(), eqv(5000L), eqv(CreditReason.PURCHASE), anyString(), eqv("CREDIT_ORDER"), anyLong(), isNull())

        client.post().uri(PATH).header("Authorization", bearer(user)).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("productId" to "if_5000", "purchaseToken" to "token-reward-fail"))
            .exchange().expectStatus().is5xxServerError
        assertThat(orders.count()).isZero()

        purchase(user, "token-reward-fail")
        assertThat(orders.count()).isEqualTo(1)
        assertThat(transactions.count()).isEqualTo(1)
    }

    @Test fun `구매 이벤트는 처음 적립에만 GOOGLE_PLAY와 앱 가격으로 한 번 발행한다`() {
        val owner = user()
        stub(owner, "token-event")
        purchase(owner, "token-event")
        purchase(owner, "token-event")
        reject(user(), "token-event")

        val event = analytics.ofType("payment_purchase").single()
        assertThat(event.userId).isEqualTo(owner.publicId.toString())
        assertThat(event.eventProperties).containsEntry("provider", "GOOGLE_PLAY").containsEntry("product_id", "if_5000")
            .containsEntry("price_krw", 6700L).containsEntry("credit_amount", 5000L)
    }

    // --- 무효 구매 대사 ---

    @Test fun `무효 구매가 된 완료 주문은 남은 수량만 회수하고 부족분과 환불 이벤트를 남기며 재조회해도 한 번만 회수한다`() {
        val user = user()
        stub(user, "token-voided")
        purchase(user, "token-voided")
        walletService.deductBatch(user.id, listOf(CreditDeduction(1200, CreditReason.STORY_CREATION, "STORY", 1)))
        voided("token-voided")
        val before = metric("voided", "reversed")

        reconciler.run()
        reconciler.run()

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.REFUNDED)
        assertThat(order.refundedAt).isNotNull()
        assertThat(order.reversalShortfall).isEqualTo(1200)
        assertThat(transactions.findAll().filter { it.reason == CreditReason.PURCHASE_REVERSAL }.map { it.amount }).containsExactly(-3800L)
        assertThat(walletService.balanceOf(user.id)).isZero()
        assertThat(metric("voided", "reversed") - before).isEqualTo(1.0)
        val event = analytics.ofType("payment_refund").single()
        assertThat(event.userId).isEqualTo(user.publicId.toString())
        assertThat(event.deviceId).isNull()
        assertThat(event.insertId).isEqualTo("voided:${order.publicId}:server_payment_refund_processed_succeeded")
        assertThat(event.eventProperties).containsEntry("provider", "GOOGLE_PLAY").containsEntry("product_id", "if_5000")
            .containsEntry("reversal_shortfall", 1200L).doesNotContainKey("request_id")
        verify(structuredLogger).event("google_play_voided_reconciled",
            mapOf("voided_scanned" to 1, "orders_reversed" to 1, "consume_retried" to 0))
    }

    @Test fun `무효 구매와 소비 대기 주문이 없으면 완료 로그를 한 번 남기고 세 필드는 0이다`() {
        `when`(google.listVoidedPurchases(eqv(PACKAGE), anyLong())).thenReturn(emptyList())

        reconciler.run()

        verify(structuredLogger).event("google_play_voided_reconciled",
            mapOf("voided_scanned" to 0, "orders_reversed" to 0, "consume_retried" to 0))
    }

    @Test fun `주문이 없는 무효 구매와 해시가 같은 다른 제공자 주문은 건너뛴다`() {
        val user = user()
        val groble = orders.save(CreditOrder(userId = user.id, productId = "if_5000", provider = CreditOrderProvider.GROBLE,
            status = CreditOrderStatus.COMPLETED, priceKrw = 4800, creditAmount = 5000, providerRef = purchaseTokenHash("token-groble")))
        `when`(google.listVoidedPurchases(eqv(PACKAGE), anyLong())).thenReturn(listOf(
            GooglePlayVoidedPurchase("token-missing", null), GooglePlayVoidedPurchase("token-groble", null)))
        val before = metric("voided", "skipped")

        reconciler.run()

        assertThat(orders.findById(groble.id).orElseThrow().status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(transactions.count()).isZero()
        assertThat(metric("voided", "skipped") - before).isEqualTo(2.0)
    }

    @Test fun `대사는 최근 29일 구간을 조회해 29일 전에 무효가 된 구매도 회수한다`() {
        val user = user()
        stub(user, "token-29days")
        purchase(user, "token-29days")
        val voidedAt = Instant.now().minus(Duration.ofDays(29))
        `when`(google.listVoidedPurchases(eqv(PACKAGE), anyLong()))
            .thenReturn(listOf(GooglePlayVoidedPurchase("token-29days", voidedAt.toEpochMilli())))
        val startedAt = Instant.now()

        reconciler.run()

        val start = ArgumentCaptor.forClass(Long::class.java)
        verify(google).listVoidedPurchases(eqv(PACKAGE), start.capture())
        assertThat(Instant.ofEpochMilli(start.value)).isBetween(
            startedAt.minus(Duration.ofDays(29)).minusSeconds(5), Instant.now().minus(Duration.ofDays(29)).plusSeconds(5))
        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.REFUNDED)
    }

    @Test fun `목록 조회가 실패하면 회수 없이 실패 로그를 남기고 소비 재시도는 실행하며 다음 실행에서 회수한다`() {
        val user = user()
        stub(user, "token-list-fail")
        stub(user, "token-pending-consume")
        purchase(user, "token-list-fail")
        doThrow(GooglePlayUnavailableException()).doNothing().`when`(google).consume(PACKAGE, "if_5000", "token-pending-consume")
        purchase(user, "token-pending-consume")
        `when`(google.listVoidedPurchases(eqv(PACKAGE), anyLong()))
            .thenThrow(GooglePlayUnavailableException())
            .thenReturn(listOf(GooglePlayVoidedPurchase("token-list-fail", null)))

        reconciler.run()
        assertThat(orders.findByProviderRef(purchaseTokenHash("token-list-fail"))!!.status).isEqualTo(CreditOrderStatus.COMPLETED)
        verify(structuredLogger).event("google_play_voided_reconciliation_failed", mapOf("error" to "GooglePlayUnavailableException"))
        assertThat(reconciledLogs()).isZero()
        // 목록 조회 실패와 무관하게 같은 실행에서 남은 토큰을 소비한다(4-1-21 격리).
        assertThat(orders.findByProviderRef(purchaseTokenHash("token-pending-consume"))!!.consumeToken).isNull()
        verify(google, times(2)).consume(PACKAGE, "if_5000", "token-pending-consume")

        reconciler.run()
        assertThat(orders.findByProviderRef(purchaseTokenHash("token-list-fail"))!!.status).isEqualTo(CreditOrderStatus.REFUNDED)
    }

    @Test fun `주문 하나의 회수가 실패해도 나머지 주문을 회수하고 실패 로그를 남긴다`() {
        val failing = user()
        val healthy = user()
        stub(failing, "token-fail-order")
        stub(healthy, "token-healthy-order")
        purchase(failing, "token-fail-order")
        purchase(healthy, "token-healthy-order")
        doThrow(IllegalStateException("회수 실패")).`when`(walletService).reverseLot(eqv(failing.id), anyLong(), anyString(), anyLong())
        `when`(google.listVoidedPurchases(eqv(PACKAGE), anyLong())).thenReturn(listOf(
            GooglePlayVoidedPurchase("token-fail-order", null), GooglePlayVoidedPurchase("token-healthy-order", null)))

        reconciler.run()

        val failedOrder = orders.findByProviderRef(purchaseTokenHash("token-fail-order"))!!
        assertThat(failedOrder.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(orders.findByProviderRef(purchaseTokenHash("token-healthy-order"))!!.status).isEqualTo(CreditOrderStatus.REFUNDED)
        verify(structuredLogger).event("google_play_voided_order_failed",
            mapOf("order_id" to failedOrder.id, "error" to "IllegalStateException"))
    }

    // --- 소비 재시도 ---

    @Test fun `소비 재시도는 소비되지 않은 결제 완료 구매만 소비하고 이미 소비된 구매는 토큰만 지운다`() {
        val user = user()
        val account = googlePlayAccountId(user.publicId)
        stub(user, "token-unconsumed")
        stub(user, "token-consumed")
        doThrow(GooglePlayUnavailableException()).doNothing().`when`(google).consume(PACKAGE, "if_5000", "token-unconsumed")
        doThrow(GooglePlayUnavailableException()).`when`(google).consume(PACKAGE, "if_5000", "token-consumed")
        purchase(user, "token-unconsumed")
        purchase(user, "token-consumed")
        stub(user, "token-consumed", purchased(account, consumptionState = 1))
        val consumed = metric("consume", "consumed")
        val cleared = metric("consume", "cleared")

        reconciler.run()

        assertThat(orders.findAll().map { it.consumeToken }).containsOnlyNulls()
        verify(google, times(2)).consume(PACKAGE, "if_5000", "token-unconsumed")
        verify(google, times(1)).consume(PACKAGE, "if_5000", "token-consumed")
        assertThat(metric("consume", "consumed") - consumed).isEqualTo(1.0)
        assertThat(metric("consume", "cleared") - cleared).isEqualTo(1.0)
        verify(structuredLogger).event("google_play_voided_reconciled",
            mapOf("voided_scanned" to 0, "orders_reversed" to 0, "consume_retried" to 2))
    }

    @Test fun `소비 재시도의 조회나 소비가 실패한 주문은 토큰을 남기고 다른 주문은 처리한다`() {
        val user = user()
        for (token in listOf("token-get-fails", "token-consume-fails", "token-retry-ok")) {
            stub(user, token)
            doThrow(GooglePlayUnavailableException()).`when`(google).consume(PACKAGE, "if_5000", token)
            purchase(user, token)
        }
        `when`(google.getProductPurchase(PACKAGE, "if_5000", "token-get-fails")).thenThrow(GooglePlayUnavailableException())
        doNothing().`when`(google).consume(PACKAGE, "if_5000", "token-retry-ok")

        reconciler.run()

        assertThat(orders.findAll().map { it.consumeToken }).containsExactlyInAnyOrder("token-get-fails", "token-consume-fails", null)
    }

    @Test fun `소비 재시도의 조회 결과에 consumptionState가 없으면 조회 실패로 보고 토큰을 남긴다`() {
        val user = user()
        stub(user, "token-no-consumption-state")
        doThrow(GooglePlayUnavailableException()).`when`(google).consume(PACKAGE, "if_5000", "token-no-consumption-state")
        purchase(user, "token-no-consumption-state")
        stub(user, "token-no-consumption-state", purchased(googlePlayAccountId(user.publicId), consumptionState = null))
        val failed = metric("consume", "failed")
        val cleared = metric("consume", "cleared")

        reconciler.run()

        assertThat(orders.findAll().single().consumeToken).isEqualTo("token-no-consumption-state")
        verify(google, times(1)).consume(PACKAGE, "if_5000", "token-no-consumption-state")
        assertThat(metric("consume", "failed") - failed).isEqualTo(1.0)
        assertThat(metric("consume", "cleared") - cleared).isZero()
    }

    @Test fun `소비 재시도에서 Google Play가 모르는 토큰이면 소비 요청 없이 토큰만 지운다`() {
        val user = user()
        stub(user, "token-unknown-on-retry")
        doThrow(GooglePlayUnavailableException()).`when`(google).consume(PACKAGE, "if_5000", "token-unknown-on-retry")
        purchase(user, "token-unknown-on-retry")
        `when`(google.getProductPurchase(PACKAGE, "if_5000", "token-unknown-on-retry")).thenThrow(GooglePlayVerificationException())
        val cleared = metric("consume", "cleared")

        reconciler.run()

        assertThat(orders.findAll().single().consumeToken).isNull()
        verify(google, times(1)).consume(PACKAGE, "if_5000", "token-unknown-on-retry")
        assertThat(metric("consume", "cleared") - cleared).isEqualTo(1.0)
    }

    @Test fun `무효 구매로 회수된 주문은 토큰을 지우고 소비를 요청하지 않는다`() {
        val user = user()
        stub(user, "token-voided-pending")
        doThrow(GooglePlayUnavailableException()).`when`(google).consume(PACKAGE, "if_5000", "token-voided-pending")
        purchase(user, "token-voided-pending")
        voided("token-voided-pending")

        reconciler.run()

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.REFUNDED)
        assertThat(order.consumeToken).isNull()
        verify(google, times(1)).consume(PACKAGE, "if_5000", "token-voided-pending")
        verify(google, times(1)).getProductPurchase(PACKAGE, "if_5000", "token-voided-pending")
    }

    // --- 제공자 공통 ---

    @Test fun `Google Play 주문은 본인 조회에서 COMPLETED이고 회수 뒤 REFUNDED이며 이용내역은 EARN과 EXPIRE다`() {
        val user = user()
        stub(user, "token-history")
        val orderId = purchase(user, "token-history")["orderId"]
        client.get().uri("/api/v1/users/me/credits/orders/$orderId").header("Authorization", bearer(user)).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.status").isEqualTo("COMPLETED").jsonPath("$.totalCredits").isEqualTo(5000)
            .jsonPath("$.completedAt").isNotEmpty
        client.get().uri("/api/v1/users/me/credits/orders/$orderId").header("Authorization", bearer(user())).exchange()
            .expectStatus().isNotFound

        voided("token-history")
        reconciler.run()

        client.get().uri("/api/v1/users/me/credits/orders/$orderId").header("Authorization", bearer(user)).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.status").isEqualTo("REFUNDED")
        client.get().uri("/api/v1/users/me/credits/transactions").header("Authorization", bearer(user)).exchange()
            .expectStatus().isOk.expectBody()
            .jsonPath("$.items[?(@.reason == 'PURCHASE')].type").isEqualTo(listOf("EARN"))
            .jsonPath("$.items[?(@.reason == 'PURCHASE_REVERSAL')].type").isEqualTo(listOf("EXPIRE"))
    }

    // --- 도우미 ---

    private fun user(status: UserStatus = UserStatus.ACTIVE) = users.save(User(nickname = "구매 회원", status = status))

    /** 테스트 공용 설정의 테스트 구매 허용 목록에 있는 회원([IntegrationTest.GOOGLE_PLAY_TEST_ACCOUNT]). */
    private fun tester() = users.save(User(nickname = "테스트 회원", publicId = UUID.fromString(IntegrationTest.GOOGLE_PLAY_TEST_ACCOUNT)))

    private fun bearer(user: User) = "Bearer ${jwt.issueAccessToken(user.publicId)}"

    private fun purchased(
        account: String?, state: Int = 0, productId: String? = "if_5000", quantity: Int? = 1,
        purchaseType: Int? = null, consumptionState: Int? = 0, regionCode: String? = null,
    ) = GooglePlayProductPurchase(
        purchaseState = state, consumptionState = consumptionState, productId = productId, quantity = quantity,
        purchaseType = purchaseType, obfuscatedExternalAccountId = account, regionCode = regionCode,
    )

    private fun stub(user: User, token: String, result: GooglePlayProductPurchase = purchased(googlePlayAccountId(user.publicId))) {
        `when`(google.getProductPurchase(PACKAGE, "if_5000", token)).thenReturn(result)
    }

    private fun voided(token: String) {
        `when`(google.listVoidedPurchases(eqv(PACKAGE), anyLong())).thenReturn(listOf(GooglePlayVoidedPurchase(token, null)))
    }

    private fun purchase(user: User, token: String, productId: String = "if_5000", headers: Map<String, String> = emptyMap()): Map<String, Any?> =
        client.post().uri(PATH).header("Authorization", bearer(user)).headers { h -> headers.forEach(h::add) }
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("productId" to productId, "purchaseToken" to token))
            .exchange().expectStatus().isOk.expectBody(Map::class.java).returnResult().responseBody!!
            .let { @Suppress("UNCHECKED_CAST") (it as Map<String, Any?>) }

    private fun reject(user: User, token: String, productId: String = "if_5000") {
        client.post().uri(PATH).header("Authorization", bearer(user)).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("productId" to productId, "purchaseToken" to token))
            .exchange().expectStatus().isBadRequest.expectBody()
            .jsonPath("$.code").isEqualTo("BAD_REQUEST")
            .jsonPath("$.message").value<String> { assertThat(it).doesNotContain(token) }
    }

    private fun reconciledLogs() = mockingDetails(structuredLogger).invocations
        .count { it.method.name == "event" && it.arguments[0] == "google_play_voided_reconciled" }

    /** Mockito eq는 객체에 null을 돌려줘 Kotlin non-null 인자에서 NPE가 난다. 매처를 등록한 뒤 값을 그대로 넘긴다. */
    private fun <T> eqv(value: T): T = eq(value) ?: value

    private fun metric(name: String, result: String) =
        meters.find("manyak.payment.googleplay.$name").tag("result", result).counter()?.count() ?: 0.0
}

/** 서비스 계정 키와 패키지 이름이 비어 있는 환경(6-1). */
class GooglePlayUnconfiguredIntegrationTests : AlternateConfigIntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var jwt: JwtTokenProvider
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var orders: CreditOrderRepository
    @Autowired private lateinit var google: GooglePlayClient
    @Autowired private lateinit var reconciler: GooglePlayVoidedPurchaseReconciler

    @Test fun `미설정이면 구매 적립은 조회 없이 Sentry에 보내지 않는 503이고 무효 구매 대사는 조회하지 않는다`() {
        cleaner.cleanAll()
        val user = users.save(User(nickname = "구매 회원"))
        val captured = sentryEvents {
            client.post().uri(PATH).header("Authorization", "Bearer ${jwt.issueAccessToken(user.publicId)}")
                .contentType(MediaType.APPLICATION_JSON).body(mapOf("productId" to "if_5000", "purchaseToken" to "token"))
                .exchange().expectStatus().isEqualTo(503).expectBody().jsonPath("$.code").isEqualTo("SERVICE_UNAVAILABLE")
                .jsonPath("$.message").isEqualTo("Google Play 결제가 설정되지 않았습니다.")
        }
        // 미설정 503은 예상한 응답이라 Sentry로 보내지 않는다(5-4-7은 500과 Google Play 502만 수집).
        assertThat(captured).isEmpty()

        reconciler.run()

        assertThat(orders.count()).isZero()
        verifyNoInteractions(google)
    }
}

/** 상품 설정의 앱 가격(2-4, 결정 24). */
class CreditProductAppPriceTests : IntegrationTest() {
    @Autowired private lateinit var properties: GroblePaymentProperties

    @Test fun `설정의 앱 가격은 웹 가격의 1점4배를 100원 단위로 반올림한 6종 값이고 if_100000만 App Store 가격 단계의 123000원이다`() {
        assertThat(properties.products.map { it.appPriceKrw }).containsExactly(2800L, 6700L, 13200L, 38500L, 63000L, 123000L)
        for (product in properties.products.filter { it.id != "if_100000" }) {
            assertThat(product.appPriceKrw).isEqualTo(Math.round(product.webPriceKrw * 1.4 / 100) * 100)
        }
    }
}

/** 블록 실행 중 Sentry로 보낸 이벤트. 전송은 beforeSend에서 막는다. App Store 결제 테스트도 쓴다. */
internal fun sentryEvents(block: () -> Unit): List<SentryEvent> {
    val captured = CopyOnWriteArrayList<SentryEvent>()
    Sentry.init { options ->
        options.dsn = "http://test@localhost/1"
        options.beforeSend = SentryOptions.BeforeSendCallback { event, _ -> captured.add(event); null }
    }
    try { block() } finally { Sentry.close() }
    return captured
}

/** 앱 구매 적립 요청의 헤더. 국가는 국가 DB의 테스트 주소로 정한다. */
private val APP_HEADERS = mapOf(
    "X-Manyak-Platform" to "android", "X-Manyak-App-Version" to "1.9.2", "Accept-Language" to "ko-KR,en;q=0.8",
    "X-Forwarded-For" to OpsSlackCaptureConfig.TEST_ADDRESS,
)
