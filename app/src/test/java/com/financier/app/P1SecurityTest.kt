package com.financier.app

import android.content.Context
import android.util.Base64
import androidx.room.Room
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.financier.app.common.AuthVault
import com.financier.app.common.ProfilePasswordVerifier
import com.financier.app.common.SecureStorageException
import com.financier.app.common.SecurityUtils
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.InvoiceEntity
import com.financier.app.data.local.entity.UserEntity
import com.financier.app.data.news.FinancialNewsManager
import com.financier.app.data.news.NewsUrlPolicy
import com.financier.app.ui.nearby.NearbyPlacesRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class P1SecurityTest {

    private lateinit var context: Context

    private val testPinProtector = object : AuthVault.PinEnvelopeProtector {
        override fun wrap(userId: Long, plainVerifier: String): String {
            val payload = Base64.encodeToString(plainVerifier.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            return "testv1:$userId:$payload"
        }

        override fun unwrap(userId: Long, wrapped: String): String? {
            val parts = wrapped.split(':')
            if (parts.size != 3 || parts[0] != "testv1" || parts[1].toLongOrNull() != userId) return null
            return String(Base64.decode(parts[2], Base64.NO_WRAP), Charsets.UTF_8)
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        installTestVault()
        clearTestStores()
    }

    @After
    fun tearDown() {
        clearTestStores()
        AuthVault.setTestProviders(null, null)
    }

    private fun installTestVault() {
        AuthVault.setTestProviders(
            prefsProvider = { ctx, prefName ->
                ctx.getSharedPreferences("p1_test_$prefName", Context.MODE_PRIVATE)
            },
            pinProtector = testPinProtector
        )
    }

    private fun clearTestStores() {
        context.getSharedPreferences("p1_test_financier_session", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("p1_test_financier_auth_vault", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("financier_session", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun securityUtils_pbkdf2UsesUniqueSaltsAndVerifiesCorrectly() {
        assertEquals(210_000, SecurityUtils.DEFAULT_PBKDF2_ITERATIONS)
        val hash1 = SecurityUtils.hashPassword("SecretPass123!", iterations = 10_000)
        val hash2 = SecurityUtils.hashPassword("SecretPass123!", iterations = 10_000)

        assertTrue(hash1.startsWith(SecurityUtils.PBKDF2_PREFIX))
        assertTrue(hash2.startsWith(SecurityUtils.PBKDF2_PREFIX))
        assertNotEquals(hash1, hash2)
        assertTrue(SecurityUtils.verifyPassword("SecretPass123!", hash1))
        assertFalse(SecurityUtils.verifyPassword("WrongPass!", hash1))

        val legacy = SecurityUtils.hashLegacySha256("old_password")
        assertTrue(SecurityUtils.needsHashUpgrade(legacy))
        assertFalse(SecurityUtils.needsHashUpgrade(hash1))
        assertFalse(SecurityUtils.needsHashUpgrade("${SecurityUtils.REVOKED_CREDENTIAL_PREFIX}dawn"))
    }

    @Test
    fun authVault_isolatesAppPinPerUserAndValidatesFormat() {
        assertFalse(AuthVault.isValidPinFormat("12345"))
        assertFalse(AuthVault.isValidPinFormat("12345a"))
        assertTrue(AuthVault.isValidPinFormat("123456"))

        AuthVault.saveAppPin(context, 10L, "246810")
        assertTrue(AuthVault.hasAppPin(context, 10L))
        assertFalse(AuthVault.hasAppPin(context, 20L))

        assertTrue(AuthVault.verifyAppPin(context, 10L, "246810"))
        assertFalse(AuthVault.verifyAppPin(context, 10L, "111111"))
        assertFalse(AuthVault.verifyAppPin(context, 20L, "246810"))

        AuthVault.clearAppPin(context, 10L)
        assertFalse(AuthVault.hasAppPin(context, 10L))
    }

    @Test
    fun authVault_persistentLockoutEscalatesAndSurvivesRebootAndClockAnomaly() {
        val scope = AuthVault.profileLockoutScope(42L)
        assertEquals(0L, AuthVault.getRemainingLockoutMs(context, scope, nowElapsedMs = 1_000L, currentBootCount = 5))

        repeat(4) {
            assertEquals(0L, AuthVault.recordFailedAttempt(context, scope, nowElapsedMs = 1_000L, currentBootCount = 5))
        }
        // 5th failure triggers 30s lockout
        assertEquals(30_000L, AuthVault.recordFailedAttempt(context, scope, nowElapsedMs = 1_000L, currentBootCount = 5))
        // 6th doubles to 60s
        assertEquals(60_000L, AuthVault.recordFailedAttempt(context, scope, nowElapsedMs = 2_000L, currentBootCount = 5))

        // Partial monotonic elapsed time reduces remaining window accurately
        assertEquals(50_000L, AuthVault.getRemainingLockoutMs(context, scope, nowElapsedMs = 12_000L, currentBootCount = 5))

        // Reboot resets elapsedRealtime low (bootCount changed 5 -> 6): lockout stays intact conservatively
        assertEquals(50_000L, AuthVault.getRemainingLockoutMs(context, scope, nowElapsedMs = 200L, currentBootCount = 6))

        // Backwards clock anomaly does not unlock prematurely
        assertEquals(50_000L, AuthVault.getRemainingLockoutMs(context, scope, nowElapsedMs = 100L, currentBootCount = 6))

        // Full elapsed duration unlocks
        assertEquals(0L, AuthVault.getRemainingLockoutMs(context, scope, nowElapsedMs = 50_200L, currentBootCount = 6))

        // Exponential backoff caps at 15 minutes
        AuthVault.resetAttempts(context, scope)
        var maxObserved = 0L
        repeat(14) {
            maxObserved = AuthVault.recordFailedAttempt(context, scope, nowElapsedMs = 1_000L, currentBootCount = 6)
        }
        assertEquals(15 * 60 * 1000L, maxObserved)
    }

    @Test
    fun sessionManager_neverFallsBackToPlaintextWhenKeystoreUnavailable() {
        AuthVault.setTestProviders(null, null) // Use production Keystore path which throws in Robolectric

        assertFalse(SessionManager.isSecureStorageHealthy(context))
        assertFalse(SessionManager.isSessionUnlocked(context))
        assertTrue(SessionManager.isLocked(context))
        assertEquals("", SessionManager.getSessionToken(context))

        var threw = false
        try {
            SessionManager.saveSession(context, 1L, "alice", "Alice", "user", "#7046D2")
        } catch (_: SecureStorageException) {
            threw = true
        }
        assertTrue("Production SessionManager must fail closed instead of falling back to plaintext prefs", threw)
        assertTrue(
            context.getSharedPreferences("financier_session", Context.MODE_PRIVATE).all.isEmpty()
        )
    }

    @Test
    fun sessionManager_enforcesMonotonicTimeoutBootChangeAndTokenRotation() {
        SessionManager.saveSession(
            context = context,
            userId = 7L,
            username = "alice",
            displayName = "Alice",
            role = "user",
            avatarColor = "#7046D2",
            nowElapsedMs = 10_000L,
            bootCount = 1
        )

        val token1 = SessionManager.getSessionToken(context, nowElapsedMs = 10_000L, bootCount = 1)
        assertTrue(token1.isNotBlank())
        assertTrue(SessionManager.isSessionUnlocked(context, nowElapsedMs = 189_999L, bootCount = 1))

        // Exceeding 3 minutes transitions session to LOCKED and clears session token
        assertTrue(SessionManager.requiresReauthentication(context, nowElapsedMs = 190_000L, bootCount = 1))
        assertTrue(SessionManager.isLocked(context))
        assertFalse(SessionManager.isSessionUnlocked(context, nowElapsedMs = 12_000L, bootCount = 1))
        assertEquals("", SessionManager.getSessionToken(context, nowElapsedMs = 190_000L, bootCount = 1))

        // Unlocking mints a fresh session token
        SessionManager.unlockSession(context, nowElapsedMs = 200_000L, bootCount = 1)
        val token2 = SessionManager.getSessionToken(context, nowElapsedMs = 200_000L, bootCount = 1)
        assertTrue(token2.isNotBlank())
        assertNotEquals(token1, token2)

        // Reboot immediately invalidates active unlock state
        assertFalse(SessionManager.isSessionUnlocked(context, nowElapsedMs = 201_000L, bootCount = 2))
        assertTrue(SessionManager.isLocked(context))
    }

    @Test
    fun newsPolicy_blocksUntrustedSchemesUserinfoAndOffDomainUrls() {
        assertTrue(NewsUrlPolicy.isAllowedArticleUrl("https://vnexpress.net/kinh-doanh-123.html"))
        assertTrue(NewsUrlPolicy.isAllowedArticleUrl("https://e.vnexpress.net/news/business"))
        assertTrue(NewsUrlPolicy.isAllowedArticleUrl("https://dantri.com.vn/kinh-doanh/abc.htm"))

        assertFalse(NewsUrlPolicy.isAllowedArticleUrl("http://vnexpress.net/kinh-doanh"))
        assertFalse(NewsUrlPolicy.isAllowedArticleUrl("https://vnexpress.net@evil.example/phish"))
        assertFalse(NewsUrlPolicy.isAllowedArticleUrl("https://evil.example/vnexpress.net"))
        assertFalse(NewsUrlPolicy.isAllowedArticleUrl("https://vnexpress.net:8443/kinh-doanh"))
        assertFalse(NewsUrlPolicy.isAllowedArticleUrl("javascript:alert(1)"))
        assertFalse(NewsUrlPolicy.isAllowedArticleUrl("file:///data/local/tmp/x.html"))

        val rssXml = """
            <rss><channel>
              <item><title>Valid</title><link>https://vnexpress.net/kinh-doanh/a.html</link></item>
              <item><title>Insecure Http</title><link>http://vnexpress.net/kinh-doanh/b.html</link></item>
              <item><title>Evil Host</title><link>https://phish.example/steal</link></item>
              <item><title>Userinfo</title><link>https://vnexpress.net@evil.example/x</link></item>
            </channel></rss>
        """.trimIndent()
        val parsed = FinancialNewsManager.parseRssXml(rssXml, "Spoofed Source")
        assertEquals(1, parsed.size)
        assertEquals("Valid", parsed.first().title)
        assertEquals("VnExpress", parsed.first().source)

        val newsPrefs = context.getSharedPreferences("test_news_cache_filter", Context.MODE_PRIVATE)
        val cacheArray = JSONArray().apply {
            put(JSONObject().apply {
                put("title", "Cached Malicious")
                put("link", "https://evil.example/bad")
                put("source", "VnExpress")
            })
            put(JSONObject().apply {
                put("title", "Cached Trusted")
                put("link", "https://dantri.com.vn/kinh-doanh.htm")
                put("source", "Fake Label")
            })
        }
        newsPrefs.edit().putString("cached_news_json", cacheArray.toString()).commit()
        val cached = FinancialNewsManager.loadFromCache(newsPrefs)
        assertEquals(1, cached.size)
        assertEquals("Cached Trusted", cached.first().title)
        assertEquals("Dân Trí", cached.first().source)
        newsPrefs.edit().clear().commit()
    }

    @Test
    fun nearbyPlaces_roundsApproximateCoordinatesAndNeverFabricatesOnFailure() {
        val query = NearbyPlacesRepository.buildOverpassQuery(21.028511, 105.854167)
        assertTrue(query.contains("21.029,105.854"))
        assertFalse(query.contains("21.028511"))
        assertFalse(query.contains("105.854167"))

        val invalidResult = NearbyPlacesRepository.findNearby(Double.NaN, 105.854)
        assertTrue(invalidResult is NearbyPlacesRepository.NearbySearchResult.ServiceUnavailable)

        val badElementsJson = """{"elements":[{"type":"node","lat":199.0,"lon":105.0,"tags":{"amenity":"atm"}}]}"""
        val parsedBad = NearbyPlacesRepository.parseElements(badElementsJson, 21.029, 105.854)
        assertTrue(parsedBad != null && parsedBad.isEmpty())
    }

    @Test
    fun invoiceDao_isolatesPrivateBillsAndAtomicPaymentAcrossProfiles() = runBlocking {
        val dbFile = context.getDatabasePath("test_p1_invoice_auth.db")
        if (dbFile.exists()) dbFile.delete()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .allowMainThreadQueries()
            .build()

        try {
            val now = 1_760_000_000_000L
            val issuerId = db.userDao().insertUser(UserEntity(username = "issuer", displayName = "Issuer", passwordHash = "h", role = "user"))
            val aliceId = db.userDao().insertUser(UserEntity(username = "alice", displayName = "Alice", passwordHash = "h", role = "user"))
            val bobId = db.userDao().insertUser(UserEntity(username = "bob", displayName = "Bob", passwordHash = "h", role = "user"))

            val aliceInvId = db.invoiceDao().insertInvoice(
                InvoiceEntity(
                    creatorId = issuerId,
                    creatorUsername = "issuer",
                    billCode = "INV-ALICE-01",
                    targetUsername = "alice",
                    title = "Alice Rent",
                    category = "housing",
                    amount = 3_500_000.0,
                    status = "UNPAID",
                    dueDateMs = now
                )
            )
            db.invoiceDao().insertInvoice(
                InvoiceEntity(
                    creatorId = issuerId,
                    creatorUsername = "issuer",
                    billCode = "EVN-ALL-01",
                    targetUsername = "ALL",
                    title = "Common Electric",
                    category = "bills",
                    amount = 450_000.0,
                    status = "UNPAID",
                    dueDateMs = now
                )
            )

            val bobVisible = db.invoiceDao().getVisibleInvoicesForUserSync("bob", bobId)
            assertEquals(listOf("EVN-ALL-01"), bobVisible.map { it.billCode })
            assertNull(db.invoiceDao().getPayableInvoiceByCode("INV-ALICE-01", "bob"))
            assertNotNull(db.invoiceDao().getPayableInvoiceByCode("INV-ALICE-01", "alice"))

            // Bob cannot pay Alice's private bill
            assertEquals(0, db.invoiceDao().markInvoicePaidIfAllowed(aliceInvId, "bob", bobId, now))
            assertEquals("UNPAID", db.invoiceDao().getPayableInvoiceByCode("INV-ALICE-01", "alice")!!.status)

            // Alice can pay once; replay returns 0
            assertEquals(1, db.invoiceDao().markInvoicePaidIfAllowed(aliceInvId, "alice", aliceId, now))
            assertEquals(0, db.invoiceDao().markInvoicePaidIfAllowed(aliceInvId, "alice", aliceId, now + 1))
            val paid = db.invoiceDao().getPayableInvoiceByCode("INV-ALICE-01", "alice")!!
            assertEquals("PAID", paid.status)
            assertEquals(aliceId, paid.paidByUserId)
        } finally {
            db.close()
            dbFile.delete()
        }
    }

    @Test
    fun profileScopedSecrets_isolateGeminiKeyWatchlistAndCheckinBetweenProfiles() {
        SessionManager.saveSession(context, 11L, "alice", "Alice", "user", "#7046D2")
        SessionManager.saveGeminiApiKey(context, "AIzaSy-Alice-Key-0001")
        AuthVault.saveCryptoWatchlist(context, 11L, "0x1111111111111111111111111111111111111111", "")
        AuthVault.saveCheckinState(context, 11L, "2026-11-29", 3)

        assertEquals("AIzaSy-Alice-Key-0001", SessionManager.getEffectiveGeminiApiKey(context))

        // Locking or signing out hides effective API key immediately while keeping per-user vault intact
        SessionManager.lockSession(context)
        assertEquals("", SessionManager.getEffectiveGeminiApiKey(context))

        // Signing into Profile B sees no secret/watchlist/checkin from Profile A
        SessionManager.saveSession(context, 22L, "bob", "Bob", "user", "#E9789A")
        assertEquals("", SessionManager.getGeminiApiKey(context))
        assertEquals("", SessionManager.getEffectiveGeminiApiKey(context))
        assertEquals("", AuthVault.getCryptoWatchlist(context, 22L).address)
        assertEquals(0, AuthVault.getCheckinState(context, 22L).streak)

        // Switching back to Alice sees only Alice's stored values
        SessionManager.saveSession(context, 11L, "alice", "Alice", "user", "#7046D2")
        assertEquals("AIzaSy-Alice-Key-0001", SessionManager.getEffectiveGeminiApiKey(context))
        assertEquals(3, AuthVault.getCheckinState(context, 11L).streak)
    }

    @Test
    fun profilePasswordVerifier_upgradesLegacyHashAndEnforcesPersistentLockout() = runBlocking {
        val dbFile = context.getDatabasePath("test_p1_password_verifier.db")
        if (dbFile.exists()) dbFile.delete()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .allowMainThreadQueries()
            .build()

        try {
            val legacyHash = SecurityUtils.hashLegacySha256("alice_secret_pw")
            val userId = db.userDao().insertUser(
                UserEntity(
                    username = "alice",
                    displayName = "Alice",
                    passwordHash = legacyHash,
                    role = "user"
                )
            )

            repeat(4) {
                val res = ProfilePasswordVerifier.verifyOwnerPassword(context, db.userDao(), userId, "wrong")
                assertTrue(res is ProfilePasswordVerifier.Result.Invalid)
                assertEquals(0L, (res as ProfilePasswordVerifier.Result.Invalid).lockoutMs)
            }
            val fifth = ProfilePasswordVerifier.verifyOwnerPassword(context, db.userDao(), userId, "wrong")
            assertTrue(fifth is ProfilePasswordVerifier.Result.Invalid)
            assertEquals(30_000L, (fifth as ProfilePasswordVerifier.Result.Invalid).lockoutMs)

            // Even correct password is blocked while locked out
            val blocked = ProfilePasswordVerifier.verifyOwnerPassword(context, db.userDao(), userId, "alice_secret_pw")
            assertTrue(blocked is ProfilePasswordVerifier.Result.LockedOut)

            AuthVault.resetAttempts(context, AuthVault.profileLockoutScope(userId))
            val verified = ProfilePasswordVerifier.verifyOwnerPassword(context, db.userDao(), userId, "alice_secret_pw")
            assertTrue(verified is ProfilePasswordVerifier.Result.Verified)

            // Legacy SHA-256 hash was upgraded to salted PBKDF2 in DB
            val upgradedUser = db.userDao().getUserById(userId)!!
            assertTrue(upgradedUser.passwordHash.startsWith(SecurityUtils.PBKDF2_PREFIX))
            assertTrue(SecurityUtils.verifyPassword("alice_secret_pw", upgradedUser.passwordHash))
        } finally {
            db.close()
            dbFile.delete()
        }
    }
}
