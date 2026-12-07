package com.knk.manyak.credit.migration

import com.knk.manyak.support.SharedPostgres
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate

/** V130, V131의 주문 제공자와 앱 주문 제약을 실제 PostgreSQL에서 확인한다. H2 ddl-auto로는 마이그레이션 CHECK를 검증할 수 없다. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CreditOrderProviderMigrationPostgresTests {
    private lateinit var jdbc: JdbcTemplate
    private var userId = 0L

    @BeforeAll fun migrate() {
        jdbc = JdbcTemplate(SharedPostgres.database(migrated = true))
        userId = jdbc.queryForObject("INSERT INTO users(nickname) VALUES ('구매 회원') RETURNING id", Long::class.java)!!
    }

    private fun insert(provider: String, ref: String?, consumeToken: String? = null) = jdbc.update(
        """INSERT INTO credit_orders(public_id, user_id, product_id, provider, status, price_krw, credit_amount, provider_ref, consume_token)
           VALUES (gen_random_uuid(), ?, 'if_5000', ?, 'COMPLETED', 6700, 5000, ?, ?)""",
        userId, provider, ref, consumeToken,
    )

    @Test fun `그로블과 Google Play, App Store는 허용하고 그 외 제공자는 거부한다`() {
        assertThat(insert("GROBLE", null)).isEqualTo(1)
        assertThat(insert("GOOGLE_PLAY", "a".repeat(64), "t".repeat(4096))).isEqualTo(1)
        assertThat(insert("APP_STORE", "2000000123456789")).isEqualTo(1)
        assertThatThrownBy { insert("UNKNOWN", "ref-UNKNOWN") }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test fun `App Store 주문은 제공자 참조가 있어야 하고 환불 기준 시각을 시간대와 함께 저장한다`() {
        assertThatThrownBy { insert("APP_STORE", null) }.isInstanceOf(DataIntegrityViolationException::class.java)
        insert("APP_STORE", "2000000999999999")
        jdbc.update("UPDATE credit_orders SET provider_event_at = '2026-12-05T01:02:03.456Z' WHERE provider_ref = '2000000999999999'")
        val type = jdbc.queryForObject(
            "SELECT data_type FROM information_schema.columns WHERE table_name = 'credit_orders' AND column_name = 'provider_event_at'",
            String::class.java,
        )
        assertThat(type).isEqualTo("timestamp with time zone")
    }

    @Test fun `Google Play 주문은 제공자 참조가 있어야 하고 소비 대기 토큰은 4096자까지다`() {
        assertThatThrownBy { insert("GOOGLE_PLAY", null) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { insert("GOOGLE_PLAY", "b".repeat(64), "t".repeat(4097)) }.isInstanceOf(DataIntegrityViolationException::class.java)
    }
}
