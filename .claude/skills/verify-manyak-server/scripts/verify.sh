#!/usr/bin/env bash
# manyak-server 로컬 검증 인스턴스 제어. 사용법은 같은 스킬의 SKILL.md를 본다.
#   verify.sh up <run>          PostgreSQL, Redis 컨테이너와 server를 격리 포트로 띄운다
#   verify.sh doctor <run>      이 실행이 띄운 인스턴스가 쓸 만한지 읽기 전용으로 확인한다
#   verify.sh token <run> [--admin] [닉네임]   회원(또는 관리자)을 만들고 access 토큰을 출력한다
#   verify.sh http <run> <http/ 기준 파일>... [VAR=값]...   http/*.http를 IntelliJ HTTP Client CLI로 실행한다
#   verify.sh sql <run> "<SQL>"  검증 DB에 psql을 실행한다(부수 효과 확인용)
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
private_files() {
  local f; for f in "$@"; do
    [[ -e "$f" || -L "$f" ]] || continue
    [[ -L "$f" ]] && die "$f 이 심볼릭 링크입니다"
    [[ -O "$f" ]] || die "$f 의 소유자가 현재 사용자가 아닙니다"; chmod 600 "$f"
  done
}
# 앱에 넘기는 환경 변수는 이것뿐이다(env -i). 셸의 Slack, Sentry, OTEL, AWS, Amplitude 값이 검증 서버로 새지 않는다.
APP_ENV_KEYS="PATH HOME TMPDIR LANG MANYAK_DB_URL MANYAK_DB_USERNAME MANYAK_DB_PASSWORD MANYAK_AI_BASE_URL MANYAK_CORS_ALLOWED_ORIGINS SPRING_DATA_REDIS_HOST SPRING_DATA_REDIS_PORT MANYAK_AUTH_JWT_SECRET"
load() { [[ -f "$state" ]] || die "실행 '$run'의 state가 없습니다. 먼저 verify.sh up $run"; source "$state"; }
free_port() { python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])'; }
psql_q() { docker exec -i "$pg" psql -v ON_ERROR_STOP=1 -U manyak -d manyak -tA "$@"; }

up() {
  [[ -f "$state" ]] && die "실행 '$run'이 이미 있습니다. verify.sh down $run 후 다시 올리거나 다른 run 이름을 쓰세요"
  private_dir "$ROOT"; private_dir "$dir"; private_dir "$dir/evidence"
  # down은 여기 기록한 컨테이너 ID만 지운다. 기동이 중간에 실패해도 지울 수 있게 만들자마자 기록한다.
  local pg_cid redis_cid
  pg_cid="$(docker run -d --name "$pg" --label "manyak-verify.run=$run" -e POSTGRES_DB=manyak -e POSTGRES_USER=manyak -e POSTGRES_PASSWORD=manyak \
    -p 127.0.0.1::5432 postgres:16-alpine)"
  echo "PG_CID=$pg_cid" > "$state"
  redis_cid="$(docker run -d --name "$redis" --label "manyak-verify.run=$run" -p 127.0.0.1::6379 redis:7-alpine)"
  echo "REDIS_CID=$redis_cid" >> "$state"
  # initdb 중에는 유닉스 소켓만 열려 있으므로 TCP로 확인해야 초기화가 끝난 뒤의 준비를 잡는다.
  for _ in $(seq 60); do docker exec "$pg" pg_isready -q -h 127.0.0.1 -U manyak -d manyak && break; sleep 1; done
  docker exec "$pg" pg_isready -q -h 127.0.0.1 -U manyak -d manyak || die "PostgreSQL이 60초 안에 준비되지 않았습니다"
  local pg_port redis_port port secret
  pg_port="$(docker port "$pg" 5432 | head -1 | cut -d: -f2)"
  redis_port="$(docker port "$redis" 6379 | head -1 | cut -d: -f2)"
  port="$(free_port)"
  secret="verify-$(python3 -c 'import secrets; print(secrets.token_hex(24))')"
  if [[ "${SKIP_BUILD:-}" != 1 ]]; then (cd "$REPO" && ./gradlew bootJar -q); fi
  cp "$REPO/build/libs/app.jar" "$dir/app.jar"
  # application.yml과 application-local.yml에서 기본값 없는 키 다섯 개만 채운다. AI는 local 프로파일의 스텁이 받는다.
  # MANYAK_AUTH_JWT_SECRET은 OS 환경 변수라 application-local.yml의 더미 키보다 우선한다. token 명령이 같은 키로 서명한다.
  # 그 밖의 셸 환경은 env -i로 끊는다. 외부 연동 키는 yml 기본값(빈 값, off)으로 남는다. 목록은 APP_ENV_KEYS와 같다.
  # 서버는 127.0.0.1에만 묶는다. ijhttp 컨테이너는 host.docker.internal로 닿는다(OrbStack 확인).
  env -i PATH="$PATH" HOME="$HOME" TMPDIR="${TMPDIR:-/tmp}" LANG="${LANG:-en_US.UTF-8}" \
    MANYAK_DB_URL="jdbc:postgresql://127.0.0.1:$pg_port/manyak" MANYAK_DB_USERNAME=manyak MANYAK_DB_PASSWORD=manyak \
    MANYAK_AI_BASE_URL=http://127.0.0.1:9 MANYAK_CORS_ALLOWED_ORIGINS=http://localhost:3000 \
    SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT="$redis_port" MANYAK_AUTH_JWT_SECRET="$secret" \
    nohup java -jar "$dir/app.jar" --spring.profiles.active=local --server.address=127.0.0.1 --server.port="$port" > "$dir/server.log" 2>&1 &
  local pid=$!
  cat >> "$state" <<EOF
PORT=$port
PG_PORT=$pg_port
REDIS_PORT=$redis_port
PID=$pid
JWT_SECRET=$secret
COMMIT=$(git -C "$REPO" rev-parse HEAD)
EOF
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
  local stamp out; stamp="$(date +%Y%m%d-%H%M%S)"; out="$dir/evidence/$stamp"
  private_dir "$dir/evidence"; private_dir "$out"
  set +e
  # 전사에는 Authorization 값과 JWT 모양 문자열을 가린다(요청 헤더, 응답 본문, 변수 표 모두).
  docker run --rm -v "$dir/http:/workdir" -v "$out:/report" "$IJHTTP_IMAGE" \
    --no-progress -D -L VERBOSE -r /report ${vflags[@]+"${vflags[@]}"} "${files[@]}" 2>&1 \
    | grep -vE '^[[:space:]]+(at |\.\.\. [0-9]+ more)' | mask | tee "$out/transcript.txt"
  local rc=${PIPESTATUS[0]}; set -e
  [[ -f "$out/report.xml" ]] && { mask < "$out/report.xml" > "$out/report.xml.tmp" && mv "$out/report.xml.tmp" "$out/report.xml"; }
  private_files "$out/transcript.txt" "$out/report.xml"
  echo "evidence: $out/transcript.txt $out/report.xml"
  return "$rc"
}

sql() { load; psql_q -c "$1"; }

mask() {
  sed -E -e 's/([Aa]uthorization:[[:space:]]*)[^[:space:]].*/\1<masked>/' \
    -e 's/eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+/<jwt>/g' \
    -e 's/(Token[[:space:]]*=[[:space:]]*)[^[:space:]│]+/\1<masked>/g'
}

down() {
  # state가 없으면 이 실행이 만든 것을 알 수 없으므로 아무것도 지우지 않는다.
  [[ -f "$state" ]] || { echo "down run=$run: state가 없어 지울 것이 없습니다"; return 0; }
  local PID="" PG_CID="" REDIS_CID="" cid
  source "$state"
  # 이 실행이 띄운 pid만 끈다. 프로세스 이름으로 죽이지 않는다.
  if [[ -n "$PID" ]] && kill -0 "$PID" 2>/dev/null; then kill "$PID"; for _ in $(seq 20); do kill -0 "$PID" 2>/dev/null || break; sleep 1; done; fi
  # up이 기록한 정확한 컨테이너 ID만 지운다.
  for cid in "$PG_CID" "$REDIS_CID"; do [[ -n "$cid" ]] && docker rm -f "$cid" >/dev/null 2>&1; done
  rm -rf "$dir/http" "$dir/app.jar" "$state"
  echo "down run=$run (증거와 server.log는 ${dir}에 남김)"
}

case "$cmd" in
  up) up ;; doctor) doctor ;; token) token "$@" ;; http) http "$@" ;; sql) sql "$@" ;; down) down ;;
  *) sed -n '2,8p' "$0"; exit 2 ;;
esac
