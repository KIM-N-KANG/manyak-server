# 채팅 생성과 이어쓰기 스트리밍

사용자가 스토리에서 채팅을 만들고 입력을 보내면 인물의 응답이 SSE로 흘러나오고, 끝나면 턴이 저장된다. 회원은 턴마다 모델 비용만큼 이프가 차감되고, 게스트는 기기별 체험 횟수를 쓴다.

## Sub-features

- `chat-create`: 스토리 UUID로 채팅 생성(201, `id`는 UUID).
- `chat-stream`: 이어쓰기 SSE(`started` → `token`... → `completed`).
- `chat-persist`: 스트림 뒤 상세 재조회에 턴이 저장돼 있음.
- `chat-charge`: 회원 이어쓰기의 이프 차감(새 채팅 기본 AURORA 50).
- `chat-guard`: 정수 id 404, 빈 입력 400, 토큰 없음이나 남의 회원 채팅 403, 잔액 부족 402.

## How to get to it (user POV)

- 스토리 상세의 채팅 시작, 채팅 화면의 입력창.
- API `POST /api/v1/chats`, `POST /api/v1/chats/{chatId}/turns/stream`, `GET /api/v1/chats/{chatId}`.

## Driving it with verify.sh

Preconditions:

- `$V doctor <run>`이 모두 `ok`다.
- 회원 절을 볼 때는 토큰 두 개: `tok=$($V token <run> | sed -n 's/^token=//p')`, `tok2=...`(다른 회원).

- **게스트 채팅 흐름.** `$V http <run> chat/chat-stream.http accessToken=$tok otherAccessToken=$tok2`. 요청 0~7(장르 조회, 스토리라인, 완성, 채팅 생성 201, SSE 이어쓰기, 상세 재조회, 정수 id 404, 빈 입력 400)이 통과한다. 확인한 결과는 41요청 중 10실패이고, 실패는 모두 아래 Gotchas의 유형이다.
- **회원 차감까지 curl로.** 관리자로 이프를 지급한 회원 토큰 `$tok`로 채팅을 만들고 스트림을 연다.

  ```bash
  cid=$(curl -s -X POST localhost:$PORT/api/v1/chats -H "Authorization: Bearer $tok" \
    -H 'Content-Type: application/json' -d '{"storyId":"<스토리 UUID>"}' | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])')
  curl -sN --max-time 30 -X POST localhost:$PORT/api/v1/chats/$cid/turns/stream -H "Authorization: Bearer $tok" \
    -H 'Content-Type: application/json' -H 'Accept: text/event-stream' -d '{"userInput":"마법수정에 손을 올린다."}' | grep '^event:' | sort | uniq -c
  curl -s -H "Authorization: Bearer $tok" localhost:$PORT/api/v1/auth/me
  ```

  `event:started` 1, `event:token` 여러 개(확인 때 34), `event:completed` 1이 나오고 `/me`의 `creditBalance`가 50 줄어든다(1000 → 950).
- **저장 행.** `$V sql <run> "select count(*) from story_messages m join story_chats c on c.id = m.chat_id where c.public_id = '$cid'"`. 턴 1회에 입력과 응답 2행이 생긴다.

## Gotchas

- 파일은 사람이 요청 사이에 간격을 두고 누르는 것을 전제한다. CLI는 앞 턴 생성이 끝나기 전에 다음 이어쓰기를 보내 409 `CHAT_TURN_IN_PROGRESS`가 난다(16, 23번, Redis 장애 절). 이 실패는 동작 결함이 아니다.
- 10번(회원 해피 패스)은 새 회원의 잔액이 0이라 402다. 이프를 먼저 지급하고 위 curl 절차로 확인한다.
- 13-1번(정지 계정), 25~28번(생성 중 재연결), `KNK-1482`, 자유 조회 절은 각각 정지 회원 토큰, 생성 진행 중 별도 탭, 다른 파일의 전역값, 실제 UUID가 필요하다.
- 20~21번 선택지 절은 앞 턴 번호를 상세에서 읽는데 연속 실행에서는 턴이 아직 생성 중이라 400이 날 수 있다.
- 스텁 채팅은 고정 문장이다. 응답 내용, 엔딩 판정, 실시간 이미지(S3 미설정)는 이 경로로 판정하지 않는다.
- 채팅 테이블은 `story_chats`, 메시지는 `story_messages`다(`chats`, `chat_turns`는 없다). 채팅 상세는 소유자 토큰 없이 부르면 403이다.
