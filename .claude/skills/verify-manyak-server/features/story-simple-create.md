# 간편 제작과 스토리 상세

사용자가 장르와 주인공 태그를 골라 스토리라인 세 개를 받고, 하나를 골라 스토리를 완성한 뒤 공개 UUID로 상세를 본다. 게스트도 기기 ID로 만들 수 있고, 순차 정수나 없는 UUID로는 404만 받는다.

## Sub-features

- `story-genres`: 제공 장르 목록 조회.
- `story-storylines`: 간편 제작 스토리라인 생성(201, `simpleCreationId`, `storylines[]`).
- `story-complete`: 스토리라인 선택으로 스토리 완성(201, `id`는 UUID).
- `story-detail`: 상세 조회(표시 메타, 장르, 시작 설정, 인물, 공개 범위 기본값 `PUBLIC`).
- `story-idor`: 순차 정수와 없는 UUID는 404 `스토리를 찾을 수 없습니다.`

## How to get to it (user POV)

- 웹과 앱의 간편 제작 화면(장르 → 주인공 → 화풍 → 스토리라인 선택).
- API `GET /api/v1/stories/genres`, `POST /api/v1/stories/simple/storylines`, `POST /api/v1/stories/simple`, `GET /api/v1/stories/{storyId}`.

## Driving it with verify.sh

Preconditions:

- `$V doctor <run>`이 모두 `ok`다.
- 이번 실행에서 같은 기기 ID로 게스트 생성을 한도만큼 하지 않았다(파일이 실행마다 새 `deviceId`를 만든다).

- **게스트 생성부터 상세까지.** `$V http <run> story/story-detail.http`. 요청 0~5가 통과한다: 장르 조회 200, 스토리라인 201, 완성 201, 상세 200(단언 묶음 전부), 정수 id 404, 없는 UUID 404. 확인한 결과는 `10 requests completed, 1 have failed tests`이고 실패 1건은 아래 Gotchas의 `KNK-1482` 요청이다.
- **상세를 직접 다시 읽기.** 전사에서 상세 요청 URL의 UUID를 찾아 `curl -s localhost:$PORT/api/v1/stories/<UUID>`. `visibility`가 `PUBLIC`, `status`가 `PUBLISHED`, `author`가 `null`, `isOwner`가 `false`다.
- **저장 행 확인.** `$V sql <run> "select status, visibility from stories where public_id='<UUID>'"`. `PUBLISHED|PUBLIC`.
- **회원 소유 스토리.** 회원 토큰으로 스토리라인과 완성을 curl로 보낸다(`Authorization: Bearer $tok`, 기기 헤더 없이). 본문은 `{"requestId":"<새 UUID>","genreTagIds":[<장르 id>],"protagonist":{"customTags":["신중한"]}}`와 `{"requestId":"<새 UUID>","simpleCreationId":<응답값>,"storylineId":<storylines[0].id>}`이다. 같은 토큰으로 상세를 읽으면 `isOwner`가 `true`, `author.nickname`이 `$V token`에 준 닉네임, `author.id`가 `null`이다. 확인 때 첫 회원 생성은 잔액(1000)을 차감하지 않았다.

## Gotchas

- `story-detail.http` 마지막 요청 `KNK-1482 이름 토큰 검증`은 `user/user-personas.http`가 만드는 `personaStoryId`가 필요하다. 그 파일을 같은 명령의 앞에 주지 않으면 `Invalid URL ... {{personaStoryId}}`로 실패한다.
- `story/simple-story-creation.http`는 한 기기 ID로 게스트 생성을 여러 번 해서 중간부터 402 `GUEST_TRIAL_LIMIT_EXCEEDED`가 나고, 회원 절은 `@accessToken` 등 토큰이 비어 400이 난다(2026-12-08 실행: 71요청 중 17실패). 이 파일로 판정할 때는 바꾼 동작의 요청만 본다.
- 스토리라인 요청 본문의 현행 형식은 `genreTagIds`와 `protagonist`다. `customTags`에 `category`를 붙인 옛 형식은 400이다. `chat/` 아래 여러 파일과 `story/story-list.http`, `story/story-delete.http`, `story/simple-storyline-rating.http`가 아직 옛 형식이다.
- 스텁 AI라 제목, 장르 배열, 인물이 실제 AI와 다르다(`[스텁] ...`, 인물 `스텁 주인공`). 내용의 품질은 이 경로로 판정하지 않는다.
- 인물 이미지는 저장소가 설정되지 않아 `imageUrl`이 `null`이다.
