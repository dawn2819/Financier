package com.financier.app.data.remote

import androidx.annotation.VisibleForTesting
import com.financier.app.common.Constants
import okhttp3.ConnectionSpec
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.IOException
import java.util.concurrent.TimeUnit

object RetrofitClient {

    private val queryKeyRegex = Regex("([?&]key=)[^&\\s]+", RegexOption.IGNORE_CASE)
    private val rawGeminiKeyRegex = Regex("AIzaSy[A-Za-z0-9_-]{10,}")

    @Volatile
    private var overrideTestService: GeminiApiService? = null

    @VisibleForTesting
    internal fun setTestService(service: GeminiApiService?) {
        overrideTestService = service
    }

    internal fun sanitizeLogLine(message: String): String {
        val redactedQuery = queryKeyRegex.replace(message, "$1REDACTED")
        return rawGeminiKeyRegex.replace(redactedQuery, "AIzaSy***REDACTED***")
    }

    private val httpsAndHostGuardInterceptor = Interceptor { chain ->
        val req = chain.request()
        val url = req.url
        if (!url.isHttps) {
            throw IOException("Refusing insecure non-HTTPS Gemini API request.")
        }
        if (!url.host.equals(Constants.GEMINI_HOST, ignoreCase = true)) {
            throw IOException("Refusing Gemini API request to unexpected host.")
        }
        if (url.queryParameter("key") != null) {
            throw IOException("Refusing Gemini API key inside URL query parameter.")
        }
        chain.proceed(req)
    }

    private val okHttpClient: OkHttpClient by lazy {
        // Strict TLS 1.2+ with platform trust manager & default hostname verification.
        // Intentionally attaches NO HTTP header/body logger in debug or release.
        OkHttpClient.Builder()
            .connectionSpecs(listOf(ConnectionSpec.RESTRICTED_TLS, ConnectionSpec.MODERN_TLS))
            .addInterceptor(httpsAndHostGuardInterceptor)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val defaultGeminiService: GeminiApiService by lazy {
        require(Constants.GEMINI_BASE_URL.startsWith("https://")) {
            "GEMINI_BASE_URL must use HTTPS."
        }
        Retrofit.Builder()
            .baseUrl(Constants.GEMINI_BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(GeminiApiService::class.java)
    }

    val geminiService: GeminiApiService
        get() = overrideTestService ?: defaultGeminiService
}
