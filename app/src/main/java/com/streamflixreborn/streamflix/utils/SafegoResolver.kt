package com.streamflixreborn.streamflix.utils

import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.text.InputType
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.streamflixreborn.streamflix.BuildConfig
import com.streamflixreborn.streamflix.R
import com.streamflixreborn.streamflix.StreamFlixApp
import com.streamflixreborn.streamflix.activities.main.MainTvActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

object SafegoResolver {

    private const val TAG = "SafegoResolver"

    private val SAFEGO_URL_REGEX = Regex("""https?://safego\.cc/safe\.php\?url=[^"'\s<>]+""", RegexOption.IGNORE_CASE)
    private val BASE64_IMAGE_REGEX = Regex("""data:image/png;base64,([A-Za-z0-9+/=]+)""")
    private val LINK_REGEX = Regex("""<a\s+[^>]*href=["'](https?://[^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE)
    private val PROCEED_VIDEO_REGEX = Regex("""<a\s+href=["']([^"']+)["'][^>]*>\s*<button[^>]*>\s*Proceed to video""", RegexOption.IGNORE_CASE)

    private val resolvedCache = ConcurrentHashMap<String, Pair<String, Long>>()
    private const val CACHE_TTL_MS = 15 * 60 * 1000L // 15 min TTL
    private val resolveMutex = Mutex()

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .dns(DnsResolver.doh)
            .cookieJar(NetworkClient.cookieJar)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val noRedirectClient by lazy {
        OkHttpClient.Builder()
            .dns(DnsResolver.doh)
            .cookieJar(NetworkClient.cookieJar)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun canHandle(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("clicka.cc") || lower.contains("safego.cc")
    }

    suspend fun resolve(inputUrl: String): String? = resolveMutex.withLock {
        if (inputUrl.isBlank()) return@withLock null

        // 1. Check in-memory cache
        val cached = resolvedCache[inputUrl]
        if (cached != null && System.currentTimeMillis() - cached.second < CACHE_TTL_MS) {
            Log.d(TAG, "Using cached resolution for $inputUrl -> ${cached.first}")
            return@withLock cached.first
        }

        // 2. Extract safego URL if input is a clicka.cc redirect
        val safegoUrl = withContext(Dispatchers.IO) { extractSafegoUrl(inputUrl) }
        if (safegoUrl.isNullOrBlank()) {
            Log.w(TAG, "Unable to extract safego URL from $inputUrl")
            return@withLock null
        }

        Log.d(TAG, "Resolving safego URL: $safegoUrl")

        // 3. Fetch initial page
        val initialHtml = withContext(Dispatchers.IO) { fetchPage(safegoUrl, referer = inputUrl) }
        if (initialHtml.isBlank()) {
            Log.w(TAG, "Empty initial page from $safegoUrl")
            return@withLock null
        }

        // 4. Check if already solved / has target link
        val immediateLink = extractTargetLink(initialHtml)
        if (!immediateLink.isNullOrBlank()) {
            val finalUrl = withContext(Dispatchers.IO) { followFinalRedirect(immediateLink, safegoUrl) }
            if (!finalUrl.isNullOrBlank()) {
                resolvedCache[inputUrl] = Pair(finalUrl, System.currentTimeMillis())
                return@withLock finalUrl
            }
        }

        // 5. Check if captcha is present
        val initialB64 = BASE64_IMAGE_REGEX.find(initialHtml)?.groupValues?.getOrNull(1)
        if (initialB64.isNullOrBlank()) {
            Log.w(TAG, "No captcha image found and no final link in $safegoUrl")
            return@withLock null
        }

        // 6. Present native Human-in-the-loop Captcha Dialog
        val finalUrl = showCaptchaDialog(safegoUrl, initialB64)
        if (!finalUrl.isNullOrBlank()) {
            resolvedCache[inputUrl] = Pair(finalUrl, System.currentTimeMillis())
        }
        return@withLock finalUrl
    }

    private fun extractSafegoUrl(url: String): String? {
        if (url.contains("safego.cc", ignoreCase = true)) return url

        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", NetworkClient.USER_AGENT)
                .build()

            noRedirectClient.newCall(req).execute().use { resp ->
                val loc = resp.header("Location")
                if (!loc.isNullOrBlank() && loc.contains("safego.cc", ignoreCase = true)) {
                    loc
                } else {
                    val body = resp.body?.string().orEmpty()
                    SAFEGO_URL_REGEX.find(body)?.value
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error extracting safego URL from $url: ${e.message}")
            null
        }
    }

    private fun fetchPage(url: String, referer: String? = null): String {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", NetworkClient.USER_AGENT)
                .apply { if (!referer.isNullOrBlank()) header("Referer", referer) }
                .build()

            httpClient.newCall(req).execute().use { it.body?.string().orEmpty() }
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching page $url: ${e.message}")
            ""
        }
    }

    private fun submitCaptcha(safegoUrl: String, code: String): String {
        return try {
            val body = FormBody.Builder()
                .add("captch5", code)
                .build()

            val req = Request.Builder()
                .url(safegoUrl)
                .header("User-Agent", NetworkClient.USER_AGENT)
                .header("Referer", safegoUrl)
                .post(body)
                .build()

            httpClient.newCall(req).execute().use { it.body?.string().orEmpty() }
        } catch (e: Exception) {
            Log.e(TAG, "Error submitting captcha to $safegoUrl: ${e.message}")
            ""
        }
    }

    private fun extractTargetLink(html: String): String? {
        // 1. Look for Proceed to video button if present
        val proceedMatch = PROCEED_VIDEO_REGEX.find(html)?.groupValues?.getOrNull(1)
        if (!proceedMatch.isNullOrBlank()) return proceedMatch

        // 2. Look for any <a> with clicka.cc/t or known video hosts
        val allLinks = LINK_REGEX.findAll(html).map { it.groupValues[1].trim() }.toList()
        return allLinks.firstOrNull { link ->
            link.contains("clicka.cc/t", ignoreCase = true) ||
            link.contains("deltabit", ignoreCase = true) ||
            link.contains("mixdrop", ignoreCase = true) ||
            link.contains("turbovid", ignoreCase = true)
        }
    }

    private fun followFinalRedirect(url: String, referer: String): String? {
        if (!url.contains("clicka.cc", ignoreCase = true)) return url

        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", NetworkClient.USER_AGENT)
                .header("Referer", referer)
                .build()

            noRedirectClient.newCall(req).execute().use { resp ->
                resp.header("Location")?.takeIf { it.isNotBlank() } ?: url
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error following redirect for $url: ${e.message}")
            url
        }
    }

    private suspend fun showCaptchaDialog(safegoUrl: String, initialB64: String): String? {
        return withContext(Dispatchers.Main) {
            val activity = StreamFlixApp.currentActivity
            if (activity == null || activity.isFinishing || activity.isDestroyed) {
                Log.e(TAG, "Cannot show captcha dialog: no valid Activity")
                return@withContext null
            }

            val isTv = activity is MainTvActivity ||
                    BuildConfig.APP_LAYOUT == "tv" ||
                    activity.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

            suspendCancellableCoroutine { continuation ->
                val density = activity.resources.displayMetrics.density

                val rootLayout = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((16 * density).toInt(), (14 * density).toInt(), (16 * density).toInt(), (10 * density).toInt())
                    gravity = Gravity.CENTER_HORIZONTAL
                }

                val title = TextView(activity).apply {
                    text = activity.getString(R.string.safego_dialog_title)
                    textSize = 17f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, (2 * density).toInt())
                }
                rootLayout.addView(title)

                val description = TextView(activity).apply {
                    text = activity.getString(R.string.safego_dialog_description)
                    textSize = 12f
                    setTextColor(Color.parseColor("#CCCCCC"))
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, (10 * density).toInt())
                }
                rootLayout.addView(description)

                // Compact horizontal row: Captcha Image on the Left, EditText on the Right
                val inputRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }

                val imageContainer = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setBackgroundColor(Color.WHITE)
                    setPadding((8 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        (120 * density).toInt(),
                        (50 * density).toInt()
                    )
                }

                val imageView = ImageView(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = true
                }
                decodeAndSetImage(imageView, initialB64)
                imageContainer.addView(imageView)
                inputRow.addView(imageContainer)

                val spacer = View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams((12 * density).toInt(), 1)
                }
                inputRow.addView(spacer)

                val inputBg = GradientDrawable().apply {
                    setColor(Color.parseColor("#262626"))
                    setStroke((2 * density).toInt(), Color.parseColor("#4CAF50"))
                    cornerRadius = 6 * density
                }

                val errorText = TextView(activity).apply {
                    text = activity.getString(R.string.safego_error_wrong_code)
                    textSize = 12f
                    setTextColor(Color.parseColor("#FF5252"))
                    gravity = Gravity.CENTER
                    visibility = View.GONE
                    setPadding(0, (6 * density).toInt(), 0, 0)
                }

                var alertDialog: AlertDialog? = null
                var hasAutoOpenedKeyboard = false
                var lastForceToggleAtMs = 0L

                fun isImeCurrentlyVisible(): Boolean {
                    val dialogVisible = alertDialog?.window?.decorView?.let {
                        ViewCompat.getRootWindowInsets(it)?.isVisible(WindowInsetsCompat.Type.ime())
                    } == true
                    val activityVisible = ViewCompat.getRootWindowInsets(activity.window.decorView)
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                    return dialogVisible || activityVisible
                }

                fun showNumericKeyboard(target: EditText) {
                    target.requestFocus()
                    if (isTv) {
                        target.requestFocusFromTouch()
                    }
                    target.post {
                        if (alertDialog?.isShowing != true || isImeCurrentlyVisible()) return@post
                        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return@post
                        val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
                            override fun onReceiveResult(resultCode: Int, resultData: android.os.Bundle?) {
                                Log.d(TAG, "showSoftInput resultCode=$resultCode, isTv=$isTv, imeVisible=${isImeCurrentlyVisible()}")
                                if (alertDialog?.isShowing == true &&
                                    resultCode == InputMethodManager.RESULT_UNCHANGED_HIDDEN &&
                                    isTv &&
                                    !isImeCurrentlyVisible()) {
                                    val now = System.currentTimeMillis()
                                    if (now - lastForceToggleAtMs > 800L) {
                                        lastForceToggleAtMs = now
                                        @Suppress("DEPRECATION")
                                        imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
                                    }
                                }
                            }
                        }
                        @Suppress("DEPRECATION")
                        val accepted = imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT, receiver)
                        Log.d(TAG, "showSoftInput accepted=$accepted, isTv=$isTv, hasWindowFocus=${target.hasWindowFocus()}")
                        if (!accepted && isTv && !isImeCurrentlyVisible()) {
                            val now = System.currentTimeMillis()
                            if (now - lastForceToggleAtMs > 800L) {
                                lastForceToggleAtMs = now
                                @Suppress("DEPRECATION")
                                imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
                            }
                        }
                    }
                }

                val input = EditText(activity).apply {
                    id = View.generateViewId()
                    hint = "123"
                    inputType = InputType.TYPE_CLASS_NUMBER
                    imeOptions = EditorInfo.IME_ACTION_DONE
                    textSize = 18f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.parseColor("#777777"))
                    gravity = Gravity.CENTER
                    maxLines = 1
                    background = inputBg
                    isFocusable = true
                    isFocusableInTouchMode = true
                    isClickable = true
                    setPadding((8 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        (110 * density).toInt(),
                        (50 * density).toInt()
                    )
                    setOnClickListener {
                        showNumericKeyboard(this)
                    }
                    setOnKeyListener { _, keyCode, event ->
                        if (event.action == KeyEvent.ACTION_DOWN &&
                            (keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                             keyCode == KeyEvent.KEYCODE_ENTER ||
                             keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                            showNumericKeyboard(this)
                            true
                        } else {
                            false
                        }
                    }
                    addTextChangedListener(object : android.text.TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                            if (errorText.visibility == View.VISIBLE) {
                                errorText.visibility = View.GONE
                            }
                        }
                        override fun afterTextChanged(s: android.text.Editable?) {}
                    })
                }
                inputRow.addView(input)
                rootLayout.addView(inputRow)
                rootLayout.addView(errorText)

                val loadingBar = ProgressBar(activity).apply {
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        (28 * density).toInt(),
                        (28 * density).toInt()
                    ).apply {
                        topMargin = (6 * density).toInt()
                    }
                }
                rootLayout.addView(loadingBar)

                alertDialog = AlertDialog.Builder(activity)
                    .setView(rootLayout)
                    .setCancelable(true)
                    .setPositiveButton(activity.getString(R.string.safego_btn_proceed), null)
                    .setNegativeButton(activity.getString(R.string.safego_btn_cancel)) { _, _ ->
                        if (continuation.isActive) continuation.resume(null)
                    }
                    .setOnCancelListener {
                        if (continuation.isActive) continuation.resume(null)
                    }
                    .create()

                alertDialog.setCanceledOnTouchOutside(false)

                val screenWidthDp = activity.resources.configuration.screenWidthDp

                fun configureDialogWindow(dialog: AlertDialog?) {
                    dialog?.window?.apply {
                        val lp = attributes ?: WindowManager.LayoutParams()
                        if (isTv) {
                            setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                            lp.y = (20 * density).toInt()
                        } else {
                            setGravity(Gravity.CENTER)
                        }
                        lp.width = (Math.min(screenWidthDp - 32, 400) * density).toInt()
                        lp.height = WindowManager.LayoutParams.WRAP_CONTENT
                        attributes = lp

                        clearFlags(
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                        )
                        val softInputMode = if (isTv) {
                            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
                        } else {
                            WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or
                            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
                        }
                        setSoftInputMode(softInputMode)
                    }
                }

                configureDialogWindow(alertDialog)

                input.setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_DONE) {
                        val positiveBtn = alertDialog?.getButton(AlertDialog.BUTTON_POSITIVE)
                        positiveBtn?.performClick()
                        true
                    } else {
                        false
                    }
                }

                alertDialog.setOnShowListener {
                    val positiveBtn = alertDialog?.getButton(AlertDialog.BUTTON_POSITIVE)
                    val negativeBtn = alertDialog?.getButton(AlertDialog.BUTTON_NEGATIVE)

                    input.nextFocusDownId = positiveBtn?.id ?: View.NO_ID
                    positiveBtn?.nextFocusUpId = input.id
                    negativeBtn?.nextFocusUpId = input.id

                    positiveBtn?.setOnClickListener {
                        val enteredCode = input.text?.toString()?.trim().orEmpty()
                        if (enteredCode.isBlank()) {
                            errorText.text = activity.getString(R.string.safego_error_empty_code)
                            errorText.visibility = View.VISIBLE
                            return@setOnClickListener
                        }

                        positiveBtn.isEnabled = false
                        loadingBar.visibility = View.VISIBLE
                        errorText.visibility = View.GONE

                        CoroutineScope(Dispatchers.IO).launch {
                            val responseHtml = submitCaptcha(safegoUrl, enteredCode)
                            val targetLink = extractTargetLink(responseHtml)

                            if (!targetLink.isNullOrBlank()) {
                                val finalVideoUrl = followFinalRedirect(targetLink, safegoUrl)
                                withContext(Dispatchers.Main) {
                                    alertDialog?.dismiss()
                                    if (continuation.isActive) {
                                        continuation.resume(finalVideoUrl)
                                    }
                                }
                            } else {
                                val nextB64 = BASE64_IMAGE_REGEX.find(responseHtml)?.groupValues?.getOrNull(1)
                                withContext(Dispatchers.Main) {
                                    positiveBtn.isEnabled = true
                                    loadingBar.visibility = View.GONE
                                    input.text?.clear()
                                    errorText.text = activity.getString(R.string.safego_error_wrong_code)
                                    errorText.visibility = View.VISIBLE
                                    if (!nextB64.isNullOrBlank()) {
                                        decodeAndSetImage(imageView, nextB64)
                                    }
                                    input.requestFocus()
                                }
                            }
                        }
                    }

                    configureDialogWindow(alertDialog)

                    if (isTv) {
                        input.requestFocus()
                        val decorView = alertDialog?.window?.decorView
                        fun triggerAutoOpenOnce() {
                            if (!hasAutoOpenedKeyboard) {
                                hasAutoOpenedKeyboard = true
                                input.postDelayed({ showNumericKeyboard(input) }, 120L)
                            }
                        }
                        if (decorView != null && !decorView.hasWindowFocus()) {
                            val vto = decorView.viewTreeObserver
                            val focusListener = object : ViewTreeObserver.OnWindowFocusChangeListener {
                                override fun onWindowFocusChanged(hasFocus: Boolean) {
                                    if (hasFocus) {
                                        if (vto.isAlive) {
                                            vto.removeOnWindowFocusChangeListener(this)
                                        }
                                        triggerAutoOpenOnce()
                                    }
                                }
                            }
                            vto.addOnWindowFocusChangeListener(focusListener)
                        } else {
                            triggerAutoOpenOnce()
                        }
                    }
                }

                alertDialog.setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                if (input.hasFocus()) {
                                    showNumericKeyboard(input)
                                    true
                                } else {
                                    false
                                }
                            }
                            KeyEvent.KEYCODE_BACK -> {
                                val cur = input.text?.toString().orEmpty()
                                if (cur.isNotEmpty()) {
                                    input.setText(cur.dropLast(1))
                                    input.setSelection(input.text?.length ?: 0)
                                    true
                                } else {
                                    false
                                }
                            }
                            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                                val digit = (keyCode - KeyEvent.KEYCODE_0).toString()
                                input.append(digit)
                                input.requestFocus()
                                true
                            }
                            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> {
                                val digit = (keyCode - KeyEvent.KEYCODE_NUMPAD_0).toString()
                                input.append(digit)
                                input.requestFocus()
                                true
                            }
                            KeyEvent.KEYCODE_DEL -> {
                                val cur = input.text?.toString().orEmpty()
                                if (cur.isNotEmpty()) {
                                    input.setText(cur.dropLast(1))
                                    input.setSelection(input.text?.length ?: 0)
                                }
                                true
                            }
                            else -> false
                        }
                    } else {
                        false
                    }
                }

                continuation.invokeOnCancellation {
                    runCatching { alertDialog?.dismiss() }
                }

                alertDialog.show()
            }
        }
    }

    private fun decodeAndSetImage(imageView: ImageView, base64Str: String) {
        try {
            val bytes = Base64.decode(base64Str, Base64.DEFAULT)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            imageView.setImageBitmap(bitmap)
        } catch (e: Exception) {
            Log.e(TAG, "Error decoding captcha base64 image: ${e.message}")
        }
    }
}

