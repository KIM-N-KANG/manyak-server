# 회원 인증

로그인한 사용자는 access 토큰으로 자기 정보를 읽고, 토큰이 없거나 위조, 만료됐으면 공통 401 응답을 받는다. 로그인 자체(소셜 ID 토큰 검증)와 refresh 회전은 외부 IdP가 필요해 이 경로 밖이다.

## Sub-features

- `auth-me`: 유효 토큰으로 `/me` 200, `id`는 토큰 `sub`(회원 `public_id`).
- `auth-reject`: 토큰 없음, 위조, 만료는 401 `UNAUTHORIZED`, 문구 `유효하지 않은 인증입니다.`
- `auth-refresh-errors`: refresh 본문 오류 400, 발급된 적 없는 refresh 401.
- `auth-provider-errors`: 미지원 제공자 400, Apple nonce 누락 400과 불일치 401.

## How to get to it (user POV)

- 웹과 앱의 로그인 뒤 모든 화면(마이 페이지의 닉네임, 이프 잔액).
- API `GET /api/v1/auth/me`, `POST /api/v1/auth/token/refresh`, `POST /api/v1/auth/social/{provider}`.

## Driving it with verify.sh

Preconditions:

- `$V doctor <run>`이 모두 `ok`다.

- **토큰 만들기.** `out=$($V token <run> 검증회원)`. `publicId=<UUID>`와 `token=<JWT>` 두 줄이 나온다. `tok=$(echo "$out" | sed -n 's/^token=//p')`.
- **`/me` 직접 확인.** `curl -s -H "Authorization: Bearer $tok" localhost:$PORT/api/v1/auth/me`. `id`가 위 `publicId`, `nickname`이 `검증회원`, `status`가 `ACTIVE`, `creditBalance`가 `0`이다.
- **파일 실행.** `$V http <run> auth/auth.http accessToken=$tok`. 0~8번(토큰 없음, 위조, 만료 401, `/me` 200과 `sub` 일치, refresh 400과 401), 10번대 재사용 차단, 인증 정합 절(미지원 제공자, Apple nonce), 삭제된 핸드오프 경로 401과 404가 통과한다. 확인한 결과는 42요청 중 12실패이고, 실패는 모두 아래 Gotchas의 유형이다.

## Gotchas

- 9번대 refresh 회전, 11번 정지 계정 회전, C1~C10 소셜 동의, 끝의 소셜 호환 절은 로그인이 발급한 refresh 토큰이나 실제 Google ID 토큰이 필요해 401로 실패한다. `$V token`은 access 토큰만 만든다.
- C9(게이트 on에서 미동의 회원 403)는 동의 게이트 설정을 켠 서버가 전제다. 기본 기동에서는 200이 나온다.
- `$V token`은 외부 IdP를 건너뛴다. 로그인, refresh, 소셜 연동 코드를 바꿨다면 이 기능 파일로 증명되지 않는다고 보고하고 통합 테스트로 대신한다.
- 토큰은 이 실행 전용 키로 서명된다. 다른 `run`이나 사용자의 개발 서버에서는 401이다.
