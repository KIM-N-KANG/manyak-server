package com.knk.manyak.auth.appversion

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.net.URI

/**
 * 플랫폼별 강제 업데이트 정책(ACCOUNT 6-3). 최소 버전이 비면 그 플랫폼은 아무도 막지 않는다.
 * 형식이 틀린 버전, 최소 버전보다 낮은 권장 버전, 업데이트를 요구하는데 스토어 링크가 없는 설정은 기동에 실패한다.
 */
@ConfigurationProperties("manyak.app-version")
class AppVersionProperties(
    val ios: Policy = Policy(),
    val android: Policy = Policy(),
) {
    /** 요청 플랫폼 판정값(`ios`, `android`)의 정책. 그 밖의 값은 null이다. */
    fun of(platform: String): Policy? = when (platform) {
        "ios" -> ios
        "android" -> android
        else -> null
    }

    class Policy(minimumVersion: String = "", recommendedVersion: String = "", storeUrl: String = "") {
        val minimumVersion: AppVersion? = configured(minimumVersion, "최소 버전")
        val recommendedVersion: AppVersion? = configured(recommendedVersion, "권장 버전")
        val storeUrl: String? = storeUrl.trim().ifEmpty { null }

        init {
            require(this.minimumVersion == null || this.recommendedVersion == null || this.recommendedVersion >= this.minimumVersion) {
                "권장 버전은 최소 버전보다 낮을 수 없습니다."
            }
            require(this.storeUrl != null || (this.minimumVersion == null && this.recommendedVersion == null)) {
                "최소 버전이나 권장 버전을 정하면 스토어 링크가 있어야 합니다."
            }
            require(this.storeUrl == null || isHttpsUrl(this.storeUrl)) {
                "스토어 링크는 host가 있는 절대 https 주소여야 합니다."
            }
        }

        private fun isHttpsUrl(value: String): Boolean = runCatching {
            val uri = URI(value)
            uri.isAbsolute && uri.scheme == "https" && !uri.host.isNullOrEmpty()
        }.getOrDefault(false)

        private fun configured(value: String, label: String): AppVersion? =
            value.trim().takeIf { it.isNotEmpty() }?.let { requireNotNull(AppVersion.parse(it)) { "$label 형식이 잘못됐습니다." } }
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AppVersionProperties::class)
class AppVersionConfig
