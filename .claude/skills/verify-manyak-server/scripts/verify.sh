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
load() { [[ -f "$state" ]] || die "실행 '$run'의 state가 없습니다. 먼저 verify.sh up $run"; source "$state"; }
free_port() { python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])'; }
psql_q() { docker exec -i "$pg" psql -v ON_ERROR_STOP=1 -U manyak -d manyak -tA "$@"; }

up() {
  [[ -f "$state" ]] && die "실행 '$run'이 이미 있습니다. verify.sh down $run 후 다시 올리거나 다른 run 이름을 쓰세요"
  mkdir -p "$dir/evidence"
  # 라벨이 이 실행의 소유 표시다. down은 이름이 아니라 라벨로 지운다.
  docker run -d --name "$pg" --label "manyak-verify.run=$run" -e POSTGRES_DB=manyak -e POSTGRES_USER=manyak -e POSTGRES_PASSWORD=manyak \
    -p 127.0.0.1::5432 postgres:16-alpine >/dev/null
  docker run -d --name "$redis" --label "manyak-verify.run=$run" -p 127.0.0.1::6379 redis:7-alpine >/dev/null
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
  MANYAK_DB_URL="jdbc:postgresql://127.0.0.1:$pg_port/manyak" MANYAK_DB_USERNAME=manyak MANYAK_DB_PASSWORD=manyak \
    MANYAK_AI_BASE_URL=http://127.0.0.1:9 MANYAK_CORS_ALLOWED_ORIGINS=http://localhost:3000 \
    SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT="$redis_port" MANYAK_AUTH_JWT_SECRET="$secret" \
    nohup java -jar "$dir/app.jar" --spring.profiles.active=local --server.port="$port" > "$dir/server.log" 2>&1 &
  local pid=$!
  cat > "$state" <<EOF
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
  check "readiness UP" 'curl -sf "http://127.0.0.1:$PORT/actuator/health/readiness" | grep -q "\"UP\""'
  check "빌드 커밋이 기동 시점 HEAD($COMMIT)와 같음" 'curl -sf "http://127.0.0.1:$PORT/actuator/info" | grep -q "$COMMIT"'
  check "현재 HEAD가 기동 시점 HEAD와 같음(다르면 down 후 up)" '[[ "$(git -C "$REPO" rev-parse HEAD)" == "$COMMIT" ]]'
  check "Flyway 실패 이력 없음" '[[ "$(psql_q -c "select count(*) from flyway_schema_history where not success")" == 0 ]]'
  echo "flyway 최신 버전: $(psql_q -c 'select max(version::int) from flyway_schema_history where success')"
  [[ $ok == 1 ]] || exit 1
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
  local stamp out; stamp="$(date +%Y%m%d-%H%M%S)"; out="$dir/evidence/$stamp"; mkdir -p "$out"
  set +e
  docker run --rm -v "$dir/http:/workdir" -v "$out:/report" "$IJHTTP_IMAGE" \
    --no-progress -D -L VERBOSE -r /report ${vflags[@]+"${vflags[@]}"} "${files[@]}" 2>&1 \
    | grep -vE '^[[:space:]]+(at |\.\.\. [0-9]+ more)' | tee "$out/transcript.txt"
  local rc=${PIPESTATUS[0]}; set -e
  echo "evidence: $out/transcript.txt $out/report.xml"
  return "$rc"
}

sql() { load; psql_q -c "$1"; }

down() {
  if [[ -f "$state" ]]; then
    source "$state"
    # 이 실행이 띄운 pid만 끈다. 프로세스 이름으로 죽이지 않는다.
    if kill -0 "$PID" 2>/dev/null; then kill "$PID"; for _ in $(seq 20); do kill -0 "$PID" 2>/dev/null || break; sleep 1; done; fi
  fi
  # 같은 이름이라도 이 스크립트가 만들지 않은 컨테이너는 지우지 않는다. 실패한 up이 state 없이 남긴 것도 라벨로 찾는다.
  local ids; ids="$(docker ps -aq --filter "label=manyak-verify.run=$run")"
  [[ -n "$ids" ]] && docker rm -f $ids >/dev/null
  rm -rf "$dir/http" "$dir/app.jar" "$state"
  echo "down run=$run (증거와 server.log는 ${dir}에 남김)"
}

case "$cmd" in
  up) up ;; doctor) doctor ;; token) token "$@" ;; http) http "$@" ;; sql) sql "$@" ;; down) down ;;
  *) sed -n '2,8p' "$0"; exit 2 ;;
esac
