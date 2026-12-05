package com.knk.manyak.credit.repository

import com.knk.manyak.credit.entity.CreditOrder
import org.springframework.data.jpa.repository.JpaRepository
import java.util.UUID
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.transaction.annotation.Transactional

interface CreditOrderRepository : JpaRepository<CreditOrder, Long> {
    fun findByPublicId(publicId: UUID): CreditOrder?
    fun findByProviderRef(providerRef: String): CreditOrder?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM CreditOrder o WHERE o.publicId = :publicId")
    fun findByPublicIdForUpdate(publicId: UUID): CreditOrder?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM CreditOrder o WHERE o.providerRef = :providerRef")
    fun findByProviderRefForUpdate(providerRef: String): CreditOrder?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM CreditOrder o WHERE o.id = :id")
    fun findByIdForUpdate(id: Long): CreditOrder?

    /** 소비 대기 토큰이 남은 완료 상태의 Google Play 주문(4-1-21 소비 재시도). */
    @Query(
        "SELECT o FROM CreditOrder o WHERE o.provider = com.knk.manyak.credit.dto.CreditOrderProvider.GOOGLE_PLAY " +
            "AND o.status = com.knk.manyak.credit.dto.CreditOrderStatus.COMPLETED AND o.consumeToken IS NOT NULL ORDER BY o.id",
    )
    fun findGooglePlayConsumePending(): List<CreditOrder>

    @Transactional
    @Modifying
    @Query("UPDATE CreditOrder o SET o.consumeToken = NULL WHERE o.id = :id")
    fun clearConsumeToken(id: Long): Int
}
