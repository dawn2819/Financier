package com.financier.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.financier.app.common.AuthVault
import com.financier.app.common.CardAccountSanitizer
import com.financier.app.common.SecurityUtils
import com.financier.app.common.SessionManager
import com.financier.app.data.remote.RetrofitClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class P0SecurityPolicyTest {

    @Before
    fun setUpTestVault() {
        AuthVault.setTestProviders(
            prefsProvider = { ctx, prefName ->
                ctx.getSharedPreferences("test_p0_$prefName", Context.MODE_PRIVATE)
            },
            pinProtector = null
        )
    }

    @After
    fun tearDownTestVault() {
        AuthVault.setTestProviders(null, null)
    }

    @Test
    fun cardSanitizer_extractsAtMostLast4Digits() {
        assertEquals("4444", CardAccountSanitizer.extractLast4Digits("4111 2222 3333 4444"))
        assertEquals("9876", CardAccountSanitizer.extractLast4Digits("4111-****-****-9876"))
        assertEquals("1234", CardAccountSanitizer.extractLast4Digits("1234"))
        assertEquals("12", CardAccountSanitizer.extractLast4Digits("12"))
        assertNull(CardAccountSanitizer.extractLast4Digits(""))
        assertNull(CardAccountSanitizer.extractLast4Digits("   "))
        assertNull(CardAccountSanitizer.extractLast4Digits("abcd"))
        assertNull(CardAccountSanitizer.extractLast4Digits(null))
    }

    @Test
    fun cardSanitizer_validatesOptionalLast4Input() {
        assertTrue(CardAccountSanitizer.isValidOptionalLast4(""))
        assertTrue(CardAccountSanitizer.isValidOptionalLast4("4444"))
        assertFalse(CardAccountSanitizer.isValidOptionalLast4("444"))
        assertFalse(CardAccountSanitizer.isValidOptionalLast4("44444"))
        assertFalse(CardAccountSanitizer.isValidOptionalLast4("12a4"))
    }

    @Test
    fun securityUtils_matchesLegacyDemoHashAndRejectsRevokedCredentials() {
        val legacyHash = SecurityUtils.hashLegacySha256("dawn123")
        assertEquals(SecurityUtils.LEGACY_DEMO_DAWN_HASH, legacyHash)
        assertTrue(SecurityUtils.verifyPassword("dawn123", legacyHash))

        val revoked = "${SecurityUtils.REVOKED_CREDENTIAL_PREFIX}dawn"
        assertTrue(SecurityUtils.isRevokedCredential(revoked))
        assertFalse(SecurityUtils.verifyPassword("dawn123", revoked))
        assertFalse(SecurityUtils.verifyPassword("", ""))
    }

    @Test
    fun retrofitClient_redactsQueryApiKeyInLogLine() {
        val raw = "--> POST https://generativelanguage.googleapis.com/v1beta/models/gemini-1.5-flash:generateContent?key=AIzaSecret12345"
        val sanitized = RetrofitClient.sanitizeLogLine(raw)
        assertFalse(sanitized.contains("AIzaSecret12345"))
        assertTrue(sanitized.contains("?key=REDACTED"))
    }

    @Test
    fun sessionManager_enterpriseAdminNeverGrantsPrivilegeByUsernameAlone() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        SessionManager.clearSession(context)

        // Registering or logging in with username "dawn" and role "user" must never elevate privileges.
        SessionManager.saveSession(
            context = context,
            userId = 2L,
            username = "dawn",
            displayName = "Fake Dawn",
            role = "user",
            avatarColor = "#7046D2"
        )
        assertFalse(SessionManager.isEnterpriseAdmin(context))

        SessionManager.saveSession(
            context = context,
            userId = 1L,
            username = "dawn",
            displayName = "Dawn",
            role = "admin",
            avatarColor = "#7046D2"
        )
        assertEquals(BuildConfig.DEBUG, SessionManager.isEnterpriseAdmin(context))
    }

    @Test
    fun releaseBuild_neverBundlesGeminiKeyOrKeepsDemoAdminSession() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        SessionManager.clearSession(context)

        if (!BuildConfig.DEBUG) {
            assertEquals("", BuildConfig.GEMINI_API_KEY)
            assertEquals("", SessionManager.getEffectiveGeminiApiKey(context))

            SessionManager.saveSession(
                context = context,
                userId = 1L,
                username = "dawn",
                displayName = "Dawn",
                role = "admin",
                avatarColor = "#7046D2"
            )
            assertTrue(
                SessionManager.revokeDemoSessionIfInvalid(
                    context = context,
                    userRole = "user",
                    passwordHash = "${SecurityUtils.REVOKED_CREDENTIAL_PREFIX}dawn"
                )
            )
            assertFalse(SessionManager.isLoggedIn(context))
        }
    }
}
