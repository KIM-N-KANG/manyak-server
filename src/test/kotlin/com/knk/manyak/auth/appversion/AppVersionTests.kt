package com.knk.manyak.auth.appversion

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** ACCOUNT 5-5-11 버전 비교. */
class AppVersionTests {
    @Test
    fun `마케팅 버전은 자리마다 숫자로 비교하고 빠진 자리는 0으로 본다`() {
        assertThat(AppVersion.parse("1.11.0")!!).isGreaterThan(AppVersion.parse("1.2.0")!!)
        assertThat(AppVersion.parse("1.0")).isEqualTo(AppVersion.parse("1.0.0"))
        assertThat(AppVersion.parse("2")).isEqualTo(AppVersion(2, 0, 0))
        assertThat(AppVersion.parse(" 1.0.1 ")).isEqualTo(AppVersion(1, 0, 1))
        assertThat(AppVersion.parse("0.9.9")!!).isLessThan(AppVersion.parse("1.0.0")!!)
        assertThat(AppVersion.parse("1.2")!!.toString()).isEqualTo("1.2.0")
    }

    @Test
    fun `형식이 아닌 값은 비교하지 않는다`() {
        for (value in listOf(null, "", " ", "1.0.0-beta", "1.0.0.1", "v1.0.0", "1..0", "1.0.", "１.０.０", "1234567890.0.0", "1.0.0 (12)")) {
            assertThat(AppVersion.parse(value)).describedAs(value.toString()).isNull()
        }
    }
}
