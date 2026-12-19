package com.knk.manyak.global.observability

import io.micrometer.common.KeyValue
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationFilter
import org.springframework.http.server.observation.ServerRequestObservationContext
import org.springframework.stereotype.Component

/** HTTP 서버 관측의 `http.url`(트레이스 속성)에서 [SensitivePaths]의 토큰을 지운다. 지표 태그 `uri`는 이미 경로 템플릿이다. */
@Component
class SensitivePathObservationFilter : ObservationFilter {
    override fun map(context: Observation.Context): Observation.Context {
        if (context !is ServerRequestObservationContext) return context
        val url = context.getHighCardinalityKeyValue(HTTP_URL)?.value ?: return context
        val masked = SensitivePaths.mask(url)
        if (masked != url) context.addHighCardinalityKeyValue(KeyValue.of(HTTP_URL, masked))
        return context
    }

    private companion object {
        const val HTTP_URL = "http.url"
    }
}
