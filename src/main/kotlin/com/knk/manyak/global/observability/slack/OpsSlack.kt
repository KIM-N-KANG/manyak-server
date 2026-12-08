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
) {
    private val adminBase = adminWebBaseUrl.trim().trimEnd('/')

    /** [alert]는 로그와 Sentry에 남기는 알림 이름(`결제`, `가입` 등)이다. */
    fun send(webhookUrl: String, alert: String, text: String) {
        val url = webhookUrl.trim()
        if (url.isEmpty()) {
            logger.debug("{} Slack 웹훅이 비어 알림을 건너뜁니다.", alert)
            return
        }
        try {
            transport.post(url, text)
        } catch (ex: RuntimeException) {
            // 예외 메시지와 스택에 웹훅 주소(비밀 토큰)가 섞일 수 있어 예외 타입만 남긴다.
            logger.warn("{} Slack 알림 발송에 실패했습니다. (error={})", alert, ex.javaClass.simpleName)
            Sentry.captureMessage("$alert Slack 알림 발송 실패: ${ex.javaClass.simpleName}", SentryLevel.WARNING)
        }
    }

    /** 관리자 웹 화면 링크. [path]는 `/payments/{주문 공개 식별자}`처럼 `/`로 시작한다. */
    fun adminLink(path: String): String = "<$adminBase$path|관리자에서 보기>"

    private companion object {
        val logger = LoggerFactory.getLogger(OpsSlack::class.java)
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

/** 운영 알림 본문 규칙(platform 2-2의 1. 형식). */
object SlackText {
    private const val SEPARATOR = " | "
    private const val UNKNOWN = "-"
    private val LINE_BREAK = Regex("\\r\\n|\\r|\\n")

    /**
     * 3줄 알림. 1줄과 2줄은 빈 값과 구분자를 빼고 값이 하나도 없는 줄은 뺀다. 3줄은 [requestLine]으로 만든 공통 칸이다.
     */
    fun alert(first: List<String?>, second: List<String?>, third: String): String =
        listOf(join(first), join(second), third).filter { it.isNotEmpty() }.joinToString("\n")

    /** 모든 사용자 알림의 3줄 `{플랫폼} | {국가} | {언어} | {버전} | {관리자 링크}`. 모르는 값은 칸을 빼지 않고 `-`로 채운다. */
    fun requestLine(platform: String?, country: String?, language: String?, version: String?, link: String?): String =
        listOf(platform, country, language, version?.let(::escape), link).joinToString(SEPARATOR) { it?.takeIf(String::isNotBlank) ?: UNKNOWN }

    /** 요청 값으로 채운 3줄. 플랫폼은 판정값의 표시다. */
    fun requestLine(request: OpsRequestContext, link: String?): String =
        requestLine(platform(request.platform), request.country, request.language, request.appVersion, link)

    private fun join(values: List<String?>) = values.filterNot { it.isNullOrBlank() }.joinToString(SEPARATOR)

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
