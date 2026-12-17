# 신고 처리

관리자가 미처리 신고를 스토리 단위로 보고, 스토리 하나의 신고 설명을 확인한 뒤 결과(`TAKEN_DOWN`, `NO_VIOLATION`, `STORY_DELETED`)를 골라 종결한다. 기존 공개 중단 API로 내려도 그 스토리의 미처리 신고가 `TAKEN_DOWN`으로 함께 닫힌다. 기준은 하네스 MODERATION 4-1-17, 4-2-16~4-2-18, 결정 21이다(KNK-2503).

## Sub-features

- R1: `GET /api/v1/admin/moderation/reports` 미처리 신고를 스토리로 묶어 오래된 순. 설명과 신고자는 싣지 않는다.
- R2: `GET /api/v1/admin/moderation/stories/{storyId}/reports` 스토리 상태(`story`), `openReportCount`, `latestOpenReportedAt`, 신고 전체와 설명.
- R3: `POST /api/v1/admin/moderation/stories/{storyId}/reports/resolve` 결과별 종결, 재요청 `resolvedCount` 0, 409 `STORY_NOT_TAKEDOWNABLE`, `STORY_NOT_DELETED`.
- R4: 공개 중단 API 성공 시 미처리 신고 자동 종결, 감사 변경 후 값 `resolvedReportCount`.

## How to get to it (user POV)

- 관리자 웹의 신고 화면(프론트엔드 별도). 회원 앱은 바뀌지 않는다.

## Driving it with verify.sh

Preconditions: 작가 회원, 신고 회원, 관리자 토큰과 작가의 공개 스토리. 스토리는 SQL로 넣는다.

- `$V token <run> 작가`, `$V token <run> 신고회원`, `$V token <run> --admin 관리자`
- `$V sql <run> "insert into stories(public_id, user_id, title, status, visibility) select '<uuid>', id, '검증 스토리', 'PUBLISHED', 'PUBLIC' from users where public_id='<작가 publicId>'"`
- R1~R3: `$V http <run> admin/story-reports.http adminToken=... reporterToken=... storyId=<uuid>`. 2026-12-17 실행 결과 `9 requests completed, 0 have failed tests`.
- 행 다시 읽기: `$V sql <run> "select resolution, resolved_at, resolved_by_user_id is not null from story_reports"`, `$V sql <run> "select action, reason from admin_audit_logs order by id"`.
- R4: 다른 회원으로 `POST /api/v1/stories/<uuid>/reports` 201 뒤 관리자 토큰으로 `POST /api/v1/admin/moderation/stories/<uuid>/takedown` 200, 그 신고의 `resolution`이 `TAKEN_DOWN`, `after_state->>'resolvedReportCount'`가 1.

## Gotchas

- 시각은 마이크로초까지 응답한다. 목록이나 상세의 시각을 그대로 `reportedUntil`로 보내야 그 시각의 신고까지 닫힌다.
- 동시 처리 직렬화와 체크 제약은 이 경로로 재현하지 않는다. `StoryTakedownPostgresTests$ReportResolutions`가 실제 PostgreSQL에서 본다.
