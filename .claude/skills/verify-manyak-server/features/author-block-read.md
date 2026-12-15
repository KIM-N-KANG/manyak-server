# 차단한 작성자의 조회 경로 적용

회원이 작성자를 차단하면 그 회원에게서 작성자의 스토리가 공개 목록, 탐색, 홈, 검색에서 빠지고, 상세와 채팅 시작은 404 `AUTHOR_BLOCKED`가 된다. 비회원, 무효 토큰, 작성자 본인, 차단하지 않은 회원에게는 그대로 보이고, 해제하면 다음 요청부터 다시 보인다. 일괄 조회, 좋아요, 신고, 기존 채팅, 공유 링크는 바뀌지 않는다. 기준은 하네스 STORY 4-1-1 차단 적용, 4-2-7, CHAT 4-2-2다. 차단과 해제 자체는 [작성자 차단](./author-block.md)이다.

## Sub-features

- R1: `GET /api/v1/stories`(정렬 네 가지, 오리지널 필터), `GET /api/v1/stories/explore`는 쿼리의 NOT EXISTS로 빼서 페이지 크기와 커서가 그대로다.
- R2: `GET /api/v1/stories/home`은 토큰을 검사하지 않는 경로지만 유효한 회원 토큰이면 차단을 적용한다. 필터와 기본 섹션은 상한까지 다른 스토리로 채우고 수동 지정 섹션은 건너뛰고 뒤 스토리를 당긴다.
- R3: `GET /api/v1/stories/search`는 DB 재검사에서 빼고 재색인하지 않는다. 대체 검색은 쿼리에서 뺀다.
- R4: `GET /api/v1/stories/{storyId}`, `POST /api/v1/chats`는 404 `AUTHOR_BLOCKED`. 읽을 수 없는 스토리는 기존 404 `NOT_FOUND`.
- R5: 토큰 없음, 무효 토큰, 미동의와 탈퇴 회원 토큰의 홈은 401, 403으로 바뀌지 않고 차단 없이 200이다.

## How to get to it (user POV)

- 앱과 웹의 홈, 탐색, 목록, 검색 화면과 스토리 상세, 채팅 시작 버튼.
- API는 위 경로.

## Driving it with verify.sh

Preconditions: 회원 토큰 두 개(작성자, 차단하는 회원)를 만든다. 작성자 토큰은 실행마다 새로 만든다(같은 회원의 두 번째 간편 제작은 체험 소진 402).

- R1, R2, R4: `A=$($V token <run> 작가 | sed -n 's/^token=//p'); B=$($V token <run> 차단회원 | sed -n 's/^token=//p'); $V http <run> story/story-author-block-read.http authorToken=$A accessToken=$B`. 2026-12-15 실행 결과 `23 requests completed, 0 have failed tests`.
- 다시 읽기: 실행 뒤 `$V sql <run> "select count(*) from user_blocks"`가 0(파일 끝에서 해제), `$V sql <run> "select u.nickname, count(c.id) from story_chats c join users u on u.id=c.user_id group by u.nickname"`가 `차단회원|1`(차단 중 채팅 시작은 행을 만들지 않고 해제 뒤 한 건).
- NOT EXISTS 인덱스: 스토리와 `user_blocks`를 넉넉히 넣고 `ANALYZE` 뒤 `EXPLAIN`하면 차단 조건이 `Index Only Scan using uq_user_blocks_pair`(Index Cond `blocker_user_id = ...`)로 나온다. 행이 수십 개뿐이면 순차 스캔이 골라진다.

## Gotchas

- 검색은 OpenSearch를 띄우지 않아 503이라 이 경로로 못 본다. `AuthorBlockReadPathIntegrationTests`가 OpenSearch 목으로 재검사와 대체 검색을 본다.
- 탐색은 표지가 있는 스토리만 싣는다. 스텁 간편 제작본에 표지가 없으면 차단 전에도 탐색에 없으니 탐색 확인은 통합 테스트를 본다.
- 동의 게이트가 켜진 환경에서 미동의 회원 토큰의 `GET /api/v1/stories`, `/search`, `/explore`는 이 변경 전부터 403 `CONSENT_REQUIRED`다(선택 인증 경로). 홈만 토큰을 검사하지 않는 경로라 200이다.
