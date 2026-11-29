package com.financier.app.ui.news

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.financier.app.R
import com.financier.app.common.AppAudio
import com.financier.app.common.AppThemePreferences
import com.financier.app.common.LocaleHelper
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.news.NewsUrlPolicy
import com.financier.app.databinding.ActivityArticleReaderBinding
import com.financier.app.ui.auth.LoginActivity

class ArticleReaderActivity : AppCompatActivity() {

    private lateinit var binding: ActivityArticleReaderBinding
    private var articleUrl: String = ""
    private var articleTitle: String = ""

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyCurrentLocale(newBase))
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ScreenSecurityHelper.applySecureWindow(this)
        AppThemePreferences.apply(this)

        if (!SessionManager.isSessionUnlocked(this)) {
            redirectToUnlock()
            return
        }

        val candidateUrl = intent.getStringExtra(EXTRA_URL)?.trim().orEmpty()
        if (!NewsUrlPolicy.isAllowedArticleUrl(candidateUrl)) {
            Toast.makeText(this, R.string.news_url_blocked, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        binding = ActivityArticleReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)

        articleUrl = candidateUrl
        articleTitle = intent.getStringExtra(EXTRA_TITLE)?.take(200).orEmpty().ifBlank { "Bản Tin Tài Chính" }
        val trustedSource = NewsUrlPolicy.trustedSourceLabel(articleUrl)

        binding.toolbar.title = trustedSource
        binding.toolbar.subtitle = try {
            Uri.parse(articleUrl).host ?: articleUrl
        } catch (_: Exception) {
            trustedSource
        }

        binding.toolbar.setNavigationOnClickListener {
            AppAudio.playClick(this)
            finish()
        }

        binding.btnShareArticle.setOnClickListener {
            AppAudio.playClick(this)
            if (!NewsUrlPolicy.isAllowedArticleUrl(articleUrl)) return@setOnClickListener
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, articleTitle)
                putExtra(Intent.EXTRA_TEXT, "$articleTitle\n\n$articleUrl")
            }
            startActivity(Intent.createChooser(shareIntent, "Chia sẻ bài viết"))
        }

        binding.btnOpenBrowser.setOnClickListener {
            AppAudio.playClick(this)
            if (!NewsUrlPolicy.isAllowedArticleUrl(articleUrl)) {
                Toast.makeText(this, R.string.news_url_blocked, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(articleUrl))
                startActivity(intent)
            } catch (_: Exception) {
            }
        }

        setupWebView()
        binding.webView.loadUrl(articleUrl)
    }

    override fun onResume() {
        super.onResume()
        if (!SessionManager.isSessionUnlocked(this)) {
            redirectToUnlock()
        }
    }

    private fun redirectToUnlock() {
        val loginIntent = Intent(this, LoginActivity::class.java).apply {
            if (SessionManager.isLoggedIn(this@ArticleReaderActivity)) {
                SessionManager.lockSession(this@ArticleReaderActivity)
                putExtra("require_authentication", true)
            }
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        startActivity(loginIntent)
        finish()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        binding.webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.progressBar.progress = newProgress
                if (newProgress >= 100) {
                    binding.progressBar.visibility = View.GONE
                } else {
                    binding.progressBar.visibility = View.VISIBLE
                }
            }
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString()
                if (!NewsUrlPolicy.isAllowedArticleUrl(url)) {
                    Toast.makeText(this@ArticleReaderActivity, R.string.news_url_blocked, Toast.LENGTH_SHORT).show()
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (!NewsUrlPolicy.isAllowedArticleUrl(url)) {
                    view?.stopLoading()
                    Toast.makeText(this@ArticleReaderActivity, R.string.news_url_blocked, Toast.LENGTH_SHORT).show()
                    binding.progressBar.visibility = View.GONE
                    return
                }
                binding.progressBar.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.progressBar.visibility = View.GONE
            }
        }
    }

    override fun onDestroy() {
        if (::binding.isInitialized) {
            binding.webView.stopLoading()
            binding.webView.destroy()
        }
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (::binding.isInitialized && binding.webView.canGoBack()) {
            binding.webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    companion object {
        const val EXTRA_URL = "article_url"
        const val EXTRA_TITLE = "article_title"
        const val EXTRA_SOURCE = "article_source"

        fun open(context: Context, url: String, title: String, @Suppress("UNUSED_PARAMETER") source: String = "Tin tức") {
            if (!NewsUrlPolicy.isAllowedArticleUrl(url)) {
                Toast.makeText(context, R.string.news_url_blocked, Toast.LENGTH_SHORT).show()
                return
            }
            val intent = Intent(context, ArticleReaderActivity::class.java).apply {
                putExtra(EXTRA_URL, url.trim())
                putExtra(EXTRA_TITLE, title.take(200))
                putExtra(EXTRA_SOURCE, NewsUrlPolicy.trustedSourceLabel(url))
            }
            context.startActivity(intent)
        }
    }
}
