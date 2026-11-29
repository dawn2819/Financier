package com.financier.app.data.news

import java.net.URI
import java.util.Locale

/**
 * Validates news article URLs and resolves trusted publisher names from allowlisted HTTPS hosts.
 */
object NewsUrlPolicy {

    private val ALLOWED_ROOT_HOSTS = setOf(
        "vnexpress.net",
        "dantri.com.vn"
    )

    fun isAllowedArticleUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val trimmed = rawUrl.trim()
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "https") return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        if (uri.port != -1 && uri.port != 443) return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (host.isEmpty()) return false
        return ALLOWED_ROOT_HOSTS.any { root -> host == root || host.endsWith(".$root") }
    }

    fun trustedSourceLabel(rawUrl: String?): String {
        val host = try {
            URI(rawUrl.orEmpty().trim()).host?.lowercase(Locale.ROOT).orEmpty()
        } catch (_: Exception) {
            ""
        }
        return when {
            host == "vnexpress.net" || host.endsWith(".vnexpress.net") -> "VnExpress"
            host == "dantri.com.vn" || host.endsWith(".dantri.com.vn") -> "Dân Trí"
            else -> "Tin tức tài chính"
        }
    }
}
