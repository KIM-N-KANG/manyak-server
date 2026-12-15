#!/usr/bin/env bash
# manyak-server 로컬 검증 인스턴스 제어. 사용법은 같은 스킬의 SKILL.md를 본다.
#   verify.sh up <run>          PostgreSQL, Redis 컨테이너와 server를 격리 포트로 띄운다
#   verify.sh doctor <run>      이 실행이 띄운 인스턴스가 쓸 만한지 읽기 전용으로 확인한다
#   verify.sh token <run> [--admin] [닉네임]   회원(또는 관리자)을 만들고 access 토큰을 출력한다
#   verify.sh http <run> <http/ 기준 파일>... [VAR=값]...   http/*.http를 IntelliJ HTTP Client CLI로 실행한다
#   verify.sh sql <run> "<SQL>"  검증 DB에 psql을 실행한다(부수 효과 확인용)
#   verify.sh url <run>         검증한 state에서 서버 주소(http://127.0.0.1:<port>)만 출력한다
#   verify.sh down <run>        이 실행이 만든 프로세스와 컨테이너만 지운다. 증거는 남긴다
set -euo pipefail
# state.env에 실행 전용 JWT 키가 들어가므로 상태 디렉터리와 파일은 현재 사용자만 읽는다.
umask 077

REPO="$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
ROOT="${MANYAK_VERIFY_ROOT:-/tmp/manyak-verify}"
IJHTTP_IMAGE="jetbrains/intellij-http-client:latest"

cmd="${1:-}"; run="${2:-}"
# run은 필수다. 생략을 허용하면 닉네임, SQL, 파일 이름을 run으로 오인한다.
[[ -n "$cmd" && -n "$run" && "$run" =~ ^[A-Za-z0-9_-]+$ ]] || { sed -n '2,8p' "$0"; exit 2; }
shift 2
dir="$ROOT/$run"; state="$dir/state.env"; pg="mv-$run-pg"; redis="mv-$run-redis"

die() { echo "verify: $*" >&2; exit 1; }
# 상태와 증거는 토큰, JWT 키, 응답 본문을 담는다. 이미 있으면 내 소유의 일반 디렉터리, 파일인지 보고 700, 600으로 맞춘다.
private_dir() {
  [[ -L "$1" ]] && die "$1 이 심볼릭 링크입니다. 지우고 다시 실행하세요"
  mkdir -p "$1"; [[ -O "$1" && -d "$1" ]] || die "$1 의 소유자가 현재 사용자가 아닙니다"; chmod 700 "$1"
}
# 쓰기 전에 목적지가 링크나 일반 파일이 아닌 것이면 거부한다.
reject_link() {
  if [[ -L "$1" ]]; then die "$1 이 심볼릭 링크입니다"; fi
  if [[ -e "$1" && ! -f "$1" ]]; then die "$1 이 일반 파일이 아닙니다"; fi
}
# 같은 디렉터리에 새로 만든 600 임시 파일($2)을 목적지($1)로 바꿔 넣는다. 링크를 따라 쓰지 않는다.
install_file() { reject_link "$1"; chmod 600 "$2"; mv -h -f "$2" "$1"; }

# state.env는 source하지 않는다. 내 소유의 600 일반 파일인지 보고, 허용 키의 KEY=VALUE만 값 형식을 검사해 읽는다.
STATE_KEYS="PG_CID REDIS_CID PORT PG_PORT REDIS_PORT PID JWT_SECRET COMMIT"
# shellcheck disable=SC2034 # state_write가 ${!k}로 읽는다.
PG_CID="" REDIS_CID="" PORT="" PG_PORT="" REDIS_PORT="" PID="" JWT_SECRET="" COMMIT=""
# state가 없으면 1, 있고 안전하면 0, 링크이거나 소유자, 권한이 다르면 중단한다.
state_ok() {
  reject_link "$state"
  [[ -e "$state" ]] || return 1
  [[ -O "$state" && "$(stat -f %Lp "$state")" == 600 ]] || die "$state 이 현재 사용자 소유의 600 파일이 아닙니다"
}
state_read() {
  local line k v
  while IFS= read -r line || [[ -n "$line" ]]; do
    [[ "$line" =~ ^([A-Z_]+)=(.*)$ ]] || die "state.env 형식이 아닙니다: 줄 '${line:0:40}'"
    k="${BASH_REMATCH[1]}"; v="${BASH_REMATCH[2]}"
    case "$k" in
      PG_CID|REDIS_CID) [[ "$v" =~ ^[0-9a-f]{64}$ ]] ;;
      PORT|PG_PORT|REDIS_PORT|PID) [[ "$v" =~ ^[0-9]{1,6}$ ]] ;;
      JWT_SECRET) [[ "$v" =~ ^verify-[0-9a-f]{48}$ ]] ;;
      COMMIT) [[ "$v" =~ ^[0-9a-f]{40}$ ]] ;;
      *) false ;;
    esac || die "state.env에 허용되지 않은 키나 값이 있습니다: $k"
    printf -v "$k" '%s' "$v"
  done < "$state"
}
state_write() {
  local t k; t="$(mktemp "$dir/.state.XXXXXX")"
  for k in $STATE_KEYS; do if [[ -n "${!k}" ]]; then echo "$k=${!k}"; fi; done > "$t"
  install_file "$state" "$t"
}
# 앱에 넘기는 환경 변수는 이것뿐이다(env -i). 셸의 Slack, Sentry, OTEL, AWS, Amplitude 값이 검증 서버로 새지 않는다.
# 요청 제한 키(LIMIT_ENV_KEYS)는 호출한 셸에 값이 있을 때만 넘긴다. 시험용 가짜 공유 비밀과 작은 한도로 막기 단계를 볼 때,
# 게스트 체험 스위치(MANYAK_GUEST_TRIAL_ENABLED=false)로 닫힌 상태를 볼 때, 공개 검수 스위치
# (MANYAK_MODERATION_PUBLISH_REVIEW_ENABLED=false)로 끈 상태를 볼 때, 일괄 검수 채우기를 켜 볼 때
# (MANYAK_MODERATION_PUBLISH_BACKFILL_*, 선점을 멈춰 대기 상태를 볼 때 MANYAK_AI_MODERATION_POLL_ENABLED=false) 쓴다.
LIMIT_ENV_KEYS="MANYAK_GUEST_TRIAL_ENABLED MANYAK_MODERATION_PUBLISH_REVIEW_ENABLED MANYAK_MODERATION_PUBLISH_BACKFILL_ENABLED MANYAK_MODERATION_PUBLISH_BACKFILL_MAX_PENDING MANYAK_MODERATION_PUBLISH_BACKFILL_DEADLINE MANYAK_MODERATION_PUBLISH_BACKFILL_FAILURE_STREAK MANYAK_MODERATION_PUBLISH_BACKFILL_ENQUEUE_FAILURE_LIMIT MANYAK_MODERATION_PUBLISH_BACKFILL_INTERVAL MANYAK_AI_MODERATION_POLL_ENABLED MANYAK_BFF_SHARED_SECRET MANYAK_REQUEST_LIMIT_A1_MODE MANYAK_REQUEST_LIMIT_A1_MAX_REQUESTS MANYAK_REQUEST_LIMIT_A2_MODE MANYAK_REQUEST_LIMIT_A2_MAX_REQUESTS MANYAK_REQUEST_LIMIT_A3_MODE MANYAK_REQUEST_LIMIT_A3_MAX_REQUESTS MANYAK_REQUEST_LIMIT_A4_MODE MANYAK_REQUEST_LIMIT_A4_MAX_SIZE"
APP_ENV_KEYS="PATH HOME TMPDIR LANG MANYAK_DB_URL MANYAK_DB_USERNAME MANYAK_DB_PASSWORD MANYAK_AI_BASE_URL MANYAK_CORS_ALLOWED_ORIGINS SPRING_DATA_REDIS_HOST SPRING_DATA_REDIS_PORT MANYAK_AUTH_JWT_SECRET $LIMIT_ENV_KEYS"
load() {
  state_ok || die "실행 '$run'의 state가 없습니다. 먼저 verify.sh up $run"
  state_read
  [[ -n "$PORT" && -n "$PID" && -n "$JWT_SECRET" && -n "$COMMIT" ]] || die "state.env가 불완전합니다. verify.sh down $run 후 다시 up 하세요"
}
free_port() { python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])'; }
psql_q() { docker exec -i "$pg" psql -v ON_ERROR_STOP=1 -U manyak -d manyak -tA "$@"; }

up() {
  private_dir "$ROOT"; private_dir "$dir"; private_dir "$dir/evidence"
  if state_ok; then die "실행 '$run'이 이미 있습니다. verify.sh down $run 후 다시 올리거나 다른 run 이름을 쓰세요"; fi
  reject_link "$dir/app.jar"; reject_link "$dir/server.log"
  # down은 여기 기록한 컨테이너 ID만 지운다. 기동이 중간에 실패해도 지울 수 있게 만들자마자 기록한다.
  PG_CID="$(docker run -d --name "$pg" --label "manyak-verify.run=$run" -e POSTGRES_DB=manyak -e POSTGRES_USER=manyak -e POSTGRES_PASSWORD=manyak \
    -p 127.0.0.1::5432 postgres:16-alpine)"
  state_write
  REDIS_CID="$(docker run -d --name "$redis" --label "manyak-verify.run=$run" -p 127.0.0.1::6379 redis:7-alpine)"
  state_write
  # initdb 중에는 유닉스 소켓만 열려 있으므로 TCP로 확인해야 초기화가 끝난 뒤의 준비를 잡는다.
  for _ in $(seq 60); do docker exec "$pg" pg_isready -q -h 127.0.0.1 -U manyak -d manyak && break; sleep 1; done
  docker exec "$pg" pg_isready -q -h 127.0.0.1 -U manyak -d manyak || die "PostgreSQL이 60초 안에 준비되지 않았습니다"
  local pg_port redis_port port secret
  pg_port="$(docker port "$pg" 5432 | head -1 | cut -d: -f2)"
  redis_port="$(docker port "$redis" 6379 | head -1 | cut -d: -f2)"
  port="$(free_port)"
  secret="verify-$(python3 -c 'import secrets; print(secrets.token_hex(24))')"
  if [[ "${SKIP_BUILD:-}" != 1 ]]; then (cd "$REPO" && ./gradlew bootJar -q); fi
  local t; t="$(mktemp "$dir/.app.XXXXXX")"; cp "$REPO/build/libs/app.jar" "$t"; install_file "$dir/app.jar" "$t"
  t="$(mktemp "$dir/.log.XXXXXX")"; install_file "$dir/server.log" "$t"
  # application.yml과 application-local.yml에서 기본값 없는 키 다섯 개만 채운다. AI는 local 프로파일의 스텁이 받는다.
  # MANYAK_AUTH_JWT_SECRET은 OS 환경 변수라 application-local.yml의 더미 키보다 우선한다. token 명령이 같은 키로 서명한다.
  # 그 밖의 셸 환경은 env -i로 끊는다. 외부 연동 키는 yml 기본값(빈 값, off)으로 남는다. 목록은 APP_ENV_KEYS와 같다.
  # 서버는 127.0.0.1에만 묶는다. ijhttp 컨테이너는 host.docker.internal로 닿는다(OrbStack 확인).
  local limit_env=() k
  for k in $LIMIT_ENV_KEYS; do if [[ -n "${!k:-}" ]]; then limit_env+=("$k=${!k}"); fi; done
  env -i PATH="$PATH" HOME="$HOME" TMPDIR="${TMPDIR:-/tmp}" LANG="${LANG:-en_US.UTF-8}" ${limit_env[@]+"${limit_env[@]}"} \
    MANYAK_DB_URL="jdbc:postgresql://127.0.0.1:$pg_port/manyak" MANYAK_DB_USERNAME=manyak MANYAK_DB_PASSWORD=manyak \
    MANYAK_AI_BASE_URL=http://127.0.0.1:9 MANYAK_CORS_ALLOWED_ORIGINS=http://localhost:3000 \
    SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT="$redis_port" MANYAK_AUTH_JWT_SECRET="$secret" \
    nohup java -jar "$dir/app.jar" --spring.profiles.active=local --server.address=127.0.0.1 --server.port="$port" > "$dir/server.log" 2>&1 &
  # shellcheck disable=SC2034 # state_write가 ${!k}로 읽는다.
  PID=$! PORT="$port" PG_PORT="$pg_port" REDIS_PORT="$redis_port" JWT_SECRET="$secret" COMMIT="$(git -C "$REPO" rev-parse HEAD)"
  state_write
  load
  for _ in $(seq 120); do
    kill -0 "$PID" 2>/dev/null || { tail -40 "$dir/server.log"; die "server가 기동 중 종료됐습니다. 로그: $dir/server.log"; }
    curl -sf "http://127.0.0.1:$PORT/actuator/health/readiness" >/dev/null && break
    sleep 1
  done
  curl -sf "http://127.0.0.1:$PORT/actuator/health/readiness" >/dev/null || die "120초 안에 readiness UP이 아닙니다. 로그: $dir/server.log"
  echo "READY run=$run baseUrl=http://localhost:$PORT pg=127.0.0.1:$PG_PORT log=$dir/server.log evidence=$dir/evidence"
}

doctor() {
  load; local ok=1
  check() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; ok=0; fi; }
  check "server 프로세스 생존 pid=$PID" 'kill -0 "$PID" 2>/dev/null'
  check "포트 ${PORT}를 이 실행의 프로세스가 점유" '[[ "$(lsof -nP -iTCP:"$PORT" -sTCP:LISTEN -t 2>/dev/null | head -1)" == "$PID" ]]'
  check "127.0.0.1에만 바인딩" '[[ "$(lsof -nP -a -p "$PID" -iTCP:"$PORT" -sTCP:LISTEN -Fn 2>/dev/null | sed -n "s/^n//p" | sort -u)" == "127.0.0.1:$PORT" ]]'
  # 실행 중인 프로세스의 실제 환경(ps -E)을 본다. 넘긴 키 밖의 변수가 있으면 외부 연동이 켜질 수 있다.
  check "server 환경 변수가 허용 목록뿐(외부 연동 키 없음)" '[[ -z "$(extra_env_keys)" ]]'
  check "상태 디렉터리 700, state.env 600" '[[ "$(stat -f %Lp "$dir")" == 700 && "$(stat -f %Lp "$state")" == 600 ]]'
  check "readiness UP" 'curl -sf "http://127.0.0.1:$PORT/actuator/health/readiness" | grep -q "\"UP\""'
  check "빌드 커밋이 기동 시점 HEAD($COMMIT)와 같음" 'curl -sf "http://127.0.0.1:$PORT/actuator/info" | grep -q "$COMMIT"'
  check "현재 HEAD가 기동 시점 HEAD와 같음(다르면 down 후 up)" '[[ "$(git -C "$REPO" rev-parse HEAD)" == "$COMMIT" ]]'
  check "Flyway 실패 이력 없음" '[[ "$(psql_q -c "select count(*) from flyway_schema_history where not success")" == 0 ]]'
  echo "flyway 최신 버전: $(psql_q -c 'select max(version::int) from flyway_schema_history where success')"
  [[ -z "$(extra_env_keys)" ]] || echo "허용 목록 밖 키: $(extra_env_keys | tr '\n' ' ')"
  [[ $ok == 1 ]] || exit 1
}

# ps -E는 명령줄 뒤에 환경을 붙인다. __CF_USER_TEXT_ENCODING은 macOS가 모든 프로세스에 넣는다. 공백으로 나눈 토큰 중 KEY=값 모양의 키를 뽑아 허용 목록과 비교한다.
extra_env_keys() {
  ps -E -ww -o command= -p "$PID" | tr ' ' '\n' | sed -n 's/^\([A-Z_][A-Z0-9_]*\)=.*/\1/p' | sort -u \
    | grep -vxF -f <(tr ' ' '\n' <<<"$APP_ENV_KEYS __CF_USER_TEXT_ENCODING") || true
}

token() {
  load; local admin=0 nick="검증회원"
  [[ "${1:-}" == --admin ]] && { admin=1; shift; }
  [[ $# -gt 0 ]] && nick="$1"
  local row uid pub
  # psql 변수 :'nick'이 값을 따옴표 처리한다. -c는 변수를 치환하지 않아 표준 입력으로 보낸다.
  row="$(echo "insert into users(nickname) values (:'nick') returning id, public_id;" | psql_q -v nick="$nick" | head -1)"
  uid="${row%%|*}"; pub="${row##*|}"
  [[ $admin == 1 ]] && psql_q -c "insert into admin_accounts(user_id) values ($uid)" >/dev/null
  # JwtTokenProvider와 같은 형식이다: HS256, iss=manyak, sub=public_id. 관리자 토큰만 aud=manyak-admin을 싣는다.
  local tok
  tok="$(JWT_SECRET="$JWT_SECRET" python3 - "$pub" "$admin" <<'PY'
import base64, hashlib, hmac, json, os, sys, time
pub, admin = sys.argv[1], sys.argv[2] == "1"
b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=").decode()
now = int(time.time())
claims = {"iss": "manyak", "sub": pub, "iat": now, "exp": now + (7200 if admin else 1800)}
if admin: claims["aud"] = ["manyak-admin"]
signing = b64(json.dumps({"alg": "HS256"}).encode()) + "." + b64(json.dumps(claims).encode())
sig = hmac.new(os.environ["JWT_SECRET"].encode(), signing.encode(), hashlib.sha256).digest()
print(signing + "." + b64(sig))
PY
)"
  echo "publicId=$pub"
  echo "token=$tok"
}

http() {
  load
  local files=() vars=() a
  for a in "$@"; do if [[ "$a" == *=* ]]; then vars+=("$a"); else files+=("$a"); fi; done
  [[ ${#files[@]} -gt 0 ]] || die "실행할 .http 파일을 http/ 기준 경로로 주세요. 예: story/story-detail.http"
  # 파일 안의 @변수 선언이 -V 값보다 우선하므로, 복사본에서 @baseUrl과 넘겨받은 변수의 선언 줄을 바꾼다. 원본은 건드리지 않는다.
  rm -rf "$dir/http"; cp -R "$REPO/http" "$dir/http"
  local sed_args=(-e "s#^@baseUrl *=.*#@baseUrl = http://localhost:$PORT#") vflags=() kv
  for kv in ${vars[@]+"${vars[@]}"}; do
    sed_args+=(-e "s#^@${kv%%=*} *=.*#@${kv%%=*} = ${kv#*=}#"); vflags+=(-V "$kv")
  done
  find "$dir/http" -name '*.http' -exec sed -i.bak -E "${sed_args[@]}" {} +
  find "$dir/http" -name '*.bak' -delete
  # 증거는 실행마다 mktemp -d로 만든 새 빈 700 디렉터리에 둔다. 미리 심어 둔 링크가 있을 수 없다.
  private_dir "$dir/evidence"
  local out tmp; out="$(mktemp -d "$dir/evidence/$(date +%Y%m%d-%H%M%S).XXXXXX")"
  tmp="$(mktemp "$out/.transcript.XXXXXX")"
  set +e
  # 전사에는 Authorization 값과 JWT 모양 문자열을 가린다(요청 헤더, 응답 본문, 변수 표 모두).
  docker run --rm -v "$dir/http:/workdir" -v "$out:/report" "$IJHTTP_IMAGE" \
    --no-progress -D -L VERBOSE -r /report ${vflags[@]+"${vflags[@]}"} "${files[@]}" 2>&1 \
    | grep -vE '^[[:space:]]+(at |\.\.\. [0-9]+ more)' | mask | tee "$tmp"
  local rc=${PIPESTATUS[0]}; set -e
  install_file "$out/transcript.txt" "$tmp"
  # report.xml은 컨테이너가 쓴 파일이다. 링크나 일반 파일이 아닌 것이면 읽기 전에 거부하고, 가린 사본으로 바꿔 넣는다.
  reject_link "$out/report.xml"
  if [[ -f "$out/report.xml" ]]; then tmp="$(mktemp "$out/.report.XXXXXX")"; mask < "$out/report.xml" > "$tmp"; install_file "$out/report.xml" "$tmp"; fi
  echo "evidence: $out/transcript.txt $out/report.xml"
  return "$rc"
}

sql() { load; psql_q -c "$1"; }

# 가리는 규칙은 mask.sed에 있고 mask-test.sh가 시험한다.
mask() { sed -E -f "$(dirname "$0")/mask.sed"; }

# 검증된 state에서 서버 주소만 출력한다. curl 예제가 state.env를 source하지 않게 한다.
url() { load; echo "http://127.0.0.1:$PORT"; }

down() {
  # state가 없으면 이 실행이 만든 것을 알 수 없으므로 아무것도 지우지 않는다.
  state_ok || { echo "down run=$run: state가 없어 지울 것이 없습니다"; return 0; }
  local cid
  state_read
  # 이 실행이 띄운 pid만 끈다. 프로세스 이름으로 죽이지 않는다.
  if [[ -n "$PID" ]] && kill -0 "$PID" 2>/dev/null; then kill "$PID"; for _ in $(seq 20); do kill -0 "$PID" 2>/dev/null || break; sleep 1; done; fi
  # up이 기록한 정확한 컨테이너 ID만 지운다.
  for cid in "$PG_CID" "$REDIS_CID"; do [[ -n "$cid" ]] && docker rm -f "$cid" >/dev/null 2>&1; done
  rm -rf "$dir/http" "$dir/app.jar" "$state"
  echo "down run=$run (증거와 server.log는 ${dir}에 남김)"
}

case "$cmd" in
  up) up ;; doctor) doctor ;; token) token "$@" ;; http) http "$@" ;; sql) sql "$@" ;; url) url ;; down) down ;;
  *) sed -n '2,8p' "$0"; exit 2 ;;
esac
