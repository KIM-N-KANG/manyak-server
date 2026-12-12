#!/usr/bin/env bash
# mask.sed 시험. 실행: .claude/skills/verify-manyak-server/scripts/mask-test.sh
set -euo pipefail
sed_file="$(dirname "$0")/mask.sed"
fail=0
check() {
  local got; got="$(printf '%s\n' "$1" | sed -E -f "$sed_file")"
  if [[ "$got" == "$2" ]]; then echo "ok   $1"; else echo "FAIL $1 -> $got (기대: $2)"; fail=1; fi
}
check 'Authorization: Bearer abc.def'          'Authorization: <masked>'
check 'authorization: Bearer abc'              'authorization: <masked>'
check 'AUTHORIZATION: Bearer abc'              'AUTHORIZATION: <masked>'
check 'AuThOrIzAtIoN:Bearer abc'               'AuThOrIzAtIoN:<masked>'
check 'Proxy-Authorization: Basic dXNlcg=='    'Proxy-Authorization: <masked>'
check '{"accessToken":"eyJxxxx.eyJyyyy.zzzz"}' '{"accessToken":"<jwt>"}'
check '│ accessToken = abcdef │'                '│ accessToken = <masked> │'
check 'Content-Type: application/json'         'Content-Type: application/json'
exit "$fail"
