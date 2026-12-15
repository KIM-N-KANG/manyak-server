package com.knk.manyak.credit.scheduler

import com.knk.manyak.credit.repository.CreditLotRepository
import com.knk.manyak.credit.service.CreditWalletService
import com.knk.manyak.global.observability.StructuredLogger
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock

/** 만료 로트를 짧은 지갑별 트랜잭션으로 정리한다. 각 인스턴스의 중복 후보는 서비스의 지갑 잠금 뒤 재조회로 안전하게 건너뛴다. */
@Component
@ConditionalOnProperty(
    name = ["manyak.credit.expiry-cleanup.enabled"],
    havingValue = "true",
    matchIfMissing = true,
)
class CreditExpiryCleanupScheduler(
    private val lotRepository: CreditLotRepository,
    private val walletService: CreditWalletService,
    private val structuredLogger: StructuredLogger,
    @Value("\${manyak.credit.expiry-cleanup.batch-size:1000}") private val batchSize: Int,
    private val clock: Clock = Clock.systemUTC(),
) {
    init {
        require(batchSize > 0) { "만료 정리 배치 크기는 양수여야 합니다: $batchSize" }
    }

    @Scheduled(
        scheduler = "creditExpiryTaskScheduler",
        fixedDelayString = "\${manyak.credit.expiry-cleanup.interval-ms:1000}",
        initialDelayString = "\${manyak.credit.expiry-cleanup.initial-delay-ms:1000}",
    )
    fun run() {
        val startedAt = System.nanoTime()
        try {
            val userIds = lotRepository.findExpiredUserIds(clock.instant(), PageRequest.of(0, batchSize)).distinct()
            var lotsExpired = 0
            var amountExpired = 0L
            var failedWallets = 0
            for (userId in userIds) {
                val remainingLotBudget = batchSize - lotsExpired
                if (remainingLotBudget <= 0) break
                try {
                    val result = walletService.expireDueLots(userId, remainingLotBudget)
                    lotsExpired += result.lotsExpired
                    amountExpired += result.amountExpired
                } catch (exception: Exception) {
                    failedWallets++
                    structuredLogger.event(
                        "credit_expiry_cleanup_wallet_failed",
                        "user_id" to userId,
                        "error" to (exception.message ?: exception::class.simpleName ?: "unknown"),
                    )
                }
            }
            if (userIds.isNotEmpty() || failedWallets > 0) {
                structuredLogger.event(
                    "credit_expiry_cleanup_completed",
                    "wallets_scanned" to userIds.size,
                    "lots_expired" to lotsExpired,
                    "amount_expired" to amountExpired,
                    "failed_wallets" to failedWallets,
                    "batch_size" to batchSize,
                    "duration_ms" to (System.nanoTime() - startedAt) / 1_000_000,
                )
            }
        } catch (exception: Exception) {
            // 예외가 @Scheduled 밖으로 나가면 같은 태스크의 이후 회차가 멈출 수 있어 로깅 후 다음 회차에 재시도한다.
            structuredLogger.event(
                "credit_expiry_cleanup_failed",
                "error" to (exception.message ?: exception::class.simpleName ?: "unknown"),
            )
        }
    }
}
