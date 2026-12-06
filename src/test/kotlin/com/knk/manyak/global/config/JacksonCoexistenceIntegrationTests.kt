package com.knk.manyak.global.config

import com.knk.manyak.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.test.web.servlet.client.RestTestClient
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter
import tools.jackson.databind.ObjectMapper

/**
 * Jackson 2와 Jackson 3의 공존(KNK-2369). App Store Server Library 등이 Jackson 2를 클래스패스에 끌어와도
 * 자동 구성과 우리 매퍼, API 직렬화는 Jackson 3 그대로다. 우리 코드는 Jackson 2를 import하지 않으므로 이름으로만 확인한다.
 */
class JacksonCoexistenceIntegrationTests : IntegrationTest() {
    @Autowired private lateinit var context: ApplicationContext
    @Autowired private lateinit var adapter: RequestMappingHandlerAdapter
    @Autowired private lateinit var client: RestTestClient

    @Test fun `Jackson 2가 클래스패스에 있어도 매퍼 빈과 JSON 변환기는 Jackson 3뿐이다`() {
        val jackson2 = Class.forName("com.fasterxml.jackson.databind.ObjectMapper")

        assertThat(context.getBeanNamesForType(jackson2)).isEmpty()
        assertThat(context.getBeanNamesForType(ObjectMapper::class.java)).hasSize(1)
        // Jackson 2 YAML 변환기는 springdoc(swagger-core)이 들여온 jackson-dataformat-yaml 때문에 전부터 있다. JSON만 본다.
        assertThat(adapter.messageConverters.map { it.javaClass.name })
            .doesNotContain("org.springframework.http.converter.json.MappingJackson2HttpMessageConverter")
            .contains("org.springframework.http.converter.json.JacksonJsonHttpMessageConverter")
    }

    @Test fun `API 응답과 오류 응답은 Jackson 3 매퍼로 직렬화된다`() {
        client.get().uri("/api/v1/credits/products").exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.items[?(@.productId == 'if_5000')]").exists()
        client.post().uri("/api/v1/webhooks/app-store").header("Content-Type", "application/json").body("{}").exchange()
            .expectStatus().isBadRequest.expectBody().jsonPath("$.code").isEqualTo("BAD_REQUEST")
    }
}
