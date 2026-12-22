package com.knk.manyak.global.observability.sentry

import com.knk.manyak.global.observability.MdcKeys
import io.sentry.Hint
import io.sentry.SentryEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SentryMdcEventProcessorTests {

    private val processor = SentryMdcEventProcessor()

    @AfterEach
    fun tearDown() {
        MDC.clear()
    }

    @Test
    fun `공유 열람 event와 transaction의 URL에는 공유 토큰을 남기지 않는다`() {
        val shareUuid = "3f2504e0-4f89-41d3-9a0c-0305e82c3301"
        val event = SentryEvent().apply { request = io.sentry.protocol.Request().apply { url = "https://api.example.com/api/v1/shares/$shareUuid" } }
        processor.process(event, Hint())
        assertEquals("https://api.example.com/api/v1/shares/{shareId}", event.request!!.url)

        val transaction = io.sentry.protocol.SentryTransaction(
            "test", 1.0, 2.0, emptyList(), emptyMap(), io.sentry.protocol.TransactionInfo("url"),
        ).apply { request = io.sentry.protocol.Request().apply { url = "/api/v1/shares/$shareUuid" } }
        processor.process(transaction, Hint())
        assertEquals("/api/v1/shares/{shareId}", transaction.request!!.url)
    }

    @Test
    fun `소셜 인증 Sentry 요청에는 동의 코드와 ID 토큰 본문을 싣지 않는다`() {
        val request = io.sentry.protocol.Request().apply {
            url = "https://api.example.com/api/v1/auth/social/complete"
            headers = mapOf("X-Manyak-Consent-Token" to "secret-code", "Content-Type" to "application/json")
            data = "private-id-token"
            queryString = "private-query"
        }
        val event = SentryEvent().apply { this.request = request }
        processor.process(event, Hint())
        assertNull(event.request!!.data)
        assertNull(event.request!!.queryString)
        assertNull(event.request!!.headers?.get("X-Manyak-Consent-Token"))
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = [
        "/api/v1/auth/social/google", "/api/v1/auth/social/kakao", "/api/v1/auth/social/complete",
        "/api/v1/auth/login/google", "/api/v1/auth/login/kakao",
        "/api/v1/admin/auth/login/google",
        "/api/v1/auth/token/refresh", "/api/v1/auth/logout",
        "/api/v1/auth/links/reauth", "/api/v1/auth/links/google", "/api/v1/auth/links/kakao",
        "/api/v1/auth/social/unknown", "/api/v1/auth/links/unknown",
        "/api/v1/auth/links/KaKaO",
        "/api/v1/auth/social/apple", "/api/v1/auth/login/apple", "/api/v1/auth/links/apple",
    ])
    fun `스펙 5-4-8 인증 경로의 event와 transaction에서 요청 필드 4종을 제거한다`(path: String) {
        for (url in listOf("https://api.example.com$path?source=test", path)) {
            assertRequestPolicy(url, scrub = true)
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(strings = ["GET", "POST"])
    fun `삭제된 핸드오프 경로는 메서드와 무관하게 기본 수집한다`(method: String?) {
        for (path in listOf("/api/v1/auth/handoffs", "/api/v1/auth/handoffs/status")) {
            for (url in listOf(path, "https://api.example.com$path")) {
                assertRequestPolicy(url, scrub = false, method = method)
            }
        }
    }

    @Test
    fun `회원 탈퇴 요청은 Apple 인가 코드가 있을 수 있어 요청 필드를 제거하고 같은 경로의 다른 메서드는 보존한다`() {
        // ACCOUNT 5-4-8: 회원 탈퇴 경로의 본문에는 appleAuthorizationCode가 실린다(KNK-2363).
        for (url in listOf("/api/v1/users/me", "https://api.example.com/api/v1/users/me")) {
            assertRequestPolicy(url, scrub = true, method = "DELETE")
            assertRequestPolicy(url, scrub = true, method = "delete")
            assertRequestPolicy(url, scrub = false, method = "PATCH")
        }
        assertRequestPolicy("/api/v1/users/me/personas", scrub = false, method = "DELETE")
    }

    @Test
    fun `스토리 채팅과 URL 일부만 일치하는 일반 요청의 관측 필드는 보존한다`() {
        for (url in listOf(
            "https://api.example.com/api/v1/stories",
            "https://api.example.com/api/v1/chats",
            "https://api.example.com/api/v1/auth/me",
            "https://api.example.com/api/v1/stories?next=/api/v1/auth/social/complete",
            "https://api.example.com/api/v1/auth/social/complete/extra",
            "https://api.example.com/api/v1/auth/links/kakao/extra",
            "https://api.example.com/prefix/api/v1/auth/social/google",
            "not a valid URI /api/v1/auth/social/complete",
        )) assertRequestPolicy(url, scrub = false)
    }

    @Test
    fun `모든 event와 transaction은 URL과 무관하게 대소문자별 내부 시크릿 헤더만 제거한다`() {
        for (url in listOf(null, "/internal/users/test/push-eligibility", "/api/v1/stories", "not a valid URI", "mailto:test@example.com")) {
            fun request() = io.sentry.protocol.Request().apply {
                this.url = url
                headers = mapOf(
                    "X-Manyak-Internal-Secret" to "test-secret",
                    "x-manyak-internal-secret" to "test-secret",
                    "X-MaNyAk-InTeRnAl-SeCrEt" to "test-secret",
                    "X-Test" to "keep",
                )
                data = "keep-body"
                cookies = "keep-cookie"
                queryString = "keep-query"
            }
            val event = SentryEvent().apply { this.request = request() }
            val transaction = io.sentry.protocol.SentryTransaction(
                "test", 1.0, 2.0, emptyList(), emptyMap(), io.sentry.protocol.TransactionInfo("url"),
            ).apply { this.request = request() }
            processor.process(event, Hint())
            processor.process(transaction, Hint())
            for (actual in listOf(event.request!!, transaction.request!!)) {
                assertEquals(mapOf("X-Test" to "keep"), actual.headers)
                assertEquals("keep-body", actual.data)
                assertEquals("keep-cookie", actual.cookies)
                assertEquals("keep-query", actual.queryString)
            }
        }
    }

    @Test
    fun `공개 중단 event와 transaction은 메모와 입력 사유를 수집하지 않는다`() {
        fun request() = io.sentry.protocol.Request().apply {
            url = "/api/v1/admin/moderation/stories/not-a-uuid/takedown"
            data = "private memo and reason detail"
            queryString = "memo=private"
        }
        val event = SentryEvent().apply { this.request = request() }
        val transaction = io.sentry.protocol.SentryTransaction(
            "test", 1.0, 2.0, emptyList(), emptyMap(), io.sentry.protocol.TransactionInfo("url"),
        ).apply { this.request = request() }
        processor.process(event, Hint())
        processor.process(transaction, Hint())
        for (r in listOf(event.request!!, transaction.request!!)) {
            assertNull(r.data)
            assertNull(r.queryString)
        }
    }

    private fun assertRequestPolicy(url: String, scrub: Boolean, method: String? = null) {
        fun request() = io.sentry.protocol.Request().apply {
            this.url = url
            this.method = method
            data = "test-body"
            headers = mapOf("X-Test" to "test-header")
            cookies = "test-cookie"
            queryString = "test-query"
        }
        MDC.put(MdcKeys.REQUEST_ID, "req-scope")
        MDC.put(MdcKeys.SESSION_ID, "session-scope")
        val cause = IllegalStateException("retained-exception")
        val event = SentryEvent(cause).apply { this.request = request(); setTag("existing", "keep") }
        kotlin.test.assertSame(event, processor.process(event, Hint()))
        kotlin.test.assertSame(cause, event.throwable)
        assertEquals("keep", event.getTag("existing"))
        assertEquals("req-scope", event.getTag(MdcKeys.REQUEST_ID))
        assertEquals(mapOf(MdcKeys.SESSION_ID to "session-scope"), event.contexts["identity"])
        val transaction = io.sentry.protocol.SentryTransaction(
            "test-transaction", 1.0, 2.0, emptyList(), emptyMap(), io.sentry.protocol.TransactionInfo("url"),
        ).apply {
            this.request = request()
            setTag(MdcKeys.REQUEST_ID, "existing-request")
            contexts["identity"] = mapOf("session_id" to "existing-session")
        }
        kotlin.test.assertSame(transaction, processor.process(transaction, Hint()))
        assertEquals("existing-request", transaction.getTag(MdcKeys.REQUEST_ID))
        assertEquals(mapOf("session_id" to "existing-session"), transaction.contexts["identity"])
        for (actual in listOf(event.request!!, transaction.request!!)) {
            assertEquals(url, actual.url)
            assertEquals(method, actual.method)
            assertEquals(if (scrub) null else "test-body", actual.data)
            assertEquals(if (scrub) null else "test-cookie", actual.cookies)
            assertEquals(if (scrub) null else "test-query", actual.queryString)
            assertEquals(if (scrub) emptyMap() else mapOf("X-Test" to "test-header"), actual.headers)
        }
    }

    @Test
    fun `request_id는 tag, session·device는 identity context로 부착한다`() {
        MDC.put(MdcKeys.REQUEST_ID, "req_abc")
        MDC.put(MdcKeys.SESSION_ID, "sess_1")
        MDC.put(MdcKeys.DEVICE_ID_HASH, "device_hash_x")

        val event = processor.process(SentryEvent(), Hint())

        assertEquals("req_abc", event.getTag(MdcKeys.REQUEST_ID))
        @Suppress("UNCHECKED_CAST")
        val identity = event.contexts["identity"] as Map<String, Any>
        assertEquals("sess_1", identity[MdcKeys.SESSION_ID])
        assertEquals("device_hash_x", identity[MdcKeys.DEVICE_ID_HASH])
    }

    @Test
    fun `unknown 값과 미설정 키는 부착하지 않는다`() {
        MDC.put(MdcKeys.REQUEST_ID, "req_only")
        MDC.put(MdcKeys.SESSION_ID, "unknown")

        val event = processor.process(SentryEvent(), Hint())

        assertEquals("req_only", event.getTag(MdcKeys.REQUEST_ID))
        assertNull(event.contexts["identity"])
    }
    @Test fun `공지 제목 본문 사유와 검색어는 Sentry 요청에서 제거한다`() {
        for (path in listOf("/api/v1/admin/notices", "/api/v1/admin/notices/uuid/publish")) {
            val request = io.sentry.protocol.Request().apply { url = "https://api.test$path"; data = "notice-body"; queryString = "q=notice-title" }
            val event = processor.process(SentryEvent().apply { this.request = request }, Hint())
            assertNull(event.request!!.data)
            assertNull(event.request!!.queryString)
            assertEquals("https://api.test$path", event.request!!.url)
        }
    }

}
