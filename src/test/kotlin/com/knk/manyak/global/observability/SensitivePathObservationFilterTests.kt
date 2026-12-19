package com.knk.manyak.global.observability

import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationHandler
import io.micrometer.observation.ObservationRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention
import org.springframework.http.server.observation.ServerHttpObservationDocumentation
import org.springframework.http.server.observation.ServerRequestObservationContext
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

/** 공유 토큰은 승인되면 열람 권한이라 트레이스의 요청 URL에 원문을 남기지 않는다(KNK-2500). */
class SensitivePathObservationFilterTests {

    private fun stoppedUrl(uri: String): String? {
        var url: String? = null
        val registry = ObservationRegistry.create()
        registry.observationConfig()
            .observationFilter(SensitivePathObservationFilter())
            .observationHandler(object : ObservationHandler<Observation.Context> {
                override fun supportsContext(context: Observation.Context) = true
                override fun onStop(context: Observation.Context) {
                    url = context.getHighCardinalityKeyValue("http.url")?.value
                }
            })
        val context = ServerRequestObservationContext(MockHttpServletRequest("GET", uri), MockHttpServletResponse())
        ServerHttpObservationDocumentation.HTTP_SERVLET_SERVER_REQUESTS
            .observation(null, DefaultServerRequestObservationConvention(), { context }, registry)
            .start().stop()
        return url
    }

    @Test
    fun `공유 열람 요청의 http url에서 공유 토큰을 지운다`() {
        val shareUuid = "3f2504e0-4f89-41d3-9a0c-0305e82c3301"
        assertThat(stoppedUrl("/api/v1/shares/$shareUuid")).isEqualTo("/api/v1/shares/{shareId}")
    }

    @Test
    fun `다른 경로의 http url은 그대로 둔다`() {
        assertThat(stoppedUrl("/api/v1/chats/abc/shares")).isEqualTo("/api/v1/chats/abc/shares")
    }
}
