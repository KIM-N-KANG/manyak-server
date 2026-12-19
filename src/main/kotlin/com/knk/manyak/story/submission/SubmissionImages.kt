package com.knk.manyak.story.submission

import com.knk.manyak.image.service.UploadedImageStorage
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

data class SubmissionWork(val form: JsonNode, val copies: Map<String, String>, val submissionId: UUID, val storyId: UUID? = null)

/** 외부 PUT 권한이 없는 매번 새 키로 복사한다. S3 왕복 동안 DB 트랜잭션을 열지 않는다. */
@Component
class SubmissionImages(private val storage: UploadedImageStorage, private val forms: SubmissionFormAssembler) {
    fun prepare(work: SubmissionWork, save: (String, String) -> String?): JsonNode? {
        val copies = work.copies.toMutableMap()
        for (source in newKeys(work.form)) {
            if (source in copies) continue
            val prefix = source.substringBefore("/uploaded/")
            require(prefix in setOf("thumbnails", "characters"))
            val extension = source.substringAfterLast('.')
            require(extension in setOf("jpg", "jpeg", "png", "webp"))
            val destination = "$prefix/uploaded/moderated/${UUID.randomUUID()}.$extension"
            storage.copy(source, destination)
            copies[source] = save(source, destination) ?: return null
        }
        return input(work.form, copies, work.submissionId, work.storyId)
    }

    /**
     * 일괄 검수 dry run의 AI 입력(MODERATION 4-1-15). [prepare]와 같은 모양이지만 새 이미지를 복사하지 않고 원본 키의 URL을 싣는다.
     * 저장소에 쓰지 않고 DB도 바꾸지 않는다.
     */
    fun previewInput(form: JsonNode, submissionId: UUID, storyId: UUID): JsonNode =
        input(form, newKeys(form).associateWith { it }, submissionId, storyId)

    private fun input(source: JsonNode, copies: Map<String, String>, submissionId: UUID, storyId: UUID?): JsonNode {
        val form = source.deepCopy() as ObjectNode
        form.path("thumbnailObjectKey").takeIf { it.isString }?.asText()?.let { form.put("thumbnailUrl", url(copies.getValue(it))) }
        form.path("characters").forEach { character -> character.path("images").forEach { image ->
            image.path("objectKey").takeIf { it.isString }?.asText()?.let { (image as ObjectNode).put("imageUrl", url(copies.getValue(it))) }
        } }
        return (forms.aiInput(form) as ObjectNode).apply {
            put("submissionId", submissionId.toString())
            storyId?.let { put("storyId", it.toString()) }
        }
    }
    fun approvedUrls(work: SubmissionWork): Map<String, String> = newKeys(work.form).associateWith { source ->
        url(work.copies.getValue(source)) // 복사 결과가 없으면 원본 URL로 폴백하지 않는다.
    }
    private fun url(key: String): String = storage.serveUrlOf(key) ?: error("Image storage is unavailable")
    companion object {
        fun newKeys(form: JsonNode): Set<String> = buildSet {
            form.path("thumbnailObjectKey").takeIf { it.isString }?.asText()?.let(::add)
            form.path("characters").forEach { character -> character.path("images").forEach { image ->
                image.path("objectKey").takeIf { it.isString }?.asText()?.let(::add)
            } }
        }
    }
}
