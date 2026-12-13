# 게스트 요청 제한

게스트(유효한 회원 토큰이 없는 요청)가 같은 요청자 주소에서 게스트 AI 경로(A1)나 피드백(A3)을 한도보다 많이 부르면, 막기 단계에서는 429 `TOO_MANY_REQUESTS`와 `Retry-After`를 받고 관측 단계에서는 그대로 처리된다. 같은 주소에서 게스트 체험을 처음 받는 새 기기가 한도를 넘으면(A2) 체험 소진과 같은 402 `GUEST_TRIAL_LIMIT_EXCEEDED`를, 게스트 본문이 64 KiB를 넘으면(A4) 413 `PAYLOAD_TOO_LARGE`를 받는다. 같은 주소의 회원은 세거나 막지 않는다. 기준은 하네스 BACKEND 1-8, 설정은 3-7이다.

## Sub-features

- L1: A1 게스트 AI 경로(이어쓰기, 재생성, 입력 수정, 선택지 생성, 간편 제작 스토리라인 생성과 완성)를 주소별로 합쳐 센다.
- L2: A3 익명 피드백을 주소별로 센다.
- L3: 웹 BFF 공유 비밀이 맞을 때만 `X-Manyak-Client-Ip`를 쓴다. 틀리면 연결 주소, 주소가 없거나 IP가 아니면 주소 불명 BFF 묶음.
- L4: IPv6는 /64 대역 하나로 센다.
- L5: 관측 단계는 기록만 하고 통과시킨다.
- L6: 상한 저장소(Redis) 장애면 판정을 건너뛰고 통과시킨다.
- L7: A2 게스트 체험 카운터가 없는 새 기기의 첫 예약을 주소별 기기 집합으로 센다. 같은 기기는 한 번만 세고, 이미 예약한 기기와 회원은 세지 않는다. 창은 주소의 첫 새 기기부터 24시간이다.
- L8: A4 인증 수준이 선택이나 게스트 허용인 경로의 게스트 본문을 64 KiB로 끊는다. 길이 헤더가 있으면 읽지 않고, 청크 전송은 65,537바이트째에서 읽기를 멈춘다.

## How to get to it (user POV)

- 앱과 웹의 게스트 채팅, 간편 제작, 피드백 화면. 웹은 BFF를 거쳐 두 헤더가 붙는다.
- API: `POST /api/v1/chats/{chatId}/turns/stream`, `.../turns/regenerate/stream`, `.../turns/edit/stream`, `.../turns/{turnId}/choices`, `POST /api/v1/stories/simple/storylines`, `POST /api/v1/stories/simple`, `POST /api/v1/feedbacks`.
- A2는 위 경로 가운데 게스트 체험을 예약하는 이어쓰기, 재생성, 입력 수정, 스토리라인 생성, 간편 제작 완성에서 판정한다. A4는 선택 인증 경로 전체(채팅 생성, 공유, 스토리 batch, 스토리라인 평가 등)도 대상이다.

## Driving it with verify.sh

Preconditions: 단계와 숫자는 셸 환경 변수로 넘긴다(`verify.sh`의 `LIMIT_ENV_KEYS`, 값이 있을 때만 넘김). 공유 비밀은 가짜 값이다.

- 막기 단계로 띄우기: `MANYAK_BFF_SHARED_SECRET=test-only-bff-secret MANYAK_REQUEST_LIMIT_A1_MODE=block MANYAK_REQUEST_LIMIT_A1_MAX_REQUESTS=2 MANYAK_REQUEST_LIMIT_A3_MODE=block MANYAK_REQUEST_LIMIT_A3_MAX_REQUESTS=1 $V up <run>`.
- L1~L4: `tok=$($V token <run> | sed -n 's/^token=//p'); $V http <run> common/guest-request-limit.http accessToken=$tok`. 20개 요청이 모두 통과해야 한다(2-3, 4-4, 5-3, 6-3, 7-2가 429, 3과 7-3의 회원은 201).
- 다시 읽기: `$V sql <run> "select body, user_id is not null from feedbacks"`는 게스트 1건과 회원 1건뿐이다. Redis 컨테이너에서 `redis-cli --scan --pattern 'request_limit:*'`로 주소 해시 키와 `get`의 횟수를 본다(회원 요청은 횟수에 없다).
- 기록: `grep guest_request_limit /tmp/manyak-verify/<run>/server.log`에 `requester_hash=addr_hash_...`만 있고 주소 원문과 공유 비밀이 없다. `curl -s $B/actuator/prometheus | grep manyak_request_limit`에서 `result="blocked"`와 `manyak_request_limit_unknown_bff_total`이 는다.
- L6: Redis 컨테이너를 `docker stop`한 뒤 같은 주소로 피드백을 한도보다 많이 보내면 모두 201이고 `guest_request_limit_store_error`와 `result="store_error"`가 는다.
- L5: `MANYAK_REQUEST_LIMIT_A1_MODE=observe MANYAK_REQUEST_LIMIT_A1_MAX_REQUESTS=2`로 다른 run을 띄워 선택지 생성을 세 번 부르면 셋 다 429가 아니고 `mode=observe`의 경고 한 줄과 `result="observed"` 1이 남는다.

- L7, L8: `MANYAK_BFF_SHARED_SECRET=test-only-bff-secret MANYAK_REQUEST_LIMIT_A2_MODE=block MANYAK_REQUEST_LIMIT_A2_MAX_REQUESTS=2 MANYAK_REQUEST_LIMIT_A4_MODE=block $V up <run>` 뒤 `$V http <run> common/guest-trial-and-body-limit.http accessToken=$tok`. 13개 요청이 모두 통과해야 한다(2-3, 2-4가 402, 3-2, 3-4가 413, 2-6과 3-3의 회원은 201).
- 다시 읽기: Redis에서 `redis-cli --scan --pattern 'request_limit:A2:*'`의 각 키가 `hash`이고 `ttl`이 약 86,400, 주소 A 키의 `hlen`이 2다(막힌 기기, 이미 예약한 기기, 회원은 없다). `$V sql <run> "select count(*) from feedbacks"`는 413 피드백을 저장하지 않아 0이다.
- 청크 전송: `B=$($V url <run>)`로 주소를 얻고 유효한 스토리라인 JSON 뒤를 공백으로 채운 파일을 `curl -X POST $B/api/v1/stories/simple/storylines -H 'Content-Type: application/json' -H 'Transfer-Encoding: chunked' -H 'X-Manyak-Device-Id: chunk-1' --data-binary @body.json`로 보낸다. 65,536바이트는 201, 65,537바이트와 5 MB는 413이고, `server.log`의 `limit_id=A4` 줄은 둘 다 `count=65537`이다(넘는 순간 읽기를 멈춤).
- 지표: `curl -s $B/actuator/prometheus | grep 'limit="A[24]"'`에서 A2는 `allowed`, `blocked`, A4는 `allowed`, `blocked`(A4는 저장소를 쓰지 않아 `store_error` 계열이 없다).

## Gotchas

- 5번(공유 비밀 틀림)과 6번(주소 불명 BFF)은 연결 주소와 공용 묶음을 쓰므로 같은 run에서 다시 실행하려면 1분 창이 지나야 한다. 나머지는 0번이 실행마다 새 주소를 고른다.
- 없는 채팅으로 부르는 요청은 본 처리에서 404지만 상한은 그 전에 센다. 429가 아닌지만 본다.
- A2는 기기 헤더(`X-Manyak-Device-Id`)마다 센다. 같은 run에서 같은 기기 이름을 다시 쓰면 이미 예약한 기기로 보여 세지 않는다. 파일의 0번이 실행마다 새 기기 접두사를 고른다.
- curl로 보낸 요청은 BFF 헤더가 없으면 연결 주소(127.0.0.1) 하나로 세므로, A2 막기 단계에서 새 기기로 여러 번 보내면 한도에 걸린다. 본문 상한만 볼 때는 A2를 끄거나 BFF 헤더로 주소를 바꾼다.
- `docker stop` 뒤 `docker start`한 Redis는 호스트 포트가 바뀔 수 있어 그 run의 server가 Redis를 다시 못 찾는다. 장애 확인은 run의 마지막에 하고 `down`한다.
