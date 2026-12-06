package com.knk.manyak.auth.service

import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.support.DatabaseCleaner
import com.knk.manyak.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** ACCOUNT 4-2 경계: Google Play 계정 식별값(공개 식별자 문자열의 SHA-256 소문자 16진수)으로 회원 조회(PAYMENT 4-1-22). */
class AccountGooglePlayAccountQueryTests : IntegrationTest() {
    @Autowired private lateinit var accounts: AccountQueryService
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var cleaner: DatabaseCleaner

    @BeforeEach fun clean() = cleaner.cleanAll()

    @Test fun `계정 식별값이 가리키는 활성 회원과 정지 회원을 찾고 탈퇴 회원과 모르는 값은 없음이다`() {
        val active = users.save(User(nickname = "활성 회원"))
        val suspended = users.save(User(nickname = "정지 회원", status = UserStatus.SUSPENDED))
        val deleted = users.save(User(nickname = "탈퇴 회원", status = UserStatus.DELETED))

        assertThat(accounts.userIdOfGooglePlayAccount(sha256(active.publicId))).isEqualTo(active.id)
        assertThat(accounts.userIdOfGooglePlayAccount(sha256(suspended.publicId))).isEqualTo(suspended.id)
        assertThat(accounts.userIdOfGooglePlayAccount(sha256(deleted.publicId))).isNull()
        assertThat(accounts.userIdOfGooglePlayAccount(sha256(UUID.randomUUID()))).isNull()
        assertThat(accounts.userIdOfGooglePlayAccount(sha256(active.publicId).uppercase())).isNull()
        assertThat(accounts.userIdOfGooglePlayAccount("")).isNull()
    }

    private fun sha256(publicId: UUID) =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(publicId.toString().toByteArray()))
}
