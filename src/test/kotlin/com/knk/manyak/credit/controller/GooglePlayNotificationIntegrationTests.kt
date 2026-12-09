package com.knk.manyak.credit.controller

import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.credit.google.GooglePlayProductPurchase
import com.knk.manyak.credit.google.GooglePlayUnavailableException
import com.knk.manyak.credit.service.googlePlayAccountId
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.credit.config.GroblePaymentProperties
import com.knk.manyak.credit.dto.CreditOrderStatus
import com.knk.manyak.credit.dto.CreditReason
import com.knk.manyak.credit.google.GooglePlayClient
import com.knk.manyak.credit.google.GooglePlayRtdnTestKeys
import com.knk.manyak.credit.google.GooglePlayVoidedPurchase
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.credit.repository.CreditTransactionRepository
import com.knk.manyak.credit.service.CreditWalletService
import com.knk.manyak.credit.service.GooglePlayOrderTransactions
import com.knk.manyak.credit.service.GooglePlayVoidedPurchaseReconciler
import com.knk.manyak.credit.service.purchaseTokenHash
import com.knk.manyak.support.AlternateConfigIntegrationTest
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import com.nimbusds.jose.JWSAlgorithm
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import java.time.Instant
import java.util.Base64

private const val PATH = "/api/v1/webhooks/google-play"
private const val PACKAGE = IntegrationTest.GOOGLE_PLAY_PACKAGE_NAME

/** PAYMENT 5-5-10 Google Play 실시간 알림 행(4-1-22, 4-2-14). */
@ExtendWith(OutputCaptureExtension::class)
class GooglePlayNotificationIntegrationTests : IntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var orders: CreditOrderRepository
    @Autowired private lateinit var transactions: CreditTransactionRepository
    @Autowired private lateinit var walletService: CreditWalletService
    @Autowired private lateinit var orderTransactions: GooglePlayOrderTransactions
    @Autowired private lateinit var products: GroblePaymentProperties
    @Autowired private lateinit var analytics: PaymentAnalyticsCapture
    @Autowired private lateinit var meters: MeterRegistry
    @Autowired private lateinit var google: GooglePlayClient
    @Autowired private lateinit var reconciler: GooglePlayVoidedPurchaseReconciler
    @Autowired private lateinit var jwt: JwtTokenProvider
    @LocalServerPort private var port: Int = 0

    @Autowired private lateinit var slack: com.knk.manyak.support.SlackCapture

    @BeforeEach fun clean() { cleaner.cleanAll(); analytics.events.clear(); slack.reset() }

    @Test fun `구매 알림으로 만든 주문은 regionCode를 국가로, 플랫폼 Android, 나머지 칸 -로 결제 알림을 한 번 보낸다`() {
        val user = user()
        stubPurchase("token-slack", purchased(googlePlayAccountId(user.publicId), regionCode = "JP"))

        send(purchasedNotification("token-slack")).expectStatus().isOk
        send(purchasedNotification("token-slack")).expectStatus().isOk

        val order = orders.findAll().single()
        assertThat(order.requestPlatform).isNull()
        assertThat(slack.await("payment").single()).isEqualTo("*💳 결제 ₩6,700 이프 4,800 +200 보너스*\n구매 회원, Android, JP")
        assertThat(slack.quietly("payment")).hasSize(1)
    }

    @Test fun `일회성 상품 전체 환불 알림은 완료 주문을 회수하고 환불 이벤트를 한 번 발행한다`() {
        val user = user()
        completed(user, "token-rtdn")
        val before = metric("reversed")

        send(voided("token-rtdn")).expectStatus().isOk.expectBody().isEmpty

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.REFUNDED)
        assertThat(order.consumeToken).isNull()
        assertThat(reversals()).containsExactly(-5000L)
        assertThat(walletService.balanceOf(user.id)).isZero()
        val event = analytics.ofType("payment_refund").single()
        assertThat(event.userId).isEqualTo(user.publicId.toString())
        assertThat(event.eventProperties).containsEntry("provider", "GOOGLE_PLAY")
        assertThat(metric("reversed") - before).isEqualTo(1.0)
    }

    @Test fun `발급자는 스킴 없는 accounts google com도 통과한다`() {
        completed(user(), "token-bare-issuer")

        send(voided("token-bare-issuer"), GooglePlayRtdnTestKeys.token(issuer = "accounts.google.com")).expectStatus().isOk

        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.REFUNDED)
    }

    @Test fun `같은 알림의 재전송과 알림 뒤 무효 구매 대사는 한 번만 회수한다`() {
        completed(user(), "token-resend")
        completed(user(), "token-then-reconcile")

        send(voided("token-resend")).expectStatus().isOk
        send(voided("token-resend")).expectStatus().isOk
        send(voided("token-then-reconcile")).expectStatus().isOk
        `when`(google.listVoidedPurchases(eq(PACKAGE) ?: PACKAGE, anyLong()))
            .thenReturn(listOf(GooglePlayVoidedPurchase("token-then-reconcile", null)))
        reconciler.run()

        assertThat(orders.findAll().map { it.status }).containsOnly(CreditOrderStatus.REFUNDED)
        assertThat(reversals()).hasSize(2)
        assertThat(analytics.ofType("payment_refund")).hasSize(2)
    }

    @Test fun `회수 대상이 아니거나 풀 수 없는 알림은 200이고 회수하지 않는다`() {
        completed(user(), "token-kept")
        val ignored = metric("ignored")
        val skipped = metric("skipped")
        val notifications = listOf(
            voided("token-kept", packageName = "app.other"),
            notification("subscriptionNotification" to mapOf("purchaseToken" to "token-kept", "notificationType" to 3)),
            notification("oneTimeProductNotification" to mapOf("purchaseToken" to "token-kept", "notificationType" to 2)),
            voided("token-kept", productType = 1),
            voided("token-kept", refundType = 2),
        )

        for (data in notifications) send(data).expectStatus().isOk.expectBody().isEmpty
        send(voided("token-unknown")).expectStatus().isOk
        sendBody("""{"message":{"data":"!!!not-base64","messageId":"1"}}""").expectStatus().isOk
        sendBody("""{"message":{"data":"${encode("not-json")}","messageId":"2"}}""").expectStatus().isOk

        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(reversals()).isEmpty()
        assertThat(metric("ignored") - ignored).isEqualTo(7.0)
        assertThat(metric("skipped") - skipped).isEqualTo(1.0)
    }

    @Test fun `시험 알림은 200이고 메시지 ID를 담은 INFO 한 줄과 지표 test를 남긴다`(output: CapturedOutput) {
        val before = metric("test")

        send(notification("testNotification" to mapOf("version" to "1.0")), messageId = "rtdn-test-42").expectStatus().isOk

        assertThat(metric("test") - before).isEqualTo(1.0)
        assertThat(output.all.lines().filter { "Google Play 시험 알림" in it })
            .singleElement().satisfies({ assertThat(it).contains("INFO").contains("rtdn-test-42") })
    }

    @Test fun `토큰이 없거나 검증에 실패하면 본문을 해석하지 않고 Sentry 없이 401이다`() {
        completed(user(), "token-auth")
        val tokens = listOf(
            GooglePlayRtdnTestKeys.token(signingKey = GooglePlayRtdnTestKeys.otherKey),
            GooglePlayRtdnTestKeys.token(algorithm = JWSAlgorithm.RS384),
            GooglePlayRtdnTestKeys.token(issuer = "https://evil.example.com"),
            GooglePlayRtdnTestKeys.token(audience = "https://other.manyak.app/api/v1/webhooks/google-play"),
            GooglePlayRtdnTestKeys.token(email = "other@manyak-test.iam.gserviceaccount.com"),
            GooglePlayRtdnTestKeys.token(emailVerified = false),
            GooglePlayRtdnTestKeys.token(expiresAt = Instant.now().minusSeconds(600)),
        )
        val before = metric("invalid")

        val captured = sentryEvents {
            // 본문을 먼저 읽으면 400이 될 본문이다. 401이면 검증 전에 본문을 해석하지 않은 것이다.
            client.post().uri(PATH).contentType(MediaType.APPLICATION_JSON).body("not-json")
                .exchange().expectStatus().isUnauthorized.expectBody().jsonPath("$.code").isEqualTo("UNAUTHORIZED")
                .jsonPath("$.message").isEqualTo("Google Play 알림 검증 실패")
            for (token in tokens) {
                client.post().uri(PATH).header("Authorization", "Bearer $token").contentType(MediaType.APPLICATION_JSON)
                    .body("not-json").exchange().expectStatus().isUnauthorized
            }
            send(voided("token-auth"), GooglePlayRtdnTestKeys.token(signingKey = GooglePlayRtdnTestKeys.otherKey))
                .expectStatus().isUnauthorized
        }

        assertThat(captured).isEmpty()
        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(metric("invalid") - before).isEqualTo(9.0)
    }

    @Test fun `본문이 64 KiB를 넘거나 JSON 객체가 아니거나 message data가 없거나 문자열이 아니면 400이다`() {
        completed(user(), "token-oversized")
        val oversized = """{"message":{"data":"${encode(notificationJson(voidedPayload("token-oversized")))}"}}""" +
            " ".repeat(WEBHOOK_BODY_LIMIT)

        sendBody(oversized).expectStatus().isBadRequest.expectBody().jsonPath("$.code").isEqualTo("BAD_REQUEST")
        assertThat(postChunked(port, PATH, oversized, mapOf("Authorization" to "Bearer ${GooglePlayRtdnTestKeys.token()}"))).isEqualTo(400)
        for (body in listOf("not-json", "[]", "\"text\"", "{}", """{"message":{}}""", """{"message":{"data":1}}""", """{"message":"x"}""")) {
            sendBody(body).expectStatus().isBadRequest
        }

        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.COMPLETED)
    }

    @Test fun `알림은 접근 토큰 검증을 거치지 않고 OIDC 토큰으로만 인증한다`() {
        completed(user(), "token-no-access")

        send(voided("token-no-access")).expectStatus().isOk

        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.REFUNDED)
    }

    @Test fun `검증 뒤 회수 중 서버 오류는 500이고 Sentry에 한 건 보낸다`() {
        completed(user(), "token-error")
        doThrow(IllegalStateException("저장 실패")).`when`(walletService).reverseLot(anyLong(), anyLong(), anyString(), anyLong())

        val captured = sentryEvents {
            send(voided("token-error")).expectStatus().isEqualTo(500).expectBody().jsonPath("$.code").isEqualTo("INTERNAL_SERVER_ERROR")
        }

        assertThat(captured).hasSize(1)
        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.COMPLETED)
    }

    // --- 구매 알림 ---

    @Test fun `주문 없는 토큰의 구매 알림은 계정 식별값의 회원에게 적립하고 커밋 뒤 한 번 소비하며 구매 이벤트를 발행한다`() {
        val user = user()
        stubPurchase("token-notified", purchased(googlePlayAccountId(user.publicId)))
        val before = metric("completed")

        send(purchasedNotification("token-notified")).expectStatus().isOk.expectBody().isEmpty

        val order = orders.findAll().single()
        assertThat(order.userId).isEqualTo(user.id)
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.providerRef).isEqualTo(purchaseTokenHash("token-notified"))
        assertThat(order.consumeToken).isNull()
        assertThat(walletService.balanceOf(user.id)).isEqualTo(5000)
        verify(google, times(1)).consume(PACKAGE, "if_5000", "token-notified")
        assertThat(analytics.ofType("payment_purchase").single().userId).isEqualTo(user.publicId.toString())
        assertThat(metric("completed") - before).isEqualTo(1.0)
    }

    @Test fun `구매 알림과 앱 요청은 어느 쪽이 먼저 와도 주문 1건과 적립 1회이고 나중 알림은 duplicate다`() {
        val user = user()
        stubPurchase("token-notify-first", purchased(googlePlayAccountId(user.publicId)))
        stubPurchase("token-app-first", purchased(googlePlayAccountId(user.publicId)))
        val duplicate = metric("duplicate")

        send(purchasedNotification("token-notify-first")).expectStatus().isOk
        val appOrder = appPurchase(user, "token-notify-first")
        appPurchase(user, "token-app-first")
        send(purchasedNotification("token-app-first")).expectStatus().isOk

        assertThat(orders.findAll()).hasSize(2)
        assertThat(appOrder["orderId"]).isEqualTo(orders.findByProviderRef(purchaseTokenHash("token-notify-first"))!!.publicId.toString())
        assertThat(ledger(CreditReason.PURCHASE)).hasSize(2)
        assertThat(walletService.balanceOf(user.id)).isEqualTo(10000)
        assertThat(metric("duplicate") - duplicate).isEqualTo(1.0)
    }

    @Test fun `구매 알림과 앱 요청이 동시에 처리돼도 주문 1건과 적립 1회이고 앱은 같은 주문으로 200이다`() {
        val user = user()
        val barrier = CyclicBarrier(2)
        `when`(google.getProductPurchase(PACKAGE, "if_5000", "token-race")).thenAnswer {
            barrier.await(10, TimeUnit.SECONDS)
            purchased(googlePlayAccountId(user.publicId))
        }
        val pool = Executors.newFixedThreadPool(2)
        val app = try {
            val notified = pool.submit { send(purchasedNotification("token-race")).expectStatus().isOk }
            val requested = pool.submit<Map<String, Any?>> { appPurchase(user, "token-race") }
            notified.get(30, TimeUnit.SECONDS)
            requested.get(30, TimeUnit.SECONDS)
        } finally { pool.shutdownNow() }

        val order = orders.findAll().single()
        assertThat(app["orderId"]).isEqualTo(order.publicId.toString())
        assertThat(ledger(CreditReason.PURCHASE)).hasSize(1)
        assertThat(walletService.balanceOf(user.id)).isEqualTo(5000)
    }

    @Test fun `취소 알림, 설정에 없는 상품, 결제 대기, 계정 식별값 없음, 회원 없음, 탈퇴 회원의 구매 알림은 200이고 주문이 없다`() {
        val user = user()
        val deleted = users.save(User(nickname = "탈퇴 회원", status = UserStatus.DELETED))
        val account = googlePlayAccountId(user.publicId)
        stubPurchase("token-pending", purchased(account, state = 2))
        stubPurchase("token-no-account", purchased(null))
        stubPurchase("token-no-member", purchased(googlePlayAccountId(UUID.randomUUID())))
        stubPurchase("token-deleted", purchased(googlePlayAccountId(deleted.publicId)))
        val before = metric("ignored")

        send(purchasedNotification("token-cancel", notificationType = 2)).expectStatus().isOk
        send(purchasedNotification("token-unknown-sku", sku = "if_unknown")).expectStatus().isOk
        for (token in listOf("token-pending", "token-no-account", "token-no-member", "token-deleted")) {
            send(purchasedNotification(token)).expectStatus().isOk.expectBody().isEmpty
        }

        assertThat(orders.count()).isZero()
        assertThat(metric("ignored") - before).isEqualTo(6.0)
    }

    @Test fun `허용 목록 회원의 테스트 구매 알림은 표식의 주문으로 적립하고 소비하며 구매 이벤트가 없고 목록 밖 회원의 테스트 구매 알림은 무시한다`() {
        val tester = users.save(User(nickname = "테스트 회원", publicId = UUID.fromString(IntegrationTest.GOOGLE_PLAY_TEST_ACCOUNT)))
        val outsider = user()
        stubPurchase("token-test-notified", purchased(googlePlayAccountId(tester.publicId), purchaseType = 0))
        stubPurchase("token-test-outsider", purchased(googlePlayAccountId(outsider.publicId), purchaseType = 0))
        val ignored = metric("ignored")

        send(purchasedNotification("token-test-notified")).expectStatus().isOk
        send(purchasedNotification("token-test-outsider")).expectStatus().isOk

        val order = orders.findAll().single()
        assertThat(order.userId).isEqualTo(tester.id)
        assertThat(order.sandbox).isTrue()
        assertThat(order.consumeToken).isNull()
        assertThat(walletService.balanceOf(tester.id)).isEqualTo(5000)
        assertThat(walletService.balanceOf(outsider.id)).isZero()
        verify(google, times(1)).consume(PACKAGE, "if_5000", "token-test-notified")
        assertThat(analytics.ofType("payment_purchase")).isEmpty()
        assertThat(metric("ignored") - ignored).isEqualTo(1.0)
    }

    @Test fun `구매 알림은 정지 회원에게도 적립한다`() {
        val suspended = users.save(User(nickname = "정지 회원", status = UserStatus.SUSPENDED))
        stubPurchase("token-suspended", purchased(googlePlayAccountId(suspended.publicId)))

        send(purchasedNotification("token-suspended")).expectStatus().isOk

        assertThat(orders.findAll().single().userId).isEqualTo(suspended.id)
        assertThat(walletService.balanceOf(suspended.id)).isEqualTo(5000)
    }

    @Test fun `구매 알림의 주문 생성이 중복 주문 없이 무결성 위반으로 실패하면 duplicate로 끝내지 않고 Sentry에 한 건 보내는 500이다`() {
        val user = user()
        stubPurchase("token-integrity", purchased(googlePlayAccountId(user.publicId)))
        doThrow(DataIntegrityViolationException("다른 제약 위반")).`when`(orders).saveAndFlush(any())
        val duplicate = metric("duplicate")

        val captured = sentryEvents {
            send(purchasedNotification("token-integrity")).expectStatus().isEqualTo(500)
                .expectBody().jsonPath("$.code").isEqualTo("INTERNAL_SERVER_ERROR")
        }

        assertThat(captured).hasSize(1)
        assertThat(orders.count()).isZero()
        assertThat(metric("duplicate") - duplicate).isZero()
    }

    @Test fun `구매 알림의 구매 조회 호출이 실패하면 주문 없이 Sentry에 한 건 보내는 500이다`() {
        `when`(google.getProductPurchase(PACKAGE, "if_5000", "token-unavailable")).thenThrow(GooglePlayUnavailableException())

        val captured = sentryEvents {
            send(purchasedNotification("token-unavailable")).expectStatus().isEqualTo(500)
                .expectBody().jsonPath("$.code").isEqualTo("INTERNAL_SERVER_ERROR")
        }

        assertThat(captured).hasSize(1)
        assertThat(orders.count()).isZero()
    }

    // --- 도우미 ---

    private fun user() = users.save(User(nickname = "구매 회원"))

    private fun completed(user: User, token: String) {
        orderTransactions.complete(user.id, products.products.single { it.id == "if_5000" }, purchaseTokenHash(token), token)
    }

    private fun send(data: String, token: String = GooglePlayRtdnTestKeys.token(), messageId: String = "136969346945") =
        sendBody("""{"message":{"data":"$data","messageId":"$messageId"},"subscription":"projects/p/subscriptions/s"}""", token)

    private fun sendBody(body: String, token: String = GooglePlayRtdnTestKeys.token()) =
        client.post().uri(PATH).header("Authorization", "Bearer $token").contentType(MediaType.APPLICATION_JSON).body(body).exchange()

    private fun stubPurchase(token: String, purchase: GooglePlayProductPurchase) {
        `when`(google.getProductPurchase(PACKAGE, "if_5000", token)).thenReturn(purchase)
    }

    private fun purchased(account: String?, state: Int = 0, regionCode: String? = null, purchaseType: Int? = null) = GooglePlayProductPurchase(
        purchaseState = state, consumptionState = 0, productId = "if_5000", quantity = 1, purchaseType = purchaseType,
        obfuscatedExternalAccountId = account, regionCode = regionCode,
    )

    private fun appPurchase(user: User, token: String): Map<String, Any?> =
        client.post().uri("/api/v1/users/me/credits/purchases/google-play").header("Authorization", "Bearer ${jwt.issueAccessToken(user.publicId)}")
            .contentType(MediaType.APPLICATION_JSON).body(mapOf("productId" to "if_5000", "purchaseToken" to token))
            .exchange().expectStatus().isOk.expectBody(Map::class.java).returnResult().responseBody!!
            .let { @Suppress("UNCHECKED_CAST") (it as Map<String, Any?>) }

    private fun ledger(reason: CreditReason) = transactions.findAll().filter { it.reason == reason }.map { it.amount }

    private fun reversals() = transactions.findAll().filter { it.reason == CreditReason.PURCHASE_REVERSAL }.map { it.amount }

    private fun metric(result: String) =
        meters.find("manyak.payment.googleplay.notification").tag("result", result).counter()?.count() ?: 0.0
}

/** Google Play 결제와 실시간 알림 설정이 비어 있는 환경(6-3). */
class GooglePlayNotificationUnconfiguredIntegrationTests : AlternateConfigIntegrationTest() {
    @Autowired private lateinit var client: RestTestClient

    @Test fun `미설정이면 토큰을 보지 않고 Sentry에 한 건 보내는 503이다`() {
        val captured = sentryEvents {
            client.post().uri(PATH).header("Authorization", "Bearer ${GooglePlayRtdnTestKeys.token()}")
                .contentType(MediaType.APPLICATION_JSON).body("""{"message":{"data":"${voided("token")}"}}""")
                .exchange().expectStatus().isEqualTo(503).expectBody().jsonPath("$.code").isEqualTo("SERVICE_UNAVAILABLE")
            client.post().uri(PATH).contentType(MediaType.APPLICATION_JSON).body("{}").exchange().expectStatus().isEqualTo(503)
        }

        assertThat(captured).hasSize(2)
    }
}

private fun encode(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray())

private fun voidedPayload(token: String, productType: Int = 2, refundType: Int = 1) =
    "voidedPurchaseNotification" to mapOf(
        "purchaseToken" to token, "orderId" to "GPA.0000-0000-0000-00000", "productType" to productType, "refundType" to refundType,
    )

private fun notificationJson(payload: Pair<String, Any>, packageName: String = PACKAGE): String =
    tools.jackson.databind.json.JsonMapper().writeValueAsString(
        mapOf("version" to "1.0", "packageName" to packageName, "eventTimeMillis" to "1796600000000", payload.first to payload.second),
    )

/** 알림(DeveloperNotification) JSON의 base64. */
private fun notification(payload: Pair<String, Any>, packageName: String = PACKAGE) = encode(notificationJson(payload, packageName))

private fun purchasedNotification(token: String, notificationType: Int = 1, sku: String = "if_5000") = notification(
    "oneTimeProductNotification" to mapOf("version" to "1.0", "notificationType" to notificationType, "purchaseToken" to token, "sku" to sku),
)

private fun voided(token: String, productType: Int = 2, refundType: Int = 1, packageName: String = PACKAGE) =
    notification(voidedPayload(token, productType, refundType), packageName)
