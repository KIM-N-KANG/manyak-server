# 게스트 요청 제한

게스트(유효한 회원 토큰이 없는 요청)가 같은 요청자 주소에서 게스트 AI 경로(A1)나 피드백(A3)을 한도보다 많이 부르면, 막기 단계에서는 429 `TOO_MANY_REQUESTS`와 `Retry-After`를 받고 관측 단계에서는 그대로 처리된다. 같은 주소의 회원은 세지 않는다. 기준은 하네스 BACKEND 1-8, 설정은 3-7이다.

## Sub-features

- L1: A1 게스트 AI 경로(이어쓰기, 재생성, 입력 수정, 선택지 생성, 간편 제작 스토리라인 생성과 완성)를 주소별로 합쳐 센다.
- L2: A3 익명 피드백을 주소별로 센다.
- L3: 웹 BFF 공유 비밀이 맞을 때만 `X-Manyak-Client-Ip`를 쓴다. 틀리면 연결 주소, 주소가 없거나 IP가 아니면 주소 불명 BFF 묶음.
- L4: IPv6는 /64 대역 하나로 센다.
- L5: 관측 단계는 기록만 하고 통과시킨다.
- L6: 상한 저장소(Redis) 장애면 판정을 건너뛰고 통과시킨다.

## How to get to it (user POV)

- 앱과 웹의 게스트 채팅, 간편 제작, 피드백 화면. 웹은 BFF를 거쳐 두 헤더가 붙는다.
- API: `POST /api/v1/chats/{chatId}/turns/stream`, `.../turns/regenerate/stream`, `.../turns/edit/stream`, `.../turns/{turnId}/choices`, `POST /api/v1/stories/simple/storylines`, `POST /api/v1/stories/simple`, `POST /api/v1/feedbacks`.

## Driving it with verify.sh

Preconditions: 단계와 숫자는 셸 환경 변수로 넘긴다(`verify.sh`의 `LIMIT_ENV_KEYS`, 값이 있을 때만 넘김). 공유 비밀은 가짜 값이다.

- 막기 단계로 띄우기: `MANYAK_BFF_SHARED_SECRET=test-only-bff-secret MANYAK_REQUEST_LIMIT_A1_MODE=block MANYAK_REQUEST_LIMIT_A1_MAX_REQUESTS=2 MANYAK_REQUEST_LIMIT_A3_MODE=block MANYAK_REQUEST_LIMIT_A3_MAX_REQUESTS=1 $V up <run>`.
- L1~L4: `tok=$($V token <run> | sed -n 's/^token=//p'); $V http <run> common/guest-request-limit.http accessToken=$tok`. 20개 요청이 모두 통과해야 한다(2-3, 4-4, 5-3, 6-3, 7-2가 429, 3과 7-3의 회원은 201).
- 다시 읽기: `$V sql <run> "select body, user_id is not null from feedbacks"`는 게스트 1건과 회원 1건뿐이다. Redis 컨테이너에서 `redis-cli --scan --pattern 'request_limit:*'`로 주소 해시 키와 `get`의 횟수를 본다(회원 요청은 횟수에 없다).
- 기록: `grep guest_request_limit /tmp/manyak-verify/<run>/server.log`에 `requester_hash=addr_hash_...`만 있고 주소 원문과 공유 비밀이 없다. `curl -s $B/actuator/prometheus | grep manyak_request_limit`에서 `result="blocked"`와 `manyak_request_limit_unknown_bff_total`이 는다.
- L6: Redis 컨테이너를 `docker stop`한 뒤 같은 주소로 피드백을 한도보다 많이 보내면 모두 201이고 `guest_request_limit_store_error`와 `result="store_error"`가 는다.
- L5: `MANYAK_REQUEST_LIMIT_A1_MODE=observe MANYAK_REQUEST_LIMIT_A1_MAX_REQUESTS=2`로 다른 run을 띄워 선택지 생성을 세 번 부르면 셋 다 429가 아니고 `mode=observe`의 경고 한 줄과 `result="observed"` 1이 남는다.

## Gotchas

- 5번(공유 비밀 틀림)과 6번(주소 불명 BFF)은 연결 주소와 공용 묶음을 쓰므로 같은 run에서 다시 실행하려면 1분 창이 지나야 한다. 나머지는 0번이 실행마다 새 주소를 고른다.
- 없는 채팅으로 부르는 요청은 본 처리에서 404지만 상한은 그 전에 센다. 429가 아닌지만 본다.
- `docker stop` 뒤 `docker start`한 Redis는 호스트 포트가 바뀔 수 있어 그 run의 server가 Redis를 다시 못 찾는다. 장애 확인은 run의 마지막에 하고 `down`한다.
