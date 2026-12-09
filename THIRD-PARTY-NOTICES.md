# 제3자 고지

서버 이미지에 함께 담기는 제3자 데이터의 출처와 라이선스입니다. 라이브러리 의존성은 `build.gradle.kts`를 봅니다.

| 데이터 | 출처와 라이선스 | 쓰는 곳 |
| --- | --- | --- |
| DB-IP IP to Country Lite(`/app/geoip/dbip-country-lite.mmdb`) | IP Geolocation by DB-IP(https://db-ip.com), [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) | 운영 Slack 알림의 앱 요청 국가. 이미지 빌드 때 그 달 파일을 받고, 같은 폴더의 `LICENSE.txt`에 같은 표기를 둡니다 |
