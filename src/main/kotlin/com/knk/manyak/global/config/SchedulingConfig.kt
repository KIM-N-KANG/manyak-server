package com.knk.manyak.global.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler

/**
 * 스프링 스케줄링 활성화. 일반 배치는 단일 스레드에서, 만료 정리는 전용 스레드에서 실행한다.
 *
 * 실제 스케줄 태스크는 각 컴포넌트의 @Scheduled에 있으며, 개별 config로 켜고 끈다(예: 대사는 manyak.credit.reconciliation.enabled).
 */
@Configuration
@EnableScheduling
class SchedulingConfig

@Configuration
class ScheduledTaskConfiguration {
    @Bean("taskScheduler")
    fun taskScheduler(): ThreadPoolTaskScheduler = threadPoolTaskScheduler("manyak-scheduled-")

    /** 만료 cleanup은 다른 주기 작업의 지연에 SLA가 끌려가지 않도록 별도 단일 스레드에서 실행한다. */
    @Bean("creditExpiryTaskScheduler")
    fun creditExpiryTaskScheduler(): ThreadPoolTaskScheduler = threadPoolTaskScheduler("credit-expiry-")

    private fun threadPoolTaskScheduler(threadNamePrefix: String) = ThreadPoolTaskScheduler().apply {
        poolSize = 1
        setThreadNamePrefix(threadNamePrefix)
        setWaitForTasksToCompleteOnShutdown(true)
        setAwaitTerminationSeconds(10)
    }
}
