package io.legado.app.api

import android.net.Uri
import io.legado.app.model.analyzeRule.ReviewRuleParser
import org.json.JSONObject
import splitties.init.appCtx

internal data class OperitAiReviewSummary(
    val authority: String,
    val contentHash: String,
    val counts: Map<Int, Int>,
    val previews: Map<Int, String>,
    val sourceParagraphIndices: Map<Int, Int> = emptyMap(),
)

internal object OperitAiReviewClient {
    fun getSummary(
        bookId: String,
        chapterIndex: Int,
        contentHash: String,
        contract: OperitReviewParagraphContract? = null,
        previousAuthority: String? = null,
    ): OperitAiReviewSummary? {
        var empty: OperitAiReviewSummary? = null
        for (authority in installedAuthorities().sortedBy { it != previousAuthority }) {
            val data = query(
                authority = authority,
                path = "reviews/summary",
                parameters = mapOf(
                    "bookId" to bookId,
                    "chapterIndex" to chapterIndex.toString(),
                    "contentHash" to contentHash,
                    "mappingVersion" to OperitReviewParagraphContractSupport.MAPPING_VERSION,
                ),
            ) ?: continue
            val summary = parseSummary(authority, contentHash, contract, data) ?: continue
            if (summary.counts.isNotEmpty()) return summary
            if (authority == previousAuthority || empty == null && previousAuthority == null) {
                empty = summary
            }
        }
        // A null result means that the previous publisher could not answer for this chapter.
        return empty
    }

    internal fun parseSummary(
        authority: String,
        contentHash: String,
        contract: OperitReviewParagraphContract?,
        data: JSONObject,
    ): OperitAiReviewSummary? {
        if (data.opt("enabled") == false || data.opt("enabled") == true && data.opt("ready") == false) {
            return OperitAiReviewSummary(authority, contentHash, emptyMap(), emptyMap())
        }
        if (!data.optBoolean("enabled") || !data.optBoolean("ready")) return null
        val comments = data.optJSONArray("comments") ?: return null
        val counts = linkedMapOf<Int, Int>()
        val previews = linkedMapOf<Int, String>()
        val sources = linkedMapOf<Int,Int>()
        val ambiguous = hashSetOf<Int>()
        repeat(comments.length()) { index ->
            val item = comments.optJSONObject(index) ?: return@repeat
            val sourceIndex = item.optInt("paragraphIndex")
            val paragraphIndex = mapOperitParagraph(data,item,contentHash,contract) ?: return@repeat
            if (paragraphIndex in ambiguous) return@repeat
            if (paragraphIndex in sources) {
                ambiguous += paragraphIndex
                sources.remove(paragraphIndex); counts.remove(paragraphIndex); previews.remove(paragraphIndex)
                return@repeat
            }
            val count = item.optInt("count")
            if (paragraphIndex <= 0 || count <= 0) return@repeat
            counts[paragraphIndex] = count
            sources[paragraphIndex] = sourceIndex
            item.optString("preview").trim().takeIf(String::isNotBlank)?.let {
                previews[paragraphIndex] = it
            }
        }
        return OperitAiReviewSummary(
            authority = authority,
            contentHash = data.optString("contentHash", contentHash),
            counts = counts,
            previews = previews,
            sourceParagraphIndices = sources,
        )
    }

    fun getDetail(
        authority: String,
        bookId: String,
        chapterIndex: Int,
        paragraphIndex: Int,
        contentHash: String,
    ): List<ReviewRuleParser.DetailItem>? {
        val data = query(
            authority = authority,
            path = "reviews/detail",
            parameters = mapOf(
                "bookId" to bookId,
                "chapterIndex" to chapterIndex.toString(),
                "paragraphIndex" to paragraphIndex.toString(),
                "contentHash" to contentHash,
            ),
        ) ?: return null
        if (!data.optBoolean("ready")) return null
        val comments = data.optJSONArray("comments") ?: return null
        return buildList {
            repeat(comments.length()) { index ->
                val item = comments.optJSONObject(index) ?: return@repeat
                val content = item.optString("content").trim()
                if (content.isBlank()) return@repeat
                val badges = item.optJSONArray("badges")
                add(
                    ReviewRuleParser.DetailItem(
                        id = "operit-ai-${item.optString("id", index.toString())}",
                        // Operit sends Orbit's picture as a small data URL; anything else is ignored.
                        avatar = item.optString("avatar").trim()
                            .takeIf { it.startsWith("data:image/") },
                        name = item.optString("name", "AI 伴读"),
                        replyToName = null,
                        badges = buildList {
                            if (badges != null) {
                                repeat(badges.length()) { badgeIndex ->
                                    badges.optString(badgeIndex)
                                        .trim()
                                        .takeIf(String::isNotBlank)
                                        ?.let(::add)
                                }
                            }
                            if (isEmpty()) add("AI")
                        },
                        content = content,
                        imageUrl = null,
                        audioUrl = null,
                        time = null,
                        likeCount = null,
                        replyCount = null,
                        replies = emptyList(),
                    )
                )
            }
        }
    }

    private fun installedAuthorities(): List<String> =
        OPERIT_AUTHORITIES.filter { authority ->
            @Suppress("DEPRECATION")
            appCtx.packageManager.resolveContentProvider(authority, 0) != null
        }

    fun reviewRoots(): List<Uri> = installedAuthorities().map { authority ->
        Uri.Builder()
            .scheme("content")
            .authority(authority)
            .appendPath("reviews")
            .build()
    }

    private fun query(
        authority: String,
        path: String,
        parameters: Map<String, String>,
    ): JSONObject? {
        val uri = Uri.Builder()
            .scheme("content")
            .authority(authority)
            .appendEncodedPath(path)
            .apply {
                parameters.forEach { (name, value) -> appendQueryParameter(name, value) }
            }
            .build()
        return try {
            appCtx.contentResolver.query(uri, arrayOf(RESULT_COLUMN), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val column = cursor.getColumnIndex(RESULT_COLUMN)
                if (column < 0) return null
                val result = JSONObject(cursor.getString(column))
                result.takeIf { it.optBoolean("isSuccess") }?.optJSONObject("data")
            }
        } catch (cancel: java.util.concurrent.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    private const val RESULT_COLUMN = "result"
    private val OPERIT_AUTHORITIES = listOf(
        "com.rainy.operitry.dev.readingCompanionAnnotations",
        "com.rainy.operitry.readingCompanionAnnotations",
        "com.rainy.operitry.clone.readingCompanionAnnotations",
    )
}
