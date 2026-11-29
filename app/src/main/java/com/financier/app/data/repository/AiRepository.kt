package com.financier.app.data.repository

import android.content.Context
import com.financier.app.common.AuthVault
import com.financier.app.common.Constants
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.SecurityUtils
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.AiActionDraftEntity
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.remote.GeminiApiService
import com.financier.app.data.remote.GeminiContent
import com.financier.app.data.remote.GeminiPart
import com.financier.app.data.remote.GeminiRequest
import com.financier.app.data.remote.GeminiSystemInstruction
import com.financier.app.data.remote.RetrofitClient
import java.io.IOException
import java.text.Normalizer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import javax.net.ssl.SSLException

data class AiChatOutcome(
    val replyText: String,
    val pendingDraft: AiActionDraftEntity? = null,
    val suggestedSwitchToLocal: Boolean = false,
    val httpErrorCode: Int? = null,
    val blockedInput: Boolean = false
)

sealed class ModelDiscoveryResult {
    data class Success(val models: List<String>, val selectedModel: String) : ModelDiscoveryResult()
    data class HttpError(val code: Int) : ModelDiscoveryResult()
    object TlsError : ModelDiscoveryResult()
    data class Failed(val reason: String) : ModelDiscoveryResult()
}

class AiRepository {

    private val apiService: GeminiApiService
        get() = RetrofitClient.geminiService

    private val chatHistory = mutableListOf<GeminiContent>()
    private var activeUserId: Long = -1L
    private var activeSessionToken: String = ""

    private data class CachedModels(val keyDigest: String, val models: List<String>, val fetchedAtMs: Long)
    private val cachedModelsByProfile = ConcurrentHashMap<Long, CachedModels>()

    fun getChatHistory(): List<GeminiContent> = chatHistory.toList()

    fun syncSession(userId: Long, sessionToken: String) {
        if (userId <= 0L || sessionToken.isBlank()) {
            clearHistory()
            return
        }
        if (userId != activeUserId || sessionToken != activeSessionToken) {
            chatHistory.clear()
            activeUserId = userId
            activeSessionToken = sessionToken
        }
    }

    fun clearHistory() {
        chatHistory.clear()
        cachedModelsByProfile.clear()
        activeUserId = -1L
        activeSessionToken = ""
    }

    suspend fun discoverAvailableModels(
        context: Context,
        userId: Long = SessionManager.getUserId(context)
    ): ModelDiscoveryResult {
        if (!SessionManager.isSessionUnlocked(context) || SessionManager.getUserId(context) != userId) {
            return ModelDiscoveryResult.Failed("Session locked")
        }
        val apiKey = SessionManager.getEffectiveGeminiApiKey(context)
        if (apiKey.isBlank()) {
            return ModelDiscoveryResult.Failed("Missing Gemini API key")
        }

        return try {
            val response = apiService.listModels(apiKey = apiKey)
            if (!response.isSuccessful) {
                val code = response.code()
                if (code == 429) {
                    AiRateLimiter.recordHttp429Cooldown(context, userId, response.headers()["Retry-After"])
                }
                return ModelDiscoveryResult.HttpError(code)
            }

            val rawModels = response.body()?.models.orEmpty()
                .filter { it.supportsGenerateContent() }
                .map { it.shortModelId() }
                .filter { Constants.ALLOWED_GEMINI_MODEL_REGEX.matches(it) }
                .distinct()

            if (rawModels.isEmpty()) {
                return ModelDiscoveryResult.Failed("No generateContent models returned")
            }

            val ordered = buildList {
                Constants.PREFERRED_GEMINI_MODELS.forEach { preferred ->
                    if (preferred in rawModels) add(preferred)
                }
                rawModels.forEach { id ->
                    if (id !in this) add(id)
                }
            }

            val keyDigest = SecurityUtils.sha256Hex(apiKey)
            cachedModelsByProfile[userId] = CachedModels(keyDigest, ordered, System.currentTimeMillis())

            val existingChoice = AuthVault.getSelectedAiModel(context, userId)
            val chosen = if (existingChoice in ordered) existingChoice else ordered.first()
            AuthVault.saveSelectedAiModel(context, userId, chosen)
            ModelDiscoveryResult.Success(ordered, chosen)
        } catch (_: SSLException) {
            ModelDiscoveryResult.TlsError
        } catch (e: IOException) {
            ModelDiscoveryResult.Failed(e.message ?: "Network error")
        }
    }

    suspend fun sendMessage(
        context: Context,
        db: AppDatabase,
        userMessage: String,
        totalBalance: Double,
        monthlyIncome: Double,
        monthlyExpense: Double,
        currency: String,
        topCategories: String = "",
        unpaidBillsCount: Int = 0,
        unpaidBillsTotal: Double = 0.0,
        categories: List<CategoryEntity> = emptyList(),
        budgetSnapshots: List<String> = emptyList()
    ): Result<AiChatOutcome> {
        if (!SessionManager.isSessionUnlocked(context)) {
            clearHistory()
            return Result.failure(IllegalStateException("Session is locked"))
        }
        val expectedUserId = SessionManager.getUserId(context)
        val expectedToken = SessionManager.getSessionToken(context)
        syncSession(expectedUserId, expectedToken)
        if (expectedUserId <= 0L || expectedToken.isBlank()) {
            return Result.failure(IllegalStateException("No active unlocked session"))
        }

        fun isSameUnlockedSession(): Boolean =
            SessionManager.isSessionUnlocked(context) &&
                SessionManager.getUserId(context) == expectedUserId &&
                SessionManager.getSessionToken(context) == expectedToken

        val inputCheck = AiGuardrails.validateUserInput(userMessage)
        if (inputCheck is AiGuardrails.InputValidation.Blocked) {
            val blockMsg = when (inputCheck.reasonCode) {
                "SENSITIVE_SECRET_IN_INPUT" ->
                    "🛡️ Đã chặn gửi nội dung chứa khóa bí mật, số thẻ hoặc thông tin nhạy cảm."
                "PROMPT_INJECTION_BLOCKED" ->
                    "🛡️ Yêu cầu chứa chỉ dẫn ngoài phạm vi an toàn hoặc cố gắng ghi đè quy tắc hệ thống."
                else -> "Vui lòng nhập nội dung hợp lệ."
            }
            return Result.success(AiChatOutcome(replyText = blockMsg, blockedInput = true))
        }
        val cleanPrompt = (inputCheck as AiGuardrails.InputValidation.Allowed).cleanPrompt

        // Cloud flag is strictly decoupled from key presence: Local mode sends 0 Gemini requests even with a key stored.
        val isCloudRequested = AuthVault.isAiCloudModeEnabled(context, expectedUserId)
        val hasCloudConsent = AuthVault.hasAcceptedAiCloudConsent(context, expectedUserId)
        val apiKey = SessionManager.getEffectiveGeminiApiKey(context)
        val shouldCallCloud = isCloudRequested && hasCloudConsent && apiKey.isNotBlank()

        val requestTag = UUID.randomUUID().toString()
        when (val acquire = AiRateLimiter.tryAcquire(context, expectedUserId, requestTag, isCloudRequest = shouldCallCloud)) {
            AiRateLimiter.AcquireResult.AlreadyInFlight -> {
                return Result.success(
                    AiChatOutcome(
                        replyText = "⏳ Yêu cầu trước đó vẫn đang được xử lý. Vui lòng đợi hoàn tất trước khi gửi tiếp."
                    )
                )
            }
            is AiRateLimiter.AcquireResult.RateLimited -> {
                return Result.success(
                    AiChatOutcome(
                        replyText = "⏱️ Bạn đang thao tác quá nhanh hoặc đang trong thời gian chờ giới hạn. Thử lại sau ${acquire.waitSeconds} giây.",
                        suggestedSwitchToLocal = true,
                        httpErrorCode = 429
                    )
                )
            }
            is AiRateLimiter.AcquireResult.Acquired -> Unit
        }

        try {
            if (shouldCallCloud) {
                val modelResult = resolveCloudModel(context, expectedUserId, apiKey)
                val chosenModel = when (modelResult) {
                    is ModelDiscoveryResult.Success -> modelResult.selectedModel
                    is ModelDiscoveryResult.HttpError -> {
                        if (!isSameUnlockedSession()) {
                            clearHistory()
                            return Result.failure(IllegalStateException("Session changed during request"))
                        }
                        return Result.success(handleCloudHttpError(modelResult.code, retryAfterSec = null))
                    }
                    ModelDiscoveryResult.TlsError -> {
                        if (!isSameUnlockedSession()) {
                            clearHistory()
                            return Result.failure(IllegalStateException("Session changed during request"))
                        }
                        return Result.success(
                            AiChatOutcome(
                                replyText = "🔒 Lỗi xác thực chứng thư HTTPS/TLS khi kết nối Google Gemini. Đã dừng gửi yêu cầu Cloud để bảo vệ phiên.",
                                suggestedSwitchToLocal = true
                            )
                        )
                    }
                    is ModelDiscoveryResult.Failed -> {
                        if (!isSameUnlockedSession()) {
                            clearHistory()
                            return Result.failure(IllegalStateException("Session changed during request"))
                        }
                        val localFallback = generateLocalResponse(
                            userMessage = cleanPrompt,
                            balance = totalBalance,
                            income = monthlyIncome,
                            expense = monthlyExpense,
                            currency = currency,
                            topCategories = topCategories,
                            unpaidBillsCount = unpaidBillsCount,
                            unpaidBillsTotal = unpaidBillsTotal
                        )
                        return Result.success(
                            AiChatOutcome(
                                replyText = "🌐 Không kiểm tra được danh sách model Gemini khả dụng (${modelResult.reason}). Phản hồi từ Trợ lý On-Device:\n\n$localFallback",
                                suggestedSwitchToLocal = true
                            )
                        )
                    }
                }

                val shareSummary = AuthVault.isAiShareAggregatedSummary(context, expectedUserId)
                val summary = if (shareSummary) {
                    AiGuardrails.SafeCloudSummary(
                        balance = totalBalance,
                        monthlyIncome = monthlyIncome,
                        monthlyExpense = monthlyExpense,
                        currency = currency,
                        topCategoryShares = topCategories,
                        unpaidBillsCount = unpaidBillsCount,
                        unpaidBillsTotal = unpaidBillsTotal,
                        activeCategoryNames = categories.filter { !it.isArchived && !it.code.equals("transfer", true) }
                            .map { it.name },
                        budgetSnapshots = budgetSnapshots
                    )
                } else null

                val systemPrompt = AiGuardrails.buildMinimizedSystemInstruction(summary)
                val wrappedUserContent = GeminiContent(
                    role = "user",
                    parts = listOf(GeminiPart(AiGuardrails.wrapUntrustedUserData(cleanPrompt)))
                )
                val request = GeminiRequest(
                    contents = (chatHistory + wrappedUserContent).takeLast(maxHistoryMessages),
                    systemInstruction = GeminiSystemInstruction(parts = listOf(GeminiPart(systemPrompt)))
                )

                val response = try {
                    apiService.generateContent(
                        modelId = chosenModel,
                        apiKey = apiKey,
                        request = request
                    )
                } catch (_: SSLException) {
                    if (!isSameUnlockedSession()) {
                        clearHistory()
                        return Result.failure(IllegalStateException("Session changed during request"))
                    }
                    return Result.success(
                        AiChatOutcome(
                            replyText = "🔒 Phát hiện lỗi TLS/SSL khi giao tiếp Google Gemini. Đã dừng yêu cầu Cloud.",
                            suggestedSwitchToLocal = true
                        )
                    )
                } catch (_: IOException) {
                    if (!isSameUnlockedSession()) {
                        clearHistory()
                        return Result.failure(IllegalStateException("Session changed during request"))
                    }
                    val localAnswer = generateLocalResponse(
                        userMessage = cleanPrompt,
                        balance = totalBalance,
                        income = monthlyIncome,
                        expense = monthlyExpense,
                        currency = currency,
                        topCategories = topCategories,
                        unpaidBillsCount = unpaidBillsCount,
                        unpaidBillsTotal = unpaidBillsTotal
                    )
                    return Result.success(
                        AiChatOutcome(
                            replyText = "🌐 Hết thời gian chờ hoặc lỗi mạng tới Google Gemini. Trợ lý On-Device phản hồi:\n\n$localAnswer",
                            suggestedSwitchToLocal = true
                        )
                    )
                }

                // Discard late response immediately if profile locked / switched / logged out mid-flight.
                if (!isSameUnlockedSession()) {
                    clearHistory()
                    return Result.failure(IllegalStateException("Session changed during request"))
                }

                if (response.isSuccessful) {
                    AiRateLimiter.recordCloudSuccess(context, expectedUserId)
                    val aiRawText = response.body()?.candidates?.firstOrNull()
                        ?.content?.parts?.firstOrNull()?.text.orEmpty()

                    return when (val outCheck = AiGuardrails.validateAndParseModelOutput(aiRawText)) {
                        is AiGuardrails.OutputValidation.Blocked -> {
                            AiChatOutcome(
                                replyText = "🛡️ Phản hồi từ AI chứa mẫu không an toàn hoặc bí mật nên đã bị bộ lọc chặn hiển thị.",
                                blockedInput = true
                            ).let { Result.success(it) }
                        }
                        is AiGuardrails.OutputValidation.Safe -> {
                            val draft = outCheck.proposal?.let { prop ->
                                AiActionManager.createNormalizedDraft(
                                    context = context,
                                    db = db,
                                    userId = expectedUserId,
                                    sessionToken = expectedToken,
                                    proposal = prop
                                )
                            }
                            val finalText = if (outCheck.unauthorizedActionRejected) {
                                "${outCheck.replyText}\n\n🛡️ Đã loại bỏ thao tác vượt quyền (chỉ hỗ trợ đề xuất thêm giao dịch tay hoặc điều chỉnh ngân sách)."
                            } else {
                                outCheck.replyText
                            }
                            appendExchange(cleanPrompt, finalText)
                            Result.success(AiChatOutcome(replyText = finalText, pendingDraft = draft))
                        }
                    }
                }

                val code = response.code()
                val retryAfterSec = if (code == 429) {
                    AiRateLimiter.recordHttp429Cooldown(context, expectedUserId, response.headers()["Retry-After"])
                } else null
                if (code == 404) {
                    cachedModelsByProfile.remove(expectedUserId)
                    AuthVault.saveSelectedAiModel(context, expectedUserId, null)
                }
                return Result.success(handleCloudHttpError(code, retryAfterSec))
            }

            // Local On-Device path (0 requests sent to cloud)
            if (!isSameUnlockedSession()) {
                clearHistory()
                return Result.failure(IllegalStateException("Session changed"))
            }

            val localProposal = AiActionManager.tryExtractLocalProposal(cleanPrompt, categories)
            val draft = if (localProposal != null) {
                AiActionManager.createNormalizedDraft(
                    context = context,
                    db = db,
                    userId = expectedUserId,
                    sessionToken = expectedToken,
                    proposal = localProposal
                )
            } else null

            val localResponse = if (draft != null) {
                if (draft.actionType == AiGuardrails.ACTION_ADJUST_BUDGET) {
                    "📝 Tôi đã tạo bản nháp điều chỉnh ngân sách **${draft.categoryName}** (${draft.budgetMonth}/${draft.budgetYear}) sang **${CurrencyFormatter.format(draft.amount, draft.currency)}**.\nVui lòng xem và nhấn **Xác nhận** hoặc **Hủy** trên hộp thoại xác nhận."
                } else {
                    "📝 Tôi đã tạo bản nháp ghi giao dịch **${draft.categoryName}** số tiền **${CurrencyFormatter.format(draft.amount, draft.currency)}**.\nVui lòng xem và nhấn **Xác nhận** hoặc **Hủy** trên hộp thoại xác nhận."
                }
            } else {
                generateLocalResponse(
                    userMessage = cleanPrompt,
                    balance = totalBalance,
                    income = monthlyIncome,
                    expense = monthlyExpense,
                    currency = currency,
                    topCategories = topCategories,
                    unpaidBillsCount = unpaidBillsCount,
                    unpaidBillsTotal = unpaidBillsTotal
                )
            }

            appendExchange(cleanPrompt, localResponse)
            return Result.success(AiChatOutcome(replyText = localResponse, pendingDraft = draft))
        } finally {
            AiRateLimiter.release(expectedUserId, requestTag)
        }
    }

    private suspend fun resolveCloudModel(
        context: Context,
        userId: Long,
        apiKey: String
    ): ModelDiscoveryResult {
        val selected = AuthVault.getSelectedAiModel(context, userId)
        val cached = cachedModelsByProfile[userId]
        val keyDigest = SecurityUtils.sha256Hex(apiKey)
        if (selected.isNotBlank() &&
            Constants.ALLOWED_GEMINI_MODEL_REGEX.matches(selected) &&
            cached != null &&
            cached.keyDigest == keyDigest &&
            selected in cached.models
        ) {
            return ModelDiscoveryResult.Success(cached.models, selected)
        }
        return discoverAvailableModels(context, userId)
    }

    private fun handleCloudHttpError(code: Int, retryAfterSec: Long?): AiChatOutcome {
        val message = when (code) {
            401, 403 ->
                "🔑 Gemini API Key không hợp lệ hoặc không có quyền truy cập (HTTP $code). Hãy cập nhật khóa mới hoặc chuyển sang Trợ lý On-Device."
            404 ->
                "⚠️ Model Gemini đang chọn không khả dụng trên tài khoản này (HTTP 404). Hãy bấm ⚙️/🔑 để tải lại danh sách model khả dụng hoặc chuyển sang On-Device."
            429 -> {
                val waitMsg = if (retryAfterSec != null) " Thử lại sau ${retryAfterSec}s." else ""
                "⏳ Đã vượt hạn ngạch gọi Google Gemini API (HTTP 429).$waitMsg Bạn có thể chuyển sang On-Device bất kỳ lúc nào."
            }
            else ->
                "⚠️ Google Gemini phản hồi mã lỗi HTTP $code. Vui lòng thử lại sau hoặc chuyển sang On-Device."
        }
        return AiChatOutcome(
            replyText = message,
            pendingDraft = null,
            suggestedSwitchToLocal = true,
            httpErrorCode = code
        )
    }

    private fun appendExchange(userMessage: String, assistantMessage: String) {
        chatHistory.add(GeminiContent("user", listOf(GeminiPart(AiGuardrails.wrapUntrustedUserData(userMessage)))))
        chatHistory.add(GeminiContent("model", listOf(GeminiPart(assistantMessage))))
        if (chatHistory.size > maxHistoryMessages) {
            chatHistory.subList(0, chatHistory.size - maxHistoryMessages).clear()
        }
    }

    private val maxHistoryMessages = 40

    private fun normalizeText(text: String): String {
        val temp = Normalizer.normalize(text, Normalizer.Form.NFD)
        val pattern = Pattern.compile("\\p{InCombiningDiacriticalMarks}+")
        return pattern.matcher(temp).replaceAll("")
            .lowercase()
            .replace("đ", "d")
            .trim()
    }

    private fun generateLocalResponse(
        userMessage: String,
        balance: Double,
        income: Double,
        expense: Double,
        currency: String,
        topCategories: String,
        unpaidBillsCount: Int,
        unpaidBillsTotal: Double
    ): String {
        val norm = normalizeText(userMessage)

        return when {
            norm.contains("xin chao") || norm.contains("chao") || norm.contains("hello") ||
            norm.contains("hi") || norm.contains("alo") || norm.contains("ban la ai") ||
            norm.contains("who are you") || norm.contains("tro ly") -> {
                "👋 **Xin chào! Tôi là Trợ lý tài chính Financier AI** 🤖\n\n" +
                "Tôi có thể hỗ trợ bạn mọi lúc mọi nơi:\n" +
                "• 📊 Phân tích thu chi & dòng tiền tháng này\n" +
                "• 💡 Lập kế hoạch tiết kiệm theo quy tắc 50/30/20\n" +
                "• 📄 Quản lý & nhắc nhở thanh toán hóa đơn\n" +
                "• 📝 Đề xuất ghi giao dịch tay hoặc điều chỉnh ngân sách (luôn cần bạn Xác nhận)\n" +
                "• 🏧 Tìm kiếm cây ATM & phòng giao dịch ngân hàng gần nhất\n\n" +
                "Bạn muốn tìm hiểu hoặc cần tư vấn điều gì hôm nay?"
            }

            norm.contains("so du") || norm.contains("tai khoan") || norm.contains("tien hien co") ||
            norm.contains("balance") || norm.contains("tai san") || norm.contains("con bao nhieu") ||
            norm.contains("tong tien") -> {
                val balanceFormatted = CurrencyFormatter.format(balance, currency)
                val statusText = if (income > expense) {
                    val surplus = CurrencyFormatter.format(income - expense, currency)
                    "📈 Dòng tiền tháng này đang dương (+$surplus). Bạn đang kiểm soát tài chính rất tốt!"
                } else if (income > 0.0 && expense > income) {
                    val deficit = CurrencyFormatter.format(expense - income, currency)
                    "⚠️ Chi tiêu tháng này đang vượt thu nhập (-$deficit). Hãy cân đối lại các khoản chi không cấp thiết."
                } else {
                    "💡 Duy trì ghi nhận các khoản thu chi thường xuyên để tôi phân tích dòng tiền chính xác hơn."
                }
                "💰 **Số dư tài khoản hiện tại**: $balanceFormatted\n\n$statusText"
            }

            norm.contains("chi tieu") || norm.contains("da tieu") || norm.contains("tieu dung") ||
            norm.contains("expense") || norm.contains("spending") || norm.contains("mua sam") ||
            norm.contains("thong ke chi") || norm.contains("phan tich chi tieu") || norm.contains("outcome") -> {
                val expenseStr = CurrencyFormatter.format(expense, currency)
                val catText = if (topCategories.isNotBlank()) "\n• Nhóm chi nhiều nhất: $topCategories" else ""
                val ratioText = if (income > 0.0) {
                    val ratio = (expense / income * 100).toInt()
                    val eval = if (ratio > 70) "⚠️ Cảnh báo: Tỷ lệ chi tiêu cao ($ratio%), nên rà soát lại nhu cầu cá nhân."
                               else "✅ An toàn: Tỷ lệ chi tiêu chiếm $ratio% thu nhập, được duy trì rất ổn định."
                    "\n• Tỷ lệ chi tiêu / thu nhập: $ratio%\n$eval"
                } else ""

                "📊 **Báo cáo Chi tiêu tháng này**:\n" +
                "• Tổng số tiền đã chi: $expenseStr$catText$ratioText\n\n" +
                "💡 Mẹo: Bạn có thể cài đặt hạn mức theo danh mục tại mục **Ngân sách** để nhận cảnh báo khi chạm 80% và 100% ngân sách."
            }

            norm.contains("thu nhap") || norm.contains("tien luong") || norm.contains("luong") ||
            norm.contains("income") || norm.contains("tien vao") || norm.contains("dong tien") ||
            norm.contains("kiem tien") -> {
                val incomeStr = CurrencyFormatter.format(income, currency)
                val expenseStr = CurrencyFormatter.format(expense, currency)
                val netStr = CurrencyFormatter.format(income - expense, currency)

                "💵 **Báo cáo Thu nhập & Dòng tiền tháng này**:\n" +
                "• Tổng thu nhập: $incomeStr\n" +
                "• Tổng chi tiêu: $expenseStr\n" +
                "• Thặng dư tích lũy: $netStr\n\n" +
                "💡 Lời khuyên: Hãy thiết lập nguyên tắc 'Tự trả cho mình trước' — trích ngay 15-20% thu nhập sang tài khoản tiết kiệm ngay khi nhận lương."
            }

            norm.contains("tiet kiem") || norm.contains("saving") || norm.contains("danh dum") ||
            norm.contains("50/30/20") || norm.contains("dat muc tieu tiet kiem") || norm.contains("tich luy") -> {
                val targetIncome = if (income > 0) income else 15000000.0
                val need = CurrencyFormatter.format(targetIncome * 0.5, currency)
                val want = CurrencyFormatter.format(targetIncome * 0.3, currency)
                val save = CurrencyFormatter.format(targetIncome * 0.2, currency)
                val emergencyFund = CurrencyFormatter.format(if (expense > 0) expense * 3 else 15000000.0, currency)

                "💡 **Kế hoạch Tiết kiệm thông minh theo Quy tắc 50/30/20**:\n" +
                (if (income > 0) "Phân bổ lý tưởng theo mức thu nhập ${CurrencyFormatter.format(income, currency)} của bạn:\n"
                 else "Khung phân bổ ngân sách chuẩn được khuyến nghị:\n") +
                "1. 🏠 **50% Nhu cầu thiết yếu ($need)**: Tiền thuê nhà, ăn uống, điện nước, xăng xe.\n" +
                "2. ☕ **30% Linh hoạt cá nhân ($want)**: Mua sắm, giải trí, cà phê, du lịch.\n" +
                "3. 📈 **20% Tích lũy & Đầu tư ($save)**: Quỹ khẩn cấp, sổ tiết kiệm, quỹ mở/ETF.\n\n" +
                "🛡️ **Quỹ dự phòng khẩn cấp**: Bạn nên có sẵn ít nhất $emergencyFund (tương đương 3 tháng chi tiêu) gửi tiết kiệm linh hoạt để sẵn sàng đối phó rủi ro phát sinh."
            }

            norm.contains("hoa don") || norm.contains("bill") || norm.contains("tien dien") ||
            norm.contains("tien nuoc") || norm.contains("tien mang") || norm.contains("internet") ||
            norm.contains("evn") || norm.contains("thanh toan hoa don") || norm.contains("xem hoa don") -> {
                val billNotice = if (unpaidBillsCount > 0) {
                    val billsTotalStr = CurrencyFormatter.format(unpaidBillsTotal, currency)
                    "⚠️ Bạn đang có **$unpaidBillsCount** hóa đơn chưa thanh toán với tổng số tiền **$billsTotalStr**.\n" +
                    "👉 Hãy vào mục **Dịch vụ -> Hóa đơn sinh hoạt** để tra cứu mã hóa đơn và thanh toán ngay."
                } else {
                    "✅ Hiện tại bạn không có hóa đơn sinh hoạt nào bị quá hạn hoặc đang chờ thanh toán."
                }

                "📄 **Thông tin Hóa đơn & Sinh hoạt**:\n" +
                "$billNotice\n\n" +
                "💡 Mẹo tài chính: Các nhà cung cấp điện nước EVN thường phát hành hóa đơn vào ngày 10-15 hàng tháng."
            }

            norm.contains("dau tu") || norm.contains("chung khoan") || norm.contains("co phieu") ||
            norm.contains("vang") || norm.contains("bat dong san") || norm.contains("quy etf") ||
            norm.contains("invest") || norm.contains("lai kep") || norm.contains("sinh loi") ||
            norm.contains("72") -> {
                "📈 **Chiến lược Đầu tư & Tăng trưởng tài sản an toàn**:\n" +
                "1. 🏦 **Tiết kiệm gửi góp kỳ hạn**: Dành cho tiền gửi ngắn hạn hoặc quỹ khẩn cấp.\n" +
                "2. 📊 **Quỹ ETF chỉ số**: Đầu tư đều đặn hàng tháng (DCA) từ 10-20% thu nhập.\n" +
                "3. 🪙 **Vàng**: Nắm giữ 10-15% danh mục như một kênh phòng vệ lạm phát.\n" +
                "4. ⏱️ **Quy tắc 72**: Lấy 72 chia cho tỷ suất sinh lời (%) ra số năm nhân đôi vốn."
            }

            norm.contains("vay") || norm.contains("no") || norm.contains("credit") ||
            norm.contains("the tin dung") || norm.contains("tra gop") || norm.contains("dti") ||
            norm.contains("khoan vay") || norm.contains("paylater") || norm.contains("lai suat vay") -> {
                "💳 **Nguyên tắc Quản lý Vay & Thẻ tín dụng**:\n" +
                "• 📌 **Hạn mức DTI an toàn**: Tổng số tiền phải trả nợ mỗi tháng không nên vượt quá 35-40% thu nhập ròng.\n" +
                "• ⚡ **Luôn thanh toán đúng hạn**: Tránh phí trả chậm và lãi thẻ cao."
            }

            norm.contains("chuyen tien") || norm.contains("transfer") || norm.contains("vietqr") ||
            norm.contains("gui tien") || norm.contains("nhan tien") ||
            norm.contains("ma qr") || norm.contains("p2p") -> {
                "💸 **Chuyển tiền & Tạo mã VietQR trong Financier**:\n" +
                "• **Chuyển tiền nội bộ**: Chuyển tiền trong mục **Dịch vụ -> Chuyển tiền P2P**.\n" +
                "• **Tạo mã VietQR nhận tiền**: Vào mục **Dịch vụ -> Nhận tiền & VietQR**."
            }

            norm.contains("atm") || norm.contains("ngan hang") || norm.contains("rut tien") ||
            norm.contains("chi nhanh") || norm.contains("bank") || norm.contains("cay atm") ||
            norm.contains("tim atm") || norm.contains("dia diem") -> {
                "🏦 **Tìm kiếm Cây ATM & Chi nhánh Ngân hàng gần nhất**:\n" +
                "👉 Hãy mở mục **Dịch vụ -> Điểm dịch vụ & ATM** để tìm ATM/chi nhánh thực tế gần bạn."
            }

            norm.contains("ket noi") || norm.contains("api key") || norm.contains("gemini") ||
            norm.contains("offline") || norm.contains("cai dat ai") -> {
                "⚙️ **Trạng thái Trợ lý Financier AI**:\n" +
                "• Chế độ mặc định là **On-Device** (tất cả phân tích thực hiện cục bộ, gửi 0 yêu cầu ra ngoài).\n" +
                "• Nếu muốn dùng **Google Gemini Cloud**, hãy bấm biểu tượng 🔑 ở góc trên để cấu hình API Key cá nhân (BYOK), xem rõ phạm vi dữ liệu đồng ý gửi và chọn model khả dụng."
            }

            else -> {
                val balanceStr = CurrencyFormatter.format(balance, currency)
                val incomeStr = CurrencyFormatter.format(income, currency)
                val expenseStr = CurrencyFormatter.format(expense, currency)

                "🤖 **Trợ lý Tài chính Financier**:\n" +
                "Tôi đã ghi nhận câu hỏi của bạn. Dưới đây là tóm tắt dữ liệu tài chính hiện tại:\n" +
                "• 💰 Số dư: $balanceStr\n" +
                "• 📈 Thu nhập: $incomeStr | 📉 Chi tiêu: $expenseStr\n\n" +
                "💡 **Bạn có thể thử hỏi hoặc đề xuất**:\n" +
                "1. *'Phân tích chi tiêu tháng này'*\n" +
                "2. *'Lời khuyên tiết kiệm theo quy tắc 50/30/20'*\n" +
                "3. *'Thêm chi tiêu 50000 ăn uống cơm trưa'*\n" +
                "4. *'Giảm ngân sách ăn uống xuống 2000000'*"
            }
        }
    }
}
