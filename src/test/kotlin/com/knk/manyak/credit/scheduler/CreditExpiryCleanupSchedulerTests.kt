package com.knk.manyak.credit.scheduler

import com.knk.manyak.credit.repository.CreditLotRepository
import com.knk.manyak.credit.service.CreditExpiryResult
import com.knk.manyak.credit.service.CreditWalletService
import com.knk.manyak.global.observability.StructuredLogger
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageRequest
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
        Clock.fixed(now, ZoneOffset.UTC),
        batchSize = 2,
    )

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
}
