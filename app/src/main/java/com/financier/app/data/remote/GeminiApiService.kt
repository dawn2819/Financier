package com.financier.app.data.remote

import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path

interface GeminiApiService {

    @GET("v1beta/models")
    suspend fun listModels(
        @Header("x-goog-api-key") apiKey: String
    ): Response<GeminiModelsListResponse>

    @POST("v1beta/models/{modelId}:generateContent")
    suspend fun generateContent(
        @Path("modelId") modelId: String,
        @Header("x-goog-api-key") apiKey: String,
        @Body request: GeminiRequest
    ): Response<GeminiResponse>
}

// ===== Model Discovery Models =====
data class GeminiModelsListResponse(
    val models: List<GeminiModelInfo>?
)

data class GeminiModelInfo(
    val name: String,
    val displayName: String? = null,
    val supportedGenerationMethods: List<String>? = null
) {
    fun shortModelId(): String = name.removePrefix("models/").trim()

    fun supportsGenerateContent(): Boolean =
        supportedGenerationMethods?.any { it.equals("generateContent", ignoreCase = true) } == true
}

// ===== Request Models =====
data class GeminiRequest(
    val contents: List<GeminiContent>,
    val systemInstruction: GeminiSystemInstruction? = null,
    val generationConfig: GenerationConfig = GenerationConfig()
)

data class GeminiContent(
    val role: String, // "user" | "model"
    val parts: List<GeminiPart>
)

data class GeminiPart(
    val text: String
)

data class GeminiSystemInstruction(
    val parts: List<GeminiPart>
)

data class GenerationConfig(
    val maxOutputTokens: Int = 700,
    val temperature: Double = 0.4
)

// ===== Response Models =====
data class GeminiResponse(
    val candidates: List<GeminiCandidate>?,
    val error: GeminiError?
)

data class GeminiCandidate(
    val content: GeminiContent?
)

data class GeminiError(
    val code: Int,
    val message: String?
)
