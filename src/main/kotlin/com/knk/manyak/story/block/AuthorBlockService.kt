package com.knk.manyak.story.block

import com.knk.manyak.auth.dto.UserStatus
import com.knk.manyak.auth.service.AccountLockService
import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.global.error.ApiErrorCodes
import com.knk.manyak.global.error.CodedResponseStatusException
import com.knk.manyak.global.observability.StructuredLogger
import com.knk.manyak.global.util.parsePublicIdOrNull
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.service.OfficialStoryAccount
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException

/**
 * 작성자 차단, 해제, 내 차단 목록(MODERATION 4-1-16, 4-2-11~4-2-14, KNK-2476).
 *
 * 차단은 트랜잭션 하나에서 기준 스토리를 읽고, 요청자와 작성자의 회원 행을 공유 잠금으로 잡아 상태를 확인한 뒤 행을 넣는다.
 * 공유 잠금은 탈퇴 트랜잭션의 쓰기 잠금과 충돌해, 판정 뒤 탈퇴가 커밋돼 탈퇴 회원의 차단 행이 남는 경합을 닫는다.
 * 같은 쌍의 동시 요청은 유니크 제약으로 한쪽이 실패하고, 실패한 쪽은 새 트랜잭션에서 기존 행을 다시 읽어 있을 때만 그 항목으로 답한다.
 * 기존 행이 없으면 다른 무결성 오류이므로 그대로 던진다. 트랜잭션 안에서 유니크 위반을 잡으면 그 트랜잭션은 다시 쓸 수 없어 바깥에서 잡는다.
 */
@Service
class AuthorBlockService(
    private val blocks: UserBlockRepository,
    private val stories: StoryRepository,
    private val accounts: AccountQueryService,
    private val accountLocks: AccountLockService,
    private val official: OfficialStoryAccount,
    private val events: ApplicationEventPublisher,
    private val logger: StructuredLogger,
    private val meters: MeterRegistry,
    transactionManager: PlatformTransactionManager,
) {
    private val tx = TransactionTemplate(transactionManager)
    private val readTx = TransactionTemplate(transactionManager).apply { isReadOnly = true }

    fun block(storyId: String, requesterId: Long): AuthorBlockResponse {
        val outcome = try {
            tx.execute { insertOrExisting(storyId, requesterId) }!!
        } catch (ex: BlockRejected) {
            count(ex.outcome)
            throw ex.toResponse()
        } catch (ex: ResponseStatusException) {
            if (ex.statusCode == HttpStatus.NOT_FOUND) count("not_found")
            throw ex
        } catch (ex: DataIntegrityViolationException) {
            // 쌍 유니크 위반일 때만 같은 쌍을 동시에 넣은 경합이다. 다른 제약 위반은 그 사이 같은 쌍이 생겼어도 실패로 올린다.
            if (!isPairConflict(ex)) throw ex
            readTx.execute { existingAfterConflict(storyId, requesterId) } ?: throw ex
        }
        count(if (outcome.created) "created" else "existing")
        if (outcome.created) logger.event("author_blocked", "block_public_id" to outcome.response.blockId, "story_public_id" to outcome.storyPublicId)
        return outcome.response
    }

    /** 스토리 기준 해제(4-2-12). 공개 범위는 보지 않고, 차단이 없거나 차단할 수 없는 작성자여도 성공이다. */
    fun unblockByStory(storyId: String, requesterId: Long) {
        val removed = tx.execute {
            val author = findStory(storyId).userId?.takeIf { it != requesterId } ?: return@execute null
            blocks.findPair(requesterId, author)?.takeIf { blocks.deleteRow(it.id) > 0 }
        }
        removed?.let { logger.event("author_unblocked", "block_public_id" to it.publicId.toString(), "by" to "STORY") }
    }

    /** 목록 항목 해제(4-2-14). 이미 해제했거나 다른 회원의 식별자여도 성공이라 존재 여부를 드러내지 않는다. */
    fun unblockById(blockId: String, requesterId: Long) {
        val publicId = parsePublicIdOrNull(blockId) ?: throw notFound()
        val removed = tx.execute { blocks.findOwned(requesterId, publicId)?.takeIf { blocks.deleteRow(it.id) > 0 } }
        removed?.let { logger.event("author_unblocked", "block_public_id" to it.publicId.toString(), "by" to "BLOCK_ID") }
    }

    /** 내 차단 목록(4-2-13). `limit` + 1건을 읽어 다음 페이지 유무를 정한다. */
    fun list(requesterId: Long, limit: Int?, cursor: String?): AuthorBlockListResponse = readTx.execute {
        val size = (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val page = PageRequest.of(0, size + 1)
        val rows = if (cursor == null) blocks.firstPage(requesterId, page)
        else AuthorBlockCursor.decode(cursor).let { blocks.pageAfter(requesterId, it.blockedAt, it.blockId, page) }
        val items = rows.take(size)
        val profiles = accounts.profilesOf(items.map { it.blockedUserId })
        AuthorBlockListResponse(
            items = items.map { it.toResponse(profiles[it.blockedUserId] ?: error("차단 행의 작성자 회원이 없습니다.")) },
            nextCursor = if (rows.size > size) items.last().let { AuthorBlockCursor.encode(it.createdAt, it.publicId) } else null,
        )
    }!!

    /** 회원이 한 차단과 받은 차단을 지운다. 탈퇴 트랜잭션에 참여한다. */
    fun deleteAllOf(userId: Long) {
        blocks.deleteAllOf(userId)
    }

    private fun insertOrExisting(storyId: String, requesterId: Long): BlockOutcome {
        val story = findReadableStory(storyId, requesterId)
        val author = blockableAuthor(story, requesterId)
        blocks.findPair(requesterId, author)?.let { return BlockOutcome(it.toResponse(profileOf(author)), story.publicId.toString(), created = false) }
        val saved = blocks.saveAndFlush(UserBlock(blockerUserId = requesterId, blockedUserId = author, storyId = story.id))
        events.publishEvent(AuthorBlockedEvent(saved.publicId, story.publicId, story.title))
        return BlockOutcome(saved.toResponse(profileOf(author)), story.publicId.toString(), created = true)
    }

    private fun existingAfterConflict(storyId: String, requesterId: Long): BlockOutcome? {
        val story = findReadableStory(storyId, requesterId)
        val author = story.userId ?: return null
        val existing = blocks.findPair(requesterId, author) ?: return null
        return BlockOutcome(existing.toResponse(profileOf(author)), story.publicId.toString(), created = false)
    }

    /**
     * 차단할 수 있는 작성자의 회원 id. 게스트 소유, 본인, 공식 계정을 먼저 거르고, 두 회원 행을 id 순으로 공유 잠금해 상태를 본다.
     * 요청자가 그 사이 탈퇴했으면 다른 회원 경로와 같은 401이다.
     */
    private fun blockableAuthor(story: Story, requesterId: Long): Long {
        val author = story.userId ?: throw BlockRejected(BlockRejection.NOT_BLOCKABLE)
        if (author == requesterId) throw BlockRejected(BlockRejection.SELF)
        if (author == official.officialUserId()) throw BlockRejected(BlockRejection.NOT_BLOCKABLE)
        val statuses = listOf(requesterId, author).sorted().associateWith { accountLocks.lockForShare(it)?.status }
        if (statuses[requesterId].let { it == null || it == UserStatus.DELETED }) {
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "유효하지 않은 인증입니다.")
        }
        if (statuses[author].let { it == null || it == UserStatus.DELETED }) throw BlockRejected(BlockRejection.NOT_BLOCKABLE)
        return author
    }

    /** 미삭제이고 요청자가 읽을 수 있는 스토리. 이미 차단한 작성자여도 이 판정은 차단을 보지 않는다. */
    private fun findReadableStory(storyId: String, requesterId: Long): Story =
        findStory(storyId).takeIf { it.isReadableBy(requesterId) } ?: throw notFound()

    private fun findStory(storyId: String): Story =
        parsePublicIdOrNull(storyId)?.let(stories::findByPublicIdAndDeletedAtIsNull) ?: throw notFound()

    private fun profileOf(userId: Long) = accounts.profileOf(userId) ?: error("차단 대상 작성자 회원이 없습니다.")

    private fun UserBlock.toResponse(profile: com.knk.manyak.auth.dto.AccountProfile) =
        AuthorBlockResponse(publicId.toString(), profile.nickname, profile.profileImageUrl, createdAt)

    private fun count(outcome: String) =
        Counter.builder(METRIC).tag("outcome", outcome).register(meters).increment()

    private fun notFound() = ResponseStatusException(HttpStatus.NOT_FOUND, "스토리를 찾을 수 없습니다.")

    private data class BlockOutcome(val response: AuthorBlockResponse, val storyPublicId: String, val created: Boolean)

    private enum class BlockRejection(val outcome: String, val code: String, val message: String) {
        SELF("self", ApiErrorCodes.CANNOT_BLOCK_SELF, "내 스토리의 작성자는 차단할 수 없습니다."),
        NOT_BLOCKABLE("not_blockable", ApiErrorCodes.AUTHOR_NOT_BLOCKABLE, "차단할 수 없는 작성자입니다."),
    }

    /** 트랜잭션을 되돌리고 바깥에서 지표를 센 뒤 400으로 바꾼다. */
    private class BlockRejected(val rejection: BlockRejection) : RuntimeException(null, null, false, false) {
        val outcome get() = rejection.outcome
        fun toResponse() = CodedResponseStatusException(HttpStatus.BAD_REQUEST, rejection.code, rejection.message)
    }

    companion object {
        const val METRIC = "story.author_block.requests"
        private const val PAIR_CONSTRAINT = "uq_user_blocks_pair"
        private const val UNIQUE_VIOLATION = "23505"

        /**
         * 쌍 유니크(`uq_user_blocks_pair`) 위반인지. 원인 사슬에 SQLState 23505(두 DB 공통)가 있고 위반한 제약 이름이 쌍 제약일 때만 참이다.
         * 제약 이름은 Hibernate가 방언별로 뽑은 값을 먼저 쓰고 없으면 드라이버 메시지에서 찾는다. PostgreSQL은 제약 이름 그대로
         * (`uq_user_blocks_pair`), H2는 대문자 인덱스 이름(`PUBLIC.UQ_USER_BLOCKS_PAIR_INDEX_8 ON ...`)이라 소문자로 바꿔 포함 여부를 본다.
         * 공개 식별자 유니크(`uq_user_blocks_public_id`)는 이름이 달라 거짓이다.
         */
        fun isPairConflict(ex: RuntimeException): Boolean {
            val causes = generateSequence<Throwable>(ex) { it.cause }.take(16).toList()
            val sql = causes.filterIsInstance<java.sql.SQLException>().firstOrNull { it.sqlState == UNIQUE_VIOLATION } ?: return false
            val name = causes.filterIsInstance<org.hibernate.exception.ConstraintViolationException>().firstNotNullOfOrNull { it.constraintName }
                ?: sql.message
            return name?.lowercase()?.contains(PAIR_CONSTRAINT) == true
        }
        const val DEFAULT_LIMIT = 20
        const val MAX_LIMIT = 50
    }
}
