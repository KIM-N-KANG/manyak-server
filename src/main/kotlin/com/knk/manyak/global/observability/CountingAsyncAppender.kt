package com.knk.manyak.global.observability

import ch.qos.logback.classic.AsyncAppender
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.core.status.OnConsoleStatusListener
import java.util.concurrent.atomic.AtomicLong

/**
 * 표준 출력이 막혀도 로그를 쓰는 스레드가 기다리지 않게 하는 비동기 appender(KNK-2239).
 * 큐가 차면 이벤트를 버리고(neverBlock), 다음에 큐에 자리가 나면 버린 건수를 WARN 한 줄로 남긴다.
 */
class CountingAsyncAppender : AsyncAppender() {
    private val dropped = AtomicLong()

    // ponytail: 여러 스레드가 마지막 한 칸을 동시에 노리면 offer 실패가 세지지 않을 수 있다. 건수는 근사치다.
    override fun append(event: ILoggingEvent) {
        if (remainingCapacity == 0) {
            dropped.incrementAndGet()
            return
        }
        val count = dropped.getAndSet(0)
        if (count > 0) super.append(droppedWarning(count))
        super.append(event)
    }

    /**
     * 출력이 막혀 maxFlushTime 안에 큐를 못 비우면 super.stop()이 WARN 상태를 남기고, Spring Boot의 상태 리스너
     * (OnConsoleStatusListener)가 이를 stderr에 바로 쓴다. stderr도 같은 런타임이 받아 함께 막혀 있으므로
     * 종료가 그 자리에서 멈춘다. 종료 직전에 콘솔 상태 리스너를 떼어 낸다(상태는 상태 관리자에 그대로 남는다).
     */
    override fun stop() {
        val statusManager = context.statusManager
        statusManager.copyOfStatusListenerList.filterIsInstance<OnConsoleStatusListener>().forEach(statusManager::remove)
        super.stop()
    }

    private fun droppedWarning(count: Long): ILoggingEvent {
        val logger = (context as LoggerContext).getLogger(CountingAsyncAppender::class.java)
        return LoggingEvent(
            CountingAsyncAppender::class.java.name, logger, Level.WARN,
            "표준 출력 큐가 가득 차 로그 {}건을 버렸습니다", null, arrayOf(count),
        ).apply { mdcPropertyMap = emptyMap() }
    }
}
