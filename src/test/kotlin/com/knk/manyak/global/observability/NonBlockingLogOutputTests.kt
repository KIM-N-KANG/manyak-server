package com.knk.manyak.global.observability

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.boot.logging.LoggingInitializationContext
import org.springframework.boot.logging.LoggingSystem
import org.springframework.core.env.StandardEnvironment
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * 운영 로그 설정(logback-spring.xml, prod 프로파일)으로 자식 JVM을 띄워 표준 출력 경로를 시험한다(KNK-2239).
 * 표준 출력을 받는 쪽이 멈추면 요청 스레드가 logback 쓰기에서 기다리던 문제를 재현한다.
 */
class NonBlockingLogOutputTests {

    @Test
    fun `표준 출력을 아무도 읽지 않아도 큐보다 훨씬 많은 로그 호출과 종료가 제한 시간 안에 끝난다`() {
        // stdout과 stderr를 한 PIPE로 두고 읽지 않는다. 컨테이너 런타임이 멈추면 둘 다 막힌다.
        // 파이프 버퍼(수십 KB)가 차면 쓰는 쪽이 막힌다.
        val process = childProcess(UNREAD_LINES).start()

        val finished = process.waitFor(30, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()

        assertThat(finished).withFailMessage { "로그 호출이나 종료가 막혔다" }.isTrue()
        assertThat(process.exitValue()).isZero()
    }

    @Test
    fun `표준 출력이 흐르면 큐 크기 안의 몰림은 빠지지 않고 종료 때 큐에 남은 로그까지 나간다`() {
        // 파일은 쓰기를 막지 않으므로 출력이 흐르는 상태와 같다. 종료가 멈춰도 waitFor 제한 시간 안에 실패한다.
        val output = Files.createTempFile("knk2239", ".log").toFile()
        val process = childProcess(FLOWING_LINES).redirectOutput(output).start()

        val finished = process.waitFor(30, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        assertThat(finished).withFailMessage { "로그 호출이나 종료가 막혔다" }.isTrue()

        val logged = output.readLines().filter { it.contains("\"message\":\"knk2239 line ") }
        assertThat(logged).hasSize(FLOWING_LINES)
        assertThat(logged.last()).contains("knk2239 line ${FLOWING_LINES - 1} ").contains("\"service\":\"manyak-server\"")
    }

    private fun childProcess(lines: Int) = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").path,
        "-cp", System.getProperty("java.class.path"),
        LogOutputChild::class.java.name, lines.toString(),
    ).redirectErrorStream(true)

    companion object {
        const val UNREAD_LINES = 50_000
        // 큐(2048)보다 작은 몰림. 한 스레드가 쉬지 않고 쓰는 속도는 표준 출력 쓰기보다 빨라 큐 크기를 넘기면 버린다.
        const val FLOWING_LINES = 2_000
    }
}

/** 운영 설정으로 로깅을 초기화하고 로그를 쓴 뒤 Spring Boot 종료 경로로 로깅을 멈춘다. */
object LogOutputChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val environment = StandardEnvironment().apply { setActiveProfiles("prod") }
        val loggingSystem = LoggingSystem.get(LogOutputChild::class.java.classLoader)
        loggingSystem.beforeInitialize()
        loggingSystem.initialize(LoggingInitializationContext(environment), "classpath:logback-spring.xml", null)

        val log = LoggerFactory.getLogger("knk2239")
        val padding = "x".repeat(200)
        repeat(args[0].toInt()) { log.info("knk2239 line {} {}", it, padding) }

        loggingSystem.shutdownHandler?.run()
        exitProcess(0)
    }
}
