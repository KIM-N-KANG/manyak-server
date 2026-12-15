# 간편 제작 공개 검수

간편 제작으로 완성한 스토리는 공개(PUBLIC)를 골라도 공개 검수 승인 전에는 남의 상세, 목록, 검색, 탐색, 홈에 나오지 않는다. 소유자 상세와 채팅은 바로 된다. 비공개(PRIVATE)로 완성하면 공개 검수 필요로 남고, 소유자가 공개 범위만 PUBLIC으로 바꿀 때 검수를 접수한다. 반려와 최종 실패는 스토리를 PRIVATE로 돌린다. 완성 응답과 `visibility` 값은 바뀌지 않는다. 기준은 하네스 MODERATION 4-1-14, STORY 4-3-7이다.

## Sub-features

- P1: PUBLIC 완성은 `stories.publish_review_status=PENDING`과 `story_submissions` PUBLISH 행을 만든다. 승인 전 남의 상세는 404, 소유자 상세는 200이다.
- P2: PRIVATE 완성은 `REQUIRED`로 남고 PUBLISH 행이 없다. 공개 범위만 PUBLIC으로 바꾸면 200을 주고 그때 PUBLISH 행을 만든다.
- P3: 승인하면 표시가 비고(NULL) 남의 상세와 공개 목록에 나온다.
- P4: 회원 제출본 목록(`/api/v1/stories/submissions`)에 PUBLISH 행이 나오지 않는다.
- P5: `MANYAK_MODERATION_PUBLISH_REVIEW_ENABLED=false`면 새 완성에 표시를 두지 않고 PUBLISH 행도 만들지 않는다. 공개 판정은 표시를 무시한다.

## How to get to it (user POV)

- 웹과 앱의 간편 제작 완성 화면(공개 범위 선택), 내 스토리 공개 범위 변경.
- API: `POST /api/v1/stories/simple`, `PATCH /api/v1/stories/{storyId}`(`{"visibility":"PUBLIC"}`), `GET /api/v1/stories/{storyId}`, `GET /api/v1/stories`, `GET /api/v1/stories/submissions`.

## Driving it with verify.sh

Preconditions: 회원 둘과 관리자 하나. 간편 제작은 이프 250을 먼저 차감하므로 작가 회원에게 관리자 지급으로 이프를 넣는다.

- 준비:

  ```bash
  B=$($V url <run>)
  o=$($V token <run> 공개검수작가); tok=$(echo "$o" | sed -n 's/^token=//p'); pid=$(echo "$o" | sed -n 's/^publicId=//p')
  tok2=$($V token <run> 다른회원 | sed -n 's/^token=//p')
  adm=$($V token <run> --admin 검증관리자 | sed -n 's/^token=//p')
  curl -s -H "Authorization: Bearer $adm" -H 'Content-Type: application/json' $B/api/v1/admin/credits/adjustments \
    -d "{\"memberId\":\"$pid\",\"type\":\"GRANT\",\"amount\":2000,\"expiresInDays\":90,\"idempotencyKey\":\"pr-$(date +%s)\",\"reason\":\"공개 검수 검증\"}"
  ```

- P1~P4: `$V http <run> story/simple-story-publish-review.http accessToken=$tok otherAccessToken=$tok2`. 17개 요청이 모두 통과해야 한다(5가 검수 중 404, 8이 200, 10에 PUBLISH 없음, 13~15가 승인 뒤 공개).
- 다시 읽기: `$V sql <run> "select s.visibility, s.publish_review_status, m.kind, m.status, length(m.content_hash), m.backfill from stories s join story_submissions m on m.story_id = s.id"`가 두 행 모두 `PUBLIC||PUBLISH|APPROVED|64|f`다. `grep story_publish_review_ /tmp/manyak-verify/<run>/server.log`에 `requested`(trigger COMPLETION, VISIBILITY_CHANGE)와 `completed`가 스토리마다 한 줄씩 있고 식별자만 있다.
- P5: `MANYAK_MODERATION_PUBLISH_REVIEW_ENABLED=false $V up <run>`으로 따로 띄워 같은 준비 뒤 PUBLIC 완성을 하면 남의 상세가 바로 200이고 `story_submissions`가 비어 있다.

## Gotchas

- local 프로파일의 검수 스텁은 항상 승인하고 1초 주기로 선점한다. 검수 중 상태(5번 404)는 요청을 바로 이어 보낼 때만 보인다. `.http` 12번이 응답 핸들러에서 4초를 기다려 승인 뒤 확인을 맞춘다.
- 반려, 최종 실패, 같은 내용 재공개의 이전 반려 재사용은 스텁으로 재현되지 않는다. 통합 테스트(`PublishReviewIntegrationTests`)가 고정한다. 마이그레이션의 REQUIRED 채우기와 제약은 `PublishReviewPostgresTests`가 실 PostgreSQL에서 본다.
- 게스트 소유 스토리는 공개 식별자를 아는 누구나 읽는 기존 규칙(`Story.isReadableBy`)이 있어 남의 상세 404를 볼 수 없다. 그래서 이 절차는 회원 작가로 본다.
- 스위치는 기동 때 읽는 설정이다. 켠 상태와 끈 상태는 run을 따로 띄운다.
