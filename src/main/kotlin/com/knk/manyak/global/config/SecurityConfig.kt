package com.knk.manyak.global.config

import com.knk.manyak.global.observability.RequestCorrelationFilter
import com.knk.manyak.global.ratelimit.GuestRequestLimitFilter
import com.knk.manyak.global.ratelimit.GuestRequestLimiter
import com.knk.manyak.global.security.AccountAccessPort
import com.knk.manyak.global.security.ApiAuthenticationEntryPoint
import com.knk.manyak.global.security.InternalSecretAuthenticationFilter
import com.knk.manyak.global.security.DeletedAccountRejectionFilter
import com.knk.manyak.global.security.OptionalJwtAuthenticationFilter
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
import org.springframework.web.cors.CorsConfiguration
import tools.jackson.databind.ObjectMapper
import org.springframework.web.cors.CorsConfigurationSource
import org.springframework.web.cors.UrlBasedCorsConfigurationSource

@Configuration
@EnableWebSecurity
class SecurityConfig {

    @Bean
    fun securityFilterChain(
        http: HttpSecurity,
        jwtDecoder: JwtDecoder,
        environment: Environment,
        accountAccess: AccountAccessPort,
        objectMapper: ObjectMapper,
        guestRequestLimiter: GuestRequestLimiter,
        @Value("\${manyak.internal.shared-secret:}") internalSharedSecret: String,
        // 게스트 허용 경로의 무효 토큰 거절(백엔드 설정 3-7, KNK-2462). 끄면 무효 토큰을 익명으로 처리하는 롤백 스위치다.
        @Value("\${manyak.request-limit.reject-invalid-token:true}") rejectInvalidGuestAllowedToken: Boolean,
    ): SecurityFilterChain {
        val authenticationEntryPoint = ApiAuthenticationEntryPoint(objectMapper)
        return http
            .cors { }
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests {
                // 관리자 경로 이중 방어(KNK-2068). 관리자 경로는 admin 모듈의 관리자 체인(AdminSecurityConfig, @Order(1))이
                // 먼저 잡으므로 정상 상태에서는 이 규칙에 도달하지 않는다. 관리자 체인이 등록되지 않거나 매처가 바뀌어
                // 요청이 이 앱 체인으로 떨어지면, 일반 회원 토큰이 아래 anyRequest().authenticated()로 관리자 API를
                // 통과하게 된다. 그 경우에도 전부 막도록 다른 어떤 규칙보다 먼저 거부한다.
                it.requestMatchers("/api/v1/admin/**").denyAll()
                // /actuator/prometheus 무인증 허용은 local 프로파일로만 한정한다(스펙 §4-7).
                // 아래 전역 permitAll 목록에 넣으면 안 된다: 지금은 운영 exposure(health,info)에 없어 뚫리지 않을 뿐,
                // 나중에 누가 exposure에 prometheus 한 줄을 더하는 순간 인증 없이 내부 지표가 공개된다.
                // 노출 목록과 인증 게이트를 두 겹으로 유지한다.
                if (environment.matchesProfiles("local")) {
                    it.requestMatchers("/actuator/prometheus").permitAll()
                }
                it
                    .requestMatchers(
                        "/actuator/health",
                        "/actuator/health/**",
                        // 빌드 정보와 커밋(KNK-2126). CI가 배포된 커밋을 공개 주소로 확인한다. env, java 같은 다른 info 기여자는
                        // 기본으로 꺼져 있어 build 절만 나간다.
                        "/actuator/info",
                        "/v3/api-docs",
                        "/v3/api-docs/**",
                        "/swagger-ui/**",
                        "/swagger-ui.html",
                        "/error",
                        // 프로필 프리셋 이미지(static/profile-presets)는 공개 자산이다(스펙 §4-5 B7). 공개 스토리
                        // author.profileImageUrl로 무인증 조회에 노출되므로 인증 없이 서빙해야 한다.
                        "/profile-presets/**",
                    ).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/batch")).permitAll()
                    // 채팅 ID는 추측 불가능한 공개 식별자(UUID)다. 형식을 제약하지 않고 모든 값을 통과시켜,
                    // 존재 여부 판단(404)은 서비스가 일관되게 처리한다. 순차 정수·임의 값 모두 404로 통일된다.
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/chats/models")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.PATCH, "/api/v1/chats/{chatId}")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/chats/{chatId}")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/chats/{chatId}/generations/{generationId}/stream")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.DELETE, "/api/v1/chats/{chatId}")).permitAll()
                    // 채팅 공유(§4-3-11). 발급은 인증 선택(소유권 게이트는 서비스가 403), 열람은 인증 불필요 —
                    // 추측 불가 공유 토큰(UUID) 보유가 접근 수단이다. 열람은 요청자 신원을 쓰지 않는다.
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/{chatId}/shares")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/shares/{shareId}")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/stream")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/regenerate/stream")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/edit/stream")).permitAll()
                    // 선택지 생성(§4-3-3). 인증 게스트 허용(회원 소유 검증은 서비스가 403). turnId는 숫자.
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/{turnId:\\d+}/choices")).permitAll()
                    // 로어북 카탈로그는 인증 없이 조회하는 공개 목록이다(일반 제작 참조용). {storyId} 매처보다 앞에 둬 명시적으로 허용한다.
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/lorebooks")).permitAll()
                    // 공개 스토리 목록(KNK-149)도 인증 없는 공개 목록이다. 요청자 신원을 쓰지 않으며,
                    // 정확 경로라 하위 {storyId} 매처와 겹치지 않는다.
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/search")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/explore")).permitAll()
                    // 스토리 ID도 추측 불가능한 공개 식별자(UUID)다(KNK-256). 형식을 제약하지 않고 모든 값을 통과시켜,
                    // 존재 여부 판단(404)은 서비스가 일관되게 처리한다. 순차 정수·임의 값 모두 404로 통일된다(IDOR 차단).
                    .requestMatchers("/api/v1/stories/submissions", "/api/v1/stories/submissions/**").authenticated()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/{storyId}")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.DELETE, "/api/v1/stories/{storyId}")).permitAll()
                    // 일반 제작 등록·PATCH·제출본 API는 인증 필수(§4-3-8).
                    // 수정 폼 조회의 기존 게스트 접근만 유지한다. 소유권 검증은 서비스가 처리한다.
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/{storyId}/edit")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/art-styles")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/simple/tags")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/stories/simple/storylines")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/stories/simple")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.PUT, "/api/v1/stories/simple/storylines/{storylineId:\\d+}/rating")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.DELETE, "/api/v1/stories/simple/storylines/{storylineId:\\d+}/rating")).permitAll()
                    // 백그라운드 생성 복구 조회(§4-3-8). 인증 선택(회원 userId 귀속·게스트 device). 소유 게이트(404)는 서비스가 처리한다.
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/simple/creation-requests/{requestId}")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/stories/batch")).permitAll()
                    // 피드백은 익명 제출을 허용한다. 로그인 상태면 인증 도입 후 서버가 user_id 를 채운다.
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/feedbacks")).permitAll()
                    // 이프 수치 조회(KNK-1090)는 로그인 전 안내 화면도 읽는 공개 조회다. OPTIONAL_AUTH_MATCHERS에 있으므로
                    // permitAll을 여기 명시해야 한다(BEARER_SKIP_MATCHERS와 달리 그 배열은 permitAll에 자동 반영되지 않는다).
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/users/me/trials")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/credits/policies")).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/credits/products")).permitAll()
                    // 인증 없이 호출하는 공개 인증 엔드포인트(Google·Kakao 로그인, refresh 회전).
                    // - 로그인: 아직 우리 토큰이 없는 상태에서 호출한다.
                    // - refresh: access 없이 회전한다(토큰 유효성은 서비스가 검증한다).
                    // 두 경로 모두 bearerTokenResolver에서도 토큰을 무시하므로(아래 resolver),
                    // 클라이언트가 자동 첨부한 만료/위조 access 헤더로 막히지 않는다.
                    // /api/v1/auth/me 는 anyRequest().authenticated() 로 보호된다.
                    // 내부 경로는 사용자 인증 대신 InternalSecretAuthenticationFilter가 시크릿을 검증한다.
                    .requestMatchers(INTERNAL_API_MATCHER).permitAll()
                    .requestMatchers(*BEARER_SKIP_MATCHERS).permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/{chatId}/fork")).authenticated()
                    .anyRequest().authenticated()
            }
            .addFilterBefore(
                InternalSecretAuthenticationFilter(internalSharedSecret, INTERNAL_API_MATCHER, objectMapper),
                BearerTokenAuthenticationFilter::class.java,
            )
            // 선택 인증과 게스트 허용 인증 필터. 익명 허용(permitAll) 도메인 경로에서만 동작한다.
            // - 선택(OPTIONAL_AUTH_MATCHERS): 유효 access 토큰이면 principal(Jwt)을 채우고 토큰이 없거나 만료·위조면 익명으로 통과(401 없음).
            // - 게스트 허용(GUEST_ALLOWED_MATCHERS): 토큰이 없으면 게스트, 유효한 앱 토큰이면 회원, 그 밖의 토큰은 401.
            // 두 수준 모두 판정 결과를 요청 속성(AppRequester)으로 남겨 게스트 요청 제한이 읽는다.
            // 이 경로들은 아래 bearerTokenResolver에서 토큰 resolve를 건너뛰므로 RS 필터(BearerTokenAuthenticationFilter)가
            // 401을 내지 않고, 인증 시도는 이 필터만 수행한다. RS 필터보다 앞에 둬 동일 요청에서 principal을 먼저 확정한다.
            .addFilterBefore(
                OptionalJwtAuthenticationFilter(
                    jwtDecoder = jwtDecoder,
                    requestMatcher = { request ->
                        OPTIONAL_AUTH_MATCHERS.any { it.matches(request) } && BEARER_SKIP_MATCHERS.none { it.matches(request) }
                    },
                    guestAllowedMatcher = { request -> GUEST_ALLOWED_MATCHERS.any { it.matches(request) } },
                    rejectInvalidGuestAllowedToken = rejectInvalidGuestAllowedToken,
                    authenticationEntryPoint = authenticationEntryPoint,
                ),
                BearerTokenAuthenticationFilter::class.java,
            )
            // 탈퇴(DELETED) 계정의 잔여 access 토큰 전면 거부(KNK-1019). optional 필터·RS 필터 둘 다의
            // 인증 확정 이후에 놓아, 엔드포인트가 principal을 읽는 방식과 무관하게 같은 계약을 보장한다.
            .addFilterAfter(
                DeletedAccountRejectionFilter(accountAccess, objectMapper),
                BearerTokenAuthenticationFilter::class.java,
            )
            // 게스트 요청의 주소별 상한(BACKEND 1-8). 인증이 확정되고 탈퇴 계정을 거른 뒤에 둬야 유효한 회원 토큰 요청을
            // 게스트로 세지 않는다. 컨트롤러 앞이라 초과 요청은 체험, 이프, AI 호출, 스트림에 닿지 않는다.
            .addFilterAfter(
                GuestRequestLimitFilter(guestRequestLimiter, objectMapper),
                DeletedAccountRejectionFilter::class.java,
            )
            // Bearer access 토큰(HS256 JWT) 검증은 리소스 서버가 JwtDecoder 빈(AuthConfig)으로 수행한다.
            // 토큰 없음·만료·위조는 공통 JSON과 고정 문구로 401 응답한다.
            // 공개 인증 경로(BEARER_SKIP_MATCHERS)에서는 토큰을 resolve하지 않아(아래 resolver) 자동 첨부된 만료/위조 access 헤더로 막히지 않는다.
            .exceptionHandling { it.authenticationEntryPoint(authenticationEntryPoint) }
            .oauth2ResourceServer {
                it.authenticationEntryPoint(authenticationEntryPoint)
                it.bearerTokenResolver(bearerSkipAwareResolver())
                it.jwt { }
            }
            .build()
    }

    /**
     * 공개 인증 경로(Google·Kakao 로그인, refresh 회전)에서는 Bearer 토큰을 resolve하지 않는다.
     *
     * 모바일 등 클라이언트가 인터셉터로 access 토큰을 모든 요청에 자동 첨부하면, 만료/위조된 access 헤더가
     * BearerTokenAuthenticationFilter에 걸려 인가(permitAll)보다 먼저 401이 난다. 그러면 로그인/회전을
     * 시도하지도 못한다(로그아웃 후 stale access를 들고 다시 로그인하는 경우 등). 이 경로들에서만 토큰을
     * 무시해(null) 인증 자체를 시도하지 않게 하고, 검증은 각 서비스(provider ID 토큰 verifier·AuthTokenService)가 한다.
     * (단일 필터체인 유지 — 체인 분리 없이 cors/csrf/session 중복 회피)
     */
    private fun bearerSkipAwareResolver(): BearerTokenResolver {
        val delegate = DefaultBearerTokenResolver()
        return BearerTokenResolver { request: HttpServletRequest ->
            if (
                INTERNAL_API_MATCHER.matches(request) ||
                BEARER_SKIP_MATCHERS.any { it.matches(request) } ||
                OPTIONAL_AUTH_MATCHERS.any { it.matches(request) } ||
                GUEST_ALLOWED_MATCHERS.any { it.matches(request) } ||
                PUBLIC_STATIC_MATCHERS.any { it.matches(request) }
            ) {
                // 공개 인증 경로(BEARER_SKIP) 또는 optional 인증 도메인 경로(OPTIONAL_AUTH)에서는
                // RS 필터가 토큰을 resolve하지 않게 해 만료/위조 헤더로 401이 나지 않게 한다.
                // OPTIONAL_AUTH와 GUEST_ALLOWED 경로의 토큰 판정은 OptionalJwtAuthenticationFilter가 별도로 처리한다.
                null
            } else {
                delegate.resolve(request)
            }
        }
    }

    private companion object {
        val INTERNAL_API_MATCHER = PathPatternRequestMatcher.withDefaults().matcher("/internal/**")

        // 공개 정적 자산(프로필 프리셋 이미지, 스펙 §4-5 B7). permitAll이면서, 모바일 등이 자동 첨부한 만료/위조
        // access 헤더가 리소스 서버 필터에 걸려 401이 나지 않도록 토큰 resolve도 건너뛴다(공개 응답 author.profileImageUrl로 참조).
        val PUBLIC_STATIC_MATCHERS = arrayOf(
            PathPatternRequestMatcher.withDefaults().matcher("/profile-presets/**"),
        )

        // 공개 인증 경로. authorizeHttpRequests의 permitAll 매처와 동일한 경로·메서드로 맞춘다.
        // 여기에 든 경로는 permitAll이면서 동시에 Bearer 토큰 resolve를 건너뛴다(만료/위조 헤더 무시).
        val BEARER_SKIP_MATCHERS = arrayOf(
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/home"),
            // 앱 버전 정책은 로그인 없이 앱 시작과 포그라운드 복귀마다 부르므로 만료 토큰으로 막히지 않게 한다(ACCOUNT 4-2-29).
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/app-version-policies/{platform}"),
            // 공지 공개 조회는 게스트·만료 토큰·관리자 토큰 모두 동일하게 처리한다.
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/notices"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/notices/{noticeId}"),
            // 미지원 제공자도 컨트롤러가 400으로 판정하며 완료 경로도 포함한다.
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/auth/social/{provider}"),
            // 게스트 동의는 회원 토큰과 상태를 사용하지 않고 디바이스 헤더로만 식별한다.
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/guests/consents"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/guests/consents"),
            // 그로블은 raw body HMAC으로 인증하며 사용자 Bearer 토큰을 사용하지 않는다.
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/webhooks/groble"),
            // App Store 서버 알림은 서명된 본문(JWS)으로 인증한다.
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/webhooks/app-store"),
            // Google Play 실시간 알림은 Authorization의 Google OIDC 토큰으로 인증하며 서비스가 직접 검증한다.
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/webhooks/google-play"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/auth/login/google"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/auth/login/kakao"),
            // Apple 호환 로그인은 컨트롤러가 400으로 거절한다(ACCOUNT 4-2-4). 토큰 유무와 무관하게 같은 응답을 준다.
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/auth/login/apple"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/auth/token/refresh"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/auth/logout"),
        )

        // 게스트 허용 경로(CHAT 4-2-1, STORY 4-2-1). AI를 부르는 게스트 경로이고 authorizeHttpRequests의 permitAll 매처와
        // 동일한 method·path로 맞춘다. 토큰이 없으면 게스트, 유효한 앱 토큰이면 회원, 그 밖의 토큰은 401이다.
        // 공개 입구는 Authorization 헤더 유무로 게스트를 가르므로 무효 토큰을 익명으로 내리면 가짜 헤더로 입구 상한을 피한다(BE-062).
        val GUEST_ALLOWED_MATCHERS = arrayOf(
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/stream"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/regenerate/stream"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/edit/stream"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/{chatId}/turns/{turnId:\\d+}/choices"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/stories/simple/storylines"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/stories/simple"),
        )

        // optional 인증 도메인 경로. authorizeHttpRequests의 permitAll 매처와 동일한 method·path로 맞춘다.
        // 이 경로들은 (1) RS 필터의 토큰 resolve를 건너뛰어 만료/위조 헤더로 401이 나지 않게 하고(아래 resolver),
        // (2) OptionalJwtAuthenticationFilter가 유효 access 토큰이면 principal(Jwt)을 채워 user_id 귀속을 가능하게 한다.
        val OPTIONAL_AUTH_MATCHERS = arrayOf(
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/batch"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/chats/models"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.PATCH, "/api/v1/chats/{chatId}"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/chats/{chatId}"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/chats/{chatId}/generations/{generationId}/stream"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.DELETE, "/api/v1/chats/{chatId}"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/chats/{chatId}/shares"),
            // 공유 열람은 신원을 쓰지 않지만(무인증), 클라이언트가 자동 첨부한 만료·위조 access 헤더가
            // 리소스 서버 필터에 걸려 401이 나지 않도록 여기 함께 둬 토큰 resolve를 건너뛴다.
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/shares/{shareId}"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/lorebooks"),
            // 공개 스토리 목록(KNK-149)도 요청자 신원을 쓰지 않지만(무인증), 클라이언트가 자동 첨부한
            // 만료·위조 access 헤더가 리소스 서버 필터에 걸려 401이 나지 않도록 여기 함께 둬 토큰 resolve를
            // 건너뛴다. 로그아웃 상태 화면이 부르는 경로라 stale 헤더 하나로 피드가 통째로 깨지면 안 된다.
            // 정확 경로라 아래 {storyId} 매처와 겹치지 않는다.
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/search"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/explore"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/{storyId}"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.DELETE, "/api/v1/stories/{storyId}"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/{storyId}/edit"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/art-styles"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/simple/tags"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.PUT, "/api/v1/stories/simple/storylines/{storylineId:\\d+}/rating"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.DELETE, "/api/v1/stories/simple/storylines/{storylineId:\\d+}/rating"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/stories/simple/creation-requests/{requestId}"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/stories/batch"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/v1/feedbacks"),
            // 이프 수치 조회(KNK-1090)는 요청자 신원을 쓰지 않지만 BEARER_SKIP이 아니라 여기 둔다.
            // BEARER_SKIP은 토큰을 아예 resolve하지 않아 principal이 비고, 그러면 DeletedAccountRejectionFilter가
            // 탈퇴 계정의 잔여 유효 토큰을 못 보고 통과시킨다 — 이 경로만 "전면 401" 계약(KNK-1019)에서 새는 것이다.
            // 여기 두면 유효 토큰은 principal이 채워져 탈퇴 게이트에 걸리고, 만료·위조 토큰은 optional 필터가
            // 삼켜 로그인 전 안내 화면이 401로 깨지지도 않는다(위 GET /api/v1/shares/{shareId}와 같은 이유).
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/users/me/trials"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/credits/policies"),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/v1/credits/products"),
        )
    }

    @Bean
    fun corsConfigurationSource(
        @Value("\${manyak.cors.allowed-origins}")
        allowedOrigins: String,
    ): CorsConfigurationSource {
        val configuration = CorsConfiguration().apply {
            this.allowedOrigins = allowedOrigins.split(",").map { it.trim() }
            allowedMethods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
            allowedHeaders = listOf("*")
            // 응답에 echo한 request_id를 브라우저 JS가 읽을 수 있게 노출한다.
            // (커스텀 헤더는 CORS-safelisted가 아니라 exposedHeaders 없이는 cross-origin에서 읽히지 않는다.)
            exposedHeaders = listOf(RequestCorrelationFilter.HEADER_REQUEST_ID)
        }

        return UrlBasedCorsConfigurationSource().apply {
            registerCorsConfiguration("/**", configuration)
        }
    }
}
