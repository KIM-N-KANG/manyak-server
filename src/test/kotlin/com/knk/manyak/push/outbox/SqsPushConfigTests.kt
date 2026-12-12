package com.knk.manyak.push.outbox

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito.mock
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.MapPropertySource
import org.springframework.core.io.ClassPathResource
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.test.context.TestConfiguration
import software.amazon.awssdk.services.sqs.SqsAsyncClient
import tools.jackson.databind.ObjectMapper
import java.time.Duration

class SqsPushConfigTests {
    /**
     * 브로커는 `manyak.push.broker`로 고른다(KNK-2125). 프로필별 기본값은 yml에 있으므로
     * `application.yml`과 `application-{profile}.yml`을 실제 기동처럼 깔아 둔다(프로필 파일이 이긴다).
     * 프로필은 쉼표로 여러 개를 켤 수 있고 뒤에 켠 프로필 파일이 이긴다. 프로필 없음은 시험하지 않는다.
     * 실제 앱은 `spring.profiles.default: local`이라 프로필 없이 띄우면 local이 켜지는데, 이 러너는 그것을 흉내 내지 않는다.
     */
    private fun runner(profile: String) = ApplicationContextRunner()
        .withInitializer { context ->
            val profiles = profile.split(",").filter { it.isNotBlank() }
            context.environment.setActiveProfiles(*profiles.toTypedArray())
            val loader = YamlPropertySourceLoader()
            for (file in profiles.reversed().map { "application-$it.yml" } + "application.yml") {
                val resource = ClassPathResource(file)
                if (resource.exists()) loader.load(file, resource).forEach { context.environment.propertySources.addLast(it) }
            }
        }
        .withUserConfiguration(
            PushBrokerCheck::class.java, SqsPushConfig::class.java, KafkaPushConfig::class.java, PushPublisherConfigTestSettings::class.java,
        )
        .withBean(ObjectMapper::class.java, { ObjectMapper() })
        .withPropertyValues("manyak.push.region=ap-northeast-2")

    @Test
    fun `dev remote도 broker=kafka면 Kafka만 등록하고 큐 URL을 요구하지 않는다`() {
        runner("dev").withPropertyValues("manyak.push.mode=remote", "manyak.push.broker=kafka").run {
            assertThat(it).hasNotFailed().hasSingleBean(PushPublisher::class.java)
            assertThat(it).hasSingleBean(KafkaPushPublisher::class.java).doesNotHaveBean(SqsAsyncClient::class.java)
        }
    }

    @Test
    fun `local remote도 broker=sqs면 SQS만 등록한다`() {
        runner("local").withPropertyValues("manyak.push.mode=remote", "manyak.push.broker=sqs", "manyak.push.queue-url=https://sqs.example.test/push").run {
            assertThat(it).hasNotFailed().hasSingleBean(SqsPushPublisher::class.java).doesNotHaveBean(KafkaPushPublisher::class.java)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["dev", "prod"])
    fun `dev와 prod remote도 broker=sqs면 SQS만 등록하고 전송 제한을 설정한다`(profile: String) {
        runner(profile).withPropertyValues("manyak.push.mode=remote", "manyak.push.broker=sqs", "manyak.push.queue-url=https://sqs.example.test/push")
            .run {
                assertThat(it).hasNotFailed().hasSingleBean(PushPublisher::class.java)
                assertThat(it).hasSingleBean(SqsPushPublisher::class.java).doesNotHaveBean(KafkaPushPublisher::class.java)
                val config = it.getBean(SqsAsyncClient::class.java).serviceClientConfiguration()
                assertThat(config.region().id()).isEqualTo("ap-northeast-2")
                assertThat(config.overrideConfiguration().apiCallTimeout()).hasValue(Duration.ofSeconds(10))
                assertThat(config.overrideConfiguration().apiCallAttemptTimeout()).hasValue(Duration.ofSeconds(5))
            }
    }

    @Test
    fun `local remote는 Kafka만 등록하고 큐 URL을 요구하지 않는다`() {
        runner("local").withPropertyValues("manyak.push.mode=remote").run {
            assertThat(it).hasNotFailed().hasSingleBean(PushPublisher::class.java)
            assertThat(it).hasSingleBean(KafkaPushPublisher::class.java).doesNotHaveBean(SqsAsyncClient::class.java)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["local", "dev", "prod", "test"])
    fun `remote가 아니거나 모드 미설정이면 브로커를 검사하지 않고 발행기도 없다`(profile: String) {
        for (properties in listOf(emptyArray<String>(), arrayOf("manyak.push.mode=local"))) {
            runner(profile).withPropertyValues(*properties).run {
                assertThat(it).hasNotFailed().doesNotHaveBean(PushPublisher::class.java)
                assertThat(it).doesNotHaveBean(SqsAsyncClient::class.java)
            }
        }
    }

    @Test
    fun `test remote는 Kafka 발행기를 등록한다`() {
        // test 프로필도 유효한 브로커(kafka)를 준다. 발행기가 필요 없는 통합 테스트는 발행기를 목으로 바꾼다(KNK-2429).
        runner("test").withPropertyValues("manyak.push.mode=remote").run {
            assertThat(it).hasNotFailed().hasSingleBean(KafkaPushPublisher::class.java)
            assertThat(it).doesNotHaveBean(SqsAsyncClient::class.java)
        }
    }

    // 브로커 기본값은 local 프로필의 kafka뿐이다. remote에서 빠지거나 틀리면 발행기 없이 뜨는 대신 원인이 보이는 오류로 멈춘다(KNK-2429).
    // 스펙 NOTIFICATION 5-5-7의 서버 행: "브로커 미설정", "브로커 값 오류", "브로커 대소문자", "local과 dev 동시 사용"은 아래 시험,
    // "local 브로커 기본값"은 `local remote는 Kafka만 등록하고…`, "로컬 모드의 브로커"는 `remote가 아니거나 모드 미설정이면…`이 덮는다.
    @ParameterizedTest
    @ValueSource(strings = ["dev", "prod"])
    fun `local이 아니면 remote에서 브로커 값이 없을 때 기동에 실패한다`(profile: String) {
        runner(profile).withPropertyValues("manyak.push.mode=remote", "manyak.push.queue-url=https://sqs.example.test/push").run {
            assertThat(it).hasFailed()
            assertThat(it.startupFailure).hasRootCauseMessage("MANYAK_PUSH_BROKER가 필요합니다(kafka 또는 sqs). 현재 값: ''")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["kafak", "rabbitmq", "none", " "])
    fun `remote에서 브로커 값이 kafka나 sqs가 아니면 기동에 실패한다`(broker: String) {
        // withPropertyValues는 값의 앞뒤 공백을 잘라 공백 입력을 시험하지 못한다. 환경 변수처럼 그대로 넣는다.
        runner("prod").withPropertyValues("manyak.push.mode=remote")
            .withInitializer { it.environment.propertySources.addFirst(MapPropertySource("broker", mapOf("manyak.push.broker" to broker))) }
            .run {
                assertThat(it).hasFailed()
                assertThat(it.startupFailure).hasRootCauseMessage("MANYAK_PUSH_BROKER가 필요합니다(kafka 또는 sqs). 현재 값: '$broker'")
            }
    }

    @Test
    fun `브로커 값은 대소문자를 가리지 않는다`() {
        runner("prod").withPropertyValues("manyak.push.mode=remote", "manyak.push.broker=KAFKA").run {
            assertThat(it).hasNotFailed().hasSingleBean(KafkaPushPublisher::class.java).doesNotHaveBean(SqsAsyncClient::class.java)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["local,dev", "dev,local"])
    fun `local과 dev를 함께 켜면 순서와 상관없이 local 기본값 kafka로 발행한다`(profiles: String) {
        runner(profiles).withPropertyValues("manyak.push.mode=remote").run {
            assertThat(it).hasNotFailed().hasSingleBean(KafkaPushPublisher::class.java).doesNotHaveBean(SqsAsyncClient::class.java)
        }
    }

    @Test
    fun `브로커 오류는 발행기를 찾지 못한 릴레이보다 먼저 보인다`() {
        // 브로커가 틀리면 발행기 빈이 없어 릴레이 생성이 NoSuchBeanDefinitionException으로 먼저 실패할 수 있다.
        // 등록 순서로 우연히 통과하지 않도록 릴레이를 검사보다 먼저 등록한다.
        ApplicationContextRunner()
            .withUserConfiguration(PushOutboxRelay::class.java, PushBrokerCheck::class.java, PushPublisherConfigTestSettings::class.java)
            .withBean(PushOutboxStore::class.java, { mock(PushOutboxStore::class.java) })
            .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
            .withPropertyValues("manyak.push.mode=remote").run {
                assertThat(it).hasFailed()
                assertThat(it.startupFailure).hasRootCauseMessage("MANYAK_PUSH_BROKER가 필요합니다(kafka 또는 sqs). 현재 값: ''")
            }
    }

    @Test
    fun `dev remote는 큐 URL이 누락되거나 공백이면 기동 실패한다`() {
        for (properties in listOf(emptyArray<String>(), arrayOf("manyak.push.queue-url="), arrayOf("manyak.push.queue-url=   "))) {
            runner("dev").withPropertyValues("manyak.push.mode=remote", "manyak.push.broker=sqs").withPropertyValues(*properties).run {
                assertThat(it).hasFailed()
                assertThat(it.startupFailure).hasRootCauseMessage("manyak.push.queue-url must not be blank in remote mode")
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["10s", "9s"])
    fun `아웃박스 전송 제한이 SQS 호출 제한 이하이면 기동 실패한다`(timeout: String) {
        runner("dev").withPropertyValues(
            "manyak.push.mode=remote", "manyak.push.broker=sqs", "manyak.push.queue-url=https://sqs.example.test/push",
            "manyak.push.outbox.send-timeout=$timeout",
        ).run {
            assertThat(it).hasFailed()
            assertThat(it.startupFailure).hasRootCauseMessage("outbox send-timeout must exceed SQS apiCallTimeout (10s)")
        }
    }

}

@TestConfiguration(proxyBeanMethods = false)
@EnableConfigurationProperties(PushOutboxProperties::class)
class PushPublisherConfigTestSettings
