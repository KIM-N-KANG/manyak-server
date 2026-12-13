# 게스트 체험 닫기

서버 설정 `MANYAK_GUEST_TRIAL_ENABLED=false`로 게스트 체험을 닫으면, 게스트(유효한 회원 토큰이 없는 요청)가 AI 기능을 쓰려 할 때 체험 소진과 같은 402 `GUEST_TRIAL_LIMIT_EXCEEDED`를 받고, 체험 조회는 네 항목 모두 소진(`used`가 `limit`과 같음)으로 보인다. 웹은 이 응답으로 기존 체험 소진 화면에서 로그인으로 넘긴다. 회원 체험은 그대로다. 기준은 하네스 PAYMENT 4-1-4, 설정은 백엔드 3-CONFIGURATION이다.

## Sub-features

- T1: 닫히면 게스트 예약 네 가지(스토리라인 생성, 간편 제작 완성, 채팅 턴, 채팅 이미지)가 402다. 기기 헤더가 없으면 400이 먼저다.
- T2: 닫힌 거절은 Redis 체험 카운터를 만들거나 늘리지 않고 새 기기 상한(A2)도 세지 않으며 AI를 부르지 않는다.
- T3: 닫히면 게스트 체험 조회가 네 항목 모두 `used = limit`이다. 응답 필드는 열린 상태와 같다.
- T4: 회원 예약, 복원, 조회, 가입 스냅샷은 스위치와 무관하다.
- T5: 닫힌 거절마다 INFO 로그 `게스트 체험 닫힘으로 예약 거절: counter=<카운터>`(기기 식별자와 주소 없음)와 지표 `manyak_guest_trial_closed_total{counter=...}`이 는다. 일반 체험 소진은 세지 않는다.
- T6: 기본값(열림)에서는 지금과 같다. 다시 열면 남아 있던 기기 카운터로 이어진다.

## How to get to it (user POV)

- 웹의 게스트 간편 제작, 채팅 화면. 앱은 로그인 필수라 닿지 않는다.
- API: `GET /api/v1/users/me/trials`, `POST /api/v1/stories/simple/storylines`, `POST /api/v1/stories/simple`, `POST /api/v1/chats/{chatId}/turns/stream`(재생성, 입력 수정도 같은 예약을 거친다).

## Driving it with verify.sh

Preconditions: 스위치는 셸 환경 변수로 넘긴다(`verify.sh`의 `LIMIT_ENV_KEYS`, 값이 있을 때만 넘김). A2가 세지 않는지 보려면 A2를 막기로 같이 켠다.

- 닫힌 상태로 띄우기: `MANYAK_GUEST_TRIAL_ENABLED=false MANYAK_REQUEST_LIMIT_A2_MODE=block $V up <run>`.
- T1, T3, T4: `tok=$($V token <run> | sed -n 's/^token=//p'); $V http <run> credit/guest-trial-closed.http accessToken=$tok`. 9개 요청이 모두 통과해야 한다(1, 8이 소진 모양, 2, 5가 400, 4가 402, 6의 회원은 201, 7의 회원 조회는 그대로).
- 간편 제작 완성과 채팅 턴(T1): 게스트 세션과 공개 스토리는 열린 상태에서만 만들 수 있어 SQL로 넣는다.

  ```bash
  B=$($V url <run>)
  sid=$($V sql <run> "insert into story_creation_sessions(user_id, status) values (null, 'STORYLINES_GENERATED') returning id" | head -1)
  lid=$($V sql <run> "insert into story_creation_storylines(creation_session_id, storyline_text, storyline_order) values ($sid, '검증 스토리라인', 1) returning id" | head -1)
  curl -s -X POST $B/api/v1/stories/simple -H 'Content-Type: application/json' -H 'X-Manyak-Device-Id: closed-curl-1' \
    -d "{\"requestId\":\"$(uuidgen)\",\"simpleCreationId\":$sid,\"storylineId\":$lid,\"additionalInfos\":[]}"
  story=$($V sql <run> "insert into stories(title, genre) values ('검증 공개 스토리', '판타지') returning public_id" | head -1)
  cid=$(curl -s -X POST $B/api/v1/chats -H 'Content-Type: application/json' -H 'X-Manyak-Device-Id: closed-curl-1' \
    -d "{\"storyId\":\"$story\"}" | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])')
  curl -s -X POST $B/api/v1/chats/$cid/turns/stream -H 'Content-Type: application/json' \
    -H 'Accept: text/event-stream, application/json' -H 'X-Manyak-Device-Id: closed-curl-1' -d '{"userInput":"주변을 살핀다."}'
  ```

  완성과 턴 모두 `application/json` 402 `GUEST_TRIAL_LIMIT_EXCEEDED`이고(SSE를 열지 않음), 채팅 생성은 체험을 쓰지 않아 201이다. 턴에서 기기 헤더를 빼면 400이다.
- 다시 읽기(T2): `$V sql <run> "select current_turn from story_chats where public_id='$cid'"`는 0, 세션의 `story_id`는 비어 있다. `$V sql <run> "select feature, device_id_hash is null, count(*) from ai_call_logs group by 1,2"`에는 회원 스토리라인 1건만 있다. Redis 컨테이너에서 `redis-cli --scan --pattern 'guest_trial:*'`과 `'request_limit:A2:*'`이 둘 다 비어 있다.
- 기록(T5): `grep '게스트 체험 닫힘으로 예약 거절' /tmp/manyak-verify/<run>/server.log`가 거절마다 한 줄이고 기기 이름이 없다. `curl -s $B/actuator/prometheus | grep manyak_guest_trial_closed`에서 거절한 카운터만 는다(채팅 이미지는 턴이 먼저 402라 0).
- 열린 상태(T6): 변수 없이 다른 run을 띄워 `$V http <run> credit/trials.http accessToken=$tok`(5개 통과)와 게스트 스토리라인 curl(201) 뒤 조회의 `storylineGeneration.used`가 1이고, `manyak_guest_trial_closed_total`은 네 카운터 모두 0이다.

## Gotchas

- 스위치는 기동 때 읽는 설정이다. 같은 run에서 열고 닫을 수 없으니 상태마다 run을 따로 띄운다. 통합 테스트(`GuestTrialClosedIntegrationTests`)는 설정 빈을 바꿔 한 컨텍스트에서 둘 다 본다.
- 지표는 기동 때 네 카운터 모두 0으로 등록된다. 0이 보인다고 거절이 있었던 것은 아니다.
- 채팅 이미지 예약은 채팅 턴 예약 뒤에 있어 닫힌 상태의 HTTP 요청으로는 닿지 않는다. 이미지 카운터 거절은 통합 테스트가 서비스 호출로 본다.
- 회원 요청(6번)은 스텁 AI를 불러 `ai_call_logs`에 1건을 남긴다. 게스트 거절과 섞어 세지 않는다.
