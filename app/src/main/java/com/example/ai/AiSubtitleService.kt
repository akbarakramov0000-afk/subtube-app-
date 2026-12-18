package com.example.ai

import android.util.Log
import com.example.data.SubtitleCueEntity
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "AiSubtitleService"
private const val PRIMARY_MODEL = "gemini-4-hydrogen"
private const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

enum class BatchAiMode {
    TRANSLATE_UZ_TO_AR,
    TRANSLATE_AR_TO_UZ,
    POLISH_BOTH,
}

data class GeneratedCueDraft(
    val startSeconds: Int,
    val endSeconds: Int,
    val uzText: String,
    val arText: String,
)

class AiSubtitleService {

    private val batchResultSchema = Schema.obj(
        properties = mapOf(
            "cues" to Schema.array(
                items = Schema.obj(
                    properties = mapOf(
                        "index" to Schema.integer(description = "Zero-based index matching input cue"),
                        "uz" to Schema.string(description = "Natural Uzbek (Latin script) subtitle text"),
                        "ar" to Schema.string(description = "Natural Modern Standard Arabic subtitle text"),
                    )
                ),
                description = "Updated subtitle cues in the exact same order",
            )
        )
    )

    private val singleCueSchema = Schema.obj(
        properties = mapOf(
            "uz" to Schema.string(description = "Uzbek (Latin script) subtitle text"),
            "ar" to Schema.string(description = "Modern Standard Arabic subtitle text"),
        )
    )

    private val generateDraftSchema = Schema.obj(
        properties = mapOf(
            "cues" to Schema.array(
                items = Schema.obj(
                    properties = mapOf(
                        "startSeconds" to Schema.integer(description = "Start timestamp in whole seconds"),
                        "endSeconds" to Schema.integer(description = "End timestamp in whole seconds"),
                        "uz" to Schema.string(description = "Concise Uzbek (Latin script) subtitle cue"),
                        "ar" to Schema.string(description = "Accurate Modern Standard Arabic subtitle cue"),
                    )
                ),
                description = "Ordered list of timed bilingual subtitle cues",
            )
        )
    )

    private fun buildJsonConfig(schema: Schema, maxTokens: Int, level: ThinkingLevel) =
        generationConfig {
            responseMimeType = "application/json"
            responseSchema = schema
            maxOutputTokens = maxTokens
            thinkingConfig = thinkingConfig {
                thinkingLevel = level
            }
        }

    private val primaryBatchModel by lazy {
        Firebase.ai.generativeModel(
            modelName = PRIMARY_MODEL,
            generationConfig = buildJsonConfig(batchResultSchema, 8192, ThinkingLevel.LOW),
        )
    }

    private val fallbackBatchModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FALLBACK_MODEL,
            generationConfig = buildJsonConfig(batchResultSchema, 8192, ThinkingLevel.MINIMAL),
        )
    }

    private val primarySingleModel by lazy {
        Firebase.ai.generativeModel(
            modelName = PRIMARY_MODEL,
            generationConfig = buildJsonConfig(singleCueSchema, 4096, ThinkingLevel.LOW),
        )
    }

    private val fallbackSingleModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FALLBACK_MODEL,
            generationConfig = buildJsonConfig(singleCueSchema, 4096, ThinkingLevel.MINIMAL),
        )
    }

    private val primaryDraftModel by lazy {
        Firebase.ai.generativeModel(
            modelName = PRIMARY_MODEL,
            generationConfig = buildJsonConfig(generateDraftSchema, 8192, ThinkingLevel.LOW),
        )
    }

    private val fallbackDraftModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FALLBACK_MODEL,
            generationConfig = buildJsonConfig(generateDraftSchema, 8192, ThinkingLevel.MINIMAL),
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun streamJsonWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        prompt: String,
    ): String {
        suspend fun runOn(model: GenerativeModel): String {
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            return buffer.toString()
        }

        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { runOn(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) throw e
            Log.w(TAG, "Primary model hit transient failure; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { runOn(fallback) }
    }

    suspend fun translateSingleCue(
        cue: SubtitleCueEntity,
        uzToArabic: Boolean,
    ): Pair<String, String> {
        val prompt = if (uzToArabic) {
            """
            You are a professional Uzbek-Arabic subtitle translator.
            Translate the following Uzbek subtitle into clear, natural Modern Standard Arabic.
            Keep the Uzbek text clean (minimal grammar fix only if obviously broken).
            Uzbek: ${cue.uzText}
            Return JSON with keys "uz" and "ar".
            """.trimIndent()
        } else {
            """
            You are a professional Arabic-Uzbek subtitle translator.
            Translate the following Arabic subtitle into clear, natural Uzbek (Latin script).
            Keep the Arabic text clean (minimal spelling fix only if obviously broken).
            Arabic: ${cue.arText}
            Return JSON with keys "uz" and "ar".
            """.trimIndent()
        }

        val jsonText = streamJsonWithFallback(primarySingleModel, fallbackSingleModel, prompt)
        if (jsonText.isBlank()) throw IllegalStateException("AI bo'sh javob qaytardi.")
        val json = JSONObject(jsonText)
        val uz = json.getString("uz").trim()
        val ar = json.getString("ar").trim()
        return uz to ar
    }

    suspend fun processBatchCues(
        cues: List<SubtitleCueEntity>,
        mode: BatchAiMode,
    ): List<SubtitleCueEntity> {
        val inputArray = JSONArray()
        cues.forEachIndexed { idx, cue ->
            inputArray.put(
                JSONObject().apply {
                    put("index", idx)
                    put("uz", cue.uzText)
                    put("ar", cue.arText)
                }
            )
        }

        val instruction = when (mode) {
            BatchAiMode.TRANSLATE_UZ_TO_AR ->
                "Translate each cue's Uzbek text ('uz') into natural Modern Standard Arabic ('ar'). Preserve 'uz' text accurately."
            BatchAiMode.TRANSLATE_AR_TO_UZ ->
                "Translate each cue's Arabic text ('ar') into natural Uzbek in Latin script ('uz'). Preserve 'ar' text accurately."
            BatchAiMode.POLISH_BOTH ->
                "Proofread and polish both Uzbek (Latin script) and Modern Standard Arabic subtitle lines for clarity, natural subtitle phrasing, accurate punctuation, and parallel meaning."
        }

        val prompt = """
            You are an expert bilingual Uzbek-Arabic subtitle editor.
            $instruction
            Keep the exact same number of cues and matching index values.
            Input cues JSON:
            $inputArray
        """.trimIndent()

        val jsonText = streamJsonWithFallback(primaryBatchModel, fallbackBatchModel, prompt)
        if (jsonText.isBlank()) throw IllegalStateException("AI bo'sh javob qaytardi.")
        val json = JSONObject(jsonText)
        val resultArray = json.getJSONArray("cues")
        val byIndex = mutableMapOf<Int, Pair<String, String>>()
        for (i in 0 until resultArray.length()) {
            val obj = resultArray.getJSONObject(i)
            val idx = obj.getInt("index")
            byIndex[idx] = obj.getString("uz").trim() to obj.getString("ar").trim()
        }

        return cues.mapIndexed { idx, cue ->
            val updated = byIndex[idx]
            if (updated != null) {
                cue.copy(
                    uzText = updated.first.ifEmpty { cue.uzText },
                    arText = updated.second.ifEmpty { cue.arText },
                )
            } else {
                cue
            }
        }
    }

    suspend fun generateDraftCues(
        videoTitle: String,
        topicOrTranscript: String,
        desiredCueCount: Int,
    ): List<GeneratedCueDraft> {
        val safeCount = desiredCueCount.coerceIn(2, 12)
        val contextText = topicOrTranscript.trim().ifEmpty { videoTitle }
        val prompt = """
            You are a bilingual Uzbek-Arabic subtitle creator.
            Create $safeCount timed subtitle cues for a video titled "$videoTitle".
            If the user provided a transcript below, split and translate it faithfully into Uzbek (Latin script) and Modern Standard Arabic.
            If the user provided a topic or short description, write realistic, useful educational/conversational subtitle lines matching that topic.
            Source text:
            $contextText

            Rules:
            - Timestamps must be sequential, starting at 0 seconds, with each cue lasting 6 to 14 seconds.
            - Keep each subtitle concise and readable on mobile screens.
            - Always fill both "uz" (Latin Uzbek) and "ar" (Modern Standard Arabic).
        """.trimIndent()

        val jsonText = streamJsonWithFallback(primaryDraftModel, fallbackDraftModel, prompt)
        if (jsonText.isBlank()) throw IllegalStateException("AI bo'sh javob qaytardi.")
        val json = JSONObject(jsonText)
        val arr = json.getJSONArray("cues")
        val drafts = mutableListOf<GeneratedCueDraft>()
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val start = item.optInt("startSeconds", i * 10).coerceAtLeast(0)
            val rawEnd = item.optInt("endSeconds", start + 8)
            val end = if (rawEnd > start) rawEnd else start + 6
            drafts.add(
                GeneratedCueDraft(
                    startSeconds = start,
                    endSeconds = end,
                    uzText = item.getString("uz").trim(),
                    arText = item.getString("ar").trim(),
                )
            )
        }
        return drafts
    }
}
