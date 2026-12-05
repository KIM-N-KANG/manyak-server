package com.knk.manyak.credit.appstore

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.util.X509CertUtils
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.security.cert.CertPathValidator
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.util.Date

/**
 * App Store가 서명한 거래와 서버 알림(JWS)의 검증(4-1-19, 5-1-4). App Store를 호출하지 않는다.
 *
 * 머리글의 `alg`는 ES256만, `x5c`는 말단, 중간, 루트 3개이고 루트는 [root]와 같아야 한다. 말단과 중간 인증서는
 * App Store 서명용 확장을 가져야 한다. 말단 키로 서명을 검증한 뒤에만 본문을 읽고, 본문의 서명 시각(`signedDate`)을
 * 기준으로 사슬의 서명, CA 제약, 유효기간을 검증한다. 실패는 원인을 담지 않은 [AppStoreVerificationException] 하나다.
 */
class AppStoreSignatureVerifier(private val root: X509Certificate, private val mapper: ObjectMapper) {
    fun verify(jws: String): JsonNode = try {
        verifyOrThrow(jws)
    } catch (_: Exception) {
        // 원인 메시지에 인증서와 본문 일부가 섞일 수 있어 기록하지 않고 고정 문구로 바꾼다(5-3-8).
        throw AppStoreVerificationException()
    }

    private fun verifyOrThrow(jws: String): JsonNode {
        val signed = JWSObject.parse(jws)
        require(signed.header.algorithm == JWSAlgorithm.ES256)
        val chain = signed.header.x509CertChain.orEmpty().map { requireNotNull(X509CertUtils.parse(it.decode())) }
        require(chain.size == 3 && chain[2].encoded.contentEquals(root.encoded))
        val (leaf, intermediate) = chain
        require(leaf.getExtensionValue(LEAF_OID) != null && intermediate.getExtensionValue(INTERMEDIATE_OID) != null)
        require(signed.verify(ECDSAVerifier(leaf.publicKey as ECPublicKey)))
        val payload = mapper.readTree(signed.payload.toString())
        val signedDate = payload.path("signedDate")
        require(payload.isObject && signedDate.isIntegralNumber)
        val parameters = PKIXParameters(setOf(TrustAnchor(root, null))).apply {
            // 폐기 확인은 외부 호출이라 하지 않는다. 유효기간은 거래가 서명된 시각 기준이다.
            isRevocationEnabled = false
            date = Date(signedDate.longValue())
        }
        CertPathValidator.getInstance("PKIX")
            .validate(CertificateFactory.getInstance("X.509").generateCertPath(listOf(leaf, intermediate)), parameters)
        return payload
    }

    private companion object {
        /** Apple이 App Store 서명용 말단 인증서에 넣는 확장. */
        const val LEAF_OID = "1.2.840.113635.100.6.11.1"
        /** Apple Worldwide Developer Relations 중간 인증서의 확장. */
        const val INTERMEDIATE_OID = "1.2.840.113635.100.6.2.1"
    }
}

/** 서명, 사슬, 형식 중 어느 검증이 실패했는지 구분하지 않는다. 입력과 원인을 담지 않는다. */
class AppStoreVerificationException : RuntimeException("App Store 서명 검증 실패")
