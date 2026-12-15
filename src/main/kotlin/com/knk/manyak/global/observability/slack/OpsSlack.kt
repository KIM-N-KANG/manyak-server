package com.knk.manyak.global.observability.slack

import io.sentry.Sentry
import io.sentry.SentryLevel
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import java.time.Duration

/**
 * 운영 Slack 알림 전송(platform 2-2). 웹훅이 비면 보내지 않고, 실패는 WARN과 Sentry 경고만 남긴다.
 * 재시도하지 않고 호출자(가입, 적립, 회수, 접수)에 예외를 넘기지 않는다.
 */
@Component
class OpsSlack(
    private val transport: SlackWebhookTransport,
    @Value("\${manyak.admin.web-base-url:https://admin.manyak.app}") adminWebBaseUrl: String,
    @Value("\${manyak.slack.mention-user-ids:}") mentionUserIds: String = "",
) {
    private val adminBase = adminWebBaseUrl.trim().trimEnd('/')

    /**
     * 손이 가야 하는 알림(신고, 검수 보류)의 담당자 멘션 `<@ID> <@ID>`. 설정이 비면 빈 문자열이다.
     * Slack 사용자 ID 형식만 받아 `<!channel>` 같은 방송 멘션이 설정 오입력으로 섞이지 않게 한다.
     */
    val mention: String = mentionUserIds.split(',').map(String::trim).filter(String::isNotEmpty)
        .partition(USER_ID::matches)
        .also { (_, rejected) -> if (rejected.isNotEmpty()) logger.warn("Slack 멘션 설정에서 사용자 ID 형식이 아닌 항목 {}개를 버립니다.", rejected.size) }
        .first.joinToString(" ") { "<@$it>" }

    /** [alert]는 로그와 Sentry에 남기는 알림 이름(`결제`, `가입` 등)이다. */
    fun send(webhookUrl: String, alert: String, text: String) {
        deliver(webhookUrl, alert, text)
    }

    /**
     * [send]와 같되 보내지 못한 이유를 돌려준다. 보냈으면 null, 웹훅이 비었으면 [WEBHOOK_UNSET], 실패면 예외 타입 이름이다.
     * 실패를 자기 로그 이름으로 남겨야 하는 호출자(작성자 차단 알림)가 쓴다. 예외는 넘기지 않는다.
     */
    fun deliver(webhookUrl: String, alert: String, text: String): String? {
        val url = webhookUrl.trim()
        if (url.isEmpty()) {
            logger.debug("{} Slack 웹훅이 비어 알림을 건너뜁니다.", alert)
            return WEBHOOK_UNSET
        }
        return try {
            transport.post(url, text)
            null
        } catch (ex: RuntimeException) {
            // 예외 메시지와 스택에 웹훅 주소(비밀 토큰)가 섞일 수 있어 예외 타입만 남긴다.
            logger.warn("{} Slack 알림 발송에 실패했습니다. (error={})", alert, ex.javaClass.simpleName)
            Sentry.captureMessage("$alert Slack 알림 발송 실패: ${ex.javaClass.simpleName}", SentryLevel.WARNING)
            ex.javaClass.simpleName
        }
    }

    /** 관리자 웹 화면 링크. [path]는 `/payments/{주문 공개 식별자}`처럼 `/`로 시작한다. */
    fun adminLink(path: String): String = "<$adminBase$path|관리자에서 보기>"

    companion object {
        /** [deliver]가 웹훅이 비어 보내지 않았을 때 돌려주는 값. */
        const val WEBHOOK_UNSET = "WebhookUnset"
        private val logger = LoggerFactory.getLogger(OpsSlack::class.java)
        private val USER_ID = Regex("[UW][A-Z0-9]+")
    }
}

/** Slack Incoming Webhook 호출. 실패는 예외로 알린다. 테스트는 이 빈을 받은 본문을 모으는 가짜로 바꾼다. */
fun interface SlackWebhookTransport {
    fun post(webhookUrl: String, text: String)
}

@Component
class RestSlackWebhookTransport : SlackWebhookTransport {
    private val client = RestClient.builder().requestFactory(SimpleClientHttpRequestFactory().apply {
        setConnectTimeout(Duration.ofSeconds(2))
        setReadTimeout(Duration.ofSeconds(3))
    }).build()

    override fun post(webhookUrl: String, text: String) {
        client.post().uri(webhookUrl).contentType(MediaType.APPLICATION_JSON).body(mapOf("text" to text)).retrieve().toBodilessEntity()
    }
}

/** 운영 알림 본문 규칙(platform 2-2의 1. 형식). 굵은 제목 한 줄, 메타 한 줄, 필요하면 본문 인용 블록. */
object SlackText {
    private val LINE_BREAK = Regex("\\r\\n|\\r|\\n")

    /** 굵은 제목 줄. 멘션이 있으면 굵은 제목 뒤 공백 하나 뒤에 붙인다. */
    fun title(text: String, mention: String = ""): String = if (mention.isEmpty()) "*$text*" else "*$text* $mention"

    /**
     * 메타 줄 `{도메인 값}, {닉네임}, {플랫폼}, {국가}, {언어}, {버전}, {관리자 링크}`. 없는 값은 빼고 하나도 없으면 빈 문자열이다.
     * 버전은 요청 헤더 값이라 여기서 이스케이프한다.
     */
    fun meta(
        nickname: String?, platform: String?, country: String?, language: String?, version: String?,
        first: String? = null, link: String? = null,
    ): String = listOf(first, nickname, platform, country, language, version?.let(::escape), link)
        .filterNot { it.isNullOrBlank() }.joinToString(", ")

    /** 요청 값으로 채운 메타. 플랫폼은 판정값의 표시다. */
    fun meta(nickname: String?, request: OpsRequestContext, first: String? = null, link: String? = null): String =
        meta(nickname, platform(request.platform), request.country, request.language, request.appVersion, first, link)

    /** 줄을 잇는다. 빈 줄(값이 없는 메타)은 뺀다. */
    fun message(vararg lines: String): String = lines.filter(String::isNotEmpty).joinToString("\n")

    /** 사용자 입력에서 온 값의 Slack 특수 문자를 바꾼다. `&`를 먼저 바꿔 이중 치환을 막는다. */
    fun escape(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** 닉네임 앞 12자(UTF-16 코드 유닛). */
    fun nickname(nickname: String?): String? = nickname?.let { escape(cut(it, 12)) }

    /** 인용 블록. 자르지 않고 줄마다(`\r\n`, `\r`, `\n`) 앞에 `> `를 붙이고 이스케이프한다. */
    fun quote(text: String): String = text.split(LINE_BREAK).joinToString("\n") { "> ${escape(it)}" }

    /** 줄바꿈을 공백으로 바꾸고 [length]자를 넘으면 자른 뒤 `…`를 붙인다. 자른 뒤에 이스케이프한다. */
    fun excerpt(text: String, length: Int): String {
        val flat = text.replace(LINE_BREAK, " ")
        return escape(if (flat.length > length) cut(flat, length) + "…" else flat)
    }

    /** 앞 [length] UTF-16 코드 유닛. 끝이 서로게이트 쌍(이모지 등) 사이에 걸리면 그 쌍을 통째로 뺀다. */
    private fun cut(text: String, length: Int): String {
        if (text.length <= length) return text
        val end = if (Character.isHighSurrogate(text[length - 1])) length - 1 else length
        return text.substring(0, end)
    }

    fun won(amount: Long): String = "₩%,d".format(amount)

    /** 요청 플랫폼 판정값의 표시. 판정하지 못했으면 null이다. */
    fun platform(platform: String?): String? = when (platform) {
        "ios" -> "iOS"
        "android" -> "Android"
        "web" -> "Web"
        else -> null
    }
}
