package com.knk.manyak.support

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

/**
 * 통합 테스트용 DB·Redis 초기화 헬퍼.
 *
 * 테스트 H2는 같은 스프링 컨텍스트를 쓰는 테스트 클래스끼리 공유되므로(컨텍스트마다 DB는 따로다, KNK-2070), 각 테스트 클래스가
 * 자기 테이블만 골라 지우면 다른 클래스가 남긴 자식 행 때문에 실행 순서(전체/서브셋)에 따라
 * 부모 테이블 삭제가 FK 위반으로 실패한다. 테이블 목록을 information_schema에서 읽어
 * 참조 무결성을 잠시 끄고 전부 TRUNCATE하므로, 엔티티가 늘어도 정리 순서를 관리할 필요가 없다.
 *
 * 체험 한도 카운터(게스트 `guest_trial:*`·회원 `member_trial:*`, 스펙 §4-3-7)는 TTL이 없어(Phase 1 명시)
 * Redis에 그대로 누적된다. TRUNCATE로 user id가 재사용되면 이전 테스트가 소진한 회원 카운터를 다음
 * 테스트가 물려받아 순서 의존이 생기므로(B13), 같은 디바이스 id 재사용과 함께 두 접두사를 DB 정리와 함께 지운다.
 */
@Component
class DatabaseCleaner(
    private val jdbcTemplate: JdbcTemplate,
    private val redisTemplate: StringRedisTemplate,
    private val officialStoryAccount: com.knk.manyak.story.service.OfficialStoryAccount,
) {

    fun cleanAll() {
        val tables = jdbcTemplate.queryForList(
            // flyway_schema_history는 스키마 이력이지 테스트 데이터가 아니므로 비우지 않는다.
            """
            SELECT table_name FROM information_schema.tables
            WHERE table_schema = SCHEMA() AND table_type = 'BASE TABLE' AND table_name <> 'flyway_schema_history'
            """.trimIndent(),
            String::class.java,
        )
        jdbcTemplate.execute("SET REFERENTIAL_INTEGRITY FALSE")
        try {
            tables.forEach { table -> jdbcTemplate.execute("""TRUNCATE TABLE "$table"""") }
        } finally {
            jdbcTemplate.execute("SET REFERENTIAL_INTEGRITY TRUE")
        }
        jdbcTemplate.execute("INSERT INTO chat_models (code, name, turn_cost, sort_order, is_active, is_default, created_at, updated_at) VALUES ('LITE', '라이트', 20, 1, true, false, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP), ('AURORA', '오로라', 50, 2, true, true, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)")
        // 공식 계정 id 기억도 지운다. TRUNCATE 뒤 공식 계정이 다른 id로 다시 만들어질 수 있다(KNK-2056).
        officialStoryAccount.forget()
        // 게스트 요청 제한 카운터(request_limit:*)도 지운다. 창이 끝나기 전에 다음 테스트가 같은 주소(127.0.0.1)로 이어 세지 않게 한다.
        val trialKeys = redisTemplate.keys("guest_trial:*").orEmpty() + redisTemplate.keys("member_trial:*").orEmpty() +
            redisTemplate.keys("request_limit:*").orEmpty()
        if (trialKeys.isNotEmpty()) {
            redisTemplate.delete(trialKeys)
        }
    }
}
