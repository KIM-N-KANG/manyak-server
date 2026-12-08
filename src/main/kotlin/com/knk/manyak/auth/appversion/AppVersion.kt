package com.knk.manyak.auth.appversion

/**
 * 강제 업데이트가 비교하는 마케팅 버전(ACCOUNT 4-2-29). 점으로 나눈 0 이상 정수 1~3개이고 빠진 자리는 0으로 본다.
 * iOS 빌드 번호는 Xcode Cloud가 정해 비교 기준으로 쓰지 않는다. 그 밖의 형식(접미사, 네 자리 이상)은 비교하지 않는다.
 */
data class AppVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int =
        compareValuesBy(this, other, AppVersion::major, AppVersion::minor, AppVersion::patch)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val PATTERN = Regex("""[0-9]{1,9}(\.[0-9]{1,9}){0,2}""")

        /** 형식에 맞지 않거나 없으면 null. 앞뒤 공백은 무시한다. */
        fun parse(value: String?): AppVersion? {
            val text = value?.trim()?.takeIf { PATTERN.matches(it) } ?: return null
            val parts = text.split('.').map(String::toInt)
            return AppVersion(parts[0], parts.getOrElse(1) { 0 }, parts.getOrElse(2) { 0 })
        }
    }
}
