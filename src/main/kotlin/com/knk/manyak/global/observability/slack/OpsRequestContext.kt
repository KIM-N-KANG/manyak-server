package com.knk.manyak.global.observability.slack

import com.knk.manyak.global.observability.RequestCorrelationFilter
import com.knk.manyak.global.observability.RequestPlatform
import com.maxmind.geoip2.DatabaseReader
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.io.File
import java.net.InetAddress

/**
 * 운영 알림 3줄의 요청 값(platform 2-2의 3). 비동기 리스너는 요청을 읽지 못하므로 요청 스레드에서 이벤트에 담는다.
 * [platform]은 요청 플랫폼 판정값(`ios`, `android`, `web`), 판정하지 못하면 null이다. [appVersion]은 앱 버전 헤더(웹은 BFF가 싣는
 * 웹 릴리스 버전)이고 1~50자가 아니면 null이다. 주문과 제출본은 이 값을 저장해 요청 없는 알림에 쓴다. IP 주소는 담지 않는다.
 */
data class OpsRequestContext(val platform: String?, val country: String?, val language: String?, val appVersion: String? = null) {
    companion object {
        val NONE = OpsRequestContext(null, null, null)
    }
}

@Component
class OpsRequestContextResolver(private val countries: IpCountryLookup) {

    /** 현재 요청의 값. 요청 밖(웹훅 리스너, 스케줄러)이면 [OpsRequestContext.NONE]이다. */
    fun current(): OpsRequestContext =
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request?.let(::of) ?: OpsRequestContext.NONE

    fun of(request: HttpServletRequest): OpsRequestContext {
        val platform = RequestPlatform.resolve(
            request.getHeader(RequestCorrelationFilter.HEADER_PLATFORM), request.getHeader(RequestCorrelationFilter.HEADER_APP_VERSION),
        ).takeIf { it != RequestCorrelationFilter.UNKNOWN }
        val country = when (platform) {
            "web" -> request.getHeader(VERCEL_COUNTRY)
            "ios", "android" -> clientAddress(request)?.let(countries::countryOf)
            else -> null
        }?.takeIf { COUNTRY.matches(it) }
        return OpsRequestContext(
            platform, country, language(request.getHeader("Accept-Language")),
            request.getHeader(RequestCorrelationFilter.HEADER_APP_VERSION)?.takeIf { it.length in 1..50 },
        )
    }

    /**
     * 클라이언트 주소. X-Forwarded-For는 직접 읽지 않는다. Tomcat RemoteIpValve(`server.forward-headers-strategy: native`)가
     * 내부 대역 프록시(traefik)가 넘긴 값을 remoteAddr로 옮기고, 모든 항목을 소비하면 헤더를 지우며 남는 항목이 있으면 그 왼쪽
     * 값(클라이언트가 끼울 수 있는 값)만 남기기 때문이다. 앞단 프록시 없이 닿은 요청은 연결 주소이고,
     * 사설 주소는 국가 DB에 없어 국가가 빠진다. IP 문자열이 아니면 null이고 이름 조회(DNS)는 하지 않는다.
     */
    private fun clientAddress(request: HttpServletRequest): InetAddress? =
        request.remoteAddr?.takeIf { it.isNotEmpty() }?.let { runCatching { InetAddress.ofLiteral(it) }.getOrNull() }

    private fun language(header: String?): String? =
        header?.substringBefore(',')?.substringBefore(';')?.trim()?.substringBefore('-')?.takeIf { LANGUAGE.matches(it) }?.lowercase()

    private companion object {
        const val VERCEL_COUNTRY = "x-vercel-ip-country"
        val COUNTRY = Regex("[A-Z]{2}")
        val LANGUAGE = Regex("[A-Za-z]{2,3}")
    }
}

/** IP 주소의 국가(두 글자 코드). 찾지 못하면 null이다. 테스트는 이 빈을 바꾼다. */
fun interface IpCountryLookup {
    fun countryOf(address: InetAddress): String?
}

/**
 * DB-IP IP to Country Lite(mmdb, CC BY 4.0)를 서버 안에서 읽는다(platform 2-2의 4). 이미지 빌드 때 받은 파일이 없으면
 * 국가를 빼고 기동은 정상이다. 외부 호출은 없다.
 */
@Component
class MmdbIpCountryLookup(file: File = File(DEFAULT_PATH)) : IpCountryLookup {
    private val reader: DatabaseReader? = if (file.isFile) {
        runCatching { DatabaseReader.Builder(file).build() }
            .onFailure { logger.warn("국가 DB를 읽지 못해 알림의 요청 국가를 뺍니다. (error={})", it.javaClass.simpleName) }
            .getOrNull()
    } else {
        logger.info("국가 DB 파일이 없어 알림의 요청 국가를 뺍니다. (path={})", file.path)
        null
    }

    override fun countryOf(address: InetAddress): String? =
        runCatching { reader?.tryCountry(address)?.orElse(null)?.country()?.isoCode() }.getOrNull()

    companion object {
        /** Dockerfile이 DB 파일을 두는 자리. 라이선스 파일이 같은 폴더에 있다. */
        const val DEFAULT_PATH = "/app/geoip/dbip-country-lite.mmdb"
        private val logger = LoggerFactory.getLogger(MmdbIpCountryLookup::class.java)
    }
}
