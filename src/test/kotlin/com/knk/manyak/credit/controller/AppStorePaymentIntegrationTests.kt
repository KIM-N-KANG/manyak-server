package com.knk.manyak.credit.controller

import com.knk.manyak.support.OpsSlackCaptureConfig
import com.knk.manyak.support.SlackCapture
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.jwt.JwtTokenProvider
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.credit.appstore.AppStoreRevocationUncheckedException
import com.knk.manyak.credit.appstore.AppStoreSignatureVerifier
import com.knk.manyak.credit.appstore.AppStoreTestPki
import com.knk.manyak.credit.appstore.AppStoreTestPki.Chain
import com.knk.manyak.credit.config.GroblePaymentProperties
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.dto.CreditOrderStatus
import com.knk.manyak.credit.dto.CreditReason
import com.knk.manyak.credit.entity.CreditOrder
import com.knk.manyak.credit.repository.CreditLotRepository
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.credit.repository.CreditTransactionRepository
import com.knk.manyak.credit.service.AppStoreOrderTransactions
import com.knk.manyak.credit.service.CreditDeduction
import com.knk.manyak.credit.service.CreditWalletService
import com.knk.manyak.support.AlternateConfigIntegrationTest
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mockingDetails
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val PURCHASE_PATH = "/api/v1/users/me/credits/purchases/app-store"
private const val NOTIFICATION_PATH = "/api/v1/webhooks/app-store"
private const val BUNDLE = IntegrationTest.APP_STORE_BUNDLE_ID
private val transactionIds = AtomicLong(2_000_000_100_000_000)
/** 앱 구매 적립 요청의 헤더. 국가는 국가 DB의 테스트 주소로 정한다. */
private val IOS_HEADERS = mapOf(
    "X-Manyak-Platform" to "ios", "X-Manyak-App-Version" to "1.2.0", "Accept-Language" to "ja-JP",
    "X-Forwarded-For" to OpsSlackCaptureConfig.TEST_ADDRESS,
)

/** PAYMENT 5-5-10의 App Store 행. 거래와 알림은 테스트 루트의 사슬로 직접 서명한다(5-5-1). */
@ExtendWith(OutputCaptureExtension::class)
class AppStorePaymentIntegrationTests : IntegrationTest() {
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
    @Autowired private lateinit var verifier: AppStoreSignatureVerifier
    @Autowired private lateinit var orderTransactions: AppStoreOrderTransactions
    @Autowired private lateinit var paymentProducts: GroblePaymentProperties
    @LocalServerPort private var port = 0

    @Autowired private lateinit var slack: SlackCapture

    @BeforeEach fun clean() { cleaner.cleanAll(); analytics.events.clear(); slack.reset() }

    // --- Slack 알림(PAYMENT 5-5-11) ---

    @Test fun `구매 적립은 요청 값을 저장하고 storefront를 결제 국가로 한 결제 알림을 한 번 보내며 재요청은 보내지 않는다`() {
        val user = user()
        val signed = sign(transaction(user) + ("storefront" to "KOR"))

        purchase(user, signed, IOS_HEADERS)
        purchase(user, signed, IOS_HEADERS)

        val order = orders.findAll().single()
        assertThat(listOf(order.requestPlatform, order.requestCountry, order.requestLanguage, order.requestAppVersion))
            .containsExactly("ios", OpsSlackCaptureConfig.TEST_COUNTRY, "ja", "1.2.0")
        assertThat(slack.await("payment").single()).isEqualTo(
            "💳 결제\n구매 회원 | 4,800 이프 +200 보너스 | ₩6,700\n" +
                "iOS | KR | ja | 1.2.0 | <https://admin.test/payments/${order.publicId}|관리자에서 보기>",
        )
        assertThat(slack.quietly("payment")).hasSize(1)
    }

    @Test fun `허용 회원의 Sandbox 거래는 테스트 결제로 알린다`() {
        val reviewer = sandboxReviewer()

        purchase(reviewer, sign(sandbox(reviewer)), IOS_HEADERS)

        assertThat(slack.await("payment").single().lines().first()).isEqualTo("🧪 결제(테스트)")
    }

    @Test fun `구매 알림이 먼저 만든 주문은 요청 값이 없어 iOS와 나머지 칸 -로 알리고 뒤이은 앱 요청은 보내지 않는다`() {
        val user = user()
        val tx = transaction(user)

        notify(notification("ONE_TIME_CHARGE", tx))
        purchase(user, sign(tx), IOS_HEADERS)

        val order = orders.findAll().single()
        assertThat(order.requestPlatform).isNull()
        assertThat(slack.await("payment").single().lines().last())
            .isEqualTo("iOS | - | - | - | <https://admin.test/payments/${order.publicId}|관리자에서 보기>")
        assertThat(slack.quietly("payment")).hasSize(1)
    }

    @Test fun `환불과 환불 번복 알림은 회수와 재적립 수량, 저장한 요청 값으로 한 번씩 보내고 재전송은 보내지 않는다`() {
        val user = user()
        val tx = transaction(user) + ("storefront" to "JPN")
        purchase(user, sign(tx), IOS_HEADERS)
        consume(user, 1200)
        val refundedAt = Instant.now()
        val refund = notification("REFUND", tx + ("revocationDate" to refundedAt.toEpochMilli()))
        val reversal = notification("REFUND_REVERSED", tx, signedAt = refundedAt.plusSeconds(60))

        notify(refund)
        notify(refund)
        notify(reversal)
        notify(reversal)

        val link = "<https://admin.test/payments/${orders.findAll().single().publicId}|관리자에서 보기>"
        val texts = slack.await("payment", 3)
        assertThat(slack.quietly("payment")).hasSize(3)
        assertThat(texts[1]).isEqualTo("↩️ 환불\n구매 회원 | 3,800 이프 회수 (부족 1,200) | ₩6,700\niOS | JP | ja | 1.2.0 | $link")
        assertThat(texts[2]).isEqualTo("🔁 환불 번복\n구매 회원 | 3,800 이프 재적립 | ₩6,700\niOS | JP | ja | 1.2.0 | $link")
    }

    @Test fun `주문 없는 환불은 회수가 없어 환불 알림을 보내지 않는다`() {
        val user = user()

        notify(notification("REFUND", transaction(user) + ("revocationDate" to Instant.now().toEpochMilli())))

        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.REFUNDED)
        assertThat(slack.quietly("payment")).isEmpty()
    }

    // --- 구매 적립 ---

    @Test fun `구매 적립은 거래 ID를 제공자 참조로 앱 가격의 완료 주문과 5년 구매 로트를 만든다`() {
        val user = user()
        val tx = transaction(user)
        val before = purchaseMetric("completed")

        val body = purchase(user, sign(tx))

        val order = orders.findAll().single()
        assertThat(body["orderId"]).isEqualTo(order.publicId.toString())
        assertThat(body["balance"]).isEqualTo(5000)
        assertThat(order.provider).isEqualTo(CreditOrderProvider.APP_STORE)
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.providerRef).isEqualTo(tx["transactionId"])
        assertThat(order.priceKrw).isEqualTo(6700)
        assertThat(order.creditAmount).isEqualTo(5000)
        assertThat(order.completedAt).isEqualTo(order.createdAt)
        assertThat(order.providerEventAt).isNull()
        val ledger = transactions.findAll().single()
        assertThat(order.creditTransactionId).isEqualTo(ledger.id)
        assertThat(ledger.reason).isEqualTo(CreditReason.PURCHASE)
        assertThat(ledger.idempotencyKey).isEqualTo("app-store:${tx["transactionId"]}")
        assertThat(ledger.refType).isEqualTo("CREDIT_ORDER")
        assertThat(ledger.refId).isEqualTo(order.id)
        val lot = lots.findAll().single()
        assertThat(lot.remaining).isEqualTo(5000)
        assertThat(lot.expiresAt).isEqualTo(lot.createdAt.atZone(ZoneOffset.UTC).plusYears(5).toInstant())
        assertThat(purchaseMetric("completed") - before).isEqualTo(1.0)
    }

    @Test fun `같은 거래의 본인 재요청은 같은 주문으로 응답하고 한 번만 적립한다`() {
        val user = user()
        val signed = sign(transaction(user))
        val first = purchase(user, signed)
        val duplicates = purchaseMetric("duplicate")

        val second = purchase(user, signed)

        assertThat(second["orderId"]).isEqualTo(first["orderId"])
        assertThat(second["balance"]).isEqualTo(5000)
        assertThat(transactions.count()).isEqualTo(1)
        assertThat(purchaseMetric("duplicate") - duplicates).isEqualTo(1.0)
    }

    @Test fun `이미 주문된 거래를 다른 회원이 보내면 400이고 적립하지 않는다`() {
        val owner = user()
        val tx = transaction(owner)
        purchase(owner, sign(tx))
        val other = user()

        reject(other, sign(tx + ("appAccountToken" to other.publicId.toString())))

        assertThat(orders.count()).isEqualTo(1)
        assertThat(transactions.count()).isEqualTo(1)
    }

    @Test fun `다른 루트의 사슬, 내용이 바뀐 문자열, JWS 형식이 아닌 문자열은 400이고 응답에 거래를 싣지 않는다`() {
        val user = user()
        val tx = transaction(user)
        val (header, _, signature) = sign(tx).split(".")
        val tampered = "$header.${sign(tx + ("productId" to "if_100000")).split(".")[1]}.$signature"
        val before = purchaseMetric("rejected")

        for (signed in listOf(AppStoreTestPki.sign(tx, Chain.OTHER_ROOT), tampered, "not-a-jws")) reject(user, signed)

        assertThat(orders.count()).isZero()
        assertThat(purchaseMetric("rejected") - before).isEqualTo(3.0)
    }

    @Test fun `ES256이 아닌 알고리즘, 3개가 아닌 사슬, 서명 시각에 만료된 말단, App Store 확장이 없는 말단은 400이다`() {
        val user = user()
        val tx = transaction(user)
        val rejected = listOf(
            AppStoreTestPki.signWithAlgorithm("none", tx),
            AppStoreTestPki.signWithAlgorithm("HS256", tx),
            AppStoreTestPki.sign(tx, certificates = 2),
            AppStoreTestPki.sign(tx, Chain.EXPIRED_LEAF),
            AppStoreTestPki.sign(tx, Chain.NO_EXTENSION),
        )

        for (signed in rejected) reject(user, signed)

        assertThat(orders.count()).isZero()
    }

    @Test fun `계정 토큰이 다른 회원의 값이거나 없으면 400이다`(output: CapturedOutput) {
        val user = user()

        reject(user, sign(transaction(user) + ("appAccountToken" to user().publicId.toString())))
        reject(user, sign(transaction(null)))

        assertThat(orders.count()).isZero()
        assertThat(output).contains("앱 구매 거절: provider=APP_STORE, reason=ACCOUNT")
    }

    @Test fun `다른 번들, 설정에 없는 상품, 소모성이 아닌 종류, 수량 2, 취소된 거래는 400이다`() {
        val user = user()
        val rejected = listOf(
            "bundleId" to "app.other.ios",
            "productId" to "if_unknown",
            "type" to "Non-Consumable",
            "quantity" to 2,
            "revocationDate" to Instant.now().toEpochMilli(),
        )

        for (field in rejected) reject(user, sign(transaction(user) + field))

        assertThat(orders.count()).isZero()
        assertThat(transactions.count()).isZero()
    }

    @Test fun `운영 프로파일은 허용 목록 밖 회원의 Sandbox 거래를 거절하고 소문자 production은 허용한다`() {
        val user = user()

        reject(user, sign(transaction(user) + ("environment" to "Sandbox")))
        purchase(user, sign(transaction(user) + ("environment" to "production")))

        assertThat(orders.count()).isEqualTo(1)
    }

    // --- 운영의 Sandbox 허용 회원(심사 계정) ---

    @Test fun `허용 목록에 있는 회원 본인의 Sandbox 거래는 Sandbox 표식의 완료 주문과 구매 로트를 만들고 구매 이벤트는 없다`() {
        val reviewer = sandboxReviewer()

        val body = purchase(reviewer, sign(sandbox(reviewer)))

        val order = orders.findAll().single()
        assertThat(body["orderId"]).isEqualTo(order.publicId.toString())
        assertThat(body["balance"]).isEqualTo(5000)
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.sandbox).isTrue()
        assertThat(lots.findAll().single().remaining).isEqualTo(5000)
        assertThat(analytics.ofType("payment_purchase")).isEmpty()
    }

    @Test fun `허용 목록 밖 회원, 다른 회원 값의 계정 토큰, 허용 회원 거래를 다른 회원이 보낸 Sandbox 거래는 400이다`() {
        val reviewer = sandboxReviewer()
        val other = user()

        reject(other, sign(sandbox(other)))
        reject(reviewer, sign(sandbox(other)))
        reject(other, sign(sandbox(reviewer)))

        assertThat(orders.count()).isZero()
        assertThat(transactions.count()).isZero()
    }

    @Test fun `허용 회원의 Sandbox 거래도 서명 변조, 다른 번들, 설정에 없는 상품, 수량 2, 취소 시각이 있으면 400이다`() {
        val reviewer = sandboxReviewer()
        val tx = sandbox(reviewer)
        val (header, _, signature) = sign(tx).split(".")
        reject(reviewer, "$header.${sign(tx + ("productId" to "if_100000")).split(".")[1]}.$signature")
        for (field in listOf(
            "bundleId" to "app.other.ios",
            "productId" to "if_unknown",
            "quantity" to 2,
            "revocationDate" to Instant.now().toEpochMilli(),
        )) reject(reviewer, sign(sandbox(reviewer) + field))

        assertThat(orders.count()).isZero()
        assertThat(transactions.count()).isZero()
    }

    @Test fun `Sandbox 주문과 같은 거래 ID의 Production 환불과 환불 번복 알림은 무시하고 주문, 원장, 잔액을 그대로 둔다`(output: CapturedOutput) {
        val reviewer = sandboxReviewer()
        val tx = sandbox(reviewer)
        purchase(reviewer, sign(tx))
        val production = tx + ("environment" to "Production")
        val refundedAt = Instant.now()

        notify(notification("REFUND", production + ("revocationDate" to refundedAt.toEpochMilli())))
        notify(notification("REFUND_REVERSED", production, signedAt = refundedAt.plusSeconds(60)))

        val order = orders.findAll().single()
        assertThat(order.sandbox).isTrue()
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.providerEventAt).isNull()
        assertThat(transactions.count()).isEqualTo(1)
        assertThat(walletService.balanceOf(reviewer.id)).isEqualTo(5000)
        assertThat(output).contains("App Store 서버 알림 무시: 주문과 거래의 환경이 다릅니다.")
        assertThat(output).doesNotContain(tx["transactionId"] as String)
        // 무시한 알림은 Slack 알림도 내지 않는다. 구매 적립의 테스트 결제 알림 한 건뿐이다(KNK-2393).
        assertThat(slack.await("payment").single().lines().first()).isEqualTo("🧪 결제(테스트)")
        assertThat(slack.quietly("payment")).hasSize(1)
    }

    @Test fun `Sandbox 주문과 같은 거래 ID의 Production 소비 정보 요청은 주문과 연결하지 않고 요청만 기록한다`(output: CapturedOutput) {
        val reviewer = sandboxReviewer()
        val tx = sandbox(reviewer)
        purchase(reviewer, sign(tx))
        val uuid = UUID.randomUUID()
        val recorded = notificationMetric("consumption_request")
        val ignored = notificationMetric("ignored")

        notify(notification("CONSUMPTION_REQUEST", tx + ("environment" to "Production"), uuid = uuid))

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(walletService.balanceOf(reviewer.id)).isEqualTo(5000)
        assertThat(notificationMetric("consumption_request") - recorded).isEqualTo(1.0)
        assertThat(notificationMetric("ignored") - ignored).isZero()
        val line = output.all.lines().single { it.contains("App Store 소비 정보 요청") && it.contains(uuid.toString()) }
        assertThat(line).contains("orderId=없음").doesNotContain(order.publicId.toString()).doesNotContain(tx["transactionId"] as String)
    }

    @Test fun `허용 회원이 같은 Sandbox 거래를 다시 보내면 같은 주문으로 응답하고 한 번만 적립한다`() {
        val reviewer = sandboxReviewer()
        val signed = sign(sandbox(reviewer))

        val first = purchase(reviewer, signed)
        val second = purchase(reviewer, signed)

        assertThat(second["orderId"]).isEqualTo(first["orderId"])
        assertThat(second["balance"]).isEqualTo(5000)
        assertThat(transactions.count()).isEqualTo(1)
    }

    @Test fun `허용 회원의 Sandbox 주문과 같은 거래 ID의 Production 거래는 같은 회원이어도 400이고 기존 주문을 유지한다`() {
        val reviewer = sandboxReviewer()
        val tx = transaction(reviewer)
        val first = purchase(reviewer, sign(tx + ("environment" to "Sandbox")))

        reject(reviewer, sign(tx))

        val order = orders.findAll().single()
        assertThat(order.publicId.toString()).isEqualTo(first["orderId"])
        assertThat(order.sandbox).isTrue()
        assertThat(transactions.count()).isEqualTo(1)
        assertThat(walletService.balanceOf(reviewer.id)).isEqualTo(5000)
    }

    @Test fun `허용 회원의 Production 주문과 같은 거래 ID의 Sandbox 거래는 같은 회원이어도 400이고 기존 주문을 유지한다`() {
        val reviewer = sandboxReviewer()
        val tx = transaction(reviewer)
        val first = purchase(reviewer, sign(tx))

        reject(reviewer, sign(tx + ("environment" to "Sandbox")))

        val order = orders.findAll().single()
        assertThat(order.publicId.toString()).isEqualTo(first["orderId"])
        assertThat(order.sandbox).isFalse()
        assertThat(transactions.count()).isEqualTo(1)
        assertThat(walletService.balanceOf(reviewer.id)).isEqualTo(5000)
    }

    @Test fun `허용 목록이 설정된 운영 프로파일에서 다른 회원의 Production 거래는 Sandbox 표식 없이 적립하고 구매 이벤트를 한 번 발행한다`() {
        sandboxReviewer()
        val user = user()

        purchase(user, sign(transaction(user)))

        assertThat(orders.findAll().single().sandbox).isFalse()
        assertThat(analytics.ofType("payment_purchase")).hasSize(1)
    }

    @Test fun `정지 회원은 403이고 정지가 풀린 뒤 같은 거래는 적립한다`() {
        val user = user(UserStatus.SUSPENDED)
        val signed = sign(transaction(user))

        client.post().uri(PURCHASE_PATH).header("Authorization", bearer(user)).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("signedTransaction" to signed)).exchange().expectStatus().isForbidden
        users.save(user.apply { status = UserStatus.ACTIVE })

        assertThat(purchase(user, signed)["balance"]).isEqualTo(5000)
    }

    @Test fun `서명된 거래가 없거나 16384자를 넘으면 400이다`() {
        val user = user()
        for (body in listOf(mapOf("signedTransaction" to ""), mapOf("signedTransaction" to "a".repeat(16385)), mapOf<String, String>())) {
            client.post().uri(PURCHASE_PATH).header("Authorization", bearer(user)).contentType(MediaType.APPLICATION_JSON)
                .body(body).exchange().expectStatus().isBadRequest
        }
    }

    @Test fun `같은 거래의 동시 요청은 주문과 적립을 한 번만 만들고 둘 다 같은 주문으로 200이다`() {
        val user = user()
        val tx = transaction(user)
        val misses = raceOnMissingOrder(tx["transactionId"] as String)

        val results = concurrently({ purchase(user, sign(tx)) }, { purchase(user, sign(tx)) })

        assertThat(misses.get()).describedAs("두 요청 모두 주문 없음을 봄").isGreaterThanOrEqualTo(2)
        assertThat(results.map { it["orderId"] }.distinct()).hasSize(1)
        assertThat(orders.count()).isEqualTo(1)
        assertThat(transactions.count()).isEqualTo(1)
        assertThat(lots.count()).isEqualTo(1)
    }

    @Test fun `구매 이벤트는 처음 적립에만 APP_STORE와 앱 가격으로 한 번 발행한다`() {
        val user = user()
        val signed = sign(transaction(user))
        purchase(user, signed)
        purchase(user, signed)

        val event = analytics.ofType("payment_purchase").single()
        assertThat(event.userId).isEqualTo(user.publicId.toString())
        assertThat(event.eventProperties).containsEntry("provider", "APP_STORE").containsEntry("product_id", "if_5000")
            .containsEntry("price_krw", 6700L).containsEntry("credit_amount", 5000L)
    }

    // --- 환불과 환불 번복 ---

    @Test fun `환불 알림은 남은 수량만 회수하고 부족분과 환불 이벤트를 남기며 재전송은 한 번만 회수한다`() {
        val user = user()
        val tx = transaction(user)
        purchase(user, sign(tx))
        consume(user, 1200)
        val refund = notification("REFUND", tx + ("revocationDate" to Instant.now().toEpochMilli()))
        val before = notificationMetric("refunded")

        notify(refund)
        notify(refund)

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.REFUNDED)
        assertThat(order.refundedAt).isNotNull()
        assertThat(order.reversalShortfall).isEqualTo(1200)
        assertThat(reversals()).containsExactly(-3800L)
        assertThat(walletService.balanceOf(user.id)).isZero()
        assertThat(notificationMetric("refunded") - before).isEqualTo(1.0)
        val event = analytics.ofType("payment_refund").single()
        assertThat(event.userId).isEqualTo(user.publicId.toString())
        assertThat(event.eventProperties).containsEntry("provider", "APP_STORE").containsEntry("reversal_shortfall", 1200L)
    }

    @Test fun `환불 번복은 회수했던 수량을 새 행으로 재적립하고 완료로 되돌리며 재전송은 한 번만 재적립한다`() {
        val user = user()
        val tx = transaction(user)
        purchase(user, sign(tx))
        consume(user, 1200)
        val refundedAt = Instant.now()
        notify(notification("REFUND", tx + ("revocationDate" to refundedAt.toEpochMilli())))
        val reversedAt = refundedAt.plusSeconds(60)
        val reversal = notification("REFUND_REVERSED", tx, signedAt = reversedAt)
        val before = notificationMetric("reinstated")

        notify(reversal)
        notify(reversal)

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.refundedAt).isNull()
        assertThat(order.reversalShortfall).isNull()
        assertThat(order.providerEventAt).isEqualTo(reversedAt.truncatedTo(ChronoUnit.MILLIS))
        val recredit = transactions.findByIdempotencyKey("app-store:refund-reversed:${tx["transactionId"]}:${reversedAt.toEpochMilli()}")!!
        assertThat(recredit.amount).isEqualTo(3800)
        assertThat(recredit.reason).isEqualTo(CreditReason.PURCHASE)
        assertThat(order.creditTransactionId).isEqualTo(recredit.id)
        assertThat(walletService.balanceOf(user.id)).isEqualTo(3800)
        assertThat(notificationMetric("reinstated") - before).isEqualTo(1.0)
        // 환불 주문의 환불 번복에는 이벤트를 발행하지 않는다.
        assertThat(analytics.ofType("payment_purchase")).hasSize(1)
    }

    @Test fun `번복 뒤 새 환불은 재적립한 로트의 남은 수량을 회수하고 환불 상태가 된다`() {
        val user = user()
        val tx = transaction(user)
        purchase(user, sign(tx))
        val start = Instant.now()
        notify(notification("REFUND", tx + ("revocationDate" to start.toEpochMilli())))
        notify(notification("REFUND_REVERSED", tx, signedAt = start.plusSeconds(60)))
        consume(user, 1000)

        notify(notification("REFUND", tx + ("revocationDate" to start.plusSeconds(120).toEpochMilli())))

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.REFUNDED)
        assertThat(order.reversalShortfall).isEqualTo(1000)
        assertThat(reversals()).containsExactly(-5000L, -4000L)
        assertThat(walletService.balanceOf(user.id)).isZero()
    }

    @Test fun `재환불 뒤의 새 번복은 다시 적립해 재적립 원장 행이 2건이다`() {
        val user = user()
        val tx = transaction(user)
        purchase(user, sign(tx))
        val start = Instant.now()

        notify(notification("REFUND", tx + ("revocationDate" to start.toEpochMilli())))
        notify(notification("REFUND_REVERSED", tx, signedAt = start.plusSeconds(60)))
        notify(notification("REFUND", tx + ("revocationDate" to start.plusSeconds(120).toEpochMilli())))
        notify(notification("REFUND_REVERSED", tx, signedAt = start.plusSeconds(180)))

        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(walletService.balanceOf(user.id)).isEqualTo(5000)
        assertThat(transactions.findAll().filter { it.idempotencyKey?.startsWith("app-store:refund-reversed:") == true }.map { it.amount })
            .containsExactly(5000L, 5000L)
    }

    @Test fun `환불된 적 없는 완료 주문의 환불 번복은 변화 없이 200이다`() {
        val user = user()
        val tx = transaction(user)
        purchase(user, sign(tx))
        val ignored = notificationMetric("ignored")

        notify(notification("REFUND_REVERSED", tx))

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(transactions.count()).isEqualTo(1)
        assertThat(walletService.balanceOf(user.id)).isEqualTo(5000)
        assertThat(notificationMetric("ignored") - ignored).isEqualTo(1.0)
    }

    @Test fun `소비 정보 요청은 주문과 잔액을 바꾸지 않고 알림 ID를 담은 INFO 한 줄과 지표를 남긴다`(output: CapturedOutput) {
        val user = user()
        val ordered = transaction(user)
        purchase(user, sign(ordered))
        val order = orders.findAll().single()
        val withOrder = UUID.randomUUID()
        val withoutOrder = UUID.randomUUID()
        val unordered = transaction(user)
        val before = notificationMetric("consumption_request")

        notify(notification("CONSUMPTION_REQUEST", ordered, uuid = withOrder))
        notify(notification("CONSUMPTION_REQUEST", unordered, uuid = withoutOrder))

        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(transactions.count()).isEqualTo(1)
        assertThat(walletService.balanceOf(user.id)).isEqualTo(5000)
        assertThat(notificationMetric("consumption_request") - before).isEqualTo(2.0)
        val lines = output.all.lines().filter { it.contains("App Store 소비 정보 요청") }
        assertThat(lines.filter { it.contains(withOrder.toString()) }).singleElement().satisfies({
            assertThat(it).contains("INFO").contains("orderId=${order.publicId}").contains("environment=Production")
        })
        assertThat(lines.filter { it.contains(withoutOrder.toString()) }).singleElement().satisfies({
            assertThat(it).contains("orderId=없음")
        })
        // 거래 ID는 기록하지 않는다(5-4-3).
        assertThat(lines).noneMatch { it.contains(ordered["transactionId"] as String) || it.contains(unordered["transactionId"] as String) }
    }

    @Test fun `REFUND_DECLINED와 TEST 알림은 변화 없이 200이다`() {
        val user = user()
        val tx = transaction(user)
        purchase(user, sign(tx))

        notify(notification("REFUND_DECLINED", tx))
        notify(notification("TEST", null))

        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(transactions.count()).isEqualTo(1)
    }

    @Test fun `거래가 없는 구매 알림은 주문과 잔액 변화 없이 200이다`() {
        val user = user()
        val ignored = notificationMetric("ignored")

        notify(notification("ONE_TIME_CHARGE", null))

        assertThat(orders.count()).isZero()
        assertThat(transactions.count()).isZero()
        assertThat(walletService.balanceOf(user.id)).isZero()
        assertThat(notificationMetric("ignored") - ignored).isEqualTo(1.0)
    }

    @Test fun `취소 시각이 없는 환불 알림은 완료 주문과 주문 없는 거래 모두 변화 없이 200이다`() {
        val user = user()
        val ordered = transaction(user)
        purchase(user, sign(ordered))
        val ignored = notificationMetric("ignored")

        notify(notification("REFUND", ordered))
        notify(notification("REFUND", transaction(user)))

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.providerEventAt).isNull()
        assertThat(reversals()).isEmpty()
        assertThat(walletService.balanceOf(user.id)).isEqualTo(5000)
        assertThat(notificationMetric("ignored") - ignored).isEqualTo(2.0)
    }

    @Test fun `주문 없는 환불 알림은 적립 없는 환불 주문을 만들고 환불 이벤트를 한 번 발행한다`() {
        val user = user()
        val revokedAt = Instant.now()
        val before = notificationMetric("marked")

        notify(notification("REFUND", transaction(user) + ("revocationDate" to revokedAt.toEpochMilli())))

        val order = orders.findAll().single()
        assertThat(order.userId).isEqualTo(user.id)
        assertThat(order.provider).isEqualTo(CreditOrderProvider.APP_STORE)
        assertThat(order.status).isEqualTo(CreditOrderStatus.REFUNDED)
        assertThat(order.creditTransactionId).isNull()
        assertThat(order.completedAt).isEqualTo(order.createdAt)
        assertThat(order.reversalShortfall).isZero()
        assertThat(order.priceKrw).isEqualTo(6700)
        assertThat(order.creditAmount).isEqualTo(5000)
        assertThat(order.providerEventAt).isEqualTo(revokedAt.truncatedTo(ChronoUnit.MILLIS))
        assertThat(transactions.count()).isZero()
        assertThat(notificationMetric("marked") - before).isEqualTo(1.0)
        assertThat(analytics.ofType("payment_refund").single().eventProperties).containsEntry("provider", "APP_STORE")
            .containsEntry("reversal_shortfall", 0L)
    }

    @Test fun `주문 없는 환불 뒤 환불 전 서명의 구매 증빙은 같은 주문으로 200이고 구매 알림은 변화가 없다`() {
        val user = user()
        val tx = transaction(user)
        notify(notification("REFUND", tx + ("revocationDate" to Instant.now().toEpochMilli())))
        val orderId = orders.findAll().single().publicId.toString()

        val body = purchase(user, sign(tx))
        notify(notification("ONE_TIME_CHARGE", tx))

        assertThat(body["orderId"]).isEqualTo(orderId)
        assertThat(body["balance"]).isEqualTo(0)
        assertThat(orders.count()).isEqualTo(1)
        assertThat(transactions.count()).isZero()
    }

    @Test fun `적립 없는 환불 주문의 환불 번복은 총량을 적립하고 완료 상태로 되돌린다`() {
        val user = user()
        val tx = transaction(user)
        val revokedAt = Instant.now()
        notify(notification("REFUND", tx + ("revocationDate" to revokedAt.toEpochMilli())))

        notify(notification("REFUND_REVERSED", tx, signedAt = revokedAt.plusSeconds(60)))

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.creditTransactionId).isNotNull()
        assertThat(walletService.balanceOf(user.id)).isEqualTo(5000)
    }

    @Test fun `Sandbox 표식의 적립 없는 환불 주문은 환불 번복으로 완료가 돼도 표식을 유지한다`() {
        // 통합 테스트 프로파일은 Sandbox 알림을 무시하므로 알림이 부르는 주문 트랜잭션을 직접 부른다(개발 프로파일 경로는 AppStoreNotificationSandboxTests).
        val user = user()
        val tx = transaction(user)
        val transactionId = tx.getValue("transactionId") as String
        val revokedAt = Instant.now()
        val product = paymentProducts.products.single { it.id == tx["productId"] }

        orderTransactions.markRefunded(user.id, product, transactionId, revokedAt, sandbox = true)
        assertThat(orders.findAll().single().sandbox).isTrue()
        orderTransactions.reinstate(orders.findAll().single(), revokedAt.plusSeconds(60))

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.sandbox).isTrue()
        assertThat(walletService.balanceOf(user.id)).isEqualTo(5000)
    }

    @Test fun `회원을 정할 수 없는 주문 없는 환불 알림은 변화 없이 200이다`() {
        val revoked = "revocationDate" to Instant.now().toEpochMilli()

        notify(notification("REFUND", transaction(null) + revoked))
        notify(notification("REFUND", transaction(null) + ("appAccountToken" to UUID.randomUUID().toString()) + revoked))

        assertThat(orders.count()).isZero()
    }

    // --- 구매 알림 ---

    @Test fun `주문 없는 거래의 구매 알림은 계정 토큰의 회원에게 완료 주문과 적립을 만들고 구매 이벤트를 발행한다`() {
        val user = user()
        val tx = transaction(user)
        val before = notificationMetric("completed")

        notify(notification("ONE_TIME_CHARGE", tx))

        val order = orders.findAll().single()
        assertThat(order.userId).isEqualTo(user.id)
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.providerRef).isEqualTo(tx["transactionId"])
        assertThat(transactions.findAll().single().idempotencyKey).isEqualTo("app-store:${tx["transactionId"]}")
        assertThat(walletService.balanceOf(user.id)).isEqualTo(5000)
        assertThat(notificationMetric("completed") - before).isEqualTo(1.0)
        assertThat(analytics.ofType("payment_purchase").single().eventProperties).containsEntry("provider", "APP_STORE")
    }

    @Test fun `구매 알림과 앱 요청은 어느 쪽이 먼저 와도 주문 1건과 적립 1회이고 앱은 같은 주문으로 200이다`() {
        val user = user()
        val first = transaction(user)
        notify(notification("ONE_TIME_CHARGE", first))
        val orderId = orders.findByProviderRef(first["transactionId"] as String)!!.publicId.toString()
        assertThat(purchase(user, sign(first))["orderId"]).isEqualTo(orderId)

        val second = transaction(user)
        val appOrderId = purchase(user, sign(second))["orderId"]
        val duplicates = notificationMetric("duplicate")
        notify(notification("ONE_TIME_CHARGE", second))

        assertThat(orders.findByProviderRef(second["transactionId"] as String)!!.publicId.toString()).isEqualTo(appOrderId)
        assertThat(orders.count()).isEqualTo(2)
        assertThat(transactions.count()).isEqualTo(2)
        assertThat(notificationMetric("duplicate") - duplicates).isEqualTo(1.0)
    }

    @Test fun `구매 알림과 앱 요청이 동시에 처리돼도 주문 1건과 적립 1회이고 앱은 200이다`() {
        val user = user()
        val tx = transaction(user)
        val misses = raceOnMissingOrder(tx["transactionId"] as String)

        val results = concurrently(
            { purchase(user, sign(tx)) },
            { notify(notification("ONE_TIME_CHARGE", tx)); emptyMap() },
        )

        assertThat(misses.get()).describedAs("두 요청 모두 주문 없음을 봄").isGreaterThanOrEqualTo(2)
        assertThat(results.first()["orderId"]).isEqualTo(orders.findAll().single().publicId.toString())
        assertThat(transactions.count()).isEqualTo(1)
        assertThat(walletService.balanceOf(user.id)).isEqualTo(5000)
    }

    @Test fun `구매 알림은 정지 회원에게도 적립하고 탈퇴 회원과 계정 토큰이 없는 거래는 무시한다`() {
        val suspended = user(UserStatus.SUSPENDED)
        val deleted = user(UserStatus.DELETED)

        notify(notification("ONE_TIME_CHARGE", transaction(suspended)))
        notify(notification("ONE_TIME_CHARGE", transaction(deleted)))
        notify(notification("ONE_TIME_CHARGE", transaction(null)))

        assertThat(orders.findAll().map { it.userId }).containsExactly(suspended.id)
        assertThat(walletService.balanceOf(suspended.id)).isEqualTo(5000)
    }

    @Test fun `구매 알림의 거래가 소모성이 아니거나 수량 2이거나 취소됐으면 무시한다`() {
        val user = user()
        for (field in listOf("type" to "Non-Consumable", "quantity" to 2, "revocationDate" to Instant.now().toEpochMilli())) {
            notify(notification("ONE_TIME_CHARGE", transaction(user) + field))
        }
        assertThat(orders.count()).isZero()
    }

    // --- 알림 순서 ---

    @Test fun `환불과 환불 번복을 처리한 뒤 같은 환불 알림이 다시 오면 완료 상태를 유지하고 회수하지 않는다`() {
        val user = user()
        val tx = transaction(user)
        purchase(user, sign(tx))
        val revokedAt = Instant.now()
        val refund = notification("REFUND", tx + ("revocationDate" to revokedAt.toEpochMilli()))
        notify(refund)
        notify(notification("REFUND_REVERSED", tx, signedAt = revokedAt.plusSeconds(60)))

        notify(refund)

        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(reversals()).hasSize(1)
        assertThat(walletService.balanceOf(user.id)).isEqualTo(5000)
    }

    @Test fun `완료 주문에 번복이 먼저 오면 그 전의 환불은 회수하지 않고 기준 시각은 번복의 서명 시각이다`() {
        val user = user()
        val tx = transaction(user)
        purchase(user, sign(tx))
        val revokedAt = Instant.now()
        val reversedAt = revokedAt.plusSeconds(60)

        notify(notification("REFUND_REVERSED", tx, signedAt = reversedAt))
        notify(notification("REFUND", tx + ("revocationDate" to revokedAt.toEpochMilli())))

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(order.providerEventAt).isEqualTo(reversedAt.truncatedTo(ChronoUnit.MILLIS))
        assertThat(reversals()).isEmpty()
    }

    @Test fun `주문 없는 거래에 번복이 먼저 오면 완료 주문과 총량을 적립하고 그 전의 환불은 무시한다`() {
        val user = user()
        val tx = transaction(user)
        val revokedAt = Instant.now()

        notify(notification("REFUND_REVERSED", tx, signedAt = revokedAt.plusSeconds(60)))
        notify(notification("REFUND", tx + ("revocationDate" to revokedAt.toEpochMilli())))

        val order = orders.findAll().single()
        assertThat(order.status).isEqualTo(CreditOrderStatus.COMPLETED)
        assertThat(walletService.balanceOf(user.id)).isEqualTo(5000)
        assertThat(reversals()).isEmpty()
        assertThat(analytics.ofType("payment_purchase")).hasSize(1)
    }

    // --- 알림 검증 ---

    @Test fun `운영 환경 알림의 앱 Apple ID가 설정과 다르면 무시한다`() {
        val user = user()
        notify(notification("ONE_TIME_CHARGE", transaction(user), appAppleId = 999L))
        notify(notification("ONE_TIME_CHARGE", transaction(user), appAppleId = null))
        assertThat(orders.count()).isZero()
    }

    @Test fun `다른 번들과 운영 프로파일의 Sandbox 알림은 무시한다`() {
        val user = user()
        notify(notification("ONE_TIME_CHARGE", transaction(user), bundleId = "app.other.ios"))
        notify(notification("ONE_TIME_CHARGE", transaction(user) + ("environment" to "Sandbox"), environment = "Sandbox"))
        notify(notification("ONE_TIME_CHARGE", transaction(user) + ("bundleId" to "app.other.ios")))
        assertThat(orders.count()).isZero()
    }

    @Test fun `다른 루트의 알림과 알림 안 거래의 서명 불일치는 Sentry 없이 401이다`() {
        val user = user()
        val tx = transaction(user)
        val (header, _, signature) = sign(tx).split(".")
        val forgedTransaction = "$header.${sign(tx + ("productId" to "if_100000")).split(".")[1]}.$signature"
        val forgedInner = notification("ONE_TIME_CHARGE", null) +
            ("data" to notificationData() + ("signedTransactionInfo" to forgedTransaction))
        val before = notificationMetric("invalid")

        val captured = sentryEvents {
            notifyRaw(mapOf("signedPayload" to AppStoreTestPki.sign(notification("ONE_TIME_CHARGE", tx), Chain.OTHER_ROOT)))
                .expectStatus().isUnauthorized.expectBody().jsonPath("$.code").isEqualTo("UNAUTHORIZED")
                .jsonPath("$.message").isEqualTo("App Store 알림 검증 실패")
            notifyRaw(mapOf("signedPayload" to sign(forgedInner))).expectStatus().isUnauthorized
        }

        assertThat(captured).isEmpty()
        assertThat(orders.count()).isZero()
        assertThat(notificationMetric("invalid") - before).isEqualTo(2.0)
    }

    @Test fun `본문이 JSON 객체가 아니거나 signedPayload가 없으면 400이다`() {
        for (body in listOf("not-json", "[]", "\"text\"", "{}", """{"signedPayload":1}""")) {
            client.post().uri(NOTIFICATION_PATH).contentType(MediaType.APPLICATION_JSON).body(body)
                .exchange().expectStatus().isBadRequest
        }
    }

    @Test fun `64 KiB를 넘는 알림 본문은 길이 헤더가 있으면 400이고 처리하지 않는다`() {
        val user = user()
        val body = oversized(sign(notification("ONE_TIME_CHARGE", transaction(user))))

        client.post().uri(NOTIFICATION_PATH).contentType(MediaType.APPLICATION_JSON).body(body)
            .exchange().expectStatus().isBadRequest.expectBody().jsonPath("$.code").isEqualTo("BAD_REQUEST")
            .jsonPath("$.message").isEqualTo("App Store 알림 검증 실패")

        assertThat(orders.count()).isZero()
    }

    @Test fun `64 KiB를 넘는 알림 본문은 길이 헤더 없는 청크 전송이어도 400이고 처리하지 않는다`() {
        val user = user()
        val body = oversized(sign(notification("ONE_TIME_CHARGE", transaction(user))))

        assertThat(postChunked(port, NOTIFICATION_PATH, body)).isEqualTo(400)

        assertThat(orders.count()).isZero()
    }

    @Test fun `알림은 접근 토큰을 읽지 않고 만료되거나 위조된 토큰이 붙어도 처리한다`() {
        val user = user()
        client.post().uri(NOTIFICATION_PATH).header("Authorization", "Bearer forged").contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("signedPayload" to sign(notification("ONE_TIME_CHARGE", transaction(user)))))
            .exchange().expectStatus().isOk.expectBody().isEmpty
        assertThat(orders.count()).isEqualTo(1)
    }

    @Test fun `검증 뒤 저장 중 서버 오류는 500이고 Sentry에 한 건 보낸다`() {
        val user = user()
        val tx = transaction(user)
        purchase(user, sign(tx))
        doThrow(IllegalStateException("저장 실패")).`when`(walletService).reverseLot(anyLong(), anyLong(), anyString(), anyLong())

        val captured = sentryEvents {
            notifyRaw(mapOf("signedPayload" to sign(notification("REFUND", tx + ("revocationDate" to Instant.now().toEpochMilli())))))
                .expectStatus().isEqualTo(500).expectBody().jsonPath("$.code").isEqualTo("INTERNAL_SERVER_ERROR")
        }

        assertThat(captured).hasSize(1)
        assertThat(orders.findAll().single().status).isEqualTo(CreditOrderStatus.COMPLETED)
    }

    @Test fun `폐기 여부를 확인하지 못하면 구매는 주문 없는 502, 서버 알림은 500이고 둘 다 Sentry에 한 건씩 보낸다`() {
        val user = user()
        val tx = transaction(user)
        doThrow(AppStoreRevocationUncheckedException()).`when`(verifier).verifyTransaction(anyString())
        doThrow(AppStoreRevocationUncheckedException()).`when`(verifier).verifyNotification(anyString())
        val before = purchaseMetric("error")

        val purchaseEvents = sentryEvents {
            client.post().uri(PURCHASE_PATH).header("Authorization", bearer(user)).contentType(MediaType.APPLICATION_JSON)
                .body(mapOf("signedTransaction" to sign(tx))).exchange()
                .expectStatus().isEqualTo(502).expectBody().jsonPath("$.code").isEqualTo("BAD_GATEWAY")
        }
        val notificationEvents = sentryEvents {
            notifyRaw(mapOf("signedPayload" to sign(notification("ONE_TIME_CHARGE", tx))))
                .expectStatus().isEqualTo(500).expectBody().jsonPath("$.code").isEqualTo("INTERNAL_SERVER_ERROR")
        }

        assertThat(purchaseEvents).hasSize(1)
        assertThat(notificationEvents).hasSize(1)
        assertThat(orders.count()).isZero()
        assertThat(purchaseMetric("error") - before).isEqualTo(1.0)
    }

    // --- 제공자 공통 ---

    @Test fun `App Store 주문은 본인 조회에서 COMPLETED이고 환불 뒤 REFUNDED이며 이용내역은 EARN과 EXPIRE다`() {
        val user = user()
        val tx = transaction(user)
        val orderId = purchase(user, sign(tx))["orderId"]
        client.get().uri("/api/v1/users/me/credits/orders/$orderId").header("Authorization", bearer(user)).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.status").isEqualTo("COMPLETED").jsonPath("$.totalCredits").isEqualTo(5000)

        notify(notification("REFUND", tx + ("revocationDate" to Instant.now().toEpochMilli())))

        client.get().uri("/api/v1/users/me/credits/orders/$orderId").header("Authorization", bearer(user)).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.status").isEqualTo("REFUNDED")
        client.get().uri("/api/v1/users/me/credits/transactions").header("Authorization", bearer(user)).exchange()
            .expectStatus().isOk.expectBody()
            .jsonPath("$.items[?(@.reason == 'PURCHASE')].type").isEqualTo(listOf("EARN"))
            .jsonPath("$.items[?(@.reason == 'PURCHASE_REVERSAL')].type").isEqualTo(listOf("EXPIRE"))
    }

    // --- 도우미 ---

    private fun user(status: UserStatus = UserStatus.ACTIVE) = users.save(User(nickname = "구매 회원", status = status))

    /** 테스트 공용 설정의 Sandbox 허용 목록에 있는 회원([IntegrationTest.APP_STORE_SANDBOX_ACCOUNT]). */
    private fun sandboxReviewer() =
        users.save(User(nickname = "심사 회원", publicId = UUID.fromString(IntegrationTest.APP_STORE_SANDBOX_ACCOUNT)))

    private fun sandbox(user: User) = transaction(user) + ("environment" to "Sandbox")

    private fun bearer(user: User) = "Bearer ${jwt.issueAccessToken(user.publicId)}"

    private fun sign(payload: Map<String, Any?>) = AppStoreTestPki.sign(payload)

    private fun purchase(user: User, signed: String, headers: Map<String, String> = emptyMap()): Map<String, Any?> =
        client.post().uri(PURCHASE_PATH).header("Authorization", bearer(user)).headers { h -> headers.forEach(h::add) }
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("signedTransaction" to signed))
            .exchange().expectStatus().isOk.expectBody(Map::class.java).returnResult().responseBody!!
            .let { @Suppress("UNCHECKED_CAST") (it as Map<String, Any?>) }

    private fun reject(user: User, signed: String) {
        client.post().uri(PURCHASE_PATH).header("Authorization", bearer(user)).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("signedTransaction" to signed))
            .exchange().expectStatus().isBadRequest.expectBody()
            .jsonPath("$.code").isEqualTo("BAD_REQUEST")
            .jsonPath("$.message").isEqualTo("App Store 구매 검증에 실패했습니다.")
    }

    private fun notify(payload: Map<String, Any?>) {
        notifyRaw(mapOf("signedPayload" to sign(payload))).expectStatus().isOk.expectBody().isEmpty
    }

    private fun notifyRaw(body: Map<String, Any?>) =
        client.post().uri(NOTIFICATION_PATH).contentType(MediaType.APPLICATION_JSON).body(body).exchange()

    private fun consume(user: User, amount: Long) {
        walletService.deductBatch(user.id, listOf(CreditDeduction(amount, CreditReason.STORY_CREATION, "STORY", 1)))
    }

    private fun reversals() = transactions.findAll().filter { it.reason == CreditReason.PURCHASE_REVERSAL }.map { it.amount }

    /** 두 요청이 모두 주문 없음을 본 뒤에 주문을 만들게 해 제공자 참조 유니크 경쟁을 재현한다. */
    private fun raceOnMissingOrder(transactionId: String): AtomicInteger {
        val barrier = CyclicBarrier(2)
        val waits = AtomicInteger()
        // 리포지토리는 JDK 프록시라 callRealMethod가 안 된다. 스파이의 기본 응답(실제 빈 위임)으로 넘긴다.
        val delegate = mockingDetails(orders).mockCreationSettings.defaultAnswer
        doAnswer { invocation ->
            (delegate.answer(invocation) as CreditOrder?).also { if (it == null && waits.incrementAndGet() <= 2) barrier.await(10, TimeUnit.SECONDS) }
        }.`when`(orders).findByProviderRef(eq(transactionId) ?: transactionId)
        return waits
    }

    private fun concurrently(vararg calls: () -> Map<String, Any?>): List<Map<String, Any?>> {
        val pool = Executors.newFixedThreadPool(calls.size)
        return try {
            calls.map { call -> pool.submit<Map<String, Any?>> { call() } }.map { it.get(30, TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }
    }

    private fun purchaseMetric(result: String) =
        meters.find("manyak.payment.appstore.purchase").tag("result", result).counter()?.count() ?: 0.0

    private fun notificationMetric(result: String) =
        meters.find("manyak.payment.appstore.notification").tag("result", result).counter()?.count() ?: 0.0
}

/** App Store 결제 설정(번들 ID, 앱 Apple ID)이 비어 있는 환경(6-3). */
class AppStoreUnconfiguredIntegrationTests : AlternateConfigIntegrationTest() {
    @Autowired private lateinit var client: RestTestClient
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var jwt: JwtTokenProvider
    @Autowired private lateinit var cleaner: DatabaseCleaner
    @Autowired private lateinit var orders: CreditOrderRepository

    @Test fun `미설정이면 구매 적립은 Sentry 없이 503이고 서버 알림은 Sentry에 한 건 보내는 503이다`() {
        cleaner.cleanAll()
        val user = users.save(User(nickname = "구매 회원"))
        val signed = AppStoreTestPki.sign(transaction(user))

        val purchaseEvents = sentryEvents {
            client.post().uri(PURCHASE_PATH).header("Authorization", "Bearer ${jwt.issueAccessToken(user.publicId)}")
                .contentType(MediaType.APPLICATION_JSON).body(mapOf("signedTransaction" to signed))
                .exchange().expectStatus().isEqualTo(503).expectBody().jsonPath("$.code").isEqualTo("SERVICE_UNAVAILABLE")
                .jsonPath("$.message").isEqualTo("App Store 결제가 설정되지 않았습니다.")
        }
        val notificationEvents = sentryEvents {
            client.post().uri(NOTIFICATION_PATH).contentType(MediaType.APPLICATION_JSON)
                .body(mapOf("signedPayload" to AppStoreTestPki.sign(notification("ONE_TIME_CHARGE", transaction(user)))))
                .exchange().expectStatus().isEqualTo(503).expectBody().jsonPath("$.code").isEqualTo("SERVICE_UNAVAILABLE")
        }

        assertThat(purchaseEvents).isEmpty()
        assertThat(notificationEvents).hasSize(1)
        assertThat(orders.count()).isZero()
    }
}

/** 서명된 거래 본문. 거래 필드 조건(4-2-12)을 모두 만족하는 값이 기본이다. 계정 토큰은 [user]의 공개 식별자다. */
private fun transaction(user: User?): Map<String, Any?> = buildMap {
    put("transactionId", transactionIds.incrementAndGet().toString())
    put("originalTransactionId", "2000000000000001")
    put("bundleId", BUNDLE)
    put("productId", "if_5000")
    put("type", "Consumable")
    put("quantity", 1)
    put("environment", "Production")
    put("signedDate", Instant.now().toEpochMilli())
    user?.let { put("appAccountToken", it.publicId.toString()) }
}

private fun notificationData(
    environment: String = "Production", bundleId: String = BUNDLE, appAppleId: Long? = IntegrationTest.APP_STORE_APP_APPLE_ID.toLong(),
): Map<String, Any?> = buildMap {
    put("bundleId", bundleId)
    put("environment", environment)
    appAppleId?.let { put("appAppleId", it) }
}

/** App Store Server Notifications V2의 서명된 알림 본문. [transaction]은 서명해 `data.signedTransactionInfo`에 넣는다. */
private fun notification(
    type: String,
    transaction: Map<String, Any?>?,
    signedAt: Instant = Instant.now(),
    uuid: UUID = UUID.randomUUID(),
    environment: String = "Production",
    bundleId: String = BUNDLE,
    appAppleId: Long? = IntegrationTest.APP_STORE_APP_APPLE_ID.toLong(),
): Map<String, Any?> = mapOf(
    "notificationType" to type,
    "notificationUUID" to uuid.toString(),
    "version" to "2.0",
    "signedDate" to signedAt.toEpochMilli(),
    "data" to notificationData(environment, bundleId, appAppleId) +
        (transaction?.let { mapOf("signedTransactionInfo" to AppStoreTestPki.sign(it)) } ?: emptyMap()),
)

/** 유효한 알림을 담되 공백을 붙여 [WEBHOOK_BODY_LIMIT]를 넘긴 본문. */
private fun oversized(signedPayload: String) =
    """{"signedPayload":"$signedPayload"}""" + " ".repeat(WEBHOOK_BODY_LIMIT)

/** 길이 헤더 없이 청크 전송으로 보낸 POST의 응답 상태. 길이를 모르는 본문이라 JDK 클라이언트가 청크로 보낸다. */
internal fun postChunked(port: Int, path: String, body: String, headers: Map<String, String> = emptyMap()): Int {
    val request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
        .header("Content-Type", "application/json")
        .apply { headers.forEach { (name, value) -> header(name, value) } }
        .POST(HttpRequest.BodyPublishers.ofInputStream { body.toByteArray().inputStream() })
        .build()
    return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
        .use { it.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() }
}

/** 알림 이력 대사 테스트가 같은 거래와 알림 본문을 쓴다. */
internal fun appStoreTransaction(user: User?) = transaction(user)

internal fun appStoreNotification(type: String, transaction: Map<String, Any?>?) = notification(type, transaction)
