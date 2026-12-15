package com.knk.manyak.search.service

import com.knk.manyak.global.error.CodedResponseStatusException
import com.knk.manyak.search.config.StorySearchProperties
import com.knk.manyak.search.dto.StorySearchCursor
import com.knk.manyak.search.dto.StorySearchDocument
import com.knk.manyak.story.block.AuthorBlockQuery
import com.knk.manyak.story.dto.StoryPageResponse
import com.knk.manyak.story.service.StoryAuthorResolver
import com.knk.manyak.story.service.OfficialStoryAccount
import com.knk.manyak.story.service.StoryPlayReader
import com.knk.manyak.story.service.StoryService
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.util.UUID
import org.opensearch.client.opensearch.OpenSearchClient
import org.opensearch.client.opensearch._types.OpenSearchException
import org.opensearch.client.opensearch._types.SortOrder
import org.opensearch.client.opensearch._types.query_dsl.TextQueryType
import org.opensearch.client.opensearch.core.SearchRequest
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

@Service
class StorySearchService(
    private val client: OpenSearchClient?,
    private val properties: StorySearchProperties,
    private val stories: StoryPlayReader,
    private val indexer: StorySearchIndexer,
    private val officialStoryAccount: OfficialStoryAccount,
    private val authorResolver: StoryAuthorResolver,
    private val fallbackStories: StoryService,
    private val authorBlocks: AuthorBlockQuery,
    meters: MeterRegistry = SimpleMeterRegistry(),
) {
    private val log = LoggerFactory.getLogger(javaClass)
    // 검색 저장소 장애로 DB 대체 검색을 한 횟수. 기동 시 0으로 등록한다(STORY 5-4).
    private val fallbacks = Counter.builder("manyak.story.search.fallback").register(meters)
    private val queryExecutor = Executors.newVirtualThreadPerTaskExecutor()

    /**
     * [viewerId]는 유효한 회원 토큰의 요청 회원이다. 그 회원이 차단한 작성자의 스토리는 DB 재검사에서 빼고 재색인하지 않는다.
     * 커서는 필터 전 마지막 hit 기준이라 응답이 `limit`보다 짧아도 다음 커서가 있을 수 있다(STORY 4-1-3, KNK-2477).
     */
    fun search(q: String, limit: Int, cursor: String?, viewerId: Long? = null): StoryPageResponse {
        val query = q.trim()
        if (query.length !in 2..100) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "검색어는 2~100자여야 합니다.")
        }
        val after = cursor?.let { StorySearchCursor.decode(it, query) }
        val searchClient = client ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "검색이 설정되지 않았습니다.")
        val pageSize = limit.coerceIn(1, 50)
        val request = SearchRequest.Builder().index(properties.storyIndex).size(pageSize + 1)
            .query { it.bool { b ->
                b.should { m -> m.multiMatch { mm ->
                    mm.query(query).fields("title^3", "oneLineIntro", "genres", "characterNames").type(TextQueryType.BestFields)
                } }.should { m -> m.wildcard { w ->
                    w.field("genres").value("*${escapeWildcard(query)}*").caseInsensitive(true)
                } }.minimumShouldMatch("1").filter { f -> f.term { t -> t.field("visible").value { v -> v.booleanValue(true) } } }
            } }
            .sort { it.score { s -> s.order(SortOrder.Desc) } }
            .sort { it.field { f -> f.field("createdAt").order(SortOrder.Desc) } }
            .sort { it.field { f -> f.field("publicId").order(SortOrder.Asc) } }
        after?.let { request.searchAfter(it.sortValues()) }
        val built = request.build()
        // 응답 한도는 연결을 포함한 전체 시간이다. HTTP 클라이언트의 연결과 응답 제한은 합쳐지므로 호출 전체에 건다.
        val call = CompletableFuture.supplyAsync({ searchClient.search(built, StorySearchDocument::class.java) }, queryExecutor)
        val response = try {
            call.get(properties.queryTimeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (ex: Exception) {
            call.cancel(true)
            if (ex is InterruptedException) Thread.currentThread().interrupt()
            val cause = (ex as? ExecutionException)?.cause ?: ex
            // 질의 원문이나 자격증명이 포함될 수 있는 외부 오류 본문은 기록하지 않는다. 없는 인덱스도 같은 실패로 본다(결정 28).
            log.warn("스토리 검색 실패 (error={})", cause.javaClass.simpleName)
            // 원인은 바로 위 WARN에 남으므로 Sentry와 ERROR에서 뺀다(STORY 5-3-8). 응답 code는 그대로 SERVICE_UNAVAILABLE.
            if (after != null) throw CodedResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.SERVICE_UNAVAILABLE.name,
                "검색을 일시적으로 사용할 수 없습니다.", reportable = false)
            fallbacks.increment()
            return StoryPageResponse(items = fallbackStories.searchListedByText(query, pageSize, viewerId), nextCursor = null)
        }
        val hits = response.hits().hits()
        val page = hits.take(pageSize)
        val documents = page.mapNotNull { it.source() }
        val publicIds = documents.mapNotNull { runCatching { UUID.fromString(it.publicId) }.getOrNull() }.distinct()
        // 파생 visible은 지연·실패로 낡을 수 있다. 정본을 한 번 조회해 공개 철회를 응답 전에 차단한다.
        val currentStories = if (publicIds.isEmpty()) emptyList() else stories.findViewsByPublicIds(publicIds)
        val listedStories = currentStories.filter { it.publiclyListed }
        val blockedAuthors = authorBlocks.blockedAmong(viewerId, listedStories.mapNotNull { it.userId })
        val visibleStories = listedStories.filterNot { it.userId in blockedAuthors }.associateBy { it.publicId.toString() }
        currentStories.filterNot { it.publiclyListed }.forEach { story ->
            try {
                // 검색에는 원 트랜잭션이 없으므로 AFTER_COMMIT 이벤트가 아닌 동기 호출로 복구한다.
                indexer.index(story.id)
            } catch (ex: Exception) {
                log.warn("검색 비공개 문서 재색인 실패 (error={})", ex.javaClass.simpleName)
            }
        }
        val authorByUserId = authorResolver.resolveAll(visibleStories.values.mapNotNull { it.userId })
        val officialId = officialStoryAccount.officialUserId()
        return StoryPageResponse(
            items = documents.mapNotNull { document ->
                val story = visibleStories[document.publicId] ?: return@mapNotNull null
                // 색인의 author.id는 null일 수 있다. 공개 게이트가 조회한 정본 소유자로 재색인 없이 판정한다.
                document.toSummary(isOriginal = officialId != null && story.userId == officialId)
                    .copy(author = story.userId?.let(authorByUserId::get))
            },
            // 필터 전 마지막 hit로 진행한다. 전부 제외돼 빈 페이지여도 다음 후보를 계속 탐색할 수 있다.
            nextCursor = if (hits.size > pageSize) StorySearchCursor.fromSort(page.last().sort()).encode(query) else null,
        )
    }

    private fun escapeWildcard(value: String): String = value
        .replace("\\", "\\\\")
        .replace("*", "\\*")
        .replace("?", "\\?")
}
