package com.knk.manyak.chat.share

import com.knk.manyak.global.observability.MdcKeys
import com.knk.manyak.global.observability.MdcTaskDecorator
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Semaphore

/** 공유 검수 전용 실행기. 스토리 검수 슬롯을 쓰지 않도록 따로 둔다. 큐가 없어 폴러가 빈 슬롯만큼만 선점한다. */
@Configuration
class ChatShareReviewExecutionConfig {
    @Bean("chatShareReviewExecutor")
    fun executor(@Value("\${manyak.ai.moderation.chat-share-pool-size:2}") poolSize: Int): Executor = ThreadPoolTaskExecutor().apply {
        corePoolSize = poolSize
        maxPoolSize = poolSize
        queueCapacity = 0
        setThreadNamePrefix("chat-share-review-")
        setTaskDecorator(MdcTaskDecorator())
        initialize()
    }
}

/**
 * 공유 검수 폴러(KNK-2500, CHAT BACKEND 4-1-9). 스토리 검수 폴러([com.knk.manyak.story.submission.SubmissionPoller])와 같은 방식이다.
 * 켜기와 끄기는 스토리 검수와 같은 `manyak.ai.moderation.poll-enabled`를 따른다.
 */
@Component
class ChatShareReviewPoller(
    private val store: ChatShareReviewStore,
    private val reviewer: ChatShareReviewer,
    @Qualifier("chatShareReviewExecutor") private val executor: Executor,
    @Value("\${manyak.ai.moderation.chat-share-pool-size:2}") poolSize: Int,
    @Value("\${manyak.ai.moderation.reclaim-after:300s}") private val lease: Duration,
    @Value("\${manyak.ai.moderation.chat-share-timeout:180s}") timeout: Duration,
    @Value("\${manyak.ai.moderation.poll-enabled:true}") private val enabled: Boolean,
) {
    init {
        require(poolSize > 0)
        require(lease > timeout) { "Moderation lease must exceed chat share moderation timeout" }
    }
    private val slots = Semaphore(poolSize)
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${manyak.ai.moderation.poll-interval:1000}")
    fun tick() { if (enabled) poll() }

    @Synchronized
    fun poll() {
        val count = slots.availablePermits()
        if (count == 0 || !slots.tryAcquire(count)) return
        val rows = try { store.claim(Instant.now(), lease, count) } catch (ex: Exception) {
            slots.release(count)
            throw ex
        }
        slots.release(count - rows.size)
        rows.forEach { row ->
            val previous = MDC.getCopyOfContextMap()
            try {
                MDC.put(MdcKeys.REQUEST_ID, UUID.randomUUID().toString())
                executor.execute {
                    try { reviewer.run(row) } finally { slots.release() }
                }
            } catch (ex: RuntimeException) {
                slots.release()
                try { store.release(row) } catch (_: Exception) { /* DB 장애면 임대 만료 뒤 다시 선점한다. */ }
                log.warn("chat_share_review_dispatch_deferred share={} attempt={} error={}", row.id, row.attempt, ex.javaClass.simpleName)
            } finally {
                if (previous != null) MDC.setContextMap(previous) else MDC.clear()
            }
        }
    }
}
