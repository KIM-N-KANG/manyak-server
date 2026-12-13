package com.knk.manyak.global.ratelimit

import com.knk.manyak.global.observability.StructuredLogger
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletRequest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.util.unit.DataSize
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.time.Duration

/**
 * A4 본문 상한의 판정과 읽는 양(BACKEND 1-8). 실제 Tomcat의 길이 헤더와 청크 전송은 [GuestBodyLimitIntegrationTests]가 본다.
 */
class GuestBodyLimitFilterTests {

    private val properties = GuestRequestLimitProperties().apply { a4.mode = RequestLimitMode.BLOCK }
    private val logger = RecordingLogger()
    private val meters = SimpleMeterRegistry()
    private var member = false
    private val mapper = JsonMapper.builder().build()

    private val limiter = GuestRequestLimiter(
        properties = properties,
        resolver = RequesterAddressResolver(properties),
        store = object : RequestLimitStore {
            override fun hit(key: String, window: Duration) = error("A4는 저장소를 쓰지 않는다")
            override fun hitDistinct(key: String, member: String, window: Duration, cap: Long, inflightKey: String?, inflightTtl: Duration, inflightToken: String?) = error("A4는 저장소를 쓰지 않는다")
            override fun releaseDistinct(key: String, member: String, inflightKey: String, inflightToken: String, guardKeys: List<String>) = error("A4는 저장소를 쓰지 않는다")
        },
        hasher = RequesterAddressHasher("test-pepper"),
        logger = logger,
        meterRegistry = meters,
        guestPolicy = { !member },
    )
    private var targeted = true
    private val filter = GuestBodyLimitFilter(limiter, mapper) { targeted }

    private fun chunked(size: Int): Pair<MockHttpServletRequest, CountingStream> {
        val stream = CountingStream(ByteArray(size) { 'a'.code.toByte() })
        val request = object : MockHttpServletRequest("POST", "/api/v1/chats/c1/turns/stream") {
            override fun getInputStream(): ServletInputStream = stream
            override fun getContentLengthLong(): Long = -1
            override fun getContentLength(): Int = -1
        }
        request.addHeader("Transfer-Encoding", "chunked")
        request.remoteAddr = "203.0.113.7"
        return request to stream
    }

    private fun sized(size: Int) = MockHttpServletRequest("POST", "/api/v1/chats/c1/turns/stream").apply {
        setContent(ByteArray(size) { 'a'.code.toByte() })
        remoteAddr = "203.0.113.7"
    }

    private fun run(request: HttpServletRequest): Pair<MockHttpServletResponse, MockFilterChain> {
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter.doFilter(request, response, chain)
        return response to chain
    }

    private fun count(mode: String, result: String): Double =
        meters.find(GuestRequestLimitMeters.DECISIONS).tags("limit", "A4", "mode", mode, "result", result).counter()?.count() ?: 0.0

    @Test
    fun `길이 헤더가 정확히 64 KiB면 통과하고 1바이트 넘으면 본문을 읽지 않고 413이다`() {
        val (exact, exactChain) = run(sized(LIMIT))
        val (over, overChain) = run(sized(LIMIT + 1))

        assertThat(exactChain.request).isNotNull()
        assertThat(exact.status).isEqualTo(200)
        assertThat(overChain.request).isNull()
        assertThat(over.status).isEqualTo(413)
        val body = mapper.readTree(over.contentAsString)
        assertThat(body["status"].asInt()).isEqualTo(413)
        assertThat(body["code"].asText()).isEqualTo("PAYLOAD_TOO_LARGE")
        assertThat(body["message"].asText()).isEqualTo("요청 본문이 너무 큽니다.")
        assertThat(body["details"].size()).isZero()
        assertThat(count("block", "allowed")).isEqualTo(1.0)
        assertThat(count("block", "blocked")).isEqualTo(1.0)
    }

    @Test
    fun `길이 헤더 없는 본문은 상한보다 1바이트만 더 읽고 멈춘다`() {
        val (request, stream) = chunked(1024 * 1024)

        val (response, chain) = run(request)

        assertThat(response.status).isEqualTo(413)
        assertThat(chain.request).isNull()
        assertThat(stream.read).isEqualTo(LIMIT + 1L)
        assertThat(logger.warnings.single().second).containsEntry("limit_id", "A4").containsEntry("mode", "block")
            .containsEntry("count", LIMIT + 1L).containsEntry("limit", LIMIT.toLong())
    }

    @Test
    fun `길이 헤더 없는 64 KiB 본문은 통과하고 다음 단계가 본문 전체를 그대로 읽는다`() {
        val (request, _) = chunked(LIMIT)

        val (response, chain) = run(request)

        assertThat(response.status).isEqualTo(200)
        val passed = chain.request as HttpServletRequest
        assertThat(passed.inputStream.readAllBytes()).hasSize(LIMIT).containsOnly('a'.code.toByte())
    }

    @Test
    fun `관측 단계의 초과는 기록하고 본문을 잃지 않고 넘긴다`() {
        properties.a4.mode = RequestLimitMode.OBSERVE
        val (request, _) = chunked(LIMIT + 10)

        val (response, chain) = run(request)

        assertThat(response.status).isEqualTo(200)
        assertThat((chain.request as HttpServletRequest).inputStream.readAllBytes()).hasSize(LIMIT + 10)
        assertThat(count("observe", "observed")).isEqualTo(1.0)
        assertThat(logger.warnings.single().second).containsEntry("mode", "observe")
    }

    @Test
    fun `회원 요청, 대상 밖 경로, 끔 단계는 재지 않는다`() {
        member = true
        assertThat(run(sized(LIMIT + 1)).first.status).isEqualTo(200)
        member = false
        targeted = false
        assertThat(run(sized(LIMIT + 1)).first.status).isEqualTo(200)
        targeted = true
        properties.a4.mode = RequestLimitMode.OFF
        val (request, stream) = chunked(LIMIT + 1)
        assertThat(run(request).first.status).isEqualTo(200)

        assertThat(stream.read).isZero()
        assertThat(meters.find(GuestRequestLimitMeters.DECISIONS).tags("limit", "A4").counters().sumOf { it.count() }).isZero()
    }

    @Test
    fun `본문이 없는 요청은 재지 않는다`() {
        val (response, chain) = run(MockHttpServletRequest("GET", "/api/v1/stories"))

        assertThat(response.status).isEqualTo(200)
        assertThat(chain.request).isNotNull()
        assertThat(meters.find(GuestRequestLimitMeters.DECISIONS).tags("limit", "A4").counters().sumOf { it.count() }).isZero()
    }

    @Test
    fun `상한 설정을 바꾸면 그 크기로 잰다`() {
        properties.a4.maxSize = DataSize.ofBytes(10)

        assertThat(run(sized(10)).first.status).isEqualTo(200)
        assertThat(run(sized(11)).first.status).isEqualTo(413)
    }

    /** 읽은 바이트 수를 세는 본문 스트림. */
    private class CountingStream(bytes: ByteArray) : ServletInputStream() {
        private val delegate = ByteArrayInputStream(bytes)
        var read = 0L

        override fun read(): Int = delegate.read().also { if (it >= 0) read++ }

        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len).also { if (it > 0) read += it }

        override fun isFinished(): Boolean = delegate.available() == 0

        override fun isReady(): Boolean = true

        override fun setReadListener(readListener: ReadListener) = Unit
    }

    private class RecordingLogger : StructuredLogger() {
        val warnings = mutableListOf<Pair<String, Map<String, Any?>>>()

        override fun warn(eventName: String, fields: Map<String, Any?>) {
            warnings += eventName to fields
        }
    }

    private companion object {
        const val LIMIT = 64 * 1024
    }
}
