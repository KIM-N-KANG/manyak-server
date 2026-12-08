# verify.sh http가 전사와 report.xml에 적용한다(sed -E). mask-test.sh가 이 규칙을 시험한다.
# Authorization 헤더 값. 헤더 이름은 대소문자를 가리지 않는다(BSD sed에 I 플래그가 없어 글자마다 묶음).
s/([Aa][Uu][Tt][Hh][Oo][Rr][Ii][Zz][Aa][Tt][Ii][Oo][Nn][[:space:]]*:[[:space:]]*)[^[:space:]].*/\1<masked>/
# JWT 모양 문자열(응답 본문, 변수 표 어디든)
s/eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+/<jwt>/g
# ijhttp 변수 표의 ...Token = 값
s/(Token[[:space:]]*=[[:space:]]*)[^[:space:]│]+/\1<masked>/g
