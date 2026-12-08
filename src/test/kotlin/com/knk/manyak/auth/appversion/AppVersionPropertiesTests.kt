package com.knk.manyak.auth.appversion

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** ACCOUNT 5-5-11 정책 설정. 잘못된 설정은 기동에 실패한다. */
class AppVersionPropertiesTests {
    @Test
    fun `비어 있으면 업데이트를 요구하지 않는다`() {
        val policy = AppVersionProperties.Policy()
        assertThat(policy.minimumVersion).isNull()
        assertThat(policy.recommendedVersion).isNull()
        assertThat(policy.storeUrl).isNull()
    }

    @Test
    fun `정한 버전은 세 자리로 읽고 플랫폼 판정값으로 고른다`() {
        val properties = AppVersionProperties(
            ios = AppVersionProperties.Policy("1.0", "1.1.0", "https://apps.apple.com/app/id1"),
            android = AppVersionProperties.Policy(storeUrl = "https://play.google.com/store/apps/details?id=app.manyak"),
        )
        assertThat(properties.of("ios")!!.minimumVersion.toString()).isEqualTo("1.0.0")
        assertThat(properties.of("android")!!.minimumVersion).isNull()
        assertThat(properties.of("web")).isNull()
        assertThat(properties.of("unknown")).isNull()
    }

    @Test
    fun `형식이 틀린 버전, 최소보다 낮은 권장 버전, 링크 없는 요구, host 있는 절대 https가 아닌 링크는 거절한다`() {
        assertThatThrownBy { AppVersionProperties.Policy("1.0.0-beta", storeUrl = "https://x.test") }.hasMessageContaining("최소 버전 형식")
        assertThatThrownBy { AppVersionProperties.Policy(recommendedVersion = "abc", storeUrl = "https://x.test") }.hasMessageContaining("권장 버전 형식")
        assertThatThrownBy { AppVersionProperties.Policy("1.2.0", "1.1.0", "https://x.test") }.hasMessageContaining("최소 버전보다 낮을")
        assertThatThrownBy { AppVersionProperties.Policy("1.0.0") }.hasMessageContaining("스토어 링크")
        assertThatThrownBy { AppVersionProperties.Policy(recommendedVersion = "1.0.0") }.hasMessageContaining("스토어 링크")
        assertThatThrownBy { AppVersionProperties.Policy("1.0.0", storeUrl = "http://x.test") }.hasMessageContaining("https")
        assertThatThrownBy { AppVersionProperties.Policy("1.0.0", storeUrl = "https:foo") }.hasMessageContaining("https")
        assertThatThrownBy { AppVersionProperties.Policy("1.0.0", storeUrl = "https:///path") }.hasMessageContaining("https")
        assertThatThrownBy { AppVersionProperties.Policy("1.0.0", storeUrl = "/app/id1") }.hasMessageContaining("https")
    }
}
