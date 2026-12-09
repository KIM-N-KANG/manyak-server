FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk-alpine AS builder

WORKDIR /app

COPY . .

RUN chmod +x ./gradlew
RUN ./gradlew bootJar --no-daemon

# 운영 Slack 알림의 앱 요청 국가를 정하는 DB-IP IP to Country Lite(CC BY 4.0, platform 2-2). 그 달 파일이 아직 없으면
# 지난달 파일을 받는다. 1MB 이상이고 파일 끝부분에 MaxMind DB 메타데이터 표식이 있어야 채택하고, 아니면 다음 후보로 넘긴다.
# 둘 다 받지 못해도 빌드는 계속하고 서버는 요청 국가만 뺀다. 빌드 플랫폼에서 한 번만 받는다.
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jre-alpine AS geoip

WORKDIR /geoip

COPY docker/geoip/LICENSE.txt LICENSE.txt

RUN marker="$(printf '\253\315\357MaxMind.com')"; \
    month="$(date -u +%Y-%m)"; \
    year="${month%-*}"; number="${month#*-}"; number="${number#0}"; \
    if [ "$number" -eq 1 ]; then previous="$((year - 1))-12"; else previous="$year-$(printf %02d $((number - 1)))"; fi; \
    for version in "$month" "$previous"; do \
      if wget -qO db.mmdb.gz "https://download.db-ip.com/free/dbip-country-lite-$version.mmdb.gz" && gunzip -f db.mmdb.gz \
        && [ "$(wc -c < db.mmdb)" -ge 1048576 ] && tail -c 131072 db.mmdb | grep -qF "$marker"; then \
        mv db.mmdb dbip-country-lite.mmdb; echo "DB-IP 국가 DB $version"; break; \
      fi; \
      echo "warning: DB-IP 국가 DB $version 파일을 받지 못했거나 MaxMind DB 형식이 아닙니다." >&2; \
      rm -f db.mmdb.gz db.mmdb; \
    done; \
    [ -f dbip-country-lite.mmdb ] || echo "warning: DB-IP 국가 DB를 받지 못해 알림의 요청 국가를 뺍니다." >&2

FROM eclipse-temurin:25-jre-alpine AS runtime-base

WORKDIR /app

COPY --from=geoip /geoip /app/geoip

RUN addgroup -S app && adduser -S app -G app

USER app

EXPOSE 8080

# 컨테이너 자체 헬스체크 (alpine busybox wget). ALB/compose 상태 판단에 사용.
HEALTHCHECK --interval=15s --timeout=5s --retries=10 --start-period=60s \
  CMD wget -qO- http://localhost:8080/actuator/health || exit 1

ENTRYPOINT ["java", "-jar", "/app/app.jar"]

# CI는 테스트와 같은 Gradle 실행에서 만든 JAR를 사용해 재컴파일하지 않는다.
FROM runtime-base AS ci-runtime
COPY build/libs/app.jar app.jar

# 마지막 target은 로컬 docker build .용이며 기존처럼 소스에서 bootJar를 만든다.
FROM runtime-base AS runtime
COPY --from=builder /app/build/libs/app.jar app.jar
