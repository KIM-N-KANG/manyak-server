package com.knk.manyak.auth.consent

import com.knk.manyak.auth.dto.TokenResponse
import com.knk.manyak.auth.dto.SocialProvider
import com.knk.manyak.auth.dto.wireValue
import com.knk.manyak.auth.entity.User
import com.knk.manyak.auth.social.SocialAccountRegistrar
import com.knk.manyak.auth.social.SocialLoginService
import com.knk.manyak.auth.social.requireNonceFor
import com.knk.manyak.auth.event.requestAppleTokenStore
import com.knk.manyak.auth.social.AppleRefreshTokenStorer
import org.springframework.context.ApplicationEventPublisher
import com.knk.manyak.auth.social.SocialUserInfo
import com.knk.manyak.global.observability.analytics.AnalyticsErrorType
import com.knk.manyak.global.observability.analytics.ServerAnalytics
import com.knk.manyak.global.observability.SocialAuthPrivacyFilter
import com.knk.manyak.global.error.ApiErrorCodes
import com.knk.manyak.global.error.CodedResponseStatusException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

/** 외부 트랜잭션 없이 계정과 동의의 원자적 저장, 멱등 후속 처리, 코드 소비 순으로 진행한다. */
@Service
class SocialConsentService(
    private val login: SocialLoginService,
    private val registrar: SocialAccountRegistrar,
    private val consents: UserConsentService,
    private val codes: ConsentTokenStore,
    private val analytics: ServerAnalytics,
    private val events: ApplicationEventPublisher,
    private val appleTokens: AppleRefreshTokenStorer,
) {
    fun start(
        provider: SocialProvider,
        idToken: String,
        deviceId: String?,
        nonce: String? = null,
        authorizationCode: String? = null,
    ): SocialAuthResponse = safely {
        // nonce 누락은 형식 오류다. 아래 401 변환에 섞이지 않게 검증 전에 400으로 끊는다.
        requireNonceFor(provider, nonce)
        val info = try {
            login.verifyIdentity(provider, idToken, nonce)
        } catch (_: ResponseStatusException) {
            // JWT 라이브러리의 cause 메시지에 토큰 또는 클레임이 들어갈 수 있다.
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "유효하지 않은 ID 토큰입니다.")
        }
        afterVerification(provider) {
            val user = registrar.findForAuthentication(provider, info)
            val status = consents.authenticationStatus(user?.id)
            if (user != null && !status.terms.needsConsent && !status.privacy.needsConsent && !status.age14.needsConsent) {
                val confirmed = registrar.completeExistingAuthentication(provider, info, UserConsentRequest())
                if (confirmed != null) {
                    val token = login.finishLogin(provider, confirmed, false, deviceId)
                    events.requestAppleTokenStore(provider, confirmed.publicId.toString(), info.providerUserId, authorizationCode)
                    return@afterVerification SocialAuthResponse("COMPLETED", token = token)
                }
            }
            // 조회 후 탈퇴한 경우에도 신규 계약으로 다시 동의를 받는다.
            val current = registrar.findForAuthentication(provider, info)
            // Apple 인가 코드는 대기 수명보다 먼저 만료되므로 대기 응답 전에 교환해 암호문만 보관한다(ACCOUNT 4-1-2).
            // 실패해도 대기 응답은 같다. 교환은 Apple 응답 한도만큼 이 응답을 늦출 수 있다(5-3-5).
            val appleCiphertext = if (provider == SocialProvider.APPLE) {
                appleTokens.exchangeForPending(current?.publicId?.toString(), info.providerUserId, authorizationCode)
            } else null
            val pending = PendingSocialConsent(provider, info.providerUserId, info.email, current?.id, deviceId, appleCiphertext)
            val issued = codes.issue(pending)
            SocialAuthResponse("CONSENT_REQUIRED", consentToken = issued.code, expiresAt = issued.expiresAt,
                isNewUser = current == null, consents = consents.authenticationStatus(current?.id))
        }
    }

    fun complete(code: String?, request: UserConsentRequest, deviceId: String?): TokenResponse = safely {
        val pending = code?.takeIf { it.isNotBlank() }?.let(codes::find)
            ?: throw CodedResponseStatusException(HttpStatus.UNAUTHORIZED, ApiErrorCodes.CONSENT_TOKEN_INVALID,
                "소셜 로그인을 다시 시작해 주세요.")
        afterVerification(pending.provider) {
            consents.validateVersions(request)
            val info = SocialUserInfo(pending.providerUserId, pending.email, null, null)
            val (user, created) = resolve(pending.provider, info, request)
            val sourceDevice = pending.deviceId ?: deviceId
            login.finishLogin(pending.provider, user, created, sourceDevice) {
                codes.consume(requireNotNull(code))
            }.also {
                events.requestAppleTokenStore(pending.provider, user.publicId.toString(), pending.providerUserId,
                    authorizationCode = null, refreshTokenCiphertext = pending.appleRefreshTokenCiphertext)
            }
        }
    }

    private fun <T> afterVerification(provider: SocialProvider, block: () -> T): T = try {
        block()
    } catch (ex: Exception) {
        // 현행 버전·필수 동의 판정은 서비스 검증 실패다. 저장소·후속 처리 장애와 구별한다(ACCOUNT §5-4-9).
        val errorType = if (ex is CodedResponseStatusException && ex.statusCode == HttpStatus.BAD_REQUEST &&
            (ex.errorCode == ApiErrorCodes.CONSENT_VERSION_MISMATCH || ex.errorCode == ApiErrorCodes.CONSENT_REQUIRED_MISSING)
        ) AnalyticsErrorType.VALIDATION else AnalyticsErrorType.SERVER
        analytics.socialLoginFailed(provider.wireValue, errorType)
        throw ex
    }

    private fun resolve(provider: SocialProvider, info: SocialUserInfo, request: UserConsentRequest): Pair<User, Boolean> {
        // 각 실패 트랜잭션이 끝난 뒤 새 조회로 소셜 유니크와 tombstone claim 경합을 복구한다.
        repeat(2) {
            try {
                registrar.completeExistingAuthentication(provider, info, request)?.let { return it to false }
                return registrar.createWithConsents(provider, info, request) to true
            } catch (_: DataIntegrityViolationException) {
                // 원시 예외는 소셜 sub와 이메일을 포함할 수 있어 기록하지 않는다.
            }
        }
        registrar.completeExistingAuthentication(provider, info, request)?.let { return it to false }
        throw ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "서버 오류가 발생했습니다.")
    }

    private fun <T> safely(block: () -> T): T = SocialAuthPrivacyFilter.safely(block)
}
