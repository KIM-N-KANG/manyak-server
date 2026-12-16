package com.knk.manyak.credit.alert

import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.credit.config.GroblePaymentProperties
import com.knk.manyak.credit.dto.CreditOrderProvider
import com.knk.manyak.credit.entity.CreditOrder
import com.knk.manyak.global.observability.slack.OpsRequestContext
import com.knk.manyak.global.observability.slack.OpsSlack
import com.knk.manyak.global.observability.slack.SlackText
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import java.util.Locale

/** 결제, 환불, 환불 번복 Slack 알림 한 건(PAYMENT 5-4-7). 주문 상태를 바꾼 트랜잭션 안에서 만들고 커밋 뒤에 보낸다. */
data class PaymentAlert(
    val kind: Kind,
    val userId: Long,
    val provider: CreditOrderProvider,
    val productId: String,
    val priceKrw: Long,
    /** 적립은 주문 총량, 환불은 회수 수량, 환불 번복은 재적립 수량. */
    val amount: Long,
    val shortfall: Long?,
    val sandbox: Boolean,
    /** 스토어가 알려 준 결제 국가. 없으면(그로블 포함) 주문에 저장한 요청 국가를 쓴다. 주문에 저장하지 않는다. */
    val storeCountry: String?,
    /** 주문을 만든 요청의 값(주문에 저장). 요청 없이 만든 주문은 모두 null이다. */
    val request: OpsRequestContext,
) {
    enum class Kind { PURCHASE, REFUND, REINSTATE }
}

/**
 * 주문 상태를 바꾼 지점(구매 분석 이벤트와 같은 판정)이 부른다. 같은 주문의 재요청, 재전송, 재처리는 상태를 바꾸지 않아
 * 부르지 않는다. Sandbox 주문도 테스트로 표시해 보낸다.
 */
@Component
class PaymentAlerts(private val events: ApplicationEventPublisher) {
    fun purchased(order: CreditOrder, storeCountry: String?) =
        publish(PaymentAlert.Kind.PURCHASE, order, order.creditAmount, null, storeCountry)

    /** 회수가 일어난 환불만. 적립 없이 환불 상태가 된 주문(선도착 환불, 주문 없는 App Store 환불)은 부르지 않는다. */
    fun refunded(order: CreditOrder, storeCountry: String?) {
        val shortfall = order.reversalShortfall ?: 0
        publish(PaymentAlert.Kind.REFUND, order, order.creditAmount - shortfall, shortfall, storeCountry)
    }

    fun reinstated(order: CreditOrder, reclaimed: Long, storeCountry: String?) =
        publish(PaymentAlert.Kind.REINSTATE, order, reclaimed, null, storeCountry)

    private fun publish(kind: PaymentAlert.Kind, order: CreditOrder, amount: Long, shortfall: Long?, storeCountry: String?) =
        events.publishEvent(PaymentAlert(
            kind, order.userId, order.provider, order.productId, order.priceKrw, amount, shortfall, order.sandbox,
            storeCountry, order.requestContext(),
        ))

    companion object {
        private val COUNTRY = Regex("[A-Z]{2}")
        private val ALPHA2_BY_ALPHA3: Map<String, String> =
            Locale.getISOCountries().associateBy { Locale.of("", it).isO3Country }

        /** App Store 거래의 `storefront`(ISO 3166-1 alpha-3)를 두 글자로. 모르면 null이다. */
        fun appStoreCountry(storefront: String?): String? = storefront?.let(ALPHA2_BY_ALPHA3::get)

        /** Google Play `regionCode`(ISO 3166-1 alpha-2). 형식이 아니면 null이다. */
        fun googlePlayCountry(regionCode: String?): String? = regionCode?.takeIf(COUNTRY::matches)
    }
}

/** 커밋 뒤 비동기로 보낸다. 실패는 [OpsSlack]이 흡수해 적립과 회수에 영향을 주지 않는다. */
@Component
class PaymentSlackNotifier(
    private val slack: OpsSlack,
    private val accounts: AccountQueryService,
    private val products: GroblePaymentProperties,
    @Value("\${manyak.slack.payment-webhook-url:}") private val webhookUrl: String,
) {
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onPaymentAlert(alert: PaymentAlert) {
        if (webhookUrl.isBlank()) return
        slack.send(webhookUrl, "결제", text(alert))
    }

    /** 구매는 가격과 상품을 나누고 요청에 실제로 있는 선택 메타만 표시한다. 링크와 멘션은 없다. */
    internal fun text(alert: PaymentAlert): String {
        val channelPlatform = when (alert.provider) {
            CreditOrderProvider.GROBLE -> "Web"
            CreditOrderProvider.GOOGLE_PLAY -> "Android"
            CreditOrderProvider.APP_STORE -> "iOS"
        }
        val price = SlackText.won(alert.priceKrw)
        val purchase = alert.kind == PaymentAlert.Kind.PURCHASE
        val title = when (alert.kind) {
            PaymentAlert.Kind.PURCHASE -> (if (alert.sandbox) "🧪 결제(테스트)" else "💳 결제") + " $price"
            PaymentAlert.Kind.REFUND -> "↩️ 환불 $price ${credits(alert.amount)} 회수" +
                (alert.shortfall?.takeIf { it > 0 }?.let { " (부족 ${count(it)})" } ?: "")
            PaymentAlert.Kind.REINSTATE -> "🔁 환불 번복 $price ${credits(alert.amount)} 재적립"
        }
        val request = alert.request
        val product = if (purchase) "상품: ${purchaseAmount(alert)}" else ""
        val meta = if (purchase) purchaseMeta(alert, request) else SlackText.meta(
            SlackText.nickname(accounts.profileOf(alert.userId)?.nickname), SlackText.platform(request.platform) ?: channelPlatform,
            alert.storeCountry ?: request.country, request.language, request.appVersion,
        )
        return SlackText.message(
            SlackText.title(title),
            product,
            meta,
        )
    }

    private fun purchaseMeta(alert: PaymentAlert, request: OpsRequestContext): String {
        val platformAndVersion = listOfNotNull(
            SlackText.platform(request.platform), request.appVersion?.takeIf(String::isNotBlank)?.let(SlackText::escape),
        ).joinToString(" ").takeIf(String::isNotEmpty)
        return listOf(
            SlackText.nickname(accounts.profileOf(alert.userId)?.nickname), platformAndVersion,
            alert.storeCountry ?: request.country, request.language,
        ).filterNot { it.isNullOrBlank() }.joinToString(" | ")
    }

    /** 적립 수량은 주문에 고정한 총량이 기준이다. 현재 설정의 기본과 보너스 합이 총량과 같을 때만 나눠 보이고, 아니면 총량만 쓴다. */
    private fun purchaseAmount(alert: PaymentAlert): String {
        val product = products.products.firstOrNull { it.id == alert.productId }?.takeIf { it.base + it.bonus == alert.amount }
            ?: return productCredits(alert.amount)
        return productCredits(product.base) + if (product.bonus > 0) " +${count(product.bonus)}보너스" else ""
    }

    private fun productCredits(value: Long) = "${count(value)}이프"

    private fun credits(value: Long) = "%,d 이프".format(value)

    private fun count(value: Long) = "%,d".format(value)
}
