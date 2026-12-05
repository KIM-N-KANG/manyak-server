package com.knk.manyak.auth.social

import com.knk.manyak.auth.config.AuthConfig
import com.knk.manyak.auth.dto.SocialProvider
import com.knk.manyak.auth.event.AppleTokenStoreRequested
import com.knk.manyak.auth.repository.SocialAccountRepository
import com.knk.manyak.global.observability.StructuredLogger
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * 로그인과 연동 뒤 Apple 갱신 토큰을 받아 암호화해 저장한다(KNK-2363, ACCOUNT 4-1-5 "Apple 갱신 토큰 저장", TN3194).
 *
 * 코드가 없거나 그 연동에 이미 토큰이 있으면 아무것도 하지 않고 로그도 남기지 않는다. 그 밖의 결과는
 * `apple_token_exchange` 로그 한 줄이다(저장 INFO, 나머지 WARN). 재시도하지 않고 로그인과 연동 결과를 바꾸지 않는다.
 * 저장은 활성 행에만 한다. 그 사이 연동이 끊겼으면 받은 토큰을 바로 철회하고 `unlinked`로 남긴다.
 */
@Component
class AppleRefreshTokenStorer(
    private val revoker: AppleTokenRevoker,
    private val cipher: AppleTokenCipher,
    private val socialAccounts: SocialAccountRepository,
    private val logger: StructuredLogger,
) {
    fun store(userPublicId: String, appleSubject: String, authorizationCode: String?) {
        if (authorizationCode.isNullOrBlank()) return
        val account = socialAccounts.findByProviderAndProviderUserId(SocialProvider.APPLE, appleSubject)
        if (account?.appleRefreshToken != null) return
        if (!revoker.signingReady || !cipher.enabled) return log(userPublicId, "config_missing")
        val refreshToken = when (val exchanged = revoker.exchange(authorizationCode, appleSubject)) {
            is AppleTokenExchange.Exchanged -> exchanged.refreshToken
            is AppleTokenExchange.Failed -> return log(userPublicId, exchanged.result, exchanged.error)
        }
        val stored = socialAccounts.storeAppleRefreshToken(SocialProvider.APPLE, appleSubject, cipher.encrypt(refreshToken), Instant.now())
        if (stored == 0) {
            // 교환 사이에 탈퇴했다. 받은 토큰을 남겨 두지 않는다.
            return log(userPublicId, "unlinked", revoker.revokeRefreshToken(refreshToken)?.error)
        }
        log(userPublicId, "stored")
    }

    fun queueFull(userPublicId: String) = log(userPublicId, "queue_full")

    private fun log(userPublicId: String, result: String, error: String? = null) {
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
            executor.execute { storer.store(event.userPublicId, event.appleSubject, event.authorizationCode) }
        } catch (_: RejectedExecutionException) {
            storer.queueFull(event.userPublicId)
        }
    }
}
