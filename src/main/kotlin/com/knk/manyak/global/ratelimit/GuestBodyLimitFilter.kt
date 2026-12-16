package com.knk.manyak.global.ratelimit

import com.knk.manyak.global.error.ApiErrorResponse
import com.knk.manyak.global.security.AppRequester
import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.security.web.util.matcher.RequestMatcher
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.ObjectMapper
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.nio.charset.Charset

/**
 * A4 게스트 본문 상한(BACKEND 1-8). 인증 수준이 선택이나 게스트 허용인 경로([targets])에서 유효한 앱 접근 토큰이 없는 요청의 본문을 잰다.
 * 대상은 기본으로 인증 필터가 [AppRequester]를 남긴 요청이다(두 인증 수준에만 남는다). 공개 인증 경로와 회원 전용 경로는 대상이 아니다.
 *
 * - 길이 헤더가 있으면 그 값만 보고 본문을 읽지 않는다.
 * - 길이 헤더가 없으면(청크 전송) 상한보다 1바이트만 더 읽어 보고, 넘으면 거기서 멈춘다. 넘지 않으면 읽은 바이트를 다음 단계에 그대로 넘긴다.
 *   본문 전체를 메모리에 올리지 않으므로 한 요청이 잡는 메모리는 상한+1바이트까지다.
 * - 막기 단계의 초과는 공통 오류 형식의 413 `PAYLOAD_TOO_LARGE`로 끝내 A1, A3과 본 처리에 닿지 않는다(판정 순서 무효 토큰 거절, A4, A1과 A3).
 *   필터 응답이라 전역 오류 핸들러를 타지 않으므로 같은 형식을 직접 쓴다.
 */
class GuestBodyLimitFilter(
    private val limiter: GuestRequestLimiter,
    private val objectMapper: ObjectMapper,
    private val targets: RequestMatcher = RequestMatcher { AppRequester.of(it) != null },
) : OncePerRequestFilter() {

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain) {
        val limit = if (mayHaveBody(request) && targets.matches(request)) limiter.bodyLimitFor(request) else null
        if (limit == null) {
            filterChain.doFilter(request, response)
            return
        }

        val declared = request.contentLengthLong
        if (declared >= 0) {
            if (limiter.recordBody(request, limit, declared)) return reject(request, response)
            filterChain.doFilter(request, response)
            return
        }

        val readLimit = limit.maxBytes.coerceAtMost(Int.MAX_VALUE - 1L).toInt() + 1
        val head = request.inputStream.readNBytes(readLimit)
        if (limiter.recordBody(request, limit, head.size.toLong())) return reject(request, response)
        // 관측 단계의 초과는 처리를 그대로 이어야 하므로 읽은 앞부분 뒤에 남은 스트림을 잇는다.
        filterChain.doFilter(BufferedBodyRequest(request, head), response)
    }

    private fun reject(request: HttpServletRequest, response: HttpServletResponse) {
        response.status = STATUS
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        // 읽지 않은 본문이 남아 있으니 연결을 다시 쓰지 않게 한다.
        response.setHeader(HttpHeaders.CONNECTION, "close")
        response.writer.write(
            objectMapper.writeValueAsString(
                ApiErrorResponse(status = STATUS, code = CODE, message = MESSAGE, path = request.requestURI),
            ),
        )
    }

    /** 길이 헤더가 0보다 크거나, 길이 헤더 없이 본문을 보낼 수 있는 요청(청크 전송, HTTP/2)만 잰다. */
    private fun mayHaveBody(request: HttpServletRequest): Boolean {
        val declared = request.contentLengthLong
        if (declared > 0) return true
        if (declared == 0L) return false
        return request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null || request.protocol == "HTTP/2.0"
    }

    /** 이미 읽은 [head] 다음에 원래 스트림의 나머지를 잇는 요청. */
    private class BufferedBodyRequest(request: HttpServletRequest, head: ByteArray) : HttpServletRequestWrapper(request) {
        private val stream = PrefixedInputStream(ByteArrayInputStream(head), request.inputStream)

        override fun getInputStream(): ServletInputStream = stream

        override fun getReader(): BufferedReader =
            BufferedReader(InputStreamReader(stream, characterEncoding?.let(Charset::forName) ?: Charsets.UTF_8))
    }

    private class PrefixedInputStream(
        private val head: ByteArrayInputStream,
        private val rest: ServletInputStream,
    ) : ServletInputStream() {
        override fun read(): Int = if (head.available() > 0) head.read() else rest.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (head.available() > 0) return head.read(b, off, len)
            return rest.read(b, off, len)
        }

        override fun isFinished(): Boolean = head.available() == 0 && rest.isFinished

        override fun isReady(): Boolean = head.available() > 0 || rest.isReady

        override fun setReadListener(readListener: ReadListener) = rest.setReadListener(readListener)
    }

    companion object {
        const val STATUS = 413
        const val CODE = "PAYLOAD_TOO_LARGE"
        const val MESSAGE = "요청 본문이 너무 큽니다."
    }
}
