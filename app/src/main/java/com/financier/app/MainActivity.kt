package com.financier.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.setupWithNavController
import com.financier.app.common.AppAudio
import com.financier.app.common.AppThemePreferences
import com.financier.app.common.DeviceEnvironmentAdvisor
import com.financier.app.common.LocaleHelper
import com.financier.app.common.ScreenPerfTracker
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.news.DailyNewsScheduler
import com.financier.app.data.news.NewsUrlPolicy
import com.financier.app.databinding.ActivityMainBinding
import com.financier.app.ui.auth.LoginActivity
import com.financier.app.ui.news.ArticleReaderActivity
import com.financier.app.widget.FinanceWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyCurrentLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ScreenSecurityHelper.applySecureWindow(this)
        AppThemePreferences.apply(this)

        if (!SessionManager.isSessionUnlocked(this)) {
            redirectToLogin()
            return
        }

        if (SessionManager.isLoggedIn(this)) {
            val userId = SessionManager.getUserId(this)
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val db = AppDatabase.getDatabase(this@MainActivity)
                    val user = db.userDao().getUserById(userId)
                    if (user == null ||
                        SessionManager.revokeDemoSessionIfInvalid(this@MainActivity, user.role, user.passwordHash)
                    ) {
                        SessionManager.clearSession(this@MainActivity)
                        withContext(Dispatchers.Main) {
                            FinanceWidgetProvider.updateAll(this@MainActivity)
                            redirectToLogin(forwardExtras = false)
                        }
                        return@launch
                    }
                    val settings = db.settingsDao().getSettingsByUser(userId)
                    withContext(Dispatchers.Main) {
                        AppThemePreferences.apply(this@MainActivity, settings?.darkMode)
                    }
                } catch (_: Exception) {
                    withContext(Dispatchers.Main) {
                        SessionManager.lockSession(this@MainActivity)
                        FinanceWidgetProvider.updateAll(this@MainActivity)
                        redirectToLogin(forwardExtras = false)
                    }
                }
            }
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.setBackgroundDrawable(null)

        setupNavigation()
        DailyNewsScheduler.scheduleDaily8AM(this)

        lifecycleScope.launch(Dispatchers.Default) {
            val assessment = DeviceEnvironmentAdvisor.assess(applicationContext)
            if (assessment.level == DeviceEnvironmentAdvisor.AdvisoryLevel.ROOT_SUSPECTED) {
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            R.string.device_env_root_toast,
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun redirectToLogin(forwardExtras: Boolean = true) {
        val loginIntent = Intent(this, LoginActivity::class.java).apply {
            if (SessionManager.isLoggedIn(this@MainActivity)) {
                SessionManager.lockSession(this@MainActivity)
                putExtra("require_authentication", true)
                if (forwardExtras) {
                    val navTarget = this@MainActivity.intent?.getStringExtra("navigate_to")
                    if (navTarget != null) {
                        putExtra("navigate_to", navTarget)
                        if (navTarget == "article_reader") {
                            val url = this@MainActivity.intent?.getStringExtra("article_url")
                            if (NewsUrlPolicy.isAllowedArticleUrl(url)) {
                                putExtra("article_url", url)
                                putExtra("article_title", this@MainActivity.intent?.getStringExtra("article_title")?.take(200))
                            }
                        }
                    }
                }
            }
        }
        startActivity(loginIntent)
        finish()
    }

    private fun setupNavigation() {
        val navHostFragment = supportFragmentManager
            .findFragmentById(R.id.nav_host_fragment) as NavHostFragment
        val navController = navHostFragment.navController

        binding.bottomNav.setupWithNavController(navController)

        handleNavigationIntent(intent)

        val topLevelDestinations = setOf(
            R.id.dashboardFragment,
            R.id.transactionsFragment,
            R.id.budgetFragment,
            R.id.reportsFragment,
            R.id.profileFragment
        )
        val navHostView = navHostFragment.view ?: findViewById<android.view.View>(R.id.nav_host_fragment)
        val bottomNavHeightPx = resources.getDimensionPixelSize(R.dimen.bottom_nav_height)

        var hasSeenDestination = false
        navController.addOnDestinationChangedListener { _, destination, _ ->
            val showBottomNav = destination.id in topLevelDestinations
            binding.bottomNav.visibility = if (showBottomNav) android.view.View.VISIBLE else android.view.View.GONE
            binding.bottomNavDivider.visibility = if (showBottomNav) android.view.View.VISIBLE else android.view.View.GONE
            (navHostView?.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                val targetMargin = if (showBottomNav) bottomNavHeightPx else 0
                if (lp.bottomMargin != targetMargin) {
                    lp.bottomMargin = targetMargin
                    navHostView.layoutParams = lp
                }
            }

            val screenLabel = runCatching {
                resources.getResourceEntryName(destination.id)
            }.getOrNull() ?: destination.label?.toString() ?: "MainActivity"
            ScreenPerfTracker.setCurrentScreen(this, screenLabel)
            if (hasSeenDestination) {
                ScreenPerfTracker.setInteractionState(this, "navigating")
                binding.root.post {
                    if (!isDestroyed) {
                        ScreenPerfTracker.setInteractionState(this, "idle")
                    }
                }
                AppAudio.playClick(this)
            }
            hasSeenDestination = true
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!SessionManager.isSessionUnlocked(this)) {
            redirectToLogin()
            return
        }
        handleNavigationIntent(intent)
    }

    private fun handleNavigationIntent(targetIntent: Intent?) {
        val navTarget = targetIntent?.getStringExtra("navigate_to") ?: return
        val navHostFragment = supportFragmentManager
            .findFragmentById(R.id.nav_host_fragment) as? NavHostFragment ?: return
        val navController = navHostFragment.navController

        when (navTarget) {
            "article_reader" -> {
                val url = targetIntent.getStringExtra("article_url")
                val title = targetIntent.getStringExtra("article_title").orEmpty().take(200)
                if (NewsUrlPolicy.isAllowedArticleUrl(url)) {
                    ArticleReaderActivity.open(
                        this,
                        url!!,
                        title.ifEmpty { "Tin tức" },
                        NewsUrlPolicy.trustedSourceLabel(url)
                    )
                } else {
                    navController.navigate(R.id.financialNewsFeedFragment)
                }
            }
            "news" -> navController.navigate(R.id.financialNewsFeedFragment)
            "bills" -> navController.navigate(R.id.billsHubFragment)
            "services" -> navController.navigate(R.id.servicesHubFragment)
            "receive_money" -> navController.navigate(R.id.receiveMoneyFragment)
            "entertainment" -> navController.navigate(R.id.entertainmentHubFragment)
        }
        // Consume navigation extras once so they cannot replay after lock/unlock.
        setIntent(Intent())
    }

    private val inactivityHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val inactivityRunnable = Runnable {
        if (SessionManager.isLoggedIn(this)) {
            SessionManager.lockSession(this)
            FinanceWidgetProvider.updateAll(this)
            val loginIntent = Intent(this, LoginActivity::class.java).apply {
                putExtra("require_authentication", true)
            }
            startActivity(loginIntent)
            finish()
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        SessionManager.recordUserActivity(this)
        resetInactivityTimer()
    }

    private fun resetInactivityTimer() {
        inactivityHandler.removeCallbacks(inactivityRunnable)
        if (SessionManager.isSessionUnlocked(this)) {
            inactivityHandler.postDelayed(inactivityRunnable, SessionManager.REAUTHENTICATION_TIMEOUT_MS)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!SessionManager.isSessionUnlocked(this)) {
            FinanceWidgetProvider.updateAll(this)
            redirectToLogin(forwardExtras = false)
            return
        }
        SessionManager.clearBackgroundedAt(this)
        resetInactivityTimer()
        FinanceWidgetProvider.updateAll(this)
        AppAudio.startMusic(this)
    }

    override fun onPause() {
        inactivityHandler.removeCallbacks(inactivityRunnable)
        SessionManager.flushActivity(this)
        AppAudio.pauseMusic()
        super.onPause()
    }

    override fun onStop() {
        if (!isChangingConfigurations && SessionManager.isLoggedIn(this)) {
            SessionManager.markBackgrounded(this)
        }
        super.onStop()
    }

    override fun onDestroy() {
        inactivityHandler.removeCallbacks(inactivityRunnable)
        if (isFinishing) AppAudio.stopMusic()
        super.onDestroy()
    }
}
