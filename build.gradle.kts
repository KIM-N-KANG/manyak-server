plugins {
    kotlin("jvm") version "2.3.21"
    kotlin("plugin.spring") version "2.3.21"
    id("org.springframework.boot") version "4.1.3"
    id("io.spring.dependency-management") version "1.1.7"
    kotlin("plugin.jpa") version "2.3.21"
    jacoco
}

group = "com.knk"
version = "0.0.1-SNAPSHOT"
description = "manyak-server"
extra["postgresql.version"] = "42.7.15"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.kafka:spring-kafka")
    testImplementation("org.testcontainers:testcontainers-kafka:2.0.3")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-webflux")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    // OTLP 메트릭(기존)과 트레이스(KNK-1552)를 함께 묶는 스타터. spring-boot-opentelemetry(메트릭 자동구성이
    // 받는 OpenTelemetryProperties 빈), micrometer-registry-otlp, micrometer-tracing-bridge-otel, otlp 익스포터를 포함한다.
    // 추적은 management.tracing.enabled 기본 off라 의존성만으로는 스팬을 만들지 않는다.
    implementation("org.springframework.boot:spring-boot-starter-opentelemetry") {
        // 익스포터 기본 전송은 okhttp 5인데 테스트의 MockWebServer 4.12가 okhttp 4 내부 클래스를 써서 깨진다.
        // JDK HttpClient 전송(sender-jdk)으로 바꿔 okhttp 의존 자체를 뺀다. 이 전송은 HTTP/protobuf만 지원해 transport=http다.
        exclude(group = "io.opentelemetry", module = "opentelemetry-exporter-sender-okhttp")
    }
    runtimeOnly("io.opentelemetry:opentelemetry-exporter-sender-jdk")
    // JDBC 쿼리를 스팬으로 남긴다(datasource-micrometer). Boot는 JDBC 관측을 자동 구성하지 않는다.
    implementation("net.ttddyy.observation:datasource-micrometer-spring-boot:2.3.0")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.0.3")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("net.logstash.logback:logstash-logback-encoder:8.0")
    implementation("io.sentry:sentry-spring-boot-4:8.43.1")
    // 메트릭은 OTLP push로 OTel Collector를 거쳐 AMP에 보낸다(스펙 §4-7). prometheus 레지스트리는 로컬에서
    // /actuator/prometheus로 export 내용을 눈으로 확인하는 용도이며 운영에서는 export를 끈다.
    // 스타터가 runtime으로만 넘겨 OtlpInstanceIdentityTests 등 컴파일 참조가 안 된다. 메트릭 레지스트리는 명시한다.
    implementation("io.micrometer:micrometer-registry-otlp")
    implementation("io.micrometer:micrometer-registry-prometheus")
    // 컴파일이 생성한 인물 이미지를 S3에 올린다(KNK-966). 스프링 BOM이 관리하지 않아 버전을 명시한다.
    implementation("software.amazon.awssdk:cloudwatch:2.46.7")
    implementation("software.amazon.awssdk:s3:2.46.7")
    implementation("software.amazon.awssdk:sqs:2.46.7")
    implementation("org.opensearch.client:opensearch-java:3.10.0")
    implementation("software.amazon.awssdk:auth:2.46.7")
    implementation("software.amazon.awssdk:apache-client:2.46.7")
    // 로컬 인덱스 매핑 JSON 파싱용 JSON-B. 전송은 OpenSearch 전용 Jackson 2 매퍼를 사용한다.
    implementation("org.eclipse:yasson:3.0.5")
    testImplementation("org.opensearch:opensearch-testcontainers:4.1.0")
    testImplementation("org.testcontainers:testcontainers:2.0.3")
    // FCM 푸시 발송(KNK-1130). HTTP v1 인증(서비스 계정 OAuth 토큰 발급·갱신)을 SDK에 맡긴다.
    implementation("com.google.firebase:firebase-admin:9.10.0") {
        // FCM만 쓴다. Firestore·Storage 클라이언트는 gRPC·netty·gax를 통째로 끌고 와 jar를 수십 MB 불리므로 뺀다.
        // FirebaseApp 초기화는 이 둘을 참조하지 않는다(FcmConfigTest가 초기화 경로를 고정한다).
        exclude(group = "com.google.cloud", module = "google-cloud-firestore")
        exclude(group = "com.google.cloud", module = "google-cloud-storage")
    }
    // firebase-admin 초기화가 JacksonFactory를 참조하는데, 그 아티팩트는 위에서 뺀 Storage를 통해서만 들어왔다. 직접 든다.
    implementation("com.google.http-client:google-http-client-jackson2:2.1.0")
    // App Store 서명 검증과 App Store Server API 호출(KNK-2369, PAYMENT 결정 29). Apple 공식 라이브러리이며
    // Jackson 2, OkHttp, java-jwt, Bouncy Castle을 끌어온다. Jackson 2는 라이브러리 내부용이고 우리 코드는 Jackson 3만 쓴다.
    implementation("com.apple.itunes.storekit:app-store-server-library:5.2.0")
    // 위 라이브러리의 HTTP 구현. API 클라이언트에 시간 한도를 주려고 요청 실행부를 덮으므로 컴파일에도 둔다. 라이브러리와 같은 버전이다.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 운영 Slack 알림의 앱 요청 국가(platform 2-2). DB-IP Lite Country mmdb를 서버 안에서 읽는다. Apache 2.0.
    implementation("com.maxmind.geoip2:geoip2:5.3.0")
    developmentOnly("org.springframework.boot:spring-boot-devtools")
    runtimeOnly("org.postgresql:postgresql")
    testRuntimeOnly("com.h2database:h2")
    testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-starter-data-redis-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
    testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.github.codemonstur:embedded-redis:1.4.3")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    // LauncherSessionListener(EmbeddedRedisLauncherSessionListener)를 컴파일·구현하려면 launcher가 컴파일 클래스패스에 필요하다.
    testImplementation("org.junit.platform:junit-platform-launcher")
    // 모듈 경계 가드(ModuleBoundaryTests, KNK-2054). 바이트코드 임포터로만 쓴다. Boot BOM이 관리하지 않아 버전을 명시한다.
    testImplementation("com.tngtech.archunit:archunit:1.5.1")
}

kotlin {
    compilerOptions {
        // -Xemit-jvm-type-annotations: 컬렉션 원소 제약(`List<@NotBlank @Size(max = 30) String>`)을 살린다(KNK-862).
        // 이 플래그가 없으면 코틀린이 타입 애노테이션을 클래스 파일에 내보내지 않아
        // (`javap -v`에 RuntimeVisibleTypeAnnotations 없음) Hibernate Validator가 원소 제약을 보지 못하고,
        // 검증을 통과한 과길이 값이 저장 단계에서 터져 400이 아니라 500이 된다. 지우면 그 간극이 되살아난다.
        freeCompilerArgs.addAll(
            "-Xjsr305=strict",
            "-Xannotation-default-target=param-property",
            "-Xemit-jvm-type-annotations",
        )
    }
}

allOpen {
    annotation("jakarta.persistence.Entity")
    annotation("jakarta.persistence.MappedSuperclass")
    annotation("jakarta.persistence.Embeddable")
}

tasks.withType<Test> {
    useJUnitPlatform()
    // 통합 테스트는 Spring 컨텍스트를 30개 넘게 캐시에 상주시킨다(각각 앱·Tomcat·H2·커넥션풀).
    // Gradle 기본 힙(512m)으로는 GC에 시간을 뺏겨 CI에서 테스트 클라이언트가 ReadTimeout으로 끊긴다
    // (OOM이 아니라 지연이다 — KNK-686). 러너는 7~16GB이므로 여유를 준다.
    maxHeapSize = "2g"
    // 포크 수(KNK-2059). 컨텍스트 조합이 23개로 줄어(KNK-2053) 포크마다 컨텍스트 캐시, 임베디드 Redis, 컨테이너를 따로 가져도
    // 2g 안에 든다. 로컬 맥(15코어, 48GB) 전체 테스트 3회씩: 포크 1 약 203초, 2 약 128초, 3 약 123초, 9회 모두 실패 0.
    // 3은 2보다 4%만 빨라 로컬 기본값은 2다. `-PtestForks=N`으로 바꾼다. CI(환경변수 CI, 2코어 러너)는 항상 1이다.
    maxParallelForks = if (providers.environmentVariable("CI").isPresent) 1
        else providers.gradleProperty("testForks").map(String::toInt).getOrElse(2)
    // 테스트는 항상 격리된 H2(test 프로파일, Flyway off)로만 돈다. 아래 두 안전장치는
    // @ActiveProfiles("test")를 빠뜨린 통합 테스트가 기본 프로파일(application.yml의 local)로 부팅해
    // datasource가 ${MANYAK_DB_URL}(dev/local Postgres)로 해석되고 Flyway가 실 DB에 도는 격리 유출을 막는다.
    // (개발자 셸에 MANYAK_DB_*가 export돼 있으면 `./gradlew test` 한 번이 실 DB에 마이그레이션을 적용할 수 있다.)
    // 1) 안전 기본값: 프로파일 미지정 시 test로 강제 → H2 + Flyway off.
    systemProperty("spring.profiles.active", "test")
    // 2) 이중 안전장치: 상속된 실 DB 접속정보를 테스트 JVM에서 비운다. test 외 프로파일로 새더라도
    //    실 DB 대신 빈 URL로 즉시 실패하게 만들어 실 DB를 절대 건드리지 않는다.
    environment("MANYAK_DB_URL", "")
    environment("MANYAK_DB_USERNAME", "")
    environment("MANYAK_DB_PASSWORD", "")
    // 3) Spring Boot 표준 env도 차단: SPRING_DATASOURCE_*·SPRING_FLYWAY_*는 relaxed binding으로
    //    application-test.yml의 H2·flyway off 설정보다 우선하므로, export돼 있으면 test 프로파일이어도
    //    테스트가 외부 DB로 붙거나 Flyway가 되살아난다.
    //    ""로 비우면 빈 값도 유효한 override라 test yml 설정을 지우므로 remove로 아예 제거한다.
    environment.keys.filter { it.startsWith("SPRING_DATASOURCE_") || it.startsWith("SPRING_FLYWAY_") }
        .forEach { environment.remove(it) }
    // 테스트 HTTP 클라이언트(RestTestClient) 메모(KNK-823 → KNK-2058).
    // KNK-823 당시에는 webflux 스타터 때문에 reactor-netty가 감지돼 ReactorClientHttpRequestFactory가 잡힌다고 보고,
    // JVM 전역 풀(HttpResources)이 죽은 keep-alive 커넥션을 내줘 POST가 PrematureCloseException으로 터지는
    // 간헐 실패를 막으려 아래 maxIdleTime=0(풀에 들어간 커넥션을 항상 축출)을 넣었다.
    // 현재는 httpclient5가 클래스패스에 있어(firebase-admin·AWS SDK가 가져옴) RestClient 기본 감지에서
    // HttpComponentsClientHttpRequestFactory가 잡힌다(KNK-2058에서 jstack으로 확인).
    // KNK-2058부터 RestTestClient는 support/NoResponseRetryRestTestClientConfig가 만든 HttpComponents 클라이언트를
    // 명시적으로 쓰며, 응답 기반(503/429) 재시도만 끄고 IOException 재시도는 기본값 그대로 둔다.
    // 아래 설정은 reactor-netty 풀에만 적용되므로 현재 RestTestClient에는 효과가 없을 가능성이 높다.
    systemProperty("reactor.netty.pool.maxIdleTime", "0")
}

// 테스트 커버리지(KNK-2119). test가 끝나면 보고서(XML은 CI 잡 요약, HTML은 사람이 보는 용도)를 만든다.
// toolVersion은 Java 25 클래스 파일을 지원하는 0.8.14로 고정한다(Gradle 기본값보다 새 버전). 측정 대상에서 빼는 클래스는 없다.
jacoco {
    toolVersion = "0.8.14"
}

tasks.test {
    finalizedBy(tasks.jacocoTestReport)
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required = true
        html.required = true
    }
}

tasks.bootJar {
    archiveFileName.set("app.jar")
    // Java 24부터 클래스패스 코드의 네이티브 호출(Netty의 System.loadLibrary)에 JEP 472 경고가 나온다.
    // `java -jar`로 띄우는 실행 jar는 이 매니페스트 속성으로 플래그 없이 허용한다(ALL-UNNAMED만 가능). Java 21은 이 속성을 무시한다(KNK-2095).
    manifest {
        attributes("Enable-Native-Access" to "ALL-UNNAMED")
    }
}

// /actuator/info의 build 절(KNK-2126). OCI 운영 호스트는 호스트가 이미지를 받아 배포하므로 CI가 공개 info의 커밋으로
// 배포 완료를 확인한다. 커밋은 CI의 GITHUB_SHA, 없으면 로컬 git HEAD, .git이 없는 소스 복사 빌드(docker의 runtime
// 단계)는 unknown이다. 빌드 시각은 Spring Boot 기본값대로 함께 들어간다.
val buildCommit: Provider<String> = providers.environmentVariable("GITHUB_SHA").orElse(
    if (file(".git").exists()) {
        providers.exec {
            commandLine("git", "rev-parse", "HEAD")
            isIgnoreExitValue = true
        }.standardOutput.asText.map { it.trim() }
    } else {
        providers.provider { "" }
    },
).map { it.ifBlank { "unknown" } }

springBoot {
    buildInfo {
        properties {
            artifact.set("manyak-server")
            additional.put("commit", buildCommit)
        }
    }
}
