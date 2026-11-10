package com.streamflixreborn.streamflix.activities.tools

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.streamflixreborn.streamflix.R
import com.streamflixreborn.streamflix.utils.AppLanguageManager
import com.streamflixreborn.streamflix.utils.NetworkClient
import com.streamflixreborn.streamflix.utils.ThemeManager
import com.streamflixreborn.streamflix.utils.UserPreferences
import java.io.ByteArrayInputStream

class BypassWebViewActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "BypassWebViewActivity"
        const val EXTRA_URL = "extra_url"
        const val EXTRA_COOKIE_HEADER = "extra_cookie_header"
        private const val COOKIE_POLL_INTERVAL_MS = 1000L

        private val popupHosts = setOf(
            "monetag.com",
            "highperformancecpmgate.com",
            "alwingulla.com",
            "deloplen.com",
            "propu.sh",
            "onclickprediction.com",
            "creativecdn.com",
            "al5sm.com",
            "nap5k.com",
            "trade-llama.com",
            "cdn.redgarto.com",
            "workdeadlinededicate.com",
            "pyppo.com",
            "susanexpectcare.com",
        )

        private const val POPUP_BLOCKER_SCRIPT = """
            (function() {
              if (window.__streamflixPopupBlockerInstalled) return;
              window.__streamflixPopupBlockerInstalled = true;
              window.open = function() { return null; };
              try {
                window.Notification = {
                  permission: 'denied',
                  requestPermission: function() { return Promise.resolve('denied'); }
                };
              } catch (e) {}
              document.addEventListener('click', function(event) {
                var link = event.target && event.target.closest
                  ? event.target.closest('a, area') : null;
                if (!link) return;
                var href = (link.getAttribute('href') || '').trim();
                var target = (link.getAttribute('target') || '').toLowerCase();
                if (target === '_blank' && (!href || href === '#' || href.indexOf('javascript:') === 0)) {
                  event.preventDefault();
                  event.stopImmediatePropagation();
                }
              }, true);
              var purge = function(root) {
                var nodes = root && root.querySelectorAll
                  ? (root || document).querySelectorAll('*') : [];
                for (var i = 0; i < nodes.length; i++) {
                  var el = nodes[i];
                  if (el.id === 'playerPrepareModal' || el.closest('#playerPrepareModal')) continue;
                  var text = ((el.id || '') + ' ' + (el.className || '') + ' ' +
                    (el.getAttribute('aria-label') || '')).toLowerCase();
                  var isAd = /(popup|popunder|pop-up|interstitial|advertisement|ad-overlay|partner-ad)/.test(text);
                  var style = window.getComputedStyle(el);
                  var isFloating = (style.position === 'fixed' || style.position === 'absolute') &&
                      parseInt(style.zIndex || '0', 10) >= 10;
                  if (isFloating) {
                    var content = (el.innerText || '').toLowerCase();
                    if (isAd || content.includes('download is ready') || content.includes('download in attesa') ||
                        content.includes('check the installation') || content.includes('reminder (1)')) {
                      el.remove();
                    }
                  } else if (isAd) {
                    el.remove();
                  }
                }
              };
              purge(document);
              try {
                var observer = new MutationObserver(function(mutations) {
                  for (var m = 0; m < mutations.length; m++) {
                    var mutation = mutations[m];
                    for (var n = 0; n < mutation.addedNodes.length; n++) {
                      var node = mutation.addedNodes[n];
                      if (node.nodeType === 1) purge(node);
                    }
                  }
                });
                observer.observe(document.documentElement || document.body, {
                  childList: true,
                  subtree: true
                });
              } catch (e) {}
            })();
        """
    }

    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var statusView: TextView
    private lateinit var continueButton: Button
    private lateinit var cancelButton: Button
    private var isCleaningUp = false
    private var currentPageUrl: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cookiePollRunnable = object : Runnable {
        override fun run() {
            if (isCleaningUp || isDestroyed || isFinishing) return
            updateBypassState(currentPageUrl)
            mainHandler.postDelayed(this, COOKIE_POLL_INTERVAL_MS)
        }
    }

    private val targetUrl: String by lazy {
        intent.getStringExtra(EXTRA_URL).orEmpty()
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguageManager.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(ThemeManager.mobileThemeRes(UserPreferences.selectedTheme))
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bypass_webview)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(0, systemBars.top, 0, systemBars.bottom)
            insets
        }
        webView = findViewById(R.id.bypass_webview)
        progressBar = findViewById(R.id.bypass_progress)
        statusView = findViewById(R.id.bypass_status)
        continueButton = findViewById(R.id.bypass_continue)
        cancelButton = findViewById(R.id.bypass_cancel)

        cancelButton.setOnClickListener {
            setResult(Activity.RESULT_CANCELED)
            finish()
        }

        continueButton.setOnClickListener {
            val cookies = collectCookieHeader()
            if (cookies.isBlank()) {
                Toast.makeText(
                    this,
                    getString(R.string.bypass_status_complete_bypass_first),
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }

            continueButton.isEnabled = false
            CookieManager.getInstance().flush()
            setResult(
                Activity.RESULT_OK,
                Intent().putExtra(EXTRA_COOKIE_HEADER, cookies)
            )
            finish()
        }

        setupWebView()

        if (targetUrl.isBlank()) {
            Toast.makeText(this, getString(R.string.bypass_status_missing_url), Toast.LENGTH_SHORT).show()
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.loadUrl(targetUrl)
        mainHandler.post(cookiePollRunnable)
    }

    override fun onDestroy() {
        isCleaningUp = true
        mainHandler.removeCallbacksAndMessages(null)
        if (::webView.isInitialized) {
            runCatching { webView.stopLoading() }
            runCatching { webView.webChromeClient = WebChromeClient() }
            runCatching { webView.webViewClient = WebViewClient() }
            runCatching { webView.destroy() }
        }
        super.onDestroy()
    }

    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = NetworkClient.USER_AGENT
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = true
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress in 0..99) View.VISIBLE else View.GONE
                if (newProgress > 25) {
                    injectPopupBlocker(view)
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val requestUrl = request?.url?.toString().orEmpty()
                if (isPopupRequest(requestUrl)) {
                    Log.d(TAG, "Blocked popup resource: $requestUrl")
                    return emptyBlockedResponse()
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                if (isCleaningUp) return true

                val url = request?.url?.toString().orEmpty()
                val isMainFrame = request?.isForMainFrame ?: true
                if (!isMainFrame || url.isBlank()) return false

                if (isPopupRequest(url)) {
                    Log.d(TAG, "Blocked popup navigation: $url")
                    return true
                }

                val scheme = Uri.parse(url).scheme
                if (scheme == "https" || scheme == "http") {
                    currentPageUrl = url
                    return false
                }

                val cookies = collectCookieHeader()
                if (cookies.isNotBlank()) {
                    continueButton.isEnabled = true
                    statusView.text = getString(R.string.bypass_status_completed_continue)
                } else {
                    statusView.text = getString(R.string.bypass_status_external_redirect_blocked)
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (isCleaningUp) return
                progressBar.visibility = View.VISIBLE
                currentPageUrl = url
                injectPopupBlocker(view)
                updateBypassState(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (isCleaningUp) return
                currentPageUrl = url
                injectPopupBlocker(view)
                updateBypassState(url)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                currentPageUrl = request?.url?.toString()
                updateBypassState(request?.url?.toString())
            }
        }
    }

    private fun updateBypassState(currentUrl: String?) {
        if (isCleaningUp) return
        val cookies = collectCookieHeader()
        val hasClearance = cookies.contains("cf_clearance")
        continueButton.isEnabled = cookies.isNotBlank()
        statusView.text = when {
            hasClearance -> getString(R.string.bypass_status_completed_continue)
            cookies.isNotBlank() -> getString(R.string.bypass_status_cookies_detected)
            else -> getString(R.string.bypass_status_complete_in_page)
        }

        if (!currentUrl.isNullOrBlank()) {
            title = Uri.parse(currentUrl).host ?: getString(R.string.app_name)
        }
    }

    private fun collectCookieHeader(): String {
        if (isCleaningUp) return ""

        val cookieManager = CookieManager.getInstance()
        val candidates = linkedSetOf<String>()
        val currentUrl = currentPageUrl

        if (targetUrl.isNotBlank()) {
            candidates += targetUrl
        }

        val host = runCatching { Uri.parse(targetUrl).host.orEmpty() }.getOrDefault("")
        if (!currentUrl.isNullOrBlank() && Uri.parse(currentUrl).host.equals(host, ignoreCase = true)) {
            candidates += currentUrl
        }
        if (host.isNotBlank()) {
            candidates += "https://$host/"
            candidates += "http://$host/"
        }

        return candidates
            .mapNotNull { candidate -> cookieManager.getCookie(candidate)?.trim() }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
    }

    private fun isPopupRequest(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.contains("/tag.min.js") || lower.contains("/tag.js")) return true
        val host = runCatching { Uri.parse(url).host.orEmpty().lowercase() }.getOrDefault("")
        return popupHosts.any { host == it || host.endsWith(".$it") }
    }

    private fun injectPopupBlocker(view: WebView?) {
        view?.evaluateJavascript(POPUP_BLOCKER_SCRIPT, null)
    }

    private fun emptyBlockedResponse(): WebResourceResponse {
        return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
    }

}
