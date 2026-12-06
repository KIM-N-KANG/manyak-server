package com.knk.manyak.credit.appstore

import com.apple.itunes.storekit.verification.SignedDataVerifier
import com.apple.itunes.storekit.verification.VerificationException
import com.apple.itunes.storekit.verification.VerificationStatus
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.Base64

/**
 * App Store가 서명한 거래와 서버 알림(JWS)의 검증(4-1-19, 5-1-4). Apple 공식 [SignedDataVerifier]가 ES256, 사슬,
 * App Store 서명용 확장, 서명, 인증서 폐기(온라인 확인)를 검증한다.
 *
 * 번들, 환경, 앱 Apple ID의 불일치(`INVALID_APP_IDENTIFIER`, `INVALID_ENVIRONMENT`)는 서명 검증을 통과한 뒤에만 나온다.
 * 이 둘은 거절하지 않고 내용을 돌려줘 구매는 400, 알림은 무시로 판정하는 기존 규칙에 맡긴다.
 * 내용은 검증된 JWS의 본문을 우리 Jackson 3로 다시 읽는다. 라이브러리의 Jackson 2 모델은 쓰지 않는다.
 * 폐기 여부를 확인하지 못한 실패는 [AppStoreRevocationUncheckedException], 나머지는 [AppStoreVerificationException]이다.
 */
class AppStoreSignatureVerifier(private val verifier: SignedDataVerifier, private val mapper: ObjectMapper) {
    fun verifyTransaction(jws: String): JsonNode = verify(jws) { verifier.verifyAndDecodeTransaction(it) }

    fun verifyNotification(jws: String): JsonNode = verify(jws) { verifier.verifyAndDecodeNotification(it) }

    private fun verify(jws: String, check: (String) -> Unit): JsonNode {
        try {
            check(jws)
        } catch (exception: VerificationException) {
            when (exception.status) {
                VerificationStatus.RETRYABLE_VERIFICATION_FAILURE -> throw AppStoreRevocationUncheckedException()
                VerificationStatus.INVALID_APP_IDENTIFIER, VerificationStatus.INVALID_ENVIRONMENT -> Unit
                // 원인 메시지에 인증서와 본문 일부가 섞일 수 있어 기록하지 않고 고정 문구로 바꾼다(5-3-8).
                else -> throw AppStoreVerificationException()
            }
        } catch (_: Exception) {
            throw AppStoreVerificationException()
        }
        val payload = try {
            mapper.readTree(Base64.getUrlDecoder().decode(jws.split(".")[1]))
        } catch (_: Exception) {
            throw AppStoreVerificationException()
        }
        // 서명 시각이 없는 내용은 형식 오류로 본다. 서버 알림의 기준 시각에 쓴다.
        if (!payload.isObject || !payload.path("signedDate").isIntegralNumber) throw AppStoreVerificationException()
        return payload
    }
}

/** 서명, 사슬, 형식 중 어느 검증이 실패했는지 구분하지 않는다. 입력과 원인을 담지 않는다. */
class AppStoreVerificationException : RuntimeException("App Store 서명 검증 실패")

/** Apple OCSP에 닿지 못해 인증서 폐기 여부를 확인하지 못했다. 다시 시도할 수 있다(5-3-3). 원인을 담지 않는다. */
class AppStoreRevocationUncheckedException : RuntimeException("App Store 인증서 폐기 확인 실패")
