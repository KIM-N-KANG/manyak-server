# 기존 간편 제작 공개본 일괄 검수

검수 없이 이미 공개된 간편 제작 스토리를 설정으로 켠 채우기 작업이 한 번 공개 검수한다. 결과 전까지 공개를 유지하고(표시 없음) `backfill` 공개 검수 행만 넣는다. 기준은 하네스 MODERATION 4-1-15, 6-3, 6-5다.

## Sub-features

- B1: 대기 중인 일괄 검수 행이 상한(`MANYAK_MODERATION_PUBLISH_BACKFILL_MAX_PENDING`, 기본 2) 미만일 때만 차이만큼 넣는다. 대상이 없으면 `story_publish_backfill_exhausted`를 한 번 남긴다.
- B2: 일괄 검수 행이 대기 중이면 소유자의 내용 수정은 409, 공개 범위 단독 수정은 200이다. 결과 전에는 남에게 계속 공개된다.
- B3: 승인은 스토리를 바꾸지 않는다.
- B4: 상한이 슬롯 수 이상이거나, 삽입 실패 상한(`MANYAK_MODERATION_PUBLISH_BACKFILL_ENQUEUE_FAILURE_LIMIT`, 기본 20)이 1 미만이거나, 켰는데 마감이 없거나 24시간을 넘으면 기동하지 않는다.

## Driving it with verify.sh

일괄 검수 키와 `MANYAK_AI_MODERATION_POLL_ENABLED`는 셸에 값이 있을 때만 서버에 넘어간다.

- B4: `MANYAK_MODERATION_PUBLISH_BACKFILL_MAX_PENDING=4 $V up <run>`, `MANYAK_MODERATION_PUBLISH_BACKFILL_ENABLED=true $V up <run>`(마감 없음). 둘 다 `server가 기동 중 종료됐습니다`, 로그에 `Publish backfill max-pending ...`, `Publish backfill deadline is required when enabled`.
- 켜서 띄우기(대기를 보려면 선점 끔):

  ```bash
  DL=$(date -u -v+2H +%Y-%m-%dT%H:%M:%SZ)
  MANYAK_MODERATION_PUBLISH_BACKFILL_ENABLED=true MANYAK_MODERATION_PUBLISH_BACKFILL_DEADLINE=$DL \
    MANYAK_MODERATION_PUBLISH_BACKFILL_INTERVAL=3000 MANYAK_AI_MODERATION_POLL_ENABLED=false $V up <run>
  ```

- 대상 만들기: `story-publish-review.md`의 준비로 간편 제작 PUBLIC 완성을 세 번 한 뒤, 공개 검수 도입 전 데이터처럼 만든다.
  `$V sql <run> "BEGIN; DELETE FROM story_submissions WHERE kind = 'PUBLISH'; UPDATE stories SET publish_review_status = NULL WHERE publish_review_status = 'PENDING'; COMMIT;"`
- B1: 몇 초 뒤 `select s.id, s.publish_review_status, m.kind, m.status, m.backfill from stories s left join story_submissions m on m.story_id = s.id`에 `backfill=t` 대기 행이 정확히 2개, 표시는 모두 NULL. 로그는 `story_publish_backfill_enqueued inserted=2 skipped_conflict=0 pending_before=0` 한 줄이고 이후 주기는 넣지 않는다.
- B2: `$V http <run> story/publish-backfill.http accessToken=$tok otherAccessToken=$tok2 backfillStoryId=<대기 행이 있는 스토리>`. 7개 요청 통과, 뒤에 SQL로 내용 그대로와 행 대기 유지를 본다.
- B3: 선점을 켠 run으로 같은 준비를 하면 2건 승인 뒤 다음 주기에 1건, 이어 `story_publish_backfill_exhausted`. `stories`의 제목과 `updated_at`이 전후 같고 공개 목록에 그대로 나온다.

## Gotchas

- 반려, 최종 실패의 보류 전환, 연속 실패 정지, 마감, 동시 삽입은 스텁으로 재현되지 않는다. `PublishBackfillIntegrationTests`가 고정한다.
- 정지와 소진 로그는 인스턴스마다 상태가 바뀐 첫 주기에만 남는다.
- 마감은 기동 시각 기준 24시간 안이어야 하므로 run을 오래 두었다가 다시 띄우면 마감을 새로 준다.

확인: 2026-12-15, run kb2479a/b(기동 실패), kb2479(선점 끔, B1, B2), kb2479c(선점 켬, B1, B3).
