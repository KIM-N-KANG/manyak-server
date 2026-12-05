package com.knk.manyak.auth.social

import com.knk.manyak.auth.config.AuthConfig
import com.knk.manyak.auth.dto.SocialProvider
import com.knk.manyak.auth.event.AppleTokenStoreRequested
import com.knk.manyak.auth.repository.SocialAccountRepository
import com.knk.manyak.auth.service.AccountLockService
import com.knk.manyak.global.observability.StructuredLogger
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * 로그인과 연동 뒤 Apple 갱신 토큰을 받아 암호화해 저장한다(KNK-2363, ACCOUNT 4-1-5 "Apple 갱신 토큰 저장", TN3194).
 *
 * 동의 대기 전에는 요청 안에서 교환만 하고 암호문을 대기에 보관했다가, 동의 완료 뒤 [storeCiphertext]로 저장한다.
 * 코드가 없거나 그 연동에 이미 토큰이 있으면 아무것도 하지 않고 로그도 남기지 않는다. 그 밖의 결과는
 * `apple_token_exchange` 로그 한 줄이다(저장 INFO, 나머지 WARN). 재시도하지 않고 로그인과 연동 결과를 바꾸지 않는다.
 * 저장은 활성 행에만 한다. 그 사이 연동이 끊겼으면 받은 토큰을 바로 철회하고 `unlinked`로 남긴다.
 */
@Component
class AppleRefreshTokenStorer(
    private val revoker: AppleTokenRevoker,
    private val cipher: AppleTokenCipher,
    private val socialAccounts: SocialAccountRepository,
    private val accountLock: AccountLockService,
    private val logger: StructuredLogger,
    transactionManager: PlatformTransactionManager,
) {
    private val storeTransaction = TransactionTemplate(transactionManager)

    /** 소셜 인증 완료와 연동 뒤(커밋 뒤, 전용 실행기): 코드를 교환해 저장한다. */
    fun store(userPublicId: String, appleSubject: String, authorizationCode: String?) {
        val refreshToken = exchangeIfNeeded(userPublicId, appleSubject, authorizationCode) ?: return
        save(userPublicId, appleSubject, cipher.encrypt(refreshToken)) { refreshToken }
    }

    /**
     * 동의 대기 응답 전(요청 안, 동기): 인가 코드 수명(5분)이 대기 수명보다 짧아 미리 교환한다(ACCOUNT 4-1-2).
     * `sub`를 대조한 갱신 토큰의 암호문을 돌려주고, 코드가 없거나 실패하면 null이다. 결과 로그는 [store]와 같다.
     * 신규 신원이면 아직 회원이 없어 [userPublicId]가 null이다.
     */
    fun exchangeForPending(userPublicId: String?, appleSubject: String, authorizationCode: String?): String? =
        exchangeIfNeeded(userPublicId, appleSubject, authorizationCode)?.let(cipher::encrypt)

    /** 동의 완료 뒤(커밋 뒤, 전용 실행기): 대기에 보관한 암호문을 교환 없이 저장한다. 이미 저장된 토큰이 있으면 로그 없이 끝낸다. */
    fun storeCiphertext(userPublicId: String, appleSubject: String, ciphertext: String) {
        if (findApple(appleSubject)?.appleRefreshToken != null) return
        save(userPublicId, appleSubject, ciphertext) { cipher.decrypt(ciphertext) }
    }

    fun queueFull(userPublicId: String) = log(userPublicId, "queue_full")

    /** 코드가 없거나 이미 저장된 토큰이 있으면 로그 없이 null. 설정이 없거나 교환과 대조가 실패하면 WARN 뒤 null. */
    private fun exchangeIfNeeded(userPublicId: String?, appleSubject: String, authorizationCode: String?): String? {
        if (authorizationCode.isNullOrBlank()) return null
        if (findApple(appleSubject)?.appleRefreshToken != null) return null
        if (!revoker.signingReady || !cipher.enabled) return null.also { log(userPublicId, "config_missing") }
        return when (val exchanged = revoker.exchange(authorizationCode, appleSubject)) {
            is AppleTokenExchange.Exchanged -> exchanged.refreshToken
            is AppleTokenExchange.Failed -> null.also { log(userPublicId, exchanged.result, exchanged.error) }
        }
    }

    /**
     * 사용자 행을 잠근 뒤 활성 연동에만 쓴다(ACCOUNT 5-2 "Apple 갱신 토큰 저장"). 탈퇴도 사용자 행을 먼저 잠그고 그 뒤에 Apple 행을
     * 읽으므로, 저장이 앞서면 탈퇴가 이 암호문을 읽어 철회하고, 뒤면 연동이 끊겨 0행이다. 0행이면 받은 토큰을 바로 철회한다.
     */
    private fun save(userPublicId: String, appleSubject: String, ciphertext: String, plain: () -> String?) {
        val stored = storeTransaction.execute {
            val owner = findApple(appleSubject)?.userId ?: return@execute 0
            accountLock.lock(owner)
            socialAccounts.storeAppleRefreshToken(SocialProvider.APPLE, appleSubject, ciphertext, Instant.now())
        } ?: 0
        if (stored == 0) {
            val error = plain()?.let { revoker.revokeRefreshToken(it)?.error }
            return log(userPublicId, "unlinked", error)
        }
        log(userPublicId, "stored")
    }

    private fun findApple(appleSubject: String) =
        socialAccounts.findByProviderAndProviderUserId(SocialProvider.APPLE, appleSubject)

    private fun log(userPublicId: String?, result: String, error: String? = null) {
        val fields = linkedMapOf<String, Any?>("user_public_id" to userPublicId, "result" to result)
        if (error != null) fields["error"] = error
        if (result == "stored") logger.event(EVENT, fields) else logger.warn(EVENT, fields)
    }

    private companion object {
        const val EVENT = "apple_token_exchange"
    }
}

/** 커밋 뒤 철회와 같은 전용 실행기에서 저장한다(ACCOUNT 5-3-5). 트랜잭션 밖에서 발행되면 바로 제출한다. */
@Component
class AppleTokenStoreListener(
    private val storer: AppleRefreshTokenStorer,
    @param:Qualifier(AuthConfig.APPLE_REVOCATION_EXECUTOR) private val executor: Executor,
) {
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    fun onStoreRequested(event: AppleTokenStoreRequested) {
        try {
            executor.execute {
                val ciphertext = event.refreshTokenCiphertext
                if (ciphertext != null) {
                    storer.storeCiphertext(event.userPublicId, event.appleSubject, ciphertext)
                } else {
                    storer.store(event.userPublicId, event.appleSubject, event.authorizationCode)
                }
            }
        } catch (_: RejectedExecutionException) {
            storer.queueFull(event.userPublicId)
        }
    }
}
