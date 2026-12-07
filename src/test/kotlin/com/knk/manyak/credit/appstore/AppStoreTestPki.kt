package com.knk.manyak.credit.appstore

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.util.Base64
import com.nimbusds.jose.util.Base64URL
import com.knk.manyak.credit.config.AppStorePaymentProperties
import com.knk.manyak.credit.config.appStoreSignedDataVerifier
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import tools.jackson.databind.ObjectMapper
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * App Store 서명 검증 테스트의 루트와 사슬(PAYMENT 5-5-1). Apple 사슬과 같은 모양(루트, 중간, 말단, EC P-256)을
 * 테스트 JVM에서 만든다. 개인 키를 저장소에 두지 않으려고 파일 대신 실행 중에 발급한다.
 * 검증기에는 [root]를 주입하고 거래와 알림은 [sign]으로 직접 서명한다.
 */
object AppStoreTestPki {
    private val from = Instant.parse("2020-01-01T00:00:00Z")
    private val until = Instant.parse("2049-12-31T00:00:00Z")

    private class Issued(val cert: X509Certificate, val key: PrivateKey)

    private val rootCa = issue("Test Root", null, ca = true, appleOid = null)
    private val intermediate = issue("Test Intermediate", rootCa, ca = true, appleOid = INTERMEDIATE_OID)
    private val leaf = issue("Test Leaf", intermediate, ca = false, appleOid = LEAF_OID)
    private val otherRoot = issue("Other Root", null, ca = true, appleOid = null)
    private val otherIntermediate = issue("Other Intermediate", otherRoot, ca = true, appleOid = INTERMEDIATE_OID)
    // 닫힌 포트의 OCSP 주소를 가진 사슬. 온라인 확인을 켜면 Apple OCSP 응답 없음과 같은 폐기 상태 미정이 된다.
    private val ocspIntermediate = issue("OCSP Intermediate", rootCa, ca = true, appleOid = INTERMEDIATE_OID, ocsp = UNREACHABLE_OCSP)

    val root: X509Certificate = rootCa.cert

    enum class Chain { VALID, OTHER_ROOT, EXPIRED_LEAF, NO_EXTENSION, UNREACHABLE_OCSP }

    private val chains = mapOf(
        Chain.VALID to listOf(leaf, intermediate, rootCa),
        Chain.OTHER_ROOT to listOf(issue("Other Leaf", otherIntermediate, ca = false, appleOid = LEAF_OID), otherIntermediate, otherRoot),
        // 2021-01-01에 만료된 말단.
        Chain.EXPIRED_LEAF to listOf(
            issue("Expired Leaf", intermediate, ca = false, appleOid = LEAF_OID, until = Instant.parse("2021-01-01T00:00:00Z")),
            intermediate, rootCa,
        ),
        // App Store 서명용 확장이 없는 말단.
        Chain.NO_EXTENSION to listOf(issue("Plain Leaf", intermediate, ca = false, appleOid = null), intermediate, rootCa),
        Chain.UNREACHABLE_OCSP to listOf(
            issue("OCSP Leaf", ocspIntermediate, ca = false, appleOid = LEAF_OID, ocsp = UNREACHABLE_OCSP), ocspIntermediate, rootCa,
        ),
    )

    fun sign(payload: Map<String, Any?>, chain: Chain = Chain.VALID, certificates: Int = 3): String {
        val issued = chains.getValue(chain)
        val header = JWSHeader.Builder(JWSAlgorithm.ES256)
            .x509CertChain(issued.take(certificates).map { Base64.encode(it.cert.encoded) })
            .build()
        return JWSObject(header, Payload(payload)).apply { sign(ECDSASigner(issued.first().key as ECPrivateKey)) }.serialize()
    }

    /** 머리글의 `alg`만 바꾼 서명. `none`은 서명이 비고 `HS256`은 임의 키의 HMAC이다. */
    fun signWithAlgorithm(algorithm: String, payload: Map<String, Any?>): String {
        val x5c = chains.getValue(Chain.VALID).joinToString(",") { "\"${Base64.encode(it.cert.encoded)}\"" }
        val header = Base64URL.encode("""{"alg":"$algorithm","x5c":[$x5c]}""")
        val body = Payload(payload).toBase64URL()
        if (algorithm != "HS256") return "$header.$body."
        val hmac = JWSObject(JWSHeader.Builder(JWSAlgorithm.HS256).build(), Payload(payload))
            .apply { sign(MACSigner(ByteArray(32) { 7 })) }
        return "$header.$body.${hmac.signature}"
    }

    /** [issuer]가 없으면 자체 서명 루트. JDK에 인증서 발급 API가 없어 X.509 v3의 DER을 직접 조립한다. */
    private fun issue(name: String, issuer: Issued?, ca: Boolean, appleOid: String?, until: Instant = this.until, ocsp: String? = null): Issued {
        val keys: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val extensions = buildList {
            // basicConstraints, critical. CA는 cA=TRUE, 말단은 빈 SEQUENCE.
            add(seq(oid("2.5.29.19"), der(0x01, byteArrayOf(-1)), octets(if (ca) seq(der(0x01, byteArrayOf(-1))) else seq())))
            appleOid?.let { add(seq(oid(it), octets(byteArrayOf(0x05, 0x00)))) }
            // authorityInfoAccess의 OCSP 주소(uniformResourceIdentifier [6]).
            ocsp?.let { add(seq(oid("1.3.6.1.5.5.7.1.1"), octets(seq(seq(oid("1.3.6.1.5.5.7.48.1"), der(0x86, it.toByteArray())))))) }
        }
        val tbs = seq(
            der(0xA0, der(0x02, byteArrayOf(2))),
            der(0x02, BigInteger(63, java.util.Random()).add(BigInteger.ONE).toByteArray()),
            seq(oid(ECDSA_SHA256)),
            dn(issuer?.cert?.subjectX500Principal?.name?.removePrefix("CN=") ?: name),
            seq(time(from), time(until)),
            dn(name),
            keys.public.encoded,
            der(0xA3, seq(*extensions.toTypedArray())),
        )
        val signature = Signature.getInstance("SHA256withECDSA")
            .apply { initSign(issuer?.key ?: keys.private); update(tbs) }.sign()
        val cert = seq(tbs, seq(oid(ECDSA_SHA256)), der(0x03, byteArrayOf(0) + signature))
        return Issued(CertificateFactory.getInstance("X.509").generateCertificate(cert.inputStream()) as X509Certificate, keys.private)
    }

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val length = when {
            content.size < 0x80 -> byteArrayOf(content.size.toByte())
            content.size < 0x100 -> byteArrayOf(0x81.toByte(), content.size.toByte())
            else -> byteArrayOf(0x82.toByte(), (content.size shr 8).toByte(), content.size.toByte())
        }
        return byteArrayOf(tag.toByte()) + length + content
    }

    private fun seq(vararg parts: ByteArray) = der(0x30, parts.fold(ByteArray(0)) { all, part -> all + part })
    private fun octets(content: ByteArray) = der(0x04, content)
    private fun dn(cn: String) = seq(der(0x31, seq(oid("2.5.4.3"), der(0x0C, cn.toByteArray()))))
    private fun time(at: Instant) = der(0x17, DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC).format(at).toByteArray())

    private fun oid(dotted: String): ByteArray {
        val arcs = dotted.split(".").map(String::toLong)
        val out = ByteArrayOutputStream().apply { write((arcs[0] * 40 + arcs[1]).toInt()) }
        for (arc in arcs.drop(2)) {
            val groups = generateSequence(arc) { it shr 7 }.takeWhile { it > 0 }.map { (it and 0x7F).toInt() }.toList().ifEmpty { listOf(0) }
            groups.reversed().forEachIndexed { i, group -> out.write(if (i < groups.size - 1) group or 0x80 else group) }
        }
        return der(0x06, out.toByteArray())
    }

    private const val ECDSA_SHA256 = "1.2.840.10045.4.3.2"
    private const val UNREACHABLE_OCSP = "http://127.0.0.1:9/ocsp"
    private const val LEAF_OID = "1.2.840.113635.100.6.11.1"
    private const val INTERMEDIATE_OID = "1.2.840.113635.100.6.2.1"
}

/** 통합 테스트의 검증기는 테스트 루트를 신뢰하고 온라인 폐기 확인을 끈다. 운영 검증기 빈은 그대로 두고 이 빈이 우선한다. */
@TestConfiguration(proxyBeanMethods = false)
class AppStoreTestRootConfig {
    @Bean
    @Primary
    fun testAppStoreSignatureVerifier(properties: AppStorePaymentProperties, mapper: ObjectMapper) = AppStoreSignatureVerifier(
        appStoreSignedDataVerifier(AppStoreTestPki.root, properties, sandbox = false, onlineChecks = false), mapper,
    )
}
