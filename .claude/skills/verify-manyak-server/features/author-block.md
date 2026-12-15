# 작성자 차단

회원이 스토리를 골라 그 작성자를 차단하고, 내 차단 목록에서 닉네임, 프로필 이미지, 차단 시각을 보고, 목록 항목이나 스토리로 해제한다. 응답에는 작성자의 회원 식별자가 없다. 새 차단마다 신고 웹훅으로 운영 Slack이 한 번 간다. 정지 회원도 쓸 수 있고 탈퇴하면 그 회원이 한 차단과 받은 차단이 지워진다. 기준은 하네스 MODERATION 4-1-16, 4-2-11~4-2-14다. 차단한 작성자의 스토리를 목록과 상세에서 빼는 것은 이 기능 파일의 범위 밖이다(KNK-2477).

## Sub-features

- B1: `POST /api/v1/stories/{storyId}/author-block` 200 차단 항목(`blockId`, `nickname`, `profileImageUrl`, `blockedAt`). 재요청은 같은 항목.
- B2: 본인 스토리 400 `CANNOT_BLOCK_SELF`, 게스트 소유, 공식 계정, 탈퇴 작성자 400 `AUTHOR_NOT_BLOCKABLE`, 없거나 읽을 수 없는 스토리 404, 토큰 없음 401.
- B3: `GET /api/v1/users/me/blocks` 커서 페이지(`limit` 1~50, 기본 20), 빈 목록은 `{"items":[],"nextCursor":null}`, 정수 아닌 `limit`와 잘못된 `cursor` 400.
- B4: `DELETE /api/v1/stories/{storyId}/author-block`과 `DELETE /api/v1/users/me/blocks/{blockId}`는 없어도 204, 다른 회원의 `blockId`는 지우지 않는다.
- B5: 정지 회원은 차단, 목록, 해제가 되고 신고만 403이다.
- B6: 작성자가 탈퇴하면 받은 차단이 지워지고 그 작성자의 스토리는 `AUTHOR_NOT_BLOCKABLE`이다.
- B7: 로그 `author_blocked`, `author_unblocked`, 웹훅 미설정이면 WARN `author_block_notification_failed ... error=WebhookUnset`, 지표 `story_author_block_requests_total{outcome}`.

## How to get to it (user POV)

- 앱과 웹의 스토리 상세 메뉴(작성자 차단), 설정의 차단 목록. 클라이언트 화면은 이 서버 변경과 별도다.
- API는 위 네 경로.

## Driving it with verify.sh

Preconditions: 서로 다른 회원 토큰 세 개(작성자, 차단하는 회원, 다른 회원)를 만든다. 작성자 토큰은 실행마다 새로 만든다(같은 회원으로 두 번째 간편 제작은 체험 소진 402).

- B1~B4: `for n in a b o; do $V token <run> 회원$n | sed -n 's/^token=//p' > /tmp/<run>-$n.tok; done` 뒤 `$V http <run> story/story-author-block.http authorToken=$(cat /tmp/<run>-a.tok) accessToken=$(cat /tmp/<run>-b.tok) otherToken=$(cat /tmp/<run>-o.tok)`. 2026-12-15 실행 결과 `27 requests completed, 0 have failed tests`.
- 행 다시 읽기: 차단 뒤 `$V sql <run> "select public_id, story_id, created_at from user_blocks"`. `public_id`가 응답의 `blockId`, `story_id`가 기준 스토리의 내부 id다.
- B5: `$V sql <run> "update users set status='SUSPENDED' where public_id='<차단 회원 publicId>'"` 뒤 같은 토큰으로 차단 200, 목록 200, 신고 403, 항목 해제 204.
- B6: 다시 차단해 `user_blocks` 1행을 만든 뒤 작성자 토큰으로 `curl -X DELETE $B/api/v1/users/me` 204, `user_blocks` 0행, 같은 스토리 차단은 400 `AUTHOR_NOT_BLOCKABLE`.
- B7: `grep -E 'author_blocked|author_unblocked|author_block_notification_failed' /tmp/manyak-verify/<run>/server.log`, `curl -s $B/actuator/prometheus | grep story_author_block`.

## Gotchas

- 이 스킬은 Slack 웹훅을 넘기지 않아 알림 본문은 볼 수 없고 WARN 한 줄만 남는다. 본문 형식은 `SlackAuthorBlockNotifierTests`와 `AuthorBlockIntegrationTests`가 본다.
- IntelliJ HTTP Client의 `response.body`에는 `onEachLine`, `onEachMessage` 함수 키가 붙는다. 필드 집합을 단언할 때 함수 키를 뺀다.
- `client.test` 본문은 핸들러 끝에 돌 수 있다. 같은 핸들러에서 덮어쓰는 전역값과 비교하려면 값을 먼저 상수에 담는다.
- 동시 차단과 탈퇴 경합(회원 행 공유 잠금)은 이 경로로 재현하지 않는다. `StoryTakedownPostgresTests$AuthorBlocks`가 실제 PostgreSQL에서 본다.
