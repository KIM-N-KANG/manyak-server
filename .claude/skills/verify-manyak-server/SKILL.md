---
name: verify-manyak-server
description: manyak-server API를 사람 없이 실제로 띄워 변경을 확인할 때 사용합니다. 격리된 PostgreSQL, Redis 컨테이너와 local 프로파일 server를 자유 포트로 띄우고, 회원과 관리자 access 토큰을 만들고, 기존 `http/*.http` 파일을 IntelliJ HTTP Client CLI(Docker)로 실행해 JUnit 리포트와 전사를 증거로 남깁니다. "실제로 돌려서 확인해", "로컬에 띄워서 검증", "http 파일 실행", "엔드포인트가 진짜 동작하는지"처럼 H2 테스트를 넘어 실 DB와 Flyway가 적용된 서버에서 동작을 증명해야 할 때 씁니다. `.http` 파일을 새로 쓰거나 고치는 일은 `create-http-verification`을 따르고, 이 스킬은 그 파일을 실행합니다.
---

# manyak-server 실행 검증

`./gradlew test`는 H2와 `flyway.enabled=false`로 돈다(AGENTS.md "테스트와 마이그레이션 검증"). 이 스킬은 실 PostgreSQL 16에 Flyway 전체를 적용한 server를 띄우고 사용자가 부르는 HTTP 경로 그대로 요청해 결과를 남긴다. 모든 명령은 저장소 루트에서 실행한다.

```bash
V=.claude/skills/verify-manyak-server/scripts/verify.sh
```

## 무엇을 쓰나

| 대상 | 방법 |
| --- | --- |
| 기동 | `bootJar`를 `java -jar --spring.profiles.active=local`로 실행. `bootRun`은 쓰지 않는다 |
| 인프라 | `docker run`으로 띄운 `mv-<run>-pg`(postgres:16-alpine), `mv-<run>-redis`(redis:7-alpine). 호스트 포트는 Docker가 고른다. `<run>`은 모든 명령의 두 번째 인자로 필수다 |
| AI | local 프로파일의 스텁(`manyak.ai.{moderation,chat,story}.stub=true`). 실제 AI 서버는 부르지 않는다 |
| 요청 | 기존 `http/*.http`를 `jetbrains/intellij-http-client` 이미지로 실행. 한두 요청은 curl |
| 인증 | 검증 DB에 회원 행을 넣고, 이 실행 전용 JWT 키로 `JwtTokenProvider`와 같은 형식의 토큰을 서명 |

`docker-compose.yml`은 쓰지 않는다. `container_name`이 고정이라 사용자가 띄운 개발 DB와 겹치고 두 실행을 나란히 못 띄운다. 이 스킬의 실행은 이름(`run`)별로 컨테이너, 포트, 상태 디렉터리가 따로라 여러 워커가 동시에 돌려도 된다. **이 스킬이 띄우지 않은 인스턴스(사용자의 8080, dev, 운영)는 몰지 않는다.**

## 실행(Launch)

```bash
$V up <run>            # 예: $V up knk2400
```

- 빈 DB에서 Flyway가 전체 마이그레이션을 적용한다(2026-12-08 기준 131개, 최신 V134, 기동 약 8초).
- `READY run=<run> baseUrl=http://localhost:<port> ...` 줄이 나오면 사용 가능하다. 이 줄은 `/actuator/health/readiness`가 UP일 때만 나온다. PostgreSQL 준비는 TCP `pg_isready`로 확인한다(initdb 중에는 유닉스 소켓만 열려 있다).
- 이미 빌드한 jar로 다시 띄울 때만 `SKIP_BUILD=1 $V up <run>`. 코드를 바꿨으면 빌드를 건너뛰지 않는다.
- 상태와 산출물: `/tmp/manyak-verify/<run>/`(`state.env`, `server.log`, `evidence/`). `MANYAK_VERIFY_ROOT`로 바꿀 수 있다.
- server는 `env -i`로 띄운다. 넘기는 환경 변수는 `PATH`, `HOME`, `TMPDIR`, `LANG`과 기본값 없는 다섯 키(`MANYAK_DB_URL`, `MANYAK_DB_USERNAME`, `MANYAK_DB_PASSWORD`, `MANYAK_AI_BASE_URL`, `MANYAK_CORS_ALLOWED_ORIGINS`), Redis 주소, 실행 전용 `MANYAK_AUTH_JWT_SECRET`뿐이다(스크립트의 `APP_ENV_KEYS`). 셸에 Slack 웹훅, Google Form, Amplitude, Sentry, OTEL, AWS 값이 있어도 넘어가지 않고, 그 키들은 `application.yml` 기본값(빈 값, off)으로 남는다. `.env`는 읽지 않는다. 다른 설정이 필요한 기능은 `up`의 `env -i` 목록과 `APP_ENV_KEYS`에 함께 더해 검증하고, 그 사실을 보고한다. 운영 연동 키는 더하지 않는다.
- server는 `--server.address=127.0.0.1`로 루프백에만 묶는다. ijhttp 컨테이너는 `host.docker.internal`로 닿는다(OrbStack에서 확인).

## 점검(Doctor)

이상해 보이면 먼저 실행한다. 읽기 전용이다.

```bash
$V doctor <run>
```

server 프로세스 생존, 포트를 이 실행의 pid가 점유, `127.0.0.1`에만 바인딩, 실행 중인 server의 실제 환경 변수(`ps -E`)가 허용 목록뿐(외부 연동 키가 있으면 FAIL과 함께 키 이름을 출력), 상태 디렉터리 700과 `state.env` 600, readiness UP, `/actuator/info`의 `build.commit`이 기동 시점 HEAD와 같음, 현재 HEAD가 그대로임, Flyway 실패 이력 없음을 확인한다. HEAD가 바뀌었으면(커밋, 리베이스) 옛 코드를 검증하는 중이니 `down` 후 `up`한다.

## 조작(Drive)

**토큰.** 회원 행을 만들고 access 토큰을 출력한다. `--admin`은 `admin_accounts`에 넣고 `aud=manyak-admin` 관리자 토큰을 만든다. 호출할 때마다 새 회원이 생긴다.

```bash
$V token <run> [닉네임]            # publicId=<UUID> / token=<JWT>
$V token <run> --admin [닉네임]
tok=$($V token <run> | sed -n 's/^token=//p')
```

**`.http` 파일 실행.** `http/` 기준 경로를 준다. 여러 파일을 한 번에 주면 같은 실행에서 전역 변수가 이어진다. `이름=값`은 복사본에서 그 파일의 `@이름 = ...` 선언 줄을 바꾸고 `-V`로도 넘긴다(파일 안 `@` 선언이 `-V`보다 우선하기 때문이다). `@baseUrl`은 자동으로 이 실행의 포트로 바뀐다. 원본 `http/`는 건드리지 않는다.

```bash
$V http <run> story/story-detail.http
$V http <run> chat/chat-stream.http accessToken=$tok otherAccessToken=$tok2
$V http <run> admin/credit.http adminToken=$admin memberId=$memberPublicId
```

끝에 `N requests completed, M have failed tests`와 증거 경로가 나온다. 파일 하나에는 준비 흐름, 핵심 검증, 오류 사례, 자유 조회, 다른 파일의 전역값이 필요한 요청이 섞여 있어 **`RUN FAILED`만 보고 판정하지 않는다.** 바꾼 동작에 해당하는 요청의 `Failed <파일>#<번호> <테스트 이름>`, `AssertionError`, `Unable to get response for <파일>#<번호>` 줄을 읽는다(`grep -E '^(Request|Failed|Unable)|AssertionError' <transcript.txt>`). 실패마다 다음 중 하나로 분류해 보고한다.

- 변경이 깨뜨림: 고친다.
- 파일이 계약보다 낡음: 스펙(하네스 `4-2-CONTRACT.md`)과 대조해 `create-http-verification` 규칙대로 그 요청을 고친다. 단언을 약하게 만들어 통과시키지 않는다.
- 이 환경의 전제 부족: 실제 소셜 ID 토큰, 다른 파일의 전역값, 사람이 간격을 두고 누르는 요청 등. 해당 기능 파일의 `Gotchas`에 있으면 그대로 적고, 없으면 추가한다.

**curl과 SQL.** 한두 요청이나 부수 효과 확인은 직접 한다.

```bash
B=$($V url <run>)   # state.env를 검증해 http://127.0.0.1:<port>만 출력한다. state.env를 source하지 않는다.
curl -s -H "Authorization: Bearer $tok" $B/api/v1/auth/me
$V sql <run> "select count(*) from admin_audit_logs"
```

기능별 경로와 관찰할 결과는 [features/README.md](features/README.md)에 있다. 바꾼 기능의 파일을 먼저 읽는다.

## 증거(Evidence)

- `$V http`는 실행마다 `mktemp -d`로 새로 만든 `/tmp/manyak-verify/<run>/evidence/<시각>.<임의 6자>/`에 `transcript.txt`(요청과 응답 헤더, 본문, 단언 결과)와 `report.xml`(JUnit)을 남긴다. 두 파일 모두 `Authorization` 헤더 값(헤더 이름 대소문자 무관), JWT 모양 문자열, 변수 표의 `...Token` 값을 가린다(`<masked>`, `<jwt>`). 규칙은 `scripts/mask.sed`, 시험은 `scripts/mask-test.sh`다. 규칙을 바꾸면 시험을 함께 고치고 돌린다.
- 상태와 증거 디렉터리는 700, 파일은 600이다. 이미 있으면 현재 사용자 소유인지 확인하고 권한을 맞추며, 심볼릭 링크이거나 소유자가 다르면 거부한다.
- `state.env`, `server.log`, `app.jar`, `transcript.txt`, `report.xml`은 같은 디렉터리의 새 임시 파일에 쓴 뒤 바꿔 넣는다. 목적지가 링크이거나 일반 파일이 아니면 쓰기 전에 거부한다.
- `state.env`는 `source`하지 않는다. 현재 사용자 소유의 600 일반 파일인지 확인하고, 허용 키(`PG_CID`, `REDIS_CID`, `PORT`, `PG_PORT`, `REDIS_PORT`, `PID`, `JWT_SECRET`, `COMMIT`)의 `KEY=VALUE`만 값 형식을 검사해 읽는다. 그 밖의 줄이나 값이 있으면 중단한다.
- 증명 기준: 사용자가 부르는 공개 경로를 쓴다. 상태를 바꾸는 요청은 다른 경로로 다시 읽어 결과를 확인한다(예: 지급 뒤 `/me`의 `creditBalance`, 생성 뒤 상세 조회). 기록이 남아야 하는 동작은 `$V sql`로 행을 확인한다. 상태 코드 200만으로 판정하지 않는다.
- 토큰 서명은 실제 Google, Kakao, Apple 로그인을 대신하는 것이다. 외부 IdP 경계만 건너뛰고 그 뒤의 인증 필터와 사용자 조회는 실제 코드가 처리한다. 로그인, refresh, 소셜 연동 자체를 바꿨다면 이 스킬로 증명되지 않는다고 보고한다.
- 보고에는 실행한 명령, 통과와 실패 개수, 실패 분류, 증거 경로를 적는다.

## 정리(Cleanup)

```bash
$V down <run>
```

`state.env`에 적힌 pid만 끄고(프로세스 이름으로 죽이지 않는다) `up`이 `state.env`에 기록한 정확한 컨테이너 ID(`PG_CID`, `REDIS_CID`)만 지운 뒤 jar, `http` 복사본을 지운다. 이름이나 라벨이 같아도 기록되지 않은 컨테이너는 지우지 않고, `state.env`가 없으면 아무것도 지우지 않는다. `evidence/`와 `server.log`는 남는다. `up`은 컨테이너를 만들자마자 ID를 기록하므로 실패한 `up` 뒤에도 `down`으로 정리된다. 다 본 증거는 `rm -rf /tmp/manyak-verify/<run>`으로 지운다.

## 테스트 실행

실행 검증과 별개로, 고친 모듈의 테스트만 로컬에서 돌리고 전체는 CI에 맡긴다.

```bash
DOCKER_HOST=unix://$HOME/.orbstack/run/docker.sock ./gradlew test --tests 'com.knk.manyak.<모듈>.*'
```

- 이 맥의 Docker는 OrbStack이고 `/var/run/docker.sock`은 실행 중이 아닌 Docker Desktop을 가리킨다. `DOCKER_HOST` 없이는 `SharedPostgres`를 쓰는 테스트가 `Could not find a valid Docker environment`로 실패하고, `StorySearchOpenSearchTests`는 실패 없이 건너뛴다(`dockerAvailable()` 조건). 결과 XML의 `skipped`를 확인한다.
- `./gradlew test`를 두 개 동시에 돌리지 않는다.
- 마이그레이션은 `up`이 빈 DB에 전체를 적용하므로 적용 가능 여부는 여기서도 보인다. 하지만 `dbdoc/` 재생성과 대조는 `scripts/gen-db-docs.sh`가 정본이다.

## 이 스킬로 확인할 수 없는 것

- 실제 AI 응답(스토리 컴파일, 채팅 턴 내용, 모더레이션 판정). 스텁 응답만 나온다.
- 실제 소셜 로그인, refresh 토큰 회전, 소셜 동의 완료(`auth/auth.http`의 C 절과 9번대).
- 검색: OpenSearch를 띄우지 않아 `/api/v1/stories/search`가 503 `검색이 설정되지 않았습니다.`를 준다.
- 이미지 업로드(S3, MinIO 미설정), 원격 푸시(`MANYAK_PUSH_MODE=remote`와 Kafka), 결제 영수증 검증, Slack 알림, Amplitude.
- dev와 운영. 이 스킬은 로컬 인스턴스만 다루며 운영 호스트, 운영 DB, 운영 비밀값에 접근하지 않는다.
