# 관리자 이프 조정

관리자는 회원에게 이프를 지급하거나 회수하고, 같은 멱등 키의 재시도는 처음 결과를 그대로 받는다. 모든 변경은 관리자 감사 로그에 남는다. 다른 기능의 회원 절에 필요한 잔액도 이 경로로 채운다.

## Sub-features

- `admin-auth`: 관리자 토큰(`aud=manyak-admin`, `admin_accounts` 행) 없이는 401.
- `credit-grant`: 지급(`appliedAmount`, `balance`, `expiresAt`).
- `credit-idempotent`: 같은 키 재시도는 처음 결과, 같은 키 금액 변경은 409.
- `credit-revoke`: 잔액 초과 회수는 부족분(`shortfall`)과 음수 없는 잔액.
- `credit-audit`: 변경마다 `admin_audit_logs` 행.

## How to get to it (user POV)

- 관리자 웹의 회원 상세 이프 조정.
- API `POST /api/v1/admin/credits/adjustments`, `GET|PUT|DELETE /api/v1/admin/credits/policies/...`.

## Driving it with verify.sh

Preconditions:

- `$V doctor <run>`이 모두 `ok`다.
- 관리자와 대상 회원: `admin=$($V token <run> --admin 검증관리자 | sed -n 's/^token=//p')`, `out=$($V token <run> 지급대상)`, `mid=$(echo "$out" | sed -n 's/^publicId=//p')`, `tok=$(echo "$out" | sed -n 's/^token=//p')`.

- **파일 실행.** `$V http <run> admin/credit.http adminToken=$admin memberId=$mid`. 3~8번(지급, 재시도, 초과 회수, 409, 366일 400, 없는 회원 404), 11~14번(출석 하한 400, 정책 삭제, 삭제 재시도 404, 토큰 없음 401)이 통과한다. 확인한 결과는 17요청 중 2실패다.
- **지급 하나만.** 다른 기능의 회원 절에 잔액이 필요하면 curl로 지급한다.

  ```bash
  curl -s -X POST localhost:$PORT/api/v1/admin/credits/adjustments -H "Authorization: Bearer $admin" \
    -H 'Content-Type: application/json' \
    -d "{\"memberId\":\"$mid\",\"type\":\"GRANT\",\"amount\":1000,\"expiresInDays\":30,\"idempotencyKey\":\"$(uuidgen)\",\"reason\":\"검증용 지급\"}"
  ```

  200과 `"appliedAmount":1000,"balance":1000`이 나온다.
- **다른 경로로 읽기.** `curl -s -H "Authorization: Bearer $tok" localhost:$PORT/api/v1/auth/me`의 `creditBalance`가 지급액이다.
- **감사 로그.** `$V sql <run> "select action, target_type from admin_audit_logs order by created_at"`. `CREDIT_GRANTED|MEMBER`, `CREDIT_REVOKED|MEMBER`, `CREDIT_POLICY_UPSERTED|CREDIT_POLICY` 등이 쌓인다.

## Gotchas

- `credit.http`는 5번에서 잔액 이상을 회수하므로 파일을 돈 뒤 대상 회원의 잔액은 0이다. 다른 기능에 쓸 회원은 curl로 따로 지급한다.
- 2번 `정책 7종`은 빈 DB에서 6종이 나와 실패한다(2026-12-08). 파일이 낡았는지 정책 시드가 빠졌는지는 아직 가리지 않았다. 정책을 바꾸는 변경이면 스펙과 대조해 분류한다.
- 10번 `갱신 주기 뒤 공개 정책 확인`은 정책 캐시 갱신 주기를 기다려야 한다. 연속 실행에서는 옛 값(250)이 나온다.
- 끝의 동시성 A와 B는 별도 클라이언트로 함께 보내야 의미가 있다. 연속 실행 결과로 판정하지 않는다.
- 관리자 토큰은 `aud`가 있어 앱 API에는 401이다. 앱 API는 회원 토큰으로 부른다.
