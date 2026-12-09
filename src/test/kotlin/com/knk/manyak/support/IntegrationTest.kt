package com.knk.manyak.support

import com.knk.manyak.admin.AdminProbeConfig
import com.knk.manyak.adminkit.audit.AdminAuditLogRepository
import com.knk.manyak.admin.service.AdminEligibilityService
import com.knk.manyak.auth.consent.ConsentTokenStore
import com.knk.manyak.auth.controller.FakeSocialLoginConfig
import com.knk.manyak.auth.repository.SocialAccountRepository
import com.knk.manyak.auth.repository.UserRepository
import com.knk.manyak.chat.repository.StoryChatRepository
import com.knk.manyak.chat.repository.StoryMessageRepository
import com.knk.manyak.chat.config.ChatCompactSettings
import com.knk.manyak.chat.service.ChatGenerationDeadlines
import com.knk.manyak.chat.service.ChatGenerationEvents
import com.knk.manyak.chat.service.ChatGenerationReceivers
import com.knk.manyak.chat.service.ChatGenerationStore
import com.knk.manyak.chat.service.ChatRealtimeImageService
import com.knk.manyak.credit.appstore.AppStoreServerApiClient
import com.knk.manyak.credit.appstore.AppStoreTestRootConfig
import com.knk.manyak.credit.google.GooglePlayClient
import com.knk.manyak.credit.google.GooglePlayRtdnTestKeyConfig
import com.knk.manyak.credit.google.GooglePlayRtdnTestKeys
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.credit.repository.CreditPolicyRepository
import com.knk.manyak.credit.repository.CreditWalletRepository
import com.knk.manyak.credit.service.CreditWalletService
import com.knk.manyak.credit.support.H2CreditAdminLocksConfig
import com.knk.manyak.global.observability.StructuredLogger
import com.knk.manyak.global.observability.aicall.AiCallRecorder
import com.knk.manyak.global.observability.analytics.AnalyticsEventPublisher
import com.knk.manyak.global.observability.analytics.ServerAnalytics
import com.knk.manyak.migration.controller.MigrationIndexEventTestConfig
import com.knk.manyak.push.inbox.DomainNotificationRecorder
import com.knk.manyak.push.inbox.UserNotificationStore
import com.knk.manyak.push.repository.PushCampaignRepository
import com.knk.manyak.push.repository.PushTargetRepository
import com.knk.manyak.story.repository.StoryCreationRequestRepository
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.service.OfficialStoryAccount
import com.knk.manyak.story.submission.SlackSubmissionHeldNotifier
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import java.util.concurrent.Executor

/**
 * 통합 테스트 공용 루트(기본 조합 D, KNK-2053).
 *
 * Spring 테스트 컨텍스트 캐시 키는 클래스에 붙은 설정(속성·`@Import`·목·스파이·중첩 설정·`@DynamicPropertySource`)을
 * 전부 합친 값이다. 클래스마다 조금씩 달라 키가 106개로 갈렸고, 캐시 상한(32)을 넘어 축출·재기동까지 생겼다.
 * 그래서 통합 테스트는 직접 `@SpringBootTest`를 달지 않고 이 클래스나 그 하위 베이스를 상속한다
 * (가드: `SpringBootTestBaseGuardTests`). 같은 베이스를 상속한 클래스는 키가 같아 컨텍스트 하나를 공유한다.
 *
 * 여기 두는 것은 **다른 테스트에 중립인 것**뿐이다.
 * - 스파이는 기본 동작이 실제 빈 그대로이고 테스트마다 자동 reset된다. 스텁이 필요한 테스트는 `@Autowired`로 받아 쓴다.
 *   클래스마다 필요한 스파이만 달면 그 조합만큼 키가 갈리므로, 스파이는 전부 여기 합쳐 둔다.
 * - executor는 스파이다. 예전에 executor를 목으로 바꿔 작업을 멈추던 테스트는 `@BeforeEach`에서
 *   `doNothing().when(executor).execute(any())`로 같은 동작을 재현한다.
 * - `@Import`한 설정은 테스트 전용 엔드포인트·캡처·H2 대체 구현처럼 다른 테스트의 경로를 바꾸지 않는 것만 둔다.
 * - 속성은 꺼져 있던 기능을 켜기만 하는 값(내부 API·웹훅 시크릿·공식 계정 id·스텁 AI)이다. 꺼진 상태를 검증하는
 *   테스트는 [AlternateConfigIntegrationTest]에 모은다.
 * 클래스마다 달라야 하는 동작은 이 설정을 늘리지 말고 토글 가능한 페이크와 `@AfterEach` 원복으로 바꾼다.
 */
@ActiveProfiles("test")
@AutoConfigureRestTestClient
@AutoConfigureMockMvc
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
    properties = [
        "manyak.ai.story.stub=true",
        "manyak.asset.image-base-url=https://cdn.test",
        "manyak.official-user-public-id=${IntegrationTest.OFFICIAL_USER_PUBLIC_ID}",
        "manyak.internal.shared-secret=${IntegrationTest.INTERNAL_SHARED_SECRET}",
        "manyak.payment.groble.webhook-secret=${IntegrationTest.GROBLE_WEBHOOK_SECRET}",
        // Google Play 결제를 켠다. 실제 호출은 아래 GooglePlayClient 목이 막으므로 키는 형식 없는 더미 값이다.
        "manyak.payment.google-play.service-account-json=test-only-service-account",
        "manyak.payment.google-play.package-name=${IntegrationTest.GOOGLE_PLAY_PACKAGE_NAME}",
        // 실시간 알림을 켠다. 검증기는 GooglePlayRtdnTestKeyConfig가 테스트 키를 신뢰하는 것으로 바꾼다.
        "manyak.payment.google-play.rtdn.audience=${GooglePlayRtdnTestKeys.AUDIENCE}",
        "manyak.payment.google-play.rtdn.service-account-email=${GooglePlayRtdnTestKeys.SERVICE_ACCOUNT}",
        // 운영(dev 외) 프로파일의 Google Play 테스트 구매 허용 회원 하나를 켠다. 이 공개 식별자의 회원을 만든 테스트에만 영향이 있다.
        "manyak.payment.google-play.test-accounts=${IntegrationTest.GOOGLE_PLAY_TEST_ACCOUNT}",
        // App Store 결제를 켠다. 서명 검증기는 AppStoreTestRootConfig가 테스트 루트를 신뢰하는 것으로 바꾼다.
        "manyak.payment.app-store.bundle-id=${IntegrationTest.APP_STORE_BUNDLE_ID}",
        "manyak.payment.app-store.app-apple-id=${IntegrationTest.APP_STORE_APP_APPLE_ID}",
        // 운영(dev 외) 프로파일의 Sandbox 허용 회원 하나를 켠다. 이 공개 식별자의 회원을 만든 테스트에만 영향이 있다.
        "manyak.payment.app-store.sandbox-accounts=${IntegrationTest.APP_STORE_SANDBOX_ACCOUNT}",
        // 알림 이력 대사를 켠다. 실제 호출은 아래 AppStoreServerApiClient 목이 막으므로 키는 형식 없는 더미 값이다.
        "manyak.payment.app-store.api.key-id=TESTKEY123",
        "manyak.payment.app-store.api.issuer-id=test-only-issuer",
        "manyak.payment.app-store.api.private-key=test-only-private-key",
        // 강제 업데이트를 켠다. 다른 테스트가 싣는 앱 버전(1.0.0 이상)은 막지 않는다. 미설정 동작은 필터 단위 테스트가 본다.
        "manyak.app-version.ios.minimum-version=1.0.0",
        "manyak.app-version.ios.recommended-version=1.2.0",
        "manyak.app-version.ios.store-url=https://apps.apple.com/app/id0000000000",
        "manyak.app-version.android.minimum-version=1.0.0",
        "manyak.app-version.android.recommended-version=1.2.0",
        // 환경변수(MANYAK_SLACK_FEEDBACK_WEBHOOK_URL·MANYAK_GOOGLE_FORM_FEEDBACK_ID)가 export돼 있어도 외부 발송을 막는다.
        // 인라인 테스트 속성은 OS 환경변수보다 우선한다. 웹훅을 로컬 목 서버로 돌리는 테스트는 @DynamicPropertySource로
        // 덮어쓴다(동적 속성이 인라인 속성보다 우선).
        "manyak.slack.feedback-webhook-url=",
        // 운영 Slack 알림을 켠다. 본문은 OpsSlackCaptureConfig의 가짜가 모으고 실제로 보내지 않는다.
        "manyak.slack.payment-webhook-url=${SlackCapture.HOOK_BASE}payment",
        "manyak.slack.signup-webhook-url=${SlackCapture.HOOK_BASE}signup",
        "manyak.slack.report-webhook-url=${SlackCapture.HOOK_BASE}report",
        "manyak.slack.moderation-webhook-url=${SlackCapture.HOOK_BASE}moderation",
        "manyak.admin.web-base-url=https://admin.test",
        // 가짜 담당자 ID. 쉼표 구분의 공백과 빈 항목을 거르는지도 함께 본다. 환경변수의 실제 ID가 섞이지 않게 덮어쓴다.
        "manyak.slack.mention-user-ids= U000TEST1 ,,U000TEST2",
        "manyak.google-form.feedback.form-id=",
    ],
)
@Import(
    FakeSocialLoginConfig::class,
    H2CreditAdminLocksConfig::class,
    AnalyticsCaptureConfig::class,
    AdminProbeConfig::class,
    MigrationIndexEventTestConfig::class,
    SubmissionApprovalTestSupport::class,
    NoResponseRetryRestTestClientConfig::class,
    AppStoreTestRootConfig::class,
    GooglePlayRtdnTestKeyConfig::class,
    OpsSlackCaptureConfig::class,
)
@MockitoSpyBean(
    types = [
        UserRepository::class,
        SocialAccountRepository::class,
        StoryRepository::class,
        StoryChatRepository::class,
        StoryMessageRepository::class,
        AdminAuditLogRepository::class,
        CreditPolicyRepository::class,
        CreditWalletRepository::class,
        CreditWalletService::class,
        CreditOrderRepository::class,
        PushCampaignRepository::class,
        PushTargetRepository::class,
        UserNotificationStore::class,
        DomainNotificationRecorder::class,
        StoryCreationRequestRepository::class,
        com.knk.manyak.story.repository.StoryCreationStorylineRecommendedInfoRepository::class,
        ConsentTokenStore::class,
        AdminEligibilityService::class,
        com.knk.manyak.auth.service.AdminCandidateQuery::class,
        OfficialStoryAccount::class,
        SlackSubmissionHeldNotifier::class,
        ServerAnalytics::class,
        StructuredLogger::class,
        ChatGenerationEvents::class,
        ChatGenerationReceivers::class,
        ChatGenerationStore::class,
        ChatRealtimeImageService::class,
        StringRedisTemplate::class,
        ChatGenerationDeadlines::class,
        ChatCompactSettings::class,
        AiCallRecorder::class,
        com.knk.manyak.auth.social.AppleTokenRevoker::class,
        com.knk.manyak.auth.social.AppleRefreshTokenStorer::class,
        com.knk.manyak.credit.appstore.AppStoreSignatureVerifier::class,
    ],
)
// Google Play Developer API는 테스트에서 절대 호출하지 않는다. 목이 실제 빈 정의를 대체해 서비스 계정 키도 읽지 않는다.
@MockitoBean(types = [GooglePlayClient::class])
// App Store Server API도 호출하지 않는다. 목이 실제 빈 정의를 대체해 인앱 구매 키도 읽지 않는다.
@MockitoBean(types = [AppStoreServerApiClient::class])
@MockitoSpyBean(name = "capturingAnalyticsEventPublisher", types = [AnalyticsEventPublisher::class])
@MockitoSpyBean(name = "storyModerationExecutor", types = [Executor::class])
@MockitoSpyBean(name = "pushExecutor", types = [Executor::class])
@MockitoSpyBean(name = "appleRevocationExecutor", types = [Executor::class])
@MockitoSpyBean(name = "chatSseExecutor", types = [Executor::class])
abstract class IntegrationTest {
    companion object {
        const val OFFICIAL_USER_PUBLIC_ID = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        const val INTERNAL_SHARED_SECRET = "internal-push-test-secret"
        const val GROBLE_WEBHOOK_SECRET = "test-only-groble-secret"
        const val GOOGLE_PLAY_PACKAGE_NAME = "app.manyak.test"
        const val APP_STORE_BUNDLE_ID = "app.manyak.test.ios"
        const val APP_STORE_APP_APPLE_ID = "1234567890"
        /** 테스트용으로 지어낸 Sandbox 허용 회원 공개 식별자. 실제 계정과 무관하다. */
        const val APP_STORE_SANDBOX_ACCOUNT = "3f6c2a9e-8b1d-4e57-a0c4-7d92e1b56f08"
        /** 테스트용으로 지어낸 Google Play 테스트 구매 허용 회원 공개 식별자. 실제 계정과 무관하다. */
        const val GOOGLE_PLAY_TEST_ACCOUNT = "9a1e5c3b-6d2f-4b8a-b7e0-2c5d8f1a4e63"
    }
}
