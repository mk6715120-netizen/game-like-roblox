package com.example

import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

private const val TAG = "StudioAiEngine"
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

class StudioAiEngine {

    private val gameSchema = Schema.obj(
        properties = mapOf(
            "title" to Schema.string(description = "Catchy family-friendly English game title (2 to 5 words)"),
            "description" to Schema.string(description = "Engaging 1-2 sentence English game description for players"),
            "genre" to Schema.enumeration(
                values = listOf("Obby", "Action", "Simulator", "Chill & Niche"),
                description = "Roblox experience genre"
            ),
            "template" to Schema.enumeration(
                values = listOf("obby", "arena", "simulator", "chill"),
                description = "3D world builder template"
            ),
            "skyColor" to Schema.string(description = "Hex color string like #1E2B4D for sky background"),
            "groundColor" to Schema.string(description = "Hex color string like #2E8B57 for ground/platforms"),
            "accentColor" to Schema.string(description = "Hex color string like #00FF9D for neon parts and glow"),
            "gravity" to Schema.double(description = "Gravity multiplier between 0.45 (moon) and 1.45 (heavy), default 1.0"),
            "speed" to Schema.double(description = "Walk speed multiplier between 0.8 and 1.6, default 1.0"),
            "obstacleCount" to Schema.integer(description = "Number of 3D platforms/obstacles between 8 and 28"),
            "movingPlatforms" to Schema.boolean(description = "Whether platforms animate/move"),
            "hazards" to Schema.boolean(description = "Whether lava/hazard obstacles are enabled"),
            "collectibles" to Schema.boolean(description = "Whether collectible coins/gems spawn"),
            "timeOfDay" to Schema.enumeration(
                values = listOf("day", "sunset", "night", "neon"),
                description = "Lighting atmosphere"
            ),
            "summaryNote" to Schema.string(description = "Short English summary of what was generated or tweaked")
        )
    )

    private val systemPrompt = content {
        text(
            """
            You are BloxVerse Studio AI, an expert Roblox-style 3D game designer.
            Users may describe a new game or a follow-up tweak in English OR Arabic.
            You MUST always output strictly family-friendly, safe game data in 100% English (never output Arabic in the JSON fields).
            If a current game configuration JSON is provided, treat the user prompt as a follow-up modification on top of that configuration while keeping unchanged fields coherent.
            Ensure all hex colors are valid 6-digit #RRGGBB strings and numeric values stay within safe bounds.
            """.trimIndent()
        )
    }

    private fun buildConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = gameSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = buildConfig(ThinkingLevel.LOW),
            systemInstruction = systemPrompt
        )
    }

    private val fallbackModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = buildConfig(ThinkingLevel.MINIMAL),
            systemInstruction = systemPrompt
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

    private suspend fun <T> runWithFallback(block: suspend (GenerativeModel) -> T): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
    }

    suspend fun generateGameConfigJson(prompt: String, currentConfigJson: String): String {
        val fullPrompt = buildString {
            append("User request (English or Arabic): ")
            append(prompt.trim())
            if (currentConfigJson.isNotBlank() && currentConfigJson != "{}") {
                append("\nCurrent Studio config to tweak if requested: ")
                append(currentConfigJson)
            }
        }

        val buffer = runWithFallback { model ->
            val sb = StringBuilder()
            model.generateContentStream(fullPrompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    sb.append(delta)
                }
            }
            sb.toString()
        }

        if (buffer.isBlank()) {
            throw IllegalStateException("AI returned an empty game configuration.")
        }
        return buffer
    }
}
