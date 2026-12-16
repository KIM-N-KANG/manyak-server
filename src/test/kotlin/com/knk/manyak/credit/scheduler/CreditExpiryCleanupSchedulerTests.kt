package com.knk.manyak.credit.scheduler

import com.knk.manyak.credit.repository.CreditLotRepository
import com.knk.manyak.credit.service.CreditExpiryResult
import com.knk.manyak.credit.service.CreditWalletService
import com.knk.manyak.global.observability.StructuredLogger
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class CreditExpiryCleanupSchedulerTests {
    private val lotRepository = mock(CreditLotRepository::class.java)
    private val walletService = mock(CreditWalletService::class.java)
    private val now = Instant.parse("2026-12-14T00:00:00Z")
    private val scheduler = CreditExpiryCleanupScheduler(
        lotRepository,
        walletService,
        StructuredLogger(),
        batchSize = 2,
        clock = Clock.fixed(now, ZoneOffset.UTC),
    )

    @Test
    fun `Clock 빈이 없는 기본 컨텍스트에서도 스케줄러 빈을 만든다`() {
        ApplicationContextRunner()
            .withBean(CreditLotRepository::class.java, { lotRepository })
            .withBean(CreditWalletService::class.java, { walletService })
            .withBean(StructuredLogger::class.java)
            .withBean(CreditExpiryCleanupScheduler::class.java)
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context).hasSingleBean(CreditExpiryCleanupScheduler::class.java)
            }
    }

    @Test
    fun `배치는 후보 회원을 중복 제거하고 회원 실패 뒤에도 다음 회원을 처리한다`() {
        `when`(lotRepository.findExpiredUserIds(now, PageRequest.of(0, 2))).thenReturn(listOf(41L, 41L, 42L))
        `when`(walletService.expireDueLots(41L, 2)).thenThrow(IllegalStateException("temporary failure"))
        `when`(walletService.expireDueLots(42L, 2)).thenReturn(CreditExpiryResult(lotsExpired = 1, amountExpired = 20))

        scheduler.run()

        verify(walletService).expireDueLots(41L, 2)
        verify(walletService).expireDueLots(42L, 2)
    }

    @Test
    fun `배치의 전체 만료 건수를 넘지 않도록 다음 회원에 남은 용량만 전달한다`() {
        `when`(lotRepository.findExpiredUserIds(now, PageRequest.of(0, 2))).thenReturn(listOf(41L, 42L))
        `when`(walletService.expireDueLots(41L, 2)).thenReturn(CreditExpiryResult(lotsExpired = 1, amountExpired = 20))
        `when`(walletService.expireDueLots(42L, 1)).thenReturn(CreditExpiryResult(lotsExpired = 1, amountExpired = 30))

        scheduler.run()

        verify(walletService).expireDueLots(41L, 2)
        verify(walletService).expireDueLots(42L, 1)
    }

    @Test
    fun `만료 정리는 초기 지연과 고정 지연을 각각 1초로 둔다`() {
        val scheduled = CreditExpiryCleanupScheduler::class.java
            .getDeclaredMethod("run")
            .getAnnotation(Scheduled::class.java)

        assertThat(scheduled.initialDelayString)
            .isEqualTo("\${manyak.credit.expiry-cleanup.initial-delay-ms:1000}")
        assertThat(scheduled.fixedDelayString)
            .isEqualTo("\${manyak.credit.expiry-cleanup.interval-ms:1000}")
    }

    @Test
    fun `4900밀리초 배치와 1초 고정 지연은 스캔 직후 만료된 6천 건을 60초 전에 마친다`() {
        val runDurationMs = 4_900L
        val fixedDelayMs = 1_000L
        val batches = 6
        val missedScanDelay = runDurationMs + fixedDelayMs
        val completionMs = missedScanDelay + batches * runDurationMs + (batches - 1) * fixedDelayMs
        val minimumRowsPerMinute = 1_000L * 60_000 / (runDurationMs + fixedDelayMs)

        assertThat(completionMs).isEqualTo(40_300L)
        assertThat(completionMs).isLessThan(60_000L)
        assertThat(minimumRowsPerMinute).isEqualTo(10_169L)
        assertThat(minimumRowsPerMinute).isGreaterThan(6_000L)
    }
}
