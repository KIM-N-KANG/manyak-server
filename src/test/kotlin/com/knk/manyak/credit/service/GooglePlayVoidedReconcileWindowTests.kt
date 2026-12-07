package com.knk.manyak.credit.service

import com.knk.manyak.credit.config.GooglePlayPaymentProperties
import com.knk.manyak.credit.google.GooglePlayClient
import com.knk.manyak.credit.repository.CreditOrderRepository
import com.knk.manyak.global.observability.StructuredLogger
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** PAYMENT 5-5-10 "대사 조회 시작 시각". Google Play는 시작 시각이 정확히 30일 전인 조회를 400으로 거절한다. */
class GooglePlayVoidedReconcileWindowTests {
    @Test
    fun `목록 조회의 시작 시각은 현재 시각의 29일 전이고 30일 전 경계보다 늦다`() {
        val now = Instant.parse("2026-12-06T03:00:00Z")
        val google = mock(GooglePlayClient::class.java)
        val reconciler = GooglePlayVoidedPurchaseReconciler(
            GooglePlayPaymentProperties(serviceAccountJson = "{}", packageName = "app.manyak"),
            google, mock(CreditOrderRepository::class.java), mock(GooglePlayOrderTransactions::class.java),
            mock(GooglePlayPurchaseService::class.java), mock(StructuredLogger::class.java), SimpleMeterRegistry(),
            Clock.fixed(now, ZoneOffset.UTC),
        )

        reconciler.run()

        val start = ArgumentCaptor.forClass(Long::class.java)
        verify(google).listVoidedPurchases(anyString(), start.capture())
        assertThat(Instant.ofEpochMilli(start.value))
            .isEqualTo(now.minus(Duration.ofDays(29)))
            .isAfter(now.minus(Duration.ofDays(30)))
    }
}
