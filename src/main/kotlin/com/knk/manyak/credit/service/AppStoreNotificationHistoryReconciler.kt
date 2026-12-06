package com.knk.manyak.credit.service

import com.knk.manyak.credit.appstore.AppStoreServerApiClient
import com.knk.manyak.credit.config.AppStorePaymentProperties
import com.knk.manyak.global.observability.StructuredLogger
import org.springframework.core.env.Environment
import org.springframework.stereotype.Service
import java.time.Clock

/**
 * 4-1-23 App Store 알림 이력 대사. 스케줄러가 고정 지연으로 부르며 예외를 밖으로 내보내지 않는다.
 * 매 실행이 받지 못한 알림의 이력 전체를 다시 읽으므로 실패한 실행과 알림은 다음 실행에서 다시 처리된다.
 * 같은 알림의 재처리는 서버 알림 수신의 주문 상태, 기준 시각, 제공자 참조 유니크가 한 번만 반영한다.
 */
@Service
class AppStoreNotificationHistoryReconciler(
    private val properties: AppStorePaymentProperties,
    private val api: AppStoreServerApiClient,
    private val notifications: AppStoreNotificationService,
    private val structuredLogger: StructuredLogger,
    environment: Environment,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val devProfile = environment.matchesProfiles("dev")

    fun run() {
        if (!properties.apiConfigured(devProfile)) return
        try {
            val end = clock.instant()
            val payloads = api.notificationHistory(end.minus(properties.notificationHistory.lookback), end)
            var failed = 0
            for (signedPayload in payloads) {
                try {
                    notifications.reprocess(signedPayload)
                } catch (_: Exception) {
                    // 알림 하나의 실패는 세고 넘어간다. App Store의 실패 기록이 남아 다음 실행이 다시 읽는다.
                    failed++
                }
            }
            structuredLogger.event("app_store_notification_history_reconciled",
                "notifications_scanned" to payloads.size, "notifications_failed" to failed)
        } catch (exception: Exception) {
            // 원인 메시지에 응답 본문이나 키 정보가 섞일 수 있어 클래스 이름만 남긴다.
            structuredLogger.event("app_store_notification_history_failed", "error" to exception.javaClass.simpleName)
        }
    }
}
