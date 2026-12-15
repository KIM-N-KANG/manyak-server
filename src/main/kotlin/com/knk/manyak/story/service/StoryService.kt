package com.knk.manyak.story.service

import com.knk.manyak.global.error.ApiErrorCodes
import com.knk.manyak.global.error.CodedResponseStatusException
import com.knk.manyak.story.block.AuthorBlockQuery
import com.knk.manyak.global.util.parsePublicIdOrNull
import com.knk.manyak.story.event.StoryIndexRequestedEvent
import com.knk.manyak.auth.service.AccountQueryService
import com.knk.manyak.auth.security.SuspensionGuard
import com.knk.manyak.global.security.isOwnerAccessAllowed
import com.knk.manyak.image.dto.ImagePresetType
import com.knk.manyak.image.service.ImageModeration
import com.knk.manyak.image.service.ImageUrlResolver
import com.knk.manyak.story.dto.BatchStoryRequest
import com.knk.manyak.story.dto.LorebookListItemResponse
import com.knk.manyak.story.dto.LorebookResponse
import com.knk.manyak.story.dto.StoryAuthorResponse
import com.knk.manyak.story.dto.StoryCharacterResponse
import com.knk.manyak.story.dto.StoryDetailResponse
import com.knk.manyak.story.dto.StoryPageResponse
import com.knk.manyak.story.dto.StoryStartSettingResponse
import com.knk.manyak.story.dto.StorySummaryResponse
import com.knk.manyak.story.dto.toMainEventResponse
import com.knk.manyak.story.entity.Lorebook
import com.knk.manyak.story.dto.PublishReviewGate
import com.knk.manyak.story.entity.Story
import com.knk.manyak.story.entity.StoryCharacterImage
import com.knk.manyak.story.entity.StoryReport
import com.knk.manyak.story.dto.StoryReportReason
import com.knk.manyak.story.entity.StoryLorebook
import com.knk.manyak.story.repository.LorebookRepository
import com.knk.manyak.story.repository.StoryCharacterImageRepository
import com.knk.manyak.story.repository.StoryCharacterRepository
import com.knk.manyak.story.repository.StoryLikeRepository
import com.knk.manyak.story.repository.StoryReportRepository
import com.knk.manyak.story.repository.StoryLorebookRepository
import com.knk.manyak.story.repository.StoryMainEventRepository
import com.knk.manyak.story.repository.StoryRepository
import com.knk.manyak.story.service.StoryListSort.Companion.POPULAR_LIKE_WEIGHT
import com.knk.manyak.story.dto.StoryStatus
import com.knk.manyak.story.dto.StoryVisibility
import com.knk.manyak.story.repository.UserStoryEndingReachRepository
import com.knk.manyak.story.report.StoryReportedEvent
import com.knk.manyak.global.observability.slack.OpsRequestContextResolver
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.Instant

@Service
class StoryService(
    private val submissions: com.knk.manyak.story.submission.StorySubmissionRepository,
    private val storyLikeWriter: StoryLikeWriter,
    private val storyRepository: StoryRepository,
    private val startSettingResponseAssembler: StartSettingResponseAssembler,
    private val lorebookRepository: LorebookRepository,
    private val storyLorebookRepository: StoryLorebookRepository,
    private val storyLikeRepository: StoryLikeRepository,
    private val storyReportRepository: StoryReportRepository,
    private val eventPublisher: ApplicationEventPublisher,
    private val suspensionGuard: SuspensionGuard,
    private val storyMainEventRepository: StoryMainEventRepository,
    private val storyCharacterRepository: StoryCharacterRepository,
    // 인물 대표 이미지의 정본(KNK-1126, V76). 옛 story_characters.image_url은 읽지 않는다.
    private val storyCharacterImageRepository: StoryCharacterImageRepository,
    private val userStoryEndingReachRepository: UserStoryEndingReachRepository,
    private val storyTurnCounts: StoryTurnCounts,
    private val imageUrlResolver: ImageUrlResolver,
    private val accounts: AccountQueryService,
    private val officialStoryAccount: OfficialStoryAccount,
    private val authorResolver: StoryAuthorResolver,
    private val exploreSeedSource: StoryExploreSeedSource,
    private val requestContexts: OpsRequestContextResolver,
    private val authorBlocks: AuthorBlockQuery,
) {

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun getExploreStories(userId: Long?, limit: Int, rawCursor: String?): StoryPageResponse {
        val cursor = rawCursor?.let(StoryExploreCursor::decode)
        val seed = cursor?.seed ?: exploreSeedSource.nextSeed()
        val order = compareBy<StoryExploreCursor> { it.sortValue }.thenBy { it.publicId.toString() }
        // ponytail: H2에는 PostgreSQL md5()가 없어 공통 MD5 정렬을 애플리케이션에서 한다.
        // 공개 후보 전체의 식별자와 표지 정보를 읽는 O(N) 메모리와 O(N log N) 정렬이다.
        // 규모가 커지면 DB별 해시 함수로 정렬과 keyset 조회를 내려야 한다.
        // 차단한 작성자도 후보 쿼리에서 빼므로 같은 시드의 다음 페이지도 같은 조건으로 이어진다(STORY 4-1-30).
        val fetched = storyRepository.findExploreCandidates(PublishReviewGate.enforced, userId, userId).asSequence()
            .filter { imageUrlResolver.visibleThumbnailSmUrlFor(it.thumbnailImageUrl, it.thumbnailImageKey, it.thumbnailModerationStatus) != null }
            .map { StoryExploreCursor(seed, StoryExploreCursor.hash(seed, it.publicId), it.publicId) }
            .filter { cursor == null || order.compare(it, cursor) > 0 }
            .sortedWith(order).take(limit + 1).toList()
        if (fetched.isEmpty()) return StoryPageResponse(emptyList(), null)
        val page = fetched.take(limit)
        val storiesById = storyRepository.findAllByPublicIdInAndDeletedAtIsNull(page.map { it.publicId }).associateBy { it.publicId }
        val items = page.map { storiesById.getValue(it.publicId) }.toSummaryResponses(officialStoryAccount.officialUserId())
        return StoryPageResponse(items, if (fetched.size > limit) page.last().encode() else null)
    }

    @Transactional(readOnly = true)
    fun getLorebooks(genre: String?): List<LorebookListItemResponse> {
        val lorebooks = genre
            ?.let { lorebookRepository.findByGenreAndIsActiveTrueOrderBySortOrderAscIdAsc(it) }
            ?: lorebookRepository.findByIsActiveTrueOrderByGenreAscSortOrderAscIdAsc()
        return lorebooks.map { it.toListItemResponse() }
    }

    @Transactional(readOnly = true)
    fun getStoriesByIds(request: BatchStoryRequest, userId: Long?): List<StorySummaryResponse> {
        // 공개 식별자(UUID 문자열)로 받는다. 형식이 잘못된 값은 매칭될 수 없으므로 조용히 제외한다.
        val requestedPublicIds = request.storyIds.mapNotNull { parsePublicIdOrNull(it) }.distinct()
        // 유효한 식별자가 하나도 없으면 DB 조회 없이 즉시 빈 목록을 반환한다.
        if (requestedPublicIds.isEmpty()) {
            return emptyList()
        }
        // 공개 목록은 공개(PUBLISHED∧PUBLIC) 스토리만, 단 요청자가 소유자면 자신의 비공개·초안도 노출한다(KNK-401).
        val storiesByPublicId = storyRepository.findAllByPublicIdInAndDeletedAtIsNull(requestedPublicIds)
            .filter { it.isReadableBy(userId) }
            .associateBy { it.publicId }
        // 요청 순서를 보존한다. 존재하지 않거나 삭제된 스토리는 자연히 제외된다.
        return requestedPublicIds
            .mapNotNull { storiesByPublicId[it] }
            .toSummaryResponses(officialStoryAccount.officialUserId())
    }

    /**
     * 회원 서재(KNK-447): 요청자가 소유한 스토리 카드를 생성 최신순으로 반환한다. 소프트 삭제는 제외한다.
     * 카드 스키마는 [getStoriesByIds](/stories/batch)와 동일하다([Story.toSummaryResponse]).
     */
    @Transactional(readOnly = true)
    fun getMyStories(userId: Long, limit: Int): List<StorySummaryResponse> =
        storyRepository
            .findByUserIdAndDeletedAtIsNullOrderByCreatedAtDescIdDesc(userId, PageRequest.of(0, limit))
            .toSummaryResponses(officialStoryAccount.officialUserId())

    /**
     * 공개 스토리 목록(KNK-149). 노출 조건은 발행(PUBLISHED)·공개(PUBLIC)·미삭제·**회원 소유** 넷을 모두
     * 만족하는 스토리다. 게스트(소유자 없음) 스토리는 작성자 신원이 없어 카드에 작성자를 표기할 수 없고
     * 좋아요·신고 같은 소셜 기능의 책임 주체가 없어 싣지 않는다. 간편 제작은 게스트도 PRIVATE으로
     * 저장되므로([SimpleStoryCompletionService], KNK-464) 실제로 걸러지는 것은 일반 제작에서 PUBLIC을 지정한
     * 게스트 스토리와 향후 경로다. 게스트가 로그인해 이관하면 회원 소유가 되어 자연히 노출된다.
     * 요청자 신원을 쓰지 않는 공개 목록이라 비로그인도 같은 결과를 본다.
     *
     * 페이지네이션은 offset이 아니라 keyset이다 — 새 스토리가 앞에 끼어들어도 다음 페이지에 중복·누락이 없다.
     * [limit] + 1건을 읽어 다음 페이지 유무를 판정하고, 마지막 페이지면 `nextCursor`는 null이다.
     *
     * [viewerId]는 유효한 회원 토큰의 요청 회원이다. 그 회원이 차단한 작성자의 스토리는 페이지 쿼리의 NOT EXISTS로 빼서
     * 페이지 크기와 커서가 그대로 유지된다(STORY 4-1-1, KNK-2477). null이면 차단 없이 모두에게 같은 결과다.
     *
     * [filter]가 `ORIGINAL`이면 공식 계정 소유로 좁힌다(KNK-1398).
     * 소유자 조건은 커서에 싣지 않으므로 클라이언트가 다음 페이지에 같은 `filter`를 다시 보낸다.
     *
     * 격리 수준이 REPEATABLE_READ인 이유는 **정렬 집계와 커서값의 출처를 같은 스냅샷으로 묶기** 위해서다.
     * `popular`·`likes`·`chats`는 1차 키가 컬럼이 아니라 집계라 정렬 쿼리가 한 번, 카드 매핑의 배치 집계가 또 한 번
     * 센다. READ_COMMITTED는 문장마다 스냅샷을 새로 떠서, 그 사이에 좋아요나 턴이 커밋되면 커서에 실리는
     * 값이 정렬에 쓰인 값과 어긋나고 다음 페이지에 같은 스토리가 다시 나온다. PostgreSQL의 REPEATABLE_READ는
     * 트랜잭션 첫 문장 시점 스냅샷을 이후 문장이 공유하므로 두 집계가 같은 값을 본다. 읽기 전용이라
     * 직렬화 실패로 재시도할 일도 없다. 집계를 정렬 쿼리에서 함께 꺼내 오는 프로젝션 방식은 JPQL 8개를
     * 전부 DTO 프로젝션으로 바꿔야 해서 택하지 않았다.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun getPublicStories(
        filter: StoryListFilter,
        sort: StoryListSort,
        limit: Int,
        rawCursor: String?,
        viewerId: Long? = null,
    ): StoryPageResponse {
        val cursor = rawCursor?.let { StoryListCursor.decode(it, sort) }
        // 공식 계정이 설정되지 않았거나 그 publicId의 회원이 없으면 목록 조회 없이 빈 페이지다.
        val officialId = officialStoryAccount.officialUserId()
        val ownerId = when (filter) {
            StoryListFilter.ALL -> null
            StoryListFilter.ORIGINAL -> officialId ?: return StoryPageResponse(items = emptyList(), nextCursor = null)
        }
        // 다음 페이지 유무 판정용으로 한 건 더 읽는다. 응답에는 limit개까지만 싣는다.
        val pageable = PageRequest.of(0, limit + 1)
        // 공개 검수 표시가 있는 스토리는 공개 목록에서 뺀다. 설정이 꺼져 있으면 표시를 보지 않는다(STORY 3-1-7).
        val reviewEnforced = PublishReviewGate.enforced
        val fetched = when (sort) {
            StoryListSort.POPULAR ->
                if (cursor == null) {
                    storyRepository.findPublicPopular(reviewEnforced, ownerId, viewerId, pageable)
                } else {
                    storyRepository.findPublicPopularAfter(reviewEnforced, ownerId, viewerId, cursor.sortValue, cursor.publicId, pageable)
                }
            StoryListSort.LATEST ->
                if (cursor == null) {
                    storyRepository.findPublicLatest(reviewEnforced, ownerId, viewerId, pageable)
                } else {
                    storyRepository.findPublicLatestAfter(reviewEnforced, ownerId, viewerId, instantOfEpochNanos(cursor.sortValue), cursor.publicId, pageable)
                }
            StoryListSort.LIKES ->
                if (cursor == null) {
                    storyRepository.findPublicLikes(reviewEnforced, ownerId, viewerId, pageable)
                } else {
                    storyRepository.findPublicLikesAfter(reviewEnforced, ownerId, viewerId, cursor.sortValue, cursor.publicId, pageable)
                }
            StoryListSort.CHATS ->
                if (cursor == null) {
                    storyRepository.findPublicChats(reviewEnforced, ownerId, viewerId, pageable)
                } else {
                    storyRepository.findPublicChatsAfter(reviewEnforced, ownerId, viewerId, cursor.sortValue, cursor.publicId, pageable)
                }
        }
        val page = fetched.take(limit)
        val items = page.toSummaryResponses(officialId)
        val nextCursor = if (fetched.size > limit) {
            val last = page.last()
            val sortValue = when (sort) {
                StoryListSort.LATEST -> epochNanosOf(last.createdAt)
                // 커서 값은 방금 매핑한 카드의 집계를 재사용한다(배치 집계라 추가 조회가 없다).
                StoryListSort.POPULAR -> items.last().likeCount * POPULAR_LIKE_WEIGHT + items.last().turnCount
                StoryListSort.LIKES -> items.last().likeCount
                StoryListSort.CHATS -> items.last().turnCount
            }
            StoryListCursor(sortValue, last.publicId).encode(sort)
        } else {
            null
        }
        return StoryPageResponse(items = items, nextCursor = nextCursor)
    }

    /**
     * 최신순 커서의 1차 키. **millis가 아니라 nanos**다 — PostgreSQL `timestamptz`는 마이크로초까지 담아서,
     * 밀리초로 자르면 같은 밀리초 안의 뒤쪽 행이 `createdAt < 커서`에도 `= 커서`에도 걸리지 않고 통째로 사라진다.
     * 값은 방금 DB에서 읽은 엔티티에서 뽑으므로 왕복이 정확하고, 2262년까지 Long 범위 안이다.
     */
    private fun epochNanosOf(instant: Instant): Long = instant.epochSecond * 1_000_000_000L + instant.nano

    private fun instantOfEpochNanos(nanos: Long): Instant =
        Instant.ofEpochSecond(Math.floorDiv(nanos, 1_000_000_000L), Math.floorMod(nanos, 1_000_000_000L))

    @Transactional(readOnly = true)
    fun getStoryDetail(storyId: String, userId: Long?): StoryDetailResponse {
        // 공개 상세 조회는 공개(PUBLISHED∧PUBLIC) 스토리만, 단 소유자는 자신의 비공개·초안도 볼 수 있다(KNK-401).
        val story = resolveReadableStory(storyId, userId)
        // 읽기 판정을 통과한 스토리만 차단을 본다. 읽을 수 없으면 위에서 이미 NOT_FOUND다(STORY 4-1-7).
        if (authorBlocks.isBlocked(userId, story.userId)) throw authorBlocked()

        // 내부 PK(story.id)로 자식 데이터를 조회한다. 외부 식별자(public_id)는 응답에만 노출한다.
        // 시작 설정 복수화(KNK-515): 등록 순서로 전부 싣고, 추천 입력·엔딩은 각 시작 설정에 종속시킨다.
        val startSettings = startSettingResponseAssembler.assemble(story.id)

        val lorebooks = storyLorebookRepository.findByStoryIdOrderBySortOrderAscIdAsc(story.id)
            .map { it.toLorebookResponse() }
        val mainEvents = storyMainEventRepository.findByStoryIdOrderBySortOrderAsc(story.id)
            .map { it.toMainEventResponse() }
        // 인물은 저장 순서(= 컴파일 응답 순서)로 싣는다(KNK-1058). 이미지가 없는 인물도 imageUrl null로 포함해
        // 프론트가 인물 구성을 그대로 보여줄 수 있게 한다(채팅 요청 매핑과 달리 URL 없는 인물을 거르지 않는다).
        val characters = buildCharacterResponses(story.id)
        // 요청 회원이 이 스토리에서 도달한 엔딩 이름 집계(스펙 §4-3-10). 게스트(userId null)는 빈 배열.
        // 저장도 노출도 이름 기준이다(V70) — 프론트는 엔딩 목록과 이름으로 상관한다(KNK-462).
        val reachedEndings = resolveReachedEndingNames(userId, story.id, startSettings)

        return StoryDetailResponse(
            id = story.publicId.toString(),
            // 생성 표지가 있으면 그것을, 없으면 프리셋 키로 조합한다(2단 폴백은 리졸버 소유, KNK-1069).
            // 검수 게이트(KNK-1126): APPROVED가 아닌 업로드 표지는 기존 프리셋 키를 사용하고 키도 없으면 null이다.
            thumbnailUrl = imageUrlResolver.visibleThumbnailUrlFor(
                story.thumbnailImageUrl,
                story.thumbnailImageKey,
                story.thumbnailModerationStatus,
            ),
            title = story.title,
            oneLineIntro = story.oneLineIntro.orEmpty(),
            description = story.description,
            genres = story.toGenreNames(),
            hashtags = emptyList(),
            author = resolveAuthor(story.userId),
            turnCount = storyTurnCounts.countByStoryId(story.id),
            likeCount = storyLikeRepository.countByStoryId(story.id),
            // 소유 판단은 서버가 내려준다(KNK-1018). 게스트(userId null)는 항상 false — 소유권 게이트(§4-5)와 달리
            // 게스트 스토리의 게스트 요청도 false다(게스트끼리 구분 불가라 메뉴 노출 판단으로 부적합).
            isOwner = userId != null && userId == story.userId,
            // 좋아요 여부도 서버 판단이다(KNK-1017). 게스트는 좋아요할 수 없으므로 항상 false다.
            isLiked = userId != null && storyLikeRepository.existsByUserIdAndStoryId(userId, story.id),
            startSettings = startSettings,
            visibility = story.visibility,
            status = story.status,
            lorebooks = lorebooks,
            mainEvents = mainEvents,
            characters = characters,
            reachedEndings = reachedEndings,
            createdAt = story.createdAt,
        ).rendered(story.protagonistName)
    }

    /**
     * 회원이 한 스토리에서 도달한 엔딩 이름을 표시 순서로 반환한다. 게스트는 빈 목록.
     *
     * 집계의 정본 식별자가 이름이므로(V70·V71) 이름을 그대로 읽는다. 표시 순서는 [startSettings]에 실린 **현재**
     * 엔딩 순서를 따른다 — 제작자가 지웠던 엔딩을 **같은 이름으로 다시 만들면 여기서 자연히 다시 이어진다.**
     * 지금 스토리에 없는 이름(교체돼 사라진 엔딩)은 순서를 알 수 없어 뒤에 이름순으로 붙인다. 도달 기록은
     * 사라지지 않으므로 화면에서 빠지지 않는다.
     */
    private fun resolveReachedEndingNames(
        userId: Long?,
        storyId: Long,
        startSettings: List<StoryStartSettingResponse>,
    ): List<String> {
        if (userId == null) {
            return emptyList()
        }
        // 이름은 NOT NULL이고 (회원, 스토리, 이름) 유니크라(V71) 그대로 읽으면 된다. 이름이 비어 있는 행을
        // ending_id로 해소하던 폴백과 중복 제거는 그 두 제약이 대신하므로 함께 걷었다.
        val reachedNames = userStoryEndingReachRepository.findByUserIdAndStoryId(userId, storyId)
            .map { it.endingNameSnapshot }
        if (reachedNames.isEmpty()) {
            return emptyList()
        }
        // 시작 설정 순서 → 그 안의 엔딩 순서(assemble이 sort_order로 정렬해 준다).
        // 동명 엔딩은 **첫 등장**이 이긴다 — associate는 마지막 값을 남기므로 putIfAbsent로 첫 인덱스를 지킨다.
        val orderByName = HashMap<String, Int>()
        startSettings.flatMap { it.endings }.forEachIndexed { index, ending ->
            orderByName.putIfAbsent(ending.name, index)
        }
        return reachedNames.sortedWith(compareBy({ orderByName[it] ?: Int.MAX_VALUE }, { it }))
    }

    /**
     * 스토리 좋아요 등록(스펙 §4-3-1, KNK-1017). 이미 좋아요한 스토리의 재등록도 성공(204)이다 — 멱등은
     * `(user_id, story_id)` UNIQUE가 보장하므로 사전 조회 없이 삽입하고 유니크 위반을 흡수한다(동시 등록 경합 포함).
     *
     * **의도적으로 트랜잭션을 열지 않는다**([AccountLinkService.link]와 같은 이유): 바깥 트랜잭션이 있으면
     * 유니크 위반을 잡는 순간 그 트랜잭션이 rollback-only로 오염돼, 경합을 흡수하고 응답하려는 순간 커밋이 터진다.
     */
    fun like(storyId: String, userId: Long) {
        suspensionGuard.requireActive(userId) // 정지 계정 소모·쓰기 차단(스펙 §4-5 B20, KNK-499).
        val story = resolveReadableStory(storyId, userId)
        try {
            storyLikeWriter.like(story.id, userId)
        } catch (ignored: DataIntegrityViolationException) {
            // 이미 좋아요한 스토리(또는 동시 등록 경합). 계약대로 멱등하게 통과한다.
        }
    }

    /**
     * 스토리 신고 등록(스펙 §4-3-1 스토리 신고, KNK-1020).
     * 같은 회원의 같은 스토리 재신고는 멱등 흡수(201)하고 알림도 다시 보내지 않는다.
     * 좋아요와 같은 이유로 트랜잭션을 열지 않는다(유니크 위반 흡수 시 rollback-only 오염 방지).
     */
    fun report(storyId: String, userId: Long, reason: StoryReportReason, detail: String?) {
        suspensionGuard.requireActive(userId) // 정지 계정 소모·쓰기 차단(스펙 §4-5 B20, KNK-499).
        val story = resolveReadableStory(storyId, userId)
        val saved = try {
            storyReportRepository.saveAndFlush(
                StoryReport(userId = userId, storyId = story.id, reason = reason, detail = detail),
            )
        } catch (ignored: DataIntegrityViolationException) {
            // 이미 신고한 스토리(또는 동시 등록 경합). 멱등하게 통과하고 알림은 중복 발송하지 않는다.
            return
        }
        eventPublisher.publishEvent(
            StoryReportedEvent(
                reportId = saved.id,
                storyPublicId = story.publicId.toString(),
                storyTitle = story.title,
                reason = saved.reason,
                detail = saved.detail,
                createdAt = saved.createdAt,
                reporterUserId = userId,
                request = requestContexts.current(),
            ),
        )
    }

    /** 스토리 좋아요 취소(스펙 §4-3-1, KNK-1017). 좋아요가 없는 스토리의 취소도 성공(204)이다. */
    fun unlike(storyId: String, userId: Long) {
        suspensionGuard.requireActive(userId) // 정지 계정 소모·쓰기 차단(스펙 §4-5 B20, KNK-499).
        val story = resolveReadableStory(storyId, userId)
        storyLikeWriter.unlike(story.id, userId)
    }

    /**
     * 스토리를 소프트 삭제한다. 행을 물리 삭제하지 않고 deletedAt만 기록해 자식 데이터(설정·시작 설정·추천 입력)를 보존한다.
     * 형식이 잘못됐거나 이미 삭제됐거나 존재하지 않으면 404로 통일한다.
     * 존재 여부를 노출하지 않도록 소유권 403은 404(없음·이미 삭제) 판정 뒤에 적용한다.
     */
    @Transactional
    fun deleteStory(storyId: String, userId: Long?) {
        // 소유권 검사와 deletedAt 기록 사이에 마이그레이션 클레임이 끼어드는 경쟁을 막으려 행에 비관적 쓰기 락을 건다(KNK-69).
        val story = resolveStoryForUpdate(storyId)
        // 소유권 게이트(§4-5, KNK-480): 게스트 스토리는 게스트만, 소유 스토리는 소유자만. 회원의 NULL 소유 스토리 삭제도 차단. 위반 시 403.
        if (!isOwnerAccessAllowed(story.userId, userId)) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "스토리를 삭제할 권한이 없습니다.")
        }
        // @Transactional 트랜잭션 커밋 시 더티 체킹으로 deletedAt 변경이 반영된다. 명시적 save 불필요.
        submissions.deleteForStory(story.id)
        story.deletedAt = Instant.now()
        eventPublisher.publishEvent(StoryIndexRequestedEvent(story.id))
    }

    /**
     * 공개 식별자(UUID 문자열)로 스토리를 조회한다. 형식이 잘못됐거나 존재하지 않으면(삭제 포함) 404로 통일한다.
     * 순차 정수든 임의 문자열이든 동일하게 404를 반환해 존재 여부를 노출하지 않는다(IDOR 차단).
     */
    private fun resolveStory(publicId: String): Story {
        val parsed = parsePublicIdOrNull(publicId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "스토리를 찾을 수 없습니다.")
        return storyRepository.findByPublicIdAndDeletedAtIsNull(parsed)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "스토리를 찾을 수 없습니다.")
    }

    /**
     * [resolveStory]에 읽기 가시성 게이트([Story.isReadableBy])를 더해 조회한다. 읽을 수 없으면 존재하지 않는
     * 것과 동일하게 404로 통일한다(존재 여부 비노출). 상세 조회·좋아요 등록·취소가 같은 게이트를 공유한다.
     */
    private fun resolveReadableStory(publicId: String, userId: Long?): Story {
        val story = resolveStory(publicId)
        if (!story.isReadableBy(userId)) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "스토리를 찾을 수 없습니다.")
        }
        return story
    }

    private fun authorBlocked() =
        CodedResponseStatusException(HttpStatus.NOT_FOUND, ApiErrorCodes.AUTHOR_BLOCKED, "차단한 작성자의 스토리입니다.")

    /** [resolveStory]와 같으나 행에 비관적 쓰기 락을 걸어 조회한다(삭제 소유권 검사의 마이그레이션 클레임 경쟁 차단 — KNK-69). */
    private fun resolveStoryForUpdate(publicId: String): Story {
        val parsed = parsePublicIdOrNull(publicId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "스토리를 찾을 수 없습니다.")
        return storyRepository.findByPublicIdAndDeletedAtIsNullForUpdate(parsed)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "스토리를 찾을 수 없습니다.")
    }

    private fun Lorebook.toListItemResponse(): LorebookListItemResponse =
        LorebookListItemResponse(id = id, name = name, genre = genre)

    private fun StoryLorebook.toLorebookResponse(): LorebookResponse =
        LorebookResponse(
            id = lorebook.id,
            name = lorebook.name,
            genre = lorebook.genre,
            content = lorebook.content,
        )

    private fun Story.toGenreNames(): List<String> =
        genre
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

    /** 작성자 카드 정보. 내부 PK는 노출하지 않으므로 id는 항상 null이다(IDOR 방지 원칙과 동일 취지). */
    private fun resolveAuthor(userId: Long?): StoryAuthorResponse? =
        userId
            ?.let(accounts::profileOf)
            ?.let { StoryAuthorResponse(id = null, nickname = it.nickname, profileImageUrl = it.profileImageUrl) }

    /** 스토리 목록을 카드 응답으로 매핑한다. turnCount·author는 한 번의 배치 조회로 채운다(N+1 방지). */
    /**
     * 상세의 인물 목록(KNK-1058, 대표 이미지 KNK-1126).
     *
     * 대표 이미지는 `{인물이름}_기본`이고, 없으면 표시 순서 첫 장이다 — 인물당 여러 장이 되면서(V76) 어느
     * 것을 카드에 쓸지 정해야 했고, 컴파일이 만든 첫 장이 `_기본`이라 그것을 우선한다. 이미지를 한 번에 읽어
     * 인물 수만큼 쿼리가 늘지 않게 한다.
     */
    private fun buildCharacterResponses(storyId: Long): List<StoryCharacterResponse> {
        val characters = storyCharacterRepository.findByStoryIdOrderByIdAsc(storyId)
        if (characters.isEmpty()) {
            return emptyList()
        }
        val imagesByCharacterId = storyCharacterImageRepository.findAllByStoryId(storyId)
            .groupBy { it.character.id }
        return characters.map { character ->
            // 검수 게이트(KNK-1126): 공개 노출은 APPROVED만이다.
            val images = imagesByCharacterId[character.id].orEmpty()
                .filter { ImageModeration.isVisible(it.moderationStatus) }
            val representative = images.firstOrNull {
                it.imageName == StoryCharacterImage.defaultImageNameOf(character.name)
            } ?: images.firstOrNull()
            StoryCharacterResponse(
                name = character.name,
                imageUrl = representative?.imageUrl,
                description = character.description,
            )
        }
    }

    /**
     * 검색 저장소 장애 때의 DB 대체 검색(STORY 4-1-3). 제목, 한 줄 소개, 장르 문자열 가운데 하나가 [query] 전체를 포함하는
     * 목록 노출 스토리를 최신순으로 [limit]건까지 카드로 돌려준다. 비교는 대소문자를 무시하고 `%`, `_`를 문자 그대로 본다.
     * 제목과 한 줄 소개는 이름 토큰을 치환하기 전 원문과 비교한다. 노출 조건은 공개 목록, 검색과 같은 [Story.isPubliclyListed]다.
     * ponytail: 후보를 전부 훑는 부분 일치라 스토리가 수만 건을 넘으면 인덱스나 다른 방식이 필요하다(결정 28).
     */
    @Transactional(readOnly = true)
    fun searchListedByText(query: String, limit: Int, viewerId: Long? = null): List<StorySummaryResponse> {
        val pattern = "%" + query.lowercase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        val listed = mutableListOf<Story>()
        var page = 0
        while (listed.size < limit) {
            val rows = storyRepository.findTextMatches(pattern, viewerId, PageRequest.of(page++, TEXT_SEARCH_SCAN_SIZE))
            rows.filterTo(listed) { it.isPubliclyListed() }
            if (rows.size < TEXT_SEARCH_SCAN_SIZE) break
        }
        return listed.take(limit).toSummaryResponses(officialStoryAccount.officialUserId())
    }

    @Transactional(readOnly = true)
    fun assembleSummaryCards(stories: List<Story>): List<StorySummaryResponse> =
        stories.toSummaryResponses(officialStoryAccount.officialUserId())

    private fun List<Story>.toSummaryResponses(officialId: Long?): List<StorySummaryResponse> {
        if (isEmpty()) {
            return emptyList()
        }
        val turnCountByStoryId = storyTurnCounts.countByStoryIds(map { it.id })
        val likeCountByStoryId = storyLikeRepository.countByStoryIds(map { it.id })
            .associate { it.storyId to it.likeCount }
        val authorByUserId = authorResolver.resolveAll(mapNotNull { it.userId })
        return map {
            it.toSummaryResponse(
                turnCount = turnCountByStoryId[it.id] ?: 0,
                likeCount = likeCountByStoryId[it.id] ?: 0,
                author = it.userId?.let(authorByUserId::get),
                isOriginal = officialId != null && it.userId == officialId,
            )
        }
    }

    private fun Story.toSummaryResponse(
        turnCount: Long,
        likeCount: Long,
        author: StoryAuthorResponse? = null,
        isOriginal: Boolean,
    ): StorySummaryResponse =
        StorySummaryResponse(
            id = publicId.toString(),
            isOriginal = isOriginal,
            // 목록 카드는 축소 변형을 쓴다(상세만 원본 — 스펙 §4-3-9 반응형 변형). 단 생성 표지는 축소본이
            // 없어 원본 URL이 그대로 실린다(KNK-1069, 무게는 후속 과제).
            thumbnailUrlSm = imageUrlResolver.visibleThumbnailSmUrlFor(
                thumbnailImageUrl,
                thumbnailImageKey,
                thumbnailModerationStatus,
            ),
            title = title,
            oneLineIntro = oneLineIntro.orEmpty(),
            genres = toGenreNames(),
            author = author,
            turnCount = turnCount,
            likeCount = likeCount,
            status = this.status,
            visibility = this.visibility,
            createdAt = createdAt,
        ).rendered(protagonistName)
}

/** 대체 검색이 후보를 한 번에 읽는 건수. */
private const val TEXT_SEARCH_SCAN_SIZE = 100
