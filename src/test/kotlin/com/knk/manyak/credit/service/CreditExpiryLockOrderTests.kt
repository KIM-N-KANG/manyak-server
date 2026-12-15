package com.knk.manyak.credit.service

import com.knk.manyak.auth.dto.AccountStatusView
import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.service.AccountLockService
import com.knk.manyak.credit.repository.CreditLotRepository
import com.knk.manyak.credit.repository.CreditTransactionRepository
import com.knk.manyak.credit.repository.CreditWalletRepository
import org.junit.jupiter.api.Test
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.UUID

/** 만료 정리는 사용자 행을 먼저 잠근 뒤 지갑을 잠가, 사용자 행부터 잡는 경로(초대 제출 등)와 교착하지 않는다. */
class CreditExpiryLockOrderTests {
    private val walletRepository = mock(CreditWalletRepository::class.java)
    private val lotRepository = mock(CreditLotRepository::class.java)
    private val accountLocks = mock(AccountLockService::class.java)
    private val service = CreditWalletService(
        walletRepository,
        mock(CreditTransactionRepository::class.java),
        lotRepository,
        mock(CreditWalletProvisioner::class.java),
        accountLocks,
    )

    @Test
    fun `만료 정리는 사용자 행 잠금 뒤에 지갑을 잠근다`() {
        `when`(accountLocks.lockForShare(41L)).thenReturn(AccountStatusView(41L, UUID.randomUUID(), UserStatus.ACTIVE))

        service.expireDueLots(41L, 10)

        val order = inOrder(accountLocks, walletRepository)
        order.verify(accountLocks).lockForShare(41L)
        order.verify(walletRepository).findByUserIdForUpdate(41L)
    }

    @Test
    fun `회원 행이 없으면 지갑을 잠그지 않는다`() {
        `when`(accountLocks.lockForShare(42L)).thenReturn(null)

        service.expireDueLots(42L, 10)

        verify(walletRepository, never()).findByUserIdForUpdate(42L)
    }
}
