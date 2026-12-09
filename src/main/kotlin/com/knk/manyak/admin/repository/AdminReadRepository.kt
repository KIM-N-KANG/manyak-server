package com.knk.manyak.admin.repository

import com.knk.manyak.admin.dto.*
import com.knk.manyak.adminkit.query.AdminPageResponse
import com.knk.manyak.adminkit.query.AdminPagination
import com.knk.manyak.adminkit.query.AdminQuery
import com.knk.manyak.adminkit.query.adminPage
import com.knk.manyak.adminkit.query.instant
import com.knk.manyak.adminkit.query.longOrNull
import com.knk.manyak.auth.dto.MEMBER_COLUMNS
import com.knk.manyak.auth.dto.memberSummary
import com.knk.manyak.credit.dto.CreditOrderStatus
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

@Repository
class AdminReadRepository(private val jdbc: NamedParameterJdbcTemplate, private val mapper: ObjectMapper) {
    private val chats = "(SELECT COUNT(*) FROM story_chats c WHERE c.user_id=u.id AND c.deleted_at IS NULL)"
    private val spent = "(SELECT COALESCE(SUM(-amount),0) FROM credit_transactions t WHERE t.user_id=u.id AND ${AdminQuery.SPENT})"
    private val paid = "(SELECT COALESCE(SUM(price_krw),0) FROM credit_orders o WHERE o.user_id=u.id AND o.status='COMPLETED' AND o.completed_at IS NOT NULL)"
    private val active = """GREATEST(
        (SELECT MAX(c.updated_at) FROM story_chats c WHERE c.user_id=u.id AND c.deleted_at IS NULL),
        (SELECT MAX(t.created_at) FROM credit_transactions t WHERE t.user_id=u.id),
        (SELECT MAX(s.created_at) FROM stories s WHERE s.user_id=u.id))"""

    // 목록·상세·정렬이 같은 활성 ASSISTANT 메시지를 센다. 채팅 삭제 여부는 제한하지 않는다.
    private val memberTurnsFrom = "FROM story_chats c JOIN story_messages m ON m.chat_id=c.id WHERE m.role='ASSISTANT' AND ${AdminQuery.generatedAssistant()}"
    private val turns = "(SELECT COUNT(*) $memberTurnsFrom AND c.user_id=u.id)"

    fun members(request: AdminMembersRequest, page: AdminPagination, memberId: UUID? = null): AdminPageResponse<AdminMemberListResponse> {
        val q = AdminQuery()
        q.equal("u.public_id", memberId)
        q.equal("u.status", request.status?.name)
        if (request.excludeDeleted == true) q.add("u.status <> 'DELETED'")
        q.range("u.created_at", request.from, request.to)
        val search = request.normalizedQuery()
        if (search != null) {
            val uuid = runCatching { UUID.fromString(search) }.getOrNull()?.takeIf { it.toString() == search }
            if (uuid != null) q.equal("u.public_id", uuid) else {
                q.params["search"] = search
                q.params["nickname"] = com.knk.manyak.auth.service.nicknameKeyOf(search)
                q.add("""((u.status <> 'DELETED' AND POSITION(:nickname IN REGEXP_REPLACE(LOWER(u.nickname), '\s+', '', 'g')) > 0)
                    OR EXISTS (SELECT 1 FROM social_accounts sa WHERE sa.user_id=u.id AND sa.deleted_at IS NULL AND LOWER(sa.email)=:search))""")
            }
        }
        val period = request.chatFrom != null || request.chatTo != null
        val chatQ = AdminQuery().apply { range("c.created_at", request.chatFrom, request.chatTo) }
        q.params.putAll(chatQ.params.mapKeys { "chat_${it.key}" })
        var chatWhere = chatQ.where()
        chatQ.params.keys.forEach { chatWhere = chatWhere.replace(":$it", ":chat_$it") }
        val periodChats = "(SELECT COUNT(*) FROM story_chats c WHERE c.user_id=u.id AND c.deleted_at IS NULL AND $chatWhere)"
        val count = if (period) periodChats else chats
        if (period) q.add("$count > 0")
        request.chatBucket?.let { val bounds = AdminQuery.memberBounds[it]; q.add("$count BETWEEN ${bounds.first} AND ${bounds.last}") }
        request.creditDirection?.let {
            val credit = AdminQuery().apply {
                add("t.user_id=u.id"); add(if (it == "granted") AdminQuery.GRANTED else AdminQuery.SPENT)
                range("t.created_at", request.creditDate, request.creditDate)
            }
            var sql = credit.where()
            credit.params.forEach { (key, value) -> sql = sql.replace(":$key", ":credit_$key"); q.params["credit_$key"] = value }
            q.add("EXISTS (SELECT 1 FROM credit_transactions t WHERE $sql)")
        }
        request.attendanceDate?.let {
            val attendance = AdminQuery().apply { range("t.created_at", it, it) }
            var sql = attendance.where()
            attendance.params.forEach { (key, value) -> sql = sql.replace(":$key", ":att_$key"); q.params["att_$key"] = value }
            q.add("EXISTS (SELECT 1 FROM credit_transactions t WHERE t.user_id=u.id AND CAST(t.reason AS VARCHAR)='ATTENDANCE_REWARD' AND $sql)")
        }
        // 정렬 집계만 후보 회원 전체에 계산하고, 나머지 집계는 페이지가 정해진 뒤에 읽는다.
        val sortColumn = page.orderBy.substringBefore(' ')
        val sortExpression = mapOf("last_active_at" to active, "credits_spent" to spent, "paid_krw" to paid,
            "chat_count" to chats, "turn_count" to turns)[sortColumn]
        val selected = jdbc.adminPage("u.id AS internal_member_id, $MEMBER_COLUMNS" +
            (sortExpression?.let { ", $it AS $sortColumn" } ?: ""),
            "FROM users u LEFT JOIN admin_accounts a ON a.user_id=u.id", q, page, "u.public_id",
            RowMapper { rs, _ -> rs.getLong("internal_member_id") to memberSummary(rs)!! })
        if (selected.items.isEmpty()) return page.response(emptyList(), selected.totalElements)
        val members = selected.items.toMap()
        val turnCounts = memberTurnCounts(members.keys.toList(), request.chatFrom, request.chatTo)
        val summaries = jdbc.query("""SELECT u.id AS internal_member_id, $active AS last_active_at,
            $spent AS credits_spent, $paid AS paid_krw, $chats AS chat_count,
            ${if (period) periodChats else "NULL"} AS period_chat_count
            FROM users u WHERE u.id IN (:memberIds)""", q.params + mapOf("memberIds" to members.keys.toList()), RowMapper { rs, _ ->
            val id = rs.getLong("internal_member_id")
            val summary = members.getValue(id)
            val turnCount = turnCounts[id]
            id to AdminMemberListResponse(summary.memberId, summary.nickname, summary.status, summary.isAdmin, summary.createdAt,
                rs.instant("last_active_at"), rs.getLong("credits_spent"), rs.getLong("paid_krw"), rs.getLong("chat_count"),
                rs.longOrNull("period_chat_count"), turnCount?.total ?: 0L, if (period) turnCount?.period ?: 0L else null)
        }).toMap()
        return page.response(selected.items.map { summaries.getValue(it.first) }, selected.totalElements)
    }

    private val paymentColumns = """o.public_id, o.product_id, o.status, o.price_krw, o.credit_amount, o.completed_at, o.refunded_at, o.reversal_shortfall, $MEMBER_COLUMNS"""
    private val paymentMapper = RowMapper { rs: ResultSet, _: Int ->
        AdminPaymentOrderResponse(rs.getObject("public_id", UUID::class.java), memberSummary(rs)!!, rs.getString("product_id"),
            CreditOrderStatus.valueOf(rs.getString("status")), rs.getLong("price_krw"), rs.getLong("credit_amount"),
            rs.instant("completed_at")!!, rs.instant("refunded_at"), rs.longOrNull("reversal_shortfall"))
    }
    // 지표 제외 회원(팀 계정, 심사 계정)의 주문은 회원 필터로 지정해도 목록과 총건수에서 뺀다.
    fun payments(request: AdminPaymentsRequest, page: AdminPagination, excluded: List<Long>): AdminPageResponse<AdminPaymentOrderResponse> {
        val q = AdminQuery()
        q.add("o.completed_at IS NOT NULL AND o.status IN ('COMPLETED','REFUNDED')")
        if (excluded.isNotEmpty()) { q.params["excluded"] = excluded; q.add("o.user_id NOT IN (:excluded)") }
        q.equal("o.status", request.status?.name)
        q.equal("u.public_id", request.memberId)
        q.range("o.completed_at", request.from, request.to)
        q.search(request.normalizedQuery(), listOf("o.public_id", "u.public_id"), listOf("u.nickname"))
        return jdbc.adminPage(paymentColumns, "FROM credit_orders o JOIN users u ON u.id=o.user_id LEFT JOIN admin_accounts a ON a.user_id=u.id",
            q, page, "o.public_id", paymentMapper)
    }
    fun payment(orderId: UUID): AdminPaymentOrderResponse? = jdbc.query("""SELECT $paymentColumns FROM credit_orders o JOIN users u ON u.id=o.user_id
        LEFT JOIN admin_accounts a ON a.user_id=u.id WHERE o.public_id=:id AND o.completed_at IS NOT NULL AND o.status IN ('COMPLETED','REFUNDED')""",
        mapOf("id" to orderId), paymentMapper).firstOrNull()

    fun firstPaidAt(memberId: UUID): Instant = jdbc.queryForObject("""SELECT MIN(o.completed_at) FROM credit_orders o JOIN users u ON u.id=o.user_id
        WHERE u.public_id=:id AND o.completed_at IS NOT NULL AND o.status IN ('COMPLETED','REFUNDED')""", mapOf("id" to memberId), java.sql.Timestamp::class.java)!!.toInstant()

    fun paymentUsage(userId: Long, first: Instant): Pair<AdminPaymentUsage, AdminPaymentUsage> {
        val rows = jdbc.query("""SELECT CASE WHEN created_at < :first THEN 0 ELSE 1 END AS period,
            SUM(CASE WHEN CAST(reason AS VARCHAR)='CHAT_TURN' THEN 1 ELSE 0 END) AS turns,
            SUM(CASE WHEN CAST(reason AS VARCHAR)='STORY_CREATION' THEN 1 ELSE 0 END) AS stories,
            ABS(SUM(CASE WHEN CAST(reason AS VARCHAR) IN ('CHAT_TURN','STORY_CREATION','CHAT_IMAGE') THEN amount ELSE 0 END))
            - SUM(CASE WHEN CAST(reason AS VARCHAR)='REFUND' THEN amount ELSE 0 END) AS spent
            FROM credit_transactions WHERE user_id=:id GROUP BY 1""",
            mapOf("id" to userId, "first" to first.atOffset(ZoneOffset.UTC)), RowMapper { rs, _ ->
                rs.getInt("period") to AdminPaymentUsage(rs.getLong("turns"), rs.getLong("stories"), rs.getLong("spent"))
            }).toMap()
        return (rows[0] ?: AdminPaymentUsage(0, 0, 0)) to (rows[1] ?: AdminPaymentUsage(0, 0, 0))
    }

    fun creditTransactions(request: AdminCreditTransactionsRequest, page: AdminPagination): AdminPageResponse<AdminCreditTransactionResponse> {
        val q = AdminQuery()
        request.direction?.let { q.add(if (it == "granted") AdminQuery.GRANTED else AdminQuery.SPENT) }
        q.range("t.created_at", request.date, request.date)
        return jdbc.adminPage("t.amount, t.reason, t.created_at, $MEMBER_COLUMNS",
            "FROM credit_transactions t JOIN users u ON u.id=t.user_id LEFT JOIN admin_accounts a ON a.user_id=u.id",
            q, page, "t.id", RowMapper { rs, _ ->
                AdminCreditTransactionResponse(rs.getLong("amount"), rs.getString("reason"), rs.instant("created_at")!!, memberSummary(rs)!!)
            }, idDescending = true)
    }

    fun transactions(userId: Long, page: AdminPagination): AdminPageResponse<AdminTransactionResponse> {
        val q = AdminQuery().apply { equal("user_id", userId) }
        // 누계를 전체 회원 원장에 먼저 적용하고 바깥에서 페이징한다. 동시각의 조회 순서는 요청한 정렬 방향을 따른다.
        val from = """FROM (SELECT id, amount, reason, created_at, user_id,
            SUM(amount) OVER (ORDER BY created_at ASC, id ASC ROWS UNBOUNDED PRECEDING) AS balance_after
            FROM credit_transactions WHERE user_id=:p0) t"""
        return jdbc.adminPage("amount, reason, balance_after, created_at", from, q, page, "id", RowMapper { rs, _ ->
            AdminTransactionResponse(rs.getLong("amount"), rs.getString("reason"), rs.getLong("balance_after"), rs.instant("created_at")!!)
        }, idDescending = page.orderBy.contains(" desc", ignoreCase = true))
    }
    fun attendance(userId: Long, page: AdminPagination): AdminPageResponse<AdminAttendanceResponse> {
        val q = AdminQuery().apply { params["user"] = userId }
        val date = "FLOOR((EXTRACT(EPOCH FROM created_at) + ${AdminQuery.KST_OFFSET_SECONDS}) / 86400)"
        return jdbc.adminPage("attendance_date, credit_amount", """FROM (SELECT $date AS attendance_date, SUM(amount) AS credit_amount
            FROM credit_transactions WHERE user_id=:user AND CAST(reason AS VARCHAR)='ATTENDANCE_REWARD' GROUP BY $date) t""",
            q, page, "attendance_date", RowMapper { rs, _ -> AdminAttendanceResponse(LocalDate.ofEpochDay(rs.getLong("attendance_date")), rs.getLong("credit_amount")) })
    }

    fun auditLogs(request: AdminAuditLogsRequest, page: AdminPagination): AdminPageResponse<AdminAuditLogResponse> {
        val q = AdminQuery()
        q.equal("u.public_id", request.adminId); q.equal("l.action", request.action?.name)
        q.equal("l.target_type", request.targetType?.name); q.equal("l.target_id", request.targetId); q.equal("l.category", request.category?.name)
        q.range("l.created_at", request.from, request.to)
        q.search(request.normalizedQuery(), listOf("l.public_id"), listOf("u.nickname", "l.action", "l.reason"), listOf("l.target_id"))
        return jdbc.adminPage("l.public_id, l.category, l.action, l.target_type, l.target_id, l.reason, l.before_state, l.after_state, l.request_id, l.created_at, $MEMBER_COLUMNS",
            "FROM admin_audit_logs l JOIN users u ON u.id=l.admin_user_id LEFT JOIN admin_accounts a ON a.user_id=u.id", q, page, "l.public_id", RowMapper { rs, _ ->
                AdminAuditLogResponse(rs.getObject("public_id", UUID::class.java), memberSummary(rs)!!, rs.getString("category"), rs.getString("action"),
                    rs.getString("target_type"), rs.getString("target_id"), rs.getString("reason"), rs.getString("before_state")?.let(mapper::readTree),
                    rs.getString("after_state")?.let(mapper::readTree), rs.getString("request_id"), rs.instant("created_at")!!)
            })
    }
    private data class MemberTurnCounts(val total: Long, val period: Long?)
    private fun memberTurnCounts(userIds: List<Long>, from: String? = null, to: String? = null): Map<Long, MemberTurnCounts> {
        if (userIds.isEmpty()) return emptyMap()
        val range = AdminQuery().apply { range("c.created_at", from, to) }
        val period = if (from != null || to != null) "SUM(CASE WHEN ${range.where()} THEN 1 ELSE 0 END)" else "NULL"
        return jdbc.query("""SELECT c.user_id, COUNT(*) AS turn_count, $period AS period_turn_count
            $memberTurnsFrom AND c.user_id IN (:memberIds) GROUP BY c.user_id""",
            range.params + mapOf("memberIds" to userIds), RowMapper { rs, _ ->
                rs.getLong("user_id") to MemberTurnCounts(rs.getLong("turn_count"), rs.longOrNull("period_turn_count"))
            }).toMap()
    }
    fun memberTurnCount(userId: Long): Long = memberTurnCounts(listOf(userId))[userId]?.total ?: 0L

    fun contentCount(table: String, userId: Long): Long {
        require(table in setOf("stories", "story_chats"))
        return jdbc.queryForObject("SELECT COUNT(*) FROM $table WHERE user_id=:id AND deleted_at IS NULL", mapOf("id" to userId), Long::class.java)!!
    }
}
