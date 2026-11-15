package com.streamflixreborn.streamflix.utils

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.streamflixreborn.streamflix.R
import com.streamflixreborn.streamflix.StreamFlixApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.security.MessageDigest
import kotlin.coroutines.resume

object UprotResolver {

    private const val TAG = "UprotResolver"
    private const val UPROT_CONFIG_URL =
        "https://git.gay/streamflix-reborn2/streamflix/raw/branch/main/uprot.enc"
    private const val MAXSTREAM_EMBED_CONFIG_URL =
        "https://git.gay/streamflix-reborn2/streamflix/raw/branch/main/maxstream_embed.json"

    @Volatile
    private var cachedMaxstreamEmbedBase: String? = null

    @Volatile
    private var videoIdToUprotMap = ConcurrentHashMap<String, Pair<String, String>>()

    private val resolvedUprotCache = ConcurrentHashMap<String, Pair<String, Long>>()
    private const val RESOLVE_CACHE_TTL_MS = 10 * 60 * 1000L // 10 min TTL

    private val apiLock = Any()
    @Volatile
    private var lastApiCallTime = 0L
    private const val MIN_API_INTERVAL_MS = 800L // Minimum delay between Uprot API calls to avoid anti-bot burst shadowban

    @Volatile
    private var lastDirectRefreshAttemptTime = 0L
    private const val DIRECT_REFRESH_COOLDOWN_MS = 1 * 60 * 1000L // 1 minute cooldown to avoid spamming remote config

    private const val CONFIG_CACHE_TTL_MS = 5 * 60 * 1000L // 5 minutes TTL for remote uprot.enc

    private val dialogMutex = Mutex()

    data class UpCaptchaChallenge(
        val keyword: String,
        val instruction: String,
        val payloadParamName: String,
        val cells: List<UpCaptchaCell>,
        val extraInputs: Map<String, String>
    )

    data class UpCaptchaCell(
        val index: String,
        val bitmap: Bitmap
    )

    data class Config(
        val version: Int,
        val signKey: String,
        val endpoint: String,
        val paramId: String,
        val paramType: String,
        val paramTs: String,
        val paramVer: String,
        val paramSig: String,
        val skewPrefix: String,
        val userAgent: String,
        val apiBase: String = "",
        val salt: String = "",
        val msgFormat: String = "",
        val directApiBase: String = "",
        val directKey: String = "",
        val directUserAgent: String = "",
        val uprotEnabled: Boolean = true,
        val directEnabled: Boolean = true,
        val fallbackEnabled: Boolean = true,
        val blockedIds: List<String> = emptyList(),
        val urlPattern: String = "",
        val httpMethod: String = "GET",
        val customHeaders: Map<String, String> = emptyMap(),
        val signKeyFormat: String = "",
        val postBodyPattern: String = "",
        val responseRegex: String = "",
        val sigFormat: String = "",
        val signAlgo: String = "SHA256",
        val jsSign: String = "",
    ) {
        fun isBlockedVideoId(id: String?): Boolean {
            if (id.isNullOrBlank()) return false
            val cleanId = id.trim()
            return blockedIds.any { cleanId.equals(it.trim(), ignoreCase = true) }
        }
    }

    @Volatile
    private var cachedConfig: Config? = null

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
        return lower.contains("uprot.net") || lower.contains("/msf/") || lower.contains("/msfi/")
    }

    /**
     * Resolves a uprot.net URL or raw ID into a final MaxStream embed link.
     * Supports full URLs (e.g. /msf/..., /mse/..., /msfi/...) and raw IDs.
     * Set [isStayOnline] to true if the Uprot link originated from StayOnline, which uses apiType "msi".
     */
    suspend fun resolve(
        urlOrId: String,
        isStayOnline: Boolean = false,
        forcedApiType: String? = null,
        allowInteractive: Boolean = true
    ): String? {
        Log.d(TAG, "resolve() called with urlOrId='$urlOrId', isStayOnline=$isStayOnline, allowInteractive=$allowInteractive")

        if (urlOrId.contains("/msd/", ignoreCase = true)) {
            Log.d(TAG, "Ignoring MaxStream download link (/msd/): $urlOrId")
            return null
        }

        val currentEmbedBase = getMaxstreamEmbedBase()
        val embedHost = currentEmbedBase?.let { runCatching { java.net.URI(it).host }.getOrNull() }
        if (!embedHost.isNullOrBlank() && urlOrId.contains(embedHost, ignoreCase = true)) {
            Log.d(TAG, "Input is already a MaxStream URL: $urlOrId")
            return urlOrId
        }

        val apiType = forcedApiType ?: if (
            isStayOnline ||
            urlOrId.contains("stayonline.pro", ignoreCase = true) ||
            urlOrId.contains("/msfi/", ignoreCase = true) ||
            urlOrId.contains("/msf/", ignoreCase = true)
        ) {
            "msi"
        } else {
            "ms"
        }

        val uprotId = Regex("""/ms[a-zA-Z]+/([A-Za-z0-9+/=]+)""").find(urlOrId)?.groupValues?.getOrNull(1)
            ?: urlOrId.takeIf { !it.contains("/") && it.isNotBlank() }
            ?: run {
                Log.w(TAG, "Failed to extract uprotId from input: '$urlOrId'")
                return null
            }

        Log.d(TAG, "Extracted uprotId='$uprotId', apiType='$apiType'")
        val cacheKey = "$uprotId|$apiType"
        val cached = resolvedUprotCache[cacheKey]
        val uprotConfig = getConfig()

        if (cached != null) {
            val (cachedUrl, timestamp) = cached
            val cachedVideoId = cachedUrl.substringAfterLast("/")
            if (uprotConfig?.isBlockedVideoId(cachedVideoId) == true) {
                Log.w(TAG, "resolve(): Cached URL contains blacklisted videoId='$cachedVideoId', evicting from cache")
                resolvedUprotCache.remove(cacheKey)
            } else if (System.currentTimeMillis() - timestamp < RESOLVE_CACHE_TTL_MS) {
                Log.d(TAG, "resolve(): Using cached result for $cacheKey -> $cachedUrl")
                return cachedUrl
            } else {
                resolvedUprotCache.remove(cacheKey)
            }
        }

        // 1. Try remote API resolution if enabled in uprot.enc
        if (uprotConfig?.uprotEnabled != false) {
            Log.d(TAG, "resolve(): Remote Uprot API is enabled in config, attempting API resolution...")
            val apiResult = withContext(Dispatchers.IO) { callUprotApi(uprotId, apiType) }
            if (!apiResult.isNullOrBlank()) {
                resolvedUprotCache[cacheKey] = Pair(apiResult, System.currentTimeMillis())
                Log.d(TAG, "resolve() API resolution succeeded -> $apiResult")
                return apiResult
            }
            Log.w(TAG, "resolve(): Remote Uprot API failed to resolve uprotId='$uprotId'")
        } else {
            Log.d(TAG, "resolve(): Remote Uprot API resolution is disabled in config (uprotEnabled=false)")
        }

        // 2. If API is disabled or failed, fallback to interactive UPCaptcha resolver
        if (!allowInteractive) {
            Log.d(TAG, "resolve(): Interactive UPCaptcha resolution disallowed for this call")
            return null
        }

        val targetUprotUrl = when {
            urlOrId.startsWith("http://", ignoreCase = true) || urlOrId.startsWith("https://", ignoreCase = true) -> {
                if (urlOrId.contains("uprot.net", ignoreCase = true)) {
                    urlOrId
                } else if (isStayOnline || apiType == "msi" || urlOrId.contains("/msfi/")) {
                    "https://uprot.net/msfi/$uprotId"
                } else {
                    "https://uprot.net/msf/$uprotId"
                }
            }
            isStayOnline || apiType == "msi" -> "https://uprot.net/msfi/$uprotId"
            else -> "https://uprot.net/msf/$uprotId"
        }

        Log.d(TAG, "resolve(): Falling back to UPCaptcha resolver with URL: $targetUprotUrl")
        val captchaResult = resolveWithUpCaptcha(targetUprotUrl, uprotId, apiType)
        if (!captchaResult.isNullOrBlank()) {
            resolvedUprotCache[cacheKey] = Pair(captchaResult, System.currentTimeMillis())
            Log.d(TAG, "resolve() UPCaptcha resolution succeeded -> $captchaResult")
        } else {
            Log.w(TAG, "resolve() UPCaptcha resolution was not completed or cancelled")
        }
        return captchaResult
    }

    /**
     * Executes Uprot API resolution with HMAC-SHA256, clock drift handling (MSDEC_TS),
     * and automatic remote payload refresh if needed.
     */
    fun callUprotApi(uprotId: String, apiType: String = "ms"): String? = synchronized(apiLock) {
        val cacheKey = "$uprotId|$apiType"
        val cached = resolvedUprotCache[cacheKey]
        if (cached != null) {
            val (cachedUrl, timestamp) = cached
            if (System.currentTimeMillis() - timestamp < RESOLVE_CACHE_TTL_MS) {
                Log.d(TAG, "callUprotApi(): Using cached result for $cacheKey -> $cachedUrl")
                return@synchronized cachedUrl
            } else {
                resolvedUprotCache.remove(cacheKey)
            }
        }

        val now = System.currentTimeMillis()
        val elapsed = now - lastApiCallTime
        if (lastApiCallTime > 0L && elapsed < MIN_API_INTERVAL_MS) {
            val waitTime = MIN_API_INTERVAL_MS - elapsed
            Log.d(TAG, "callUprotApi(): Throttling request for uprotId='$uprotId', waiting ${waitTime}ms to prevent IP ban...")
            try {
                Thread.sleep(waitTime)
            } catch (_: InterruptedException) {}
        }
        lastApiCallTime = System.currentTimeMillis()

        try {
            Log.d(TAG, "callUprotApi() started: uprotId='$uprotId', apiType='$apiType'")
            var videoId: String? = null
            var uprotConfig = getConfig()

            if (uprotConfig?.uprotEnabled == false) {
                Log.w(TAG, "callUprotApi(): Uprot resolution is disabled by remote config (uprotEnabled=false)")
                return null
            }

            // Direct API (attempt with automatic remote refresh if key is expired or server returns error)
            if (uprotConfig?.directEnabled != false) {
                var directAttempt = 0
                while (directAttempt < 2 && videoId == null) {
                directAttempt++

                val directBase = uprotConfig?.directApiBase?.takeIf { it.isNotBlank() } ?: Keys.getUprotDirectApiBase()
                val directKey = uprotConfig?.directKey?.takeIf { it.isNotBlank() } ?: Keys.getUprotDirectKey()
                val directUserAgent = Keys.getUprotDirectUserAgent().takeIf { it.isNotBlank() }
                    ?: uprotConfig?.directUserAgent.orEmpty()

                if (directBase.isBlank() || directKey.isBlank() || directUserAgent.isBlank()) {
                    Log.d(TAG, "Direct API skipped: directBase, directKey or directUserAgent is blank")
                    break
                }

                val endpoint = if (apiType == "msi") "api_msi_dec.php" else "api_ms_dec.php"
                val directUrl = if (directBase.contains("{url}")) {
                    val target = "${Keys.getUprotDirectApiBase()}$endpoint?fc=$uprotId&key=$directKey"
                    directBase.replace("{url}", java.net.URLEncoder.encode(target, "UTF-8"))
                } else if (directBase.contains("?url=") || directBase.endsWith("=")) {
                    val target = "${Keys.getUprotDirectApiBase()}$endpoint?fc=$uprotId&key=$directKey"
                    "$directBase${java.net.URLEncoder.encode(target, "UTF-8")}"
                } else {
                    val base = if (directBase.endsWith("/")) directBase else "$directBase/"
                    "$base$endpoint?fc=$uprotId&key=$directKey"
                }
                Log.d(TAG, "Sending Direct API request (attempt=$directAttempt, endpoint='$endpoint', uprotId='$uprotId')")
                val directReq = Request.Builder()
                    .url(directUrl)
                    .header("Accept-Language", "it")
                    .header("Sec-Fetch-Dest", "empty")
                    .header("Sec-Fetch-Mode", "no-cors")
                    .header("Sec-Fetch-Site", "none")
                    .header("User-Agent", directUserAgent)
                    .header("X-Requested-With", "")
                    .build()

                var isKeyOrAccessDenied = false
                try {
                    httpClient.newCall(directReq).execute().use { directResp ->
                        val code = directResp.code
                        val body = directResp.body?.string()?.trim().orEmpty()
                        Log.d(TAG, "Direct API response: HTTP $code, body='$body'")

                        val isHtml = body.contains("<")

                        if (!isHtml) {
                            if (body.equals("error", ignoreCase = true) ||
                                body.contains("Error: Access denied.", ignoreCase = true)
                            ) {
                                // Exact errors returned when key is incorrect, revoked, or expired:
                                // - api_msi_dec.php returns "error"
                                // - api_ms_dec.php returns "Error: Access denied."
                                isKeyOrAccessDenied = true
                                Log.w(TAG, "Direct API reported key/auth error: '$body'")
                            } else if (uprotConfig?.isBlockedVideoId(body) == true) {
                                Log.w(TAG, "Direct API returned blacklisted/honeypot videoId='$body'! Rejecting and forcing fallback to Fallback API")
                                break
                            } else if (body.isNotBlank() && !body.equals("not found", ignoreCase = true) && !body.contains(" ")) {
                                videoId = body
                                videoIdToUprotMap[body] = Pair(uprotId, apiType)
                                Log.d(TAG, "Direct API resolved valid videoId: $videoId")
                            } else {
                                Log.d(TAG, "Direct API returned non-resolvable plain text (e.g. not found): '$body'")
                            }
                        } else {
                            // If response contains HTML (e.g. Cloudflare block page, errorCode 1005),
                            // it is NOT a key/revocation error, so it should not trigger a remote refresh
                            Log.w(TAG, "Direct API returned HTML page (Cloudflare/block, not a key error): HTTP $code")
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Direct API network failure: ${e.message}")
                }

                // If Direct API returned key or access denied error ("error" or "Error: Access denied."):
                if (videoId == null && directAttempt == 1 && isKeyOrAccessDenied) {
                    val nowMs = System.currentTimeMillis()
                    val timeSinceLastRefresh = nowMs - lastDirectRefreshAttemptTime
                    if (lastDirectRefreshAttemptTime > 0L && timeSinceLastRefresh < DIRECT_REFRESH_COOLDOWN_MS) {
                        Log.d(TAG, "Direct API key error, but remote refresh cooldown active (${(DIRECT_REFRESH_COOLDOWN_MS - timeSinceLastRefresh)/1000}s remaining); skipping remote download and proceeding to fallback")
                        break
                    }

                    Log.w(TAG, "Direct API key invalid or access denied, checking remote uprot.enc for updated credentials...")
                    lastDirectRefreshAttemptTime = nowMs
                    val refreshed = refreshConfig()
                    if (refreshed != null) {
                        val newDirectBase = refreshed.directApiBase.takeIf { it.isNotBlank() } ?: Keys.getUprotDirectApiBase()
                        val newDirectKey = refreshed.directKey.takeIf { it.isNotBlank() } ?: Keys.getUprotDirectKey()
                        val newDirectUA = Keys.getUprotDirectUserAgent().takeIf { it.isNotBlank() }
                            ?: refreshed.directUserAgent.takeIf { it.isNotBlank() }
                            ?: directUserAgent

                        val hasNewDirectParams = newDirectKey != directKey || newDirectBase != directBase || newDirectUA != directUserAgent
                        if (hasNewDirectParams) {
                            Log.d(TAG, "Direct API remote config has updated credentials, retrying direct API...")
                            uprotConfig = refreshed
                        } else {
                            Log.w(TAG, "Remote config direct credentials identical to failed ones; aborting direct retry and falling back")
                            break
                        }
                    } else {
                        break
                    }
                }
            }
            } else {
                Log.d(TAG, "callUprotApi(): Direct API is disabled by remote config (directEnabled=false)")
            }
            // Fallback API (HMAC)

            if (videoId == null && uprotConfig?.fallbackEnabled != false) {

                val defaultApiBase = Keys.getUprotApiBase()
                if (uprotConfig == null) {
                    uprotConfig = getConfig()
                }

                for (refreshAttempt in 0..1) {
                    val currentConfig = uprotConfig ?: break
                    if (currentConfig.signKey.isBlank()) break

                    val effectiveApiBase = currentConfig.apiBase.ifBlank { defaultApiBase }
                    if (effectiveApiBase.isBlank()) {
                        Log.w(TAG, "Uprot API base URL is blank")
                        break
                    }

                    var tsSkew = 0L
                    var isTemporaryError = false

                    for (attempt in 0..4) {
                        val ts = System.currentTimeMillis() / 1000 + tsSkew
                        val sig = buildApiSignature(currentConfig, uprotId, apiType, ts)

                        val base = if (effectiveApiBase.contains("?")) {
                            effectiveApiBase.substringBeforeLast("/") + "/"
                        } else {
                            effectiveApiBase.trimEnd('/') + "/"
                        }
                        val encodedId = java.net.URLEncoder.encode(uprotId, "UTF-8")
                        val apiUrl = if (currentConfig.urlPattern.isNotBlank()) {
                            val urlVars = mapOf(
                                "base" to base,
                                "endpoint" to currentConfig.endpoint,
                                "pId" to currentConfig.paramId,
                                "pType" to currentConfig.paramType,
                                "pTs" to currentConfig.paramTs,
                                "pVer" to currentConfig.paramVer,
                                "pSig" to currentConfig.paramSig,
                                "id" to encodedId,
                                "id_raw" to uprotId,
                                "type" to apiType,
                                "ts" to ts.toString(),
                                "ver" to currentConfig.version.toString(),
                                "sig" to sig,
                                "sig_rev" to sig.reversed(),
                                "rev_sig" to sig.reversed(),
                            )
                            val preResolved = currentConfig.urlPattern
                                .replace("{base}", base)
                                .replace("{endpoint}", currentConfig.endpoint)
                                .replace("{pId}", currentConfig.paramId)
                                .replace("{pType}", currentConfig.paramType)
                                .replace("{pTs}", currentConfig.paramTs)
                                .replace("{pVer}", currentConfig.paramVer)
                                .replace("{pSig}", currentConfig.paramSig)
                                .replace("{id}", encodedId)
                                .replace("{id_raw}", uprotId)
                                .replace("{type}", apiType)
                                .replace("{ts}", ts.toString())
                                .replace("{ver}", currentConfig.version.toString())
                                .replace("{sig}", sig)
                                .replace("{sig_rev}", sig.reversed())
                                .replace("{rev:sig}", sig.reversed())
                            evaluateTemplate(preResolved, currentConfig, uprotId, apiType, ts, extraVars = urlVars)
                        } else {
                            "$base${currentConfig.endpoint}?${currentConfig.paramId}=$encodedId&${currentConfig.paramType}=$apiType&${currentConfig.paramTs}=$ts&${currentConfig.paramVer}=${currentConfig.version}&${currentConfig.paramSig}=$sig"
                        }

                        Log.d(TAG, "Sending dec API request (refreshAttempt=$refreshAttempt, attempt=$attempt, skew=${tsSkew}s)")

                        val reqBuilder = Request.Builder()
                            .url(apiUrl)
                            .header("User-Agent", currentConfig.userAgent)
                            .header("Accept", "application/json, text/plain, */*")
                            .header("X-Requested-With", "")
                            .header("Accept-Language", "it")

                        for ((headerName, headerVal) in currentConfig.customHeaders) {
                            reqBuilder.header(headerName, headerVal)
                        }

                        if (currentConfig.httpMethod.equals("POST", ignoreCase = true)) {
                            val postBodyContent = if (currentConfig.postBodyPattern.isNotBlank()) {
                                evaluateTemplate(currentConfig.postBodyPattern, currentConfig, uprotId, apiType, ts)
                            } else {
                                ""
                            }
                            val mediaType = if (postBodyContent.trimStart().startsWith("{") || postBodyContent.trimStart().startsWith("[")) {
                                "application/json; charset=utf-8".toMediaTypeOrNull()
                            } else {
                                "application/x-www-form-urlencoded; charset=utf-8".toMediaTypeOrNull()
                            }
                            reqBuilder.post(postBodyContent.toRequestBody(mediaType))
                        } else {
                            reqBuilder.get()
                        }
                        val req = reqBuilder.build()

                        val resp = try {
                            httpClient.newCall(req).execute()
                        } catch (e: Exception) {
                            Log.w(TAG, "Dec API network exception on attempt $attempt: ${e.message}")
                            break
                        }

                        Log.d(TAG, "Dec API response code: ${resp.code}")

                        if (!resp.isSuccessful) {
                            val errorSnippet = resp.body?.string()?.take(200)?.trim().orEmpty()
                            Log.w(TAG, "Dec API returned HTTP ${resp.code}: $errorSnippet")
                            break
                        }

                        val responseText = resp.body?.string()?.trim().orEmpty()
                        val preview = if (responseText.length > 200) responseText.take(200) + "..." else responseText
                        Log.d(TAG, "Dec API response received: length=${responseText.length}, body='$preview'")

                        val isClockSkew = attempt < 4 && (
                            (currentConfig.skewPrefix.isNotBlank() && responseText.contains(currentConfig.skewPrefix)) ||
                            responseText.matches(Regex("""^[A-Z0-9_]+[\s:]+\d+$"""))
                        )
                        if (isClockSkew) {
                            val serverTs = Regex("""\b(\d{10,})\b""").find(responseText)?.groupValues?.getOrNull(1)?.toLongOrNull()
                                ?: responseText.split(Regex("""[\s:]+""")).getOrNull(1)?.toLongOrNull()
                            if (serverTs != null) {
                                tsSkew = serverTs - System.currentTimeMillis() / 1000
                                Log.d(TAG, "Clock skew detected. Server timestamp: $serverTs, adjusting skew: ${tsSkew}s. Retrying...")
                            } else {
                                Log.w(TAG, "Received clock skew response but could not parse timestamp: '$responseText'")
                            }
                            continue
                        }

                        if (responseText.contains("error code: 1005", ignoreCase = true)) {
                            isTemporaryError = true
                            if (attempt < 4) {
                                val delayMs = 700L + attempt * 300L
                                Log.d(TAG, "Temporary API error (error code: 1005) detected on attempt $attempt. Retrying in ${delayMs}ms...")
                                try { Thread.sleep(delayMs) } catch (_: InterruptedException) {}
                                continue
                            } else {
                                Log.w(TAG, "Temporary API error (error code: 1005) persisted after $attempt attempts")
                                break
                            }
                        }

                        var candidateId = responseText.trim().trim('"', '\'')
                        if (currentConfig.responseRegex.isNotBlank()) {
                            val regexMatch = Regex(currentConfig.responseRegex).find(candidateId)
                            if (regexMatch != null && regexMatch.groupValues.size > 1) {
                                candidateId = regexMatch.groupValues[1].trim().trim('"', '\'')
                            }
                        } else if (candidateId.startsWith("{") && candidateId.endsWith("}")) {
                            runCatching {
                                val json = JSONObject(candidateId)
                                val parsed = listOf("id", "data", "videoId", "video_id", "result", "url", "stream")
                                    .firstNotNullOfOrNull { json.optString(it).takeIf { s -> s.isNotBlank() } }
                                if (parsed != null) {
                                    candidateId = parsed.trim().trim('"', '\'')
                                }
                            }
                        }

                        if (currentConfig.isBlockedVideoId(candidateId)) {
                            Log.w(TAG, "Dec API returned blacklisted videoId='$candidateId'! Rejecting.")
                            break
                        } else if (candidateId.isNotBlank() && !candidateId.contains("<") && !candidateId.contains(" ")) {
                            videoId = candidateId
                            videoIdToUprotMap[candidateId] = Pair(uprotId, apiType)
                            Log.d(TAG, "Extracted valid videoId: $videoId")
                        } else {
                            Log.w(TAG, "Response text is not a valid videoId: '$preview'")
                        }
                        break
                    }

                    if (videoId != null) break

                    if (isTemporaryError) {
                        Log.d(TAG, "Temporary error (error code: 1005) occurred; skipping remote config refresh")
                        break
                    }

                    if (refreshAttempt == 0) {
                        Log.d(TAG, "Initial dec attempt failed; triggering remote config refresh...")
                        val refreshed = refreshConfig()
                        if (refreshed != null && (refreshed.version != currentConfig.version || refreshed.signKey != currentConfig.signKey)) {
                            Log.d(TAG, "Remote config updated with new parameters, retrying dec API...")
                            uprotConfig = refreshed
                        } else {
                            Log.w(TAG, "Remote config was not updated or identical to current, aborting retry")
                            break
                        }
                    }
                }
            }

            if (videoId != null && uprotConfig?.isBlockedVideoId(videoId) == true) {
                Log.w(TAG, "Resolved videoId='$videoId' is blacklisted! Aborting resolution.")
                videoId = null
            }

            val finalUrl = videoId?.let { id ->
                val embedBase = getMaxstreamEmbedBase()
                if (!embedBase.isNullOrBlank()) {
                    val base = if (embedBase.endsWith("/")) embedBase else "$embedBase/"
                    "$base$id"
                } else {
                    Log.w(TAG, "Cannot format Maxstream URL for videoId='$id': embedBase is not available (remote fetch failed and no local cache)")
                    null
                }
            }
            if (finalUrl != null) {
                resolvedUprotCache[cacheKey] = Pair(finalUrl, System.currentTimeMillis())
            }
            finalUrl
        } catch (e: Exception) {
            Log.e(TAG, "Error resolving Uprot API: ${e.message}", e)
            null
        }
    }

    private fun buildApiSignature(config: Config, uprotId: String, apiType: String, ts: Long): String {
        if (config.jsSign.isNotBlank()) {
            try {
                val jsSig = evaluateJsSignature(config.jsSign, uprotId, config.signKey, ts, apiType)
                if (jsSig.isNotBlank()) {
                    Log.d(TAG, "buildApiSignature(): Signature successfully generated via JS Engine: $jsSig")
                    return jsSig
                }
            } catch (e: Exception) {
                Log.w(TAG, "buildApiSignature(): JS signature evaluation failed, falling back: ${e.message}")
            }
        }

        if (config.msgFormat.isNotBlank()) {
            try {
                val shouldReverseFinal = config.msgFormat.startsWith("{rev:") && config.msgFormat.endsWith("}")
                val cleanFormat = if (shouldReverseFinal) config.msgFormat.substring(5, config.msgFormat.length - 1) else config.msgFormat
                val formattedMsg = evaluateTemplate(cleanFormat, config, uprotId, apiType, ts)
                val effectiveKey = if (config.signKeyFormat.isNotBlank()) {
                    evaluateTemplate(config.signKeyFormat, config, uprotId, apiType, ts)
                } else {
                    config.signKey
                }
                val rawSig = hmac(formattedMsg, effectiveKey, config.signAlgo)
                val finalSig = if (config.sigFormat.isNotBlank()) {
                    val sigVars = mapOf(
                        "sig" to rawSig,
                        "raw_sig" to rawSig,
                        "sig_rev" to rawSig.reversed(),
                        "eff_key" to effectiveKey,
                        "effective_key" to effectiveKey
                    )
                    evaluateTemplate(config.sigFormat, config, uprotId, apiType, ts, extraVars = sigVars)
                } else if (shouldReverseFinal) {
                    rawSig.reversed()
                } else {
                    rawSig
                }
                return finalSig
            } catch (e: Exception) {
                Log.w(TAG, "buildApiSignature(): Dynamic format evaluation failed, falling back to default: ${e.message}")
            }
        }

        return buildDefaultSignature(config, uprotId, apiType, ts)
    }

    private fun evaluateTemplate(
        initialTemplate: String,
        config: Config,
        uprotId: String,
        apiType: String,
        ts: Long,
        maxPasses: Int = 20,
        extraVars: Map<String, String> = emptyMap()
    ): String {
        var format = initialTemplate

        val varsMap = mutableMapOf<String, String>(
            "key" to config.signKey,
            "id" to uprotId,
            "id_rev" to uprotId.reversed(),
            "ts" to ts.toString(),
            "ts_rev" to ts.toString().reversed(),
            "type" to apiType,
            "len" to uprotId.length.toString(),
            "salt" to config.salt
        )
        varsMap.putAll(extraVars)

        // Lazy cached helpers for legacy formulas
        val innerVal by lazy { hmacSHA256(apiType, config.signKey) }
        val innerIdVal by lazy { hmacSHA256(uprotId, config.signKey) }

        fun resolveVar(name: String): String = when (name) {
            "inner" -> innerVal
            "inner_id" -> innerIdVal
            else -> varsMap[name] ?: name
        }

        // Multi-pass expression evaluator
        for (pass in 0 until maxPasses) {
            val prev = format

            // 1. Generic Hash Functions: {md5:...}, {sha256:...}, {hash:algo:...}, {hmac:...:...}
            format = Regex("""\{md5:([^{}:]+)\}""").replace(format) { match ->
                digest(resolveVar(match.groupValues[1]), "MD5")
            }
            format = Regex("""\{sha256:([^{}:]+)\}""").replace(format) { match ->
                digest(resolveVar(match.groupValues[1]), "SHA-256")
            }
            format = Regex("""\{hash:(md5|sha1|sha256|sha512):([^{}:]+)\}""", RegexOption.IGNORE_CASE).replace(format) { match ->
                digest(resolveVar(match.groupValues[2]), match.groupValues[1])
            }
            format = Regex("""\{hmac:([^{}:]+):([^{}:]+)(?::(-?\d+)(?::(\d+))?)?\}""").replace(format) { match ->
                val mVal = resolveVar(match.groupValues[1])
                val kVal = resolveVar(match.groupValues[2])
                val fullHash = hmac(mVal, kVal, config.signAlgo)
                val rawStart = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull()
                val len = match.groupValues[4].takeIf { it.isNotEmpty() }?.toIntOrNull()
                if (rawStart != null) {
                    val start = if (rawStart < 0) (fullHash.length + rawStart).coerceAtLeast(0) else rawStart
                    val end = if (len != null) (start + len).coerceAtMost(fullHash.length) else fullHash.length
                    if (start < fullHash.length) fullHash.substring(start, end) else ""
                } else {
                    fullHash
                }
            }

            // 2. String Filters: {rev:...}, {upper:...}, {lower:...}, {b64:...}, {b64dec:...}, {len:...}, {code:...:...}, {replace:...:...:...}, {hexadd:...:...}
            format = Regex("""\{hexadd:([^{}:]+):([^{}:]+)\}""").replace(format) { match ->
                val e = resolveVar(match.groupValues[1])
                val t = resolveVar(match.groupValues[2])
                val sb = StringBuilder()
                for (i in 0 until e.length) {
                    val digitE = try { java.lang.Integer.parseInt(e[i].toString(), 16) } catch (_: Exception) { 0 }
                    val digitT = if (t.isNotEmpty()) try { java.lang.Integer.parseInt(t[i % t.length].toString(), 16) } catch (_: Exception) { 0 } else 0
                    val sum = (digitE + digitT) % 16
                    sb.append(java.lang.Integer.toHexString(sum))
                }
                sb.toString()
            }
            format = Regex("""\{rev:([^{}:]+)\}""").replace(format) { match ->
                resolveVar(match.groupValues[1]).reversed()
            }
            format = Regex("""\{upper:([^{}:]+)\}""").replace(format) { match ->
                resolveVar(match.groupValues[1]).uppercase()
            }
            format = Regex("""\{lower:([^{}:]+)\}""").replace(format) { match ->
                resolveVar(match.groupValues[1]).lowercase()
            }
            format = Regex("""\{b64:([^{}:]+)\}""").replace(format) { match ->
                Base64.encodeToString(resolveVar(match.groupValues[1]).toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            }
            format = Regex("""\{b64dec:([^{}:]+)\}""").replace(format) { match ->
                try { String(Base64.decode(resolveVar(match.groupValues[1]).trim(), Base64.DEFAULT), Charsets.UTF_8) } catch (_: Exception) { "" }
            }
            format = Regex("""\{len:([^{}:]+)\}""").replace(format) { match ->
                resolveVar(match.groupValues[1]).length.toString()
            }
            format = Regex("""\{code:([^{}:]+):(\d+)\}""").replace(format) { match ->
                val src = resolveVar(match.groupValues[1])
                val idx = match.groupValues[2].toIntOrNull() ?: 0
                if (idx < src.length) src[idx].code.toString() else "0"
            }
            format = Regex("""\{replace:([^{}:]+):([^{}:]+):([^{}:]+)\}""").replace(format) { match ->
                resolveVar(match.groupValues[1]).replace(match.groupValues[2], match.groupValues[3])
            }

            // 3. Generic Slices: {var:start:len} or {var:start} (supports negative start like slice(-4))
            format = Regex("""\{([a-zA-Z0-9_]+):(-?\d+)(?::(\d+))?\}""").replace(format) { match ->
                val vName = match.groupValues[1]
                val rawStart = match.groupValues[2].toIntOrNull() ?: 0
                val lenArg = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull()
                val sourceStr = resolveVar(vName)
                val start = if (rawStart < 0) (sourceStr.length + rawStart).coerceAtLeast(0) else rawStart
                val end = if (lenArg != null) (start + lenArg).coerceAtMost(sourceStr.length) else sourceStr.length
                if (start < sourceStr.length) sourceStr.substring(start, end) else ""
            }

            // 4. Modulo, Bitwise and Arithmetic: %, /, +, -, *, ^, &, |, <<, >>
            // Supports numeric literals and variables (e.g. {ts%len}, {ts+len})
            format = Regex("""\{([a-zA-Z0-9_]+)([%/\+\-\ *\^&|]|<<|>>)([a-zA-Z0-9_]+)\}""").replace(format) { match ->
                val vName = match.groupValues[1]
                val op = match.groupValues[2]
                val rawOperand = match.groupValues[3]
                val operand = rawOperand.toLongOrNull() ?: resolveVar(rawOperand).toLongOrNull() ?: 1L
                val baseVal = when (vName) {
                    "ts" -> ts
                    "len" -> uprotId.length.toLong()
                    else -> resolveVar(vName).toLongOrNull() ?: 0L
                }
                val res = when (op) {
                    "%" -> if (operand != 0L) baseVal % operand else 0L
                    "/" -> if (operand != 0L) baseVal / operand else 0L
                    "+" -> baseVal + operand
                    "-" -> baseVal - operand
                    "*" -> baseVal * operand
                    "^" -> baseVal xor operand
                    "&" -> baseVal and operand
                    "|" -> baseVal or operand
                    "<<" -> baseVal shl operand.toInt()
                    ">>" -> baseVal shr operand.toInt()
                    else -> baseVal
                }
                res.toString()
            }

            // 5. Universal Conditional Operator (supports compound and/or logic):
            // [if: <condition> then <truePart> else <falsePart>]
            val condRegex = Regex("""\[if:\s*([^\[\]]+?)\s+then\s+([^\[\]]+?)\s+else\s+([^\[\]]+?)\]""")
            format = condRegex.replace(format) { match ->
                val fullCond = match.groupValues[1].trim()
                val truePart = match.groupValues[2]
                val falsePart = match.groupValues[3]

                val isConditionMet = evaluateCondition(fullCond, ts, uprotId, ::resolveVar)
                if (isConditionMet) truePart else falsePart
            }

            // 6. Direct variable replacements
            for ((k, v) in varsMap) {
                format = format.replace("{$k}", v)
            }
            if (format.contains("{inner}")) format = format.replace("{inner}", innerVal)
            if (format.contains("{inner_id}")) format = format.replace("{inner_id}", innerIdVal)

            if (format == prev) break
        }

        return format
    }

    private fun evaluateCondition(
        fullCond: String,
        ts: Long,
        uprotId: String,
        resolveVar: (String) -> String
    ): Boolean {
        // Compound conditions: split by '||' or ' or '
        val orParts = if (fullCond.contains("||")) fullCond.split("||") else if (fullCond.contains(" or ")) fullCond.split(" or ") else listOf(fullCond)
        for (orClause in orParts) {
            val andParts = if (orClause.contains("&&")) orClause.split("&&") else if (orClause.contains(" and ")) orClause.split(" and ") else listOf(orClause)
            val andMet = andParts.all { clause ->
                evaluateSingleCondition(clause.trim(), ts, uprotId, resolveVar)
            }
            if (andMet) return true
        }
        return false
    }

    private fun evaluateSingleCondition(
        clause: String,
        ts: Long,
        uprotId: String,
        resolveVar: (String) -> String
    ): Boolean {
        val opMatch = Regex("""(==|!=|<=|>=|<|>)""").find(clause) ?: return false
        val op = opMatch.value
        val leftExpr = clause.substring(0, opMatch.range.first).trim()
        val rightExpr = clause.substring(opMatch.range.last + 1).trim()

        fun evalOperand(expr: String): Any {
            val trimmed = expr.trim()
            for (opChar in listOf("<<", ">>", "%", "/", "+", "-", "*", "^", "&", "|")) {
                if (trimmed.contains(opChar)) {
                    val p = trimmed.split(opChar, limit = 2)
                    val lRes = evalOperand(p[0])
                    val rRes = evalOperand(p[1])
                    val base = when (lRes) {
                        is Long -> lRes
                        is Number -> lRes.toLong()
                        else -> lRes.toString().toLongOrNull() ?: 0L
                    }
                    val operand = when (rRes) {
                        is Long -> rRes
                        is Number -> rRes.toLong()
                        else -> rRes.toString().toLongOrNull() ?: 1L
                    }
                    return when (opChar) {
                        "%" -> if (operand != 0L) base % operand else 0L
                        "/" -> if (operand != 0L) base / operand else 0L
                        "+" -> base + operand
                        "-" -> base - operand
                        "*" -> base * operand
                        "^" -> base xor operand
                        "&" -> base and operand
                        "|" -> base or operand
                        "<<" -> base shl operand.toInt()
                        ">>" -> base shr operand.toInt()
                        else -> base
                    }
                }
            }
            if (trimmed.contains(":")) {
                val parts = trimmed.split(":")
                val src = resolveVar(parts[0])
                val idx = parts.getOrNull(1)?.toIntOrNull() ?: 0
                val third = parts.getOrNull(2)
                val fourth = parts.getOrNull(3)
                val len = third?.toIntOrNull()
                val mode = if (len != null) fourth else third
                val subLen = len ?: 1
                return if (idx < src.length) {
                    val sub = src.substring(idx, (idx + subLen).coerceAtMost(src.length))
                    if (mode == "hex") {
                        try { java.lang.Long.parseLong(sub, 16) } catch (_: Exception) { 0L }
                    } else {
                        sub.firstOrNull()?.code?.toLong() ?: 0L
                    }
                } else 0L
            }
            if (trimmed == "ts") return ts
            if (trimmed == "len") return uprotId.length.toLong()
            val num = trimmed.toLongOrNull()
            if (num != null) return num
            return resolveVar(trimmed)
        }

        val lVal = evalOperand(leftExpr)
        val rVal = evalOperand(rightExpr)

        return if (lVal is Long && rVal is Long) {
            when (op) {
                "==" -> lVal == rVal
                "!=" -> lVal != rVal
                "<=" -> lVal <= rVal
                ">=" -> lVal >= rVal
                "<" -> lVal < rVal
                ">" -> lVal > rVal
                else -> false
            }
        } else {
            when (op) {
                "==" -> lVal.toString() == rVal.toString()
                "!=" -> lVal.toString() != rVal.toString()
                else -> false
            }
        }
    }

    private fun digest(message: String, algorithm: String = "SHA-256"): String {
        val standardAlgo = when (algorithm.uppercase()) {
            "MD5" -> "MD5"
            "SHA1", "SHA-1" -> "SHA-1"
            "SHA512", "SHA-512" -> "SHA-512"
            else -> "SHA-256"
        }
        val digest = MessageDigest.getInstance(standardAlgo)
        return digest.digest(message.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun buildDefaultSignature(config: Config, uprotId: String, apiType: String, ts: Long): String {
        val msg = if (config.salt.isNotBlank()) {
            "${ts.toString().reversed()}_${uprotId.reversed()}_${apiType}_${uprotId.length}_${config.salt}"
        } else {
            "$uprotId|$apiType|$ts"
        }
        return hmacSHA256(msg, config.signKey)
    }

    private fun evaluateJsSignature(jsCode: String, id: String, key: String, ts: Long, apiType: String): String {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return ""
        }
        val context = try { StreamFlixApp.instance } catch (_: Exception) { null } ?: return ""
        val latch = java.util.concurrent.CountDownLatch(1)
        var result = ""
        Handler(Looper.getMainLooper()).post {
            try {
                val webView = WebView(context)
                webView.settings.javaScriptEnabled = true
                webView.addJavascriptInterface(object {
                    @android.webkit.JavascriptInterface
                    fun hmac(m: String, k: String): String = hmacSHA256(m, k)

                    @android.webkit.JavascriptInterface
                    fun sha256(m: String): String = digest(m, "SHA-256")

                    @android.webkit.JavascriptInterface
                    fun md5(m: String): String = digest(m, "MD5")
                }, "_nativeCrypto")

                val wrappedScript = """
                    (function() {
                        try {
                            const hmac = (m, k) => String(_nativeCrypto.hmac(String(m), String(k)));
                            const sha256 = (m) => String(_nativeCrypto.sha256(String(m)));
                            const md5 = (m) => String(_nativeCrypto.md5(String(m)));

                            $jsCode

                            if (typeof sign === 'function') {
                                return String(sign('$id', '$key', $ts, '$apiType'));
                            }
                            if (typeof calculateSig === 'function') {
                                return String(calculateSig('$id', '$key', $ts, '$apiType'));
                            }
                            if (typeof resolveMs === 'function') {
                                return String(resolveMs('$id', '$apiType', $ts, '$key'));
                            }
                            return "";
                        } catch(e) {
                            return "ERROR:" + e;
                        }
                    })();
                """.trimIndent()
                webView.evaluateJavascript(wrappedScript) { res ->
                    try {
                        val raw = res?.trim() ?: ""
                        result = if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) {
                            raw.substring(1, raw.length - 1).replace("\\\"", "\"")
                        } else if (raw != "null") {
                            raw
                        } else {
                            ""
                        }
                    } finally {
                        try { webView.destroy() } catch (_: Exception) {}
                        latch.countDown()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "evaluateJsSignature post failed: ${e.message}")
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        return if (result.startsWith("ERROR:")) {
            Log.w(TAG, "evaluateJsSignature JS runtime error: $result")
            ""
        } else {
            result
        }
    }

    private fun hmac(message: String, key: String, algorithm: String = "SHA256"): String {
        val standardAlgo = when (algorithm.uppercase().replace("-", "")) {
            "MD5", "HMACMD5" -> "HmacMD5"
            "SHA1", "HMACSHA1" -> "HmacSHA1"
            "SHA512", "HMACSHA512" -> "HmacSHA512"
            else -> "HmacSHA256"
        }
        val mac = Mac.getInstance(standardAlgo)
        val secretKey = SecretKeySpec(key.toByteArray(Charsets.UTF_8), standardAlgo)
        mac.init(secretKey)
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun hmacSHA256(message: String, key: String): String = hmac(message, key, "SHA256")

    /**
     * Returns the Uprot configuration (version and signKey).
     * 1. Uses in-memory cachedConfig if present.
     * 2. Uses local persistent storage (UserPreferences) if present.
     * 3. If absent, performs a refresh by downloading and decrypting the remote payload.
     */
    fun getConfig(forceRefresh: Boolean = false): Config? {
        val now = System.currentTimeMillis()
        val lastFetched = runCatching { UserPreferences.uprotConfigLastFetchedAt }.getOrDefault(0L)
        val isCacheExpired = forceRefresh || (now - lastFetched > CONFIG_CACHE_TTL_MS)

        if (!isCacheExpired) {
            cachedConfig?.let {
                Log.d(TAG, "getConfig(): Using in-memory cached config")
                return it
            }

            val jsonStr = runCatching { UserPreferences.uprotConfigJson }.getOrNull()
            if (!jsonStr.isNullOrBlank()) {
                val parsed = parseConfigJson(jsonStr)
                if (parsed != null) {
                    Log.d(TAG, "getConfig(): Loaded valid config from UserPreferences")
                    cachedConfig = parsed
                    return parsed
                }
            }
        }

        Log.d(TAG, "getConfig(): Config expired or missing (isCacheExpired=$isCacheExpired), initiating remote refresh...")
        val refreshed = refreshConfig()
        if (refreshed != null) {
            return refreshed
        }

        // Remote refresh failed (e.g. offline/network failure). Fallback to local cached config if present
        Log.w(TAG, "getConfig(): Remote refresh failed, falling back to local cached config if available")
        cachedConfig?.let { return it }
        val jsonStr = runCatching { UserPreferences.uprotConfigJson }.getOrNull()
        if (!jsonStr.isNullOrBlank()) {
            val parsed = parseConfigJson(jsonStr)
            if (parsed != null) {
                cachedConfig = parsed
                return parsed
            }
        }

        return null
    }

    /**
     * Downloads and decrypts the remote configuration using the AES key protected in C++/NDK.
     * Saves decrypted parameters in memory and in UserPreferences.
     */
    @Synchronized
    fun refreshConfig(): Config? {
        Log.d(TAG, "refreshConfig(): Fetching payload from $UPROT_CONFIG_URL")
        return try {
            val req = Request.Builder()
                .url("$UPROT_CONFIG_URL?t=${System.currentTimeMillis()}")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/156.0.0.0 Safari/537.36")
                .header("Accept", "text/plain, */*")
                .build()

            val responseBody = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Remote Uprot config download failed: HTTP ${resp.code}")
                    return null
                }
                resp.body?.string().orEmpty().trim()
            }

            if (responseBody.isBlank()) {
                Log.w(TAG, "Remote Uprot config response body is blank")
                return null
            }
            Log.d(TAG, "refreshConfig(): Remote payload downloaded (length=${responseBody.length})")

            val (decrypted, rawJson) = decryptConfig(responseBody) ?: run {
                Log.w(TAG, "refreshConfig(): Failed to decrypt remote payload")
                return null
            }

            cachedConfig = decrypted
            runCatching {
                UserPreferences.uprotConfigJson = rawJson
                UserPreferences.uprotConfigLastFetchedAt = System.currentTimeMillis()
            }

            Log.d(TAG, "Remote config successfully refreshed and stored")
            decrypted
        } catch (e: Exception) {
            Log.e(TAG, "Error refreshing remote config: ${e.message}", e)
            null
        }
    }

    /**
     * Decrypts a Base64 string containing [IV (16 bytes) + AES-256-CBC ciphertext].
     * The 256-bit AES key is securely retrieved from the native C++ NDK layer.
     */
    fun decryptConfig(base64Payload: String): Pair<Config, String>? {
        val hexKey = Keys.getUprotAesKey().takeIf { it.isNotBlank() } ?: run {
            Log.w(TAG, "decryptConfig(): Uprot AES key from Keys is blank")
            return null
        }
        return try {
            val raw = Base64.decode(base64Payload.trim(), Base64.DEFAULT)
            if (raw.size <= 16) {
                Log.w(TAG, "decryptConfig(): Encrypted payload too short (size=${raw.size})")
                return null
            }

            val iv = raw.copyOfRange(0, 16)
            val ciphertext = raw.copyOfRange(16, raw.size)

            val keyBytes = hexKey.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val secretKey = SecretKeySpec(keyBytes, "AES")

            val cipher = Cipher.getInstance("AES/CBC/PKCS7Padding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, IvParameterSpec(iv))

            val decryptedJson = String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            val config = parseConfigJson(decryptedJson)
            if (config != null) {
                Log.d(TAG, "decryptConfig(): Payload successfully decrypted")
                Pair(config, decryptedJson)
            } else {
                Log.w(TAG, "decryptConfig(): Decrypted payload invalid or missing required parameters")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error decrypting AES payload: ${e.message}", e)
            null
        }
    }

    private fun parseConfigJson(jsonStr: String): Config? {
        return try {
            val json = JSONObject(jsonStr)
            val version = json.optInt("version", 0)
            val signKey = json.optString("signKey", "")
            val endpoint = json.optString("endpoint", "")
            val paramId = json.optString("paramId", "")
            val paramType = json.optString("paramType", "")
            val paramTs = json.optString("paramTs", "")
            val paramVer = json.optString("paramVer", "")
            val paramSig = json.optString("paramSig", "")
            val skewPrefix = json.optString("skewPrefix", "")
            val userAgent = json.optString("userAgent", "").trim()
            val apiBase = json.optString("apiBase", "").trim()
            val salt = json.optString("salt", "").trim()
            val msgFormat = json.optString("msgFormat", "").trim()
            val directApiBase = json.optString("directApiBase", "").trim()
            val directKey = json.optString("directKey", "").trim()
            val directUserAgent = json.optString("directUserAgent", "").trim()
            val uprotEnabled = json.optBoolean("uprotEnabled", true)
            val directEnabled = json.optBoolean("directEnabled", true)
            val fallbackEnabled = json.optBoolean("fallbackEnabled", true)
            val urlPattern = json.optString("urlPattern", "").trim()
            val httpMethod = json.optString("httpMethod", "GET").trim().uppercase()
            val signKeyFormat = json.optString("signKeyFormat", "").trim()
            val postBodyPattern = json.optString("postBodyPattern", "").trim()
            val responseRegex = json.optString("responseRegex", "").trim()
            val sigFormat = json.optString("sigFormat", "").trim()
            val signAlgo = json.optString("signAlgo", "SHA256").trim().uppercase()
            val jsSign = json.optString("jsSign", "").trim()

            val customHeadersMap = mutableMapOf<String, String>()
            val headersObj = json.optJSONObject("customHeaders")
            if (headersObj != null) {
                for (key in headersObj.keys()) {
                    val value = headersObj.optString(key, "").trim()
                    if (value.isNotBlank()) {
                        customHeadersMap[key] = value
                    }
                }
            }

            val blockedIdsList = mutableListOf<String>()
            val blockedArray = json.optJSONArray("blockedIds")
            if (blockedArray != null) {
                for (i in 0 until blockedArray.length()) {
                    val item = blockedArray.optString(i, "").trim()
                    if (item.isNotBlank()) {
                        blockedIdsList.add(item)
                    }
                }
            }

            if (version > 0 &&
                signKey.isNotBlank() &&
                endpoint.isNotBlank() &&
                paramId.isNotBlank() &&
                paramType.isNotBlank() &&
                paramTs.isNotBlank() &&
                paramVer.isNotBlank() &&
                paramSig.isNotBlank() &&
                userAgent.isNotBlank()
            ) {
                Config(
                    version = version,
                    signKey = signKey,
                    endpoint = endpoint,
                    paramId = paramId,
                    paramType = paramType,
                    paramTs = paramTs,
                    paramVer = paramVer,
                    paramSig = paramSig,
                    skewPrefix = skewPrefix,
                    userAgent = userAgent,
                    apiBase = apiBase,
                    salt = salt,
                    msgFormat = msgFormat,
                    directApiBase = directApiBase,
                    directKey = directKey,
                    directUserAgent = directUserAgent,
                    uprotEnabled = uprotEnabled,
                    directEnabled = directEnabled,
                    fallbackEnabled = fallbackEnabled,
                    blockedIds = blockedIdsList,
                    urlPattern = urlPattern,
                    httpMethod = httpMethod,
                    customHeaders = customHeadersMap,
                    signKeyFormat = signKeyFormat,
                    postBodyPattern = postBodyPattern,
                    responseRegex = responseRegex,
                    sigFormat = sigFormat,
                    signAlgo = signAlgo,
                    jsSign = jsSign,
                )
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Retrieves the current MaxStream embed base URL.
     * 1. Uses in-memory cachedMaxstreamEmbedBase if present.
     * 2. Uses local persistent storage (UserPreferences) if present.
     * 3. If absent, performs a refresh by downloading maxstream_embed.json from git.gay.
     * Refreshed only if absent or upon receiving a 404 error during playback.
     */
    fun getMaxstreamEmbedBase(): String? {
        cachedMaxstreamEmbedBase?.let {
            Log.d(TAG, "getMaxstreamEmbedBase(): Using in-memory cached embed base")
            return it
        }

        val saved = runCatching { UserPreferences.maxstreamEmbedBase }.getOrNull()
        if (!saved.isNullOrBlank()) {
            Log.d(TAG, "getMaxstreamEmbedBase(): Loaded valid embed base from UserPreferences")
            cachedMaxstreamEmbedBase = saved
            return saved
        }

        Log.d(TAG, "getMaxstreamEmbedBase(): No valid local embed base available, initiating remote refresh...")
        return refreshMaxstreamEmbedBase()
    }

    /**
     * Fetches the dynamic MaxStream embed base URL from maxstream_embed.json on git.gay.
     * Expects a JSON with the "url" property.
     * Updates memory cache and local persistent storage (UserPreferences).
     */
    @Synchronized
    fun refreshMaxstreamEmbedBase(): String? {
        Log.d(TAG, "refreshMaxstreamEmbedBase(): Fetching from $MAXSTREAM_EMBED_CONFIG_URL")
        return try {
            val req = Request.Builder()
                .url("$MAXSTREAM_EMBED_CONFIG_URL?t=${System.currentTimeMillis()}")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/156.0.0.0 Safari/537.36")
                .header("Accept", "application/json, text/plain, */*")
                .build()

            val responseBody = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Remote Maxstream embed config download failed: HTTP ${resp.code}")
                    return null
                }
                resp.body?.string().orEmpty().trim()
            }

            if (responseBody.isBlank()) {
                Log.w(TAG, "Remote Maxstream embed config response body is blank")
                return null
            }

            val json = JSONObject(responseBody)
            val raw = json.optString("url").trim()

            if (raw.isNotBlank()) {
                val fullUrl = if (raw.startsWith("http://") || raw.startsWith("https://")) {
                    raw
                } else {
                    "https://$raw"
                }
                val normalizedUrl = if (fullUrl.endsWith("/")) fullUrl else "$fullUrl/"
                val oldBase = cachedMaxstreamEmbedBase ?: runCatching { UserPreferences.maxstreamEmbedBase }.getOrNull()
                cachedMaxstreamEmbedBase = normalizedUrl
                if (oldBase != normalizedUrl) {
                    runCatching {
                        UserPreferences.maxstreamEmbedBase = normalizedUrl
                    }
                    Log.d(TAG, "Remote Maxstream embed base updated: $normalizedUrl")
                } else {
                    Log.d(TAG, "Remote Maxstream embed base unchanged: $normalizedUrl")
                }
                normalizedUrl
            } else {
                Log.w(TAG, "Remote Maxstream embed config JSON did not contain 'url': '$responseBody'")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching remote Maxstream embed base: ${e.message}", e)
            null
        }
    }

    /**
     * Called when Maxstream indicates the video was expired or deleted
     * (often caused by an outdated user-agent producing a fake honeypot video ID).
     * Refreshes uprot.enc from remote and re-resolves the uprot ID with the new user-agent/config.
     */
    fun invalidateCacheByVideoId(videoId: String) {
        val mapping = videoIdToUprotMap[videoId]
        if (mapping != null) {
            val (uprotId, apiType) = mapping
            resolvedUprotCache.remove("$uprotId|$apiType")
            Log.d(TAG, "invalidateCacheByVideoId(): Invalidate cache for $uprotId|$apiType (videoId=$videoId)")
        }
    }

    /**
     * Called when Maxstream indicates the video was expired or deleted.
     * Refreshes uprot.enc from remote and re-resolves the uprot ID with the new user-agent/config.
     */
    suspend fun reResolveOnExpired(videoId: String): String? {
        Log.w(TAG, "reResolveOnExpired() triggered for videoId='$videoId'")
        val refreshed = refreshConfig()
        if (refreshed != null) {
            cachedConfig = refreshed
        }
        val (uprotId, apiType) = videoIdToUprotMap[videoId] ?: run {
            Log.w(TAG, "reResolveOnExpired(): videoId '$videoId' not found in cache map")
            return null
        }
        resolvedUprotCache.remove("$uprotId|$apiType")

        val newUrl = resolve(uprotId, isStayOnline = (apiType == "msi"), forcedApiType = apiType)
        if (newUrl.isNullOrBlank()) {
            Log.w(TAG, "reResolveOnExpired(): Re-resolution produced null or empty URL")
            resolvedUprotCache.remove("$uprotId|$apiType")
            return null
        }
        val newVideoId = newUrl.substringBefore("?").trimEnd('/').substringAfterLast('/')
        if (newVideoId == videoId) {
            Log.w(TAG, "reResolveOnExpired(): Re-resolution produced same videoId ('$newVideoId')")
            resolvedUprotCache.remove("$uprotId|$apiType")
            return null
        }
        resolvedUprotCache["$uprotId|$apiType"] = Pair(newUrl, System.currentTimeMillis())
        Log.i(TAG, "reResolveOnExpired() succeeded -> $newUrl")
        return newUrl
    }

    private suspend fun resolveWithUpCaptcha(
        uprotUrl: String,
        uprotId: String,
        apiType: String
    ): String? {
        val initialHtml = withContext(Dispatchers.IO) { fetchPage(uprotUrl) }
        if (initialHtml.isBlank()) {
            Log.w(TAG, "resolveWithUpCaptcha: Failed to fetch initial page from $uprotUrl")
            return null
        }

        if (isRateLimited(initialHtml)) {
            Log.w(TAG, "resolveWithUpCaptcha: Initial page returned rate limit exceeded! Skipping Maxstream.")
            return null
        }

        val immediateSuccessLink = extractUprotsSuccessLink(initialHtml)
        if (!immediateSuccessLink.isNullOrBlank()) {
            Log.i(TAG, "resolveWithUpCaptcha: Already solved or direct success link found: $immediateSuccessLink")
            return withContext(Dispatchers.IO) {
                when (val result = resolveMaxstreamLink(immediateSuccessLink, uprotUrl, uprotId, apiType)) {
                    is MaxstreamResolveResult.Success -> result.finalEmbedUrl
                    is MaxstreamResolveResult.NeedsCaptcha -> showUpCaptchaDialog(result.pageUrl, uprotId, apiType, result.challenge)
                    is MaxstreamResolveResult.RateLimited -> {
                        Log.w(TAG, "resolveWithUpCaptcha: Maxstream rate limit exceeded for the past hour. Skipping Maxstream.")
                        null
                    }
                    is MaxstreamResolveResult.Failed -> null
                }
            }
        }

        val challenge = parseCaptchaPage(initialHtml)
        if (challenge == null || challenge.cells.isEmpty()) {
            Log.w(TAG, "resolveWithUpCaptcha: Could not parse challenge from $uprotUrl")
            return null
        }

        return showUpCaptchaDialog(uprotUrl, uprotId, apiType, challenge)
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
            Log.e(TAG, "fetchPage error for $url: ${e.message}")
            ""
        }
    }

    private fun parseCaptchaPage(html: String): UpCaptchaChallenge? {
        if (!html.contains("upcaptcha-", ignoreCase = true)) {
            return null
        }

        val keyword = Regex("""class=["']upcaptcha-header["'][\s\S]*?<strong>(.*?)</strong>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)?.trim()
            ?: Regex("""<strong>(.*?)</strong>""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.trim()
            ?: ""

        val instruction = Regex("""class=["']upcaptcha-header["'][\s\S]*?<span>(.*?)</span>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)?.trim()
            ?: ""

        val payloadParamName = Regex("""name=["'](upcapt_[a-zA-Z0-9_]+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)
            ?: Regex("""id=["']upcaptcha-response["'][^>]*name=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)
            ?: "upcaptcha-response"

        val cellRegex = Regex(
            """<div[^>]*data-idx=["']?(\d+)["']?[^>]*>[\s\S]*?<img[^>]*src=["']data:image/[^;]+;base64,([A-Za-z0-9+/=]+)["']""",
            RegexOption.IGNORE_CASE
        )

        val cells = mutableListOf<UpCaptchaCell>()
        for (match in cellRegex.findAll(html)) {
            val idx = match.groupValues[1]
            val b64 = match.groupValues[2]
            try {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bitmap != null) {
                    cells.add(UpCaptchaCell(idx, bitmap))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error decoding image for idx=$idx: ${e.message}")
            }
        }

        val extraInputs = mutableMapOf<String, String>()
        val formBlock = Regex("""<form[^>]*id=["']upcaptcha-form["'][^>]*>([\s\S]*?)</form>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1).orEmpty()
        val inputMatches = Regex("""<input[^>]+type=["']hidden["'][^>]*>""", RegexOption.IGNORE_CASE).findAll(formBlock)
        for (inputTag in inputMatches) {
            val tagStr = inputTag.value
            val name = Regex("""name=["']([^"']+)["']""").find(tagStr)?.groupValues?.getOrNull(1)
            val value = Regex("""value=["']([^"']*)["']""").find(tagStr)?.groupValues?.getOrNull(1).orEmpty()
            if (!name.isNullOrBlank() && name != payloadParamName) {
                extraInputs[name] = value
            }
        }

        if (cells.isEmpty()) {
            Log.w(TAG, "parseCaptchaPage: No image cells found in page")
            return null
        }

        return UpCaptchaChallenge(keyword, instruction, payloadParamName, cells, extraInputs)
    }

    sealed class MaxstreamResolveResult {
        data class Success(val finalEmbedUrl: String) : MaxstreamResolveResult()
        data class NeedsCaptcha(val challenge: UpCaptchaChallenge, val pageUrl: String) : MaxstreamResolveResult()
        object RateLimited : MaxstreamResolveResult()
        object Failed : MaxstreamResolveResult()
    }

    private fun isRateLimited(html: String): Boolean {
        val lower = html.lowercase()
        return lower.contains("exceeded the access limit") ||
                lower.contains("limite di accesso per l'ultima ora") ||
                lower.contains("перевищили ліміт доступу") ||
                lower.contains("superado el límite de acceso") ||
                (lower.contains("error-container") && lower.contains("premium.html"))
    }

    private fun resolveRelativeUrl(baseUrl: String, relativeOrAbsolute: String): String {
        if (relativeOrAbsolute.startsWith("http://", ignoreCase = true) || relativeOrAbsolute.startsWith("https://", ignoreCase = true)) {
            return relativeOrAbsolute
        }
        return try {
            val baseUri = java.net.URI(baseUrl)
            baseUri.resolve(relativeOrAbsolute).toString()
        } catch (e: Exception) {
            val cleanRel = if (relativeOrAbsolute.startsWith("/")) relativeOrAbsolute else "/$relativeOrAbsolute"
            val domain = Regex("""^(https?://[^/]+)""").find(baseUrl)?.groupValues?.get(1) ?: baseUrl
            "$domain$cleanRel"
        }
    }

    private fun extractVideoIdFromHtml(html: String): String? {
        val pattern1 = Regex("""/(?:freeswatc3e|watch|embed-)([a-zA-Z0-9_-]{8,20})""", RegexOption.IGNORE_CASE)
        pattern1.find(html)?.let { return it.groupValues[1] }

        val pattern2 = Regex("""https?://[a-zA-Z0-9.-]*(?:maxstream|maxsun)[a-zA-Z0-9.-]*/(?:[a-zA-Z0-9_.-]+/)*([a-z0-9]{12})(?:/|["'\s?#]|$)""", RegexOption.IGNORE_CASE)
        pattern2.find(html)?.let { return it.groupValues[1] }

        return null
    }

    private fun submitUpCaptcha(
        uprotUrl: String,
        payloadParamName: String,
        selectedIndices: List<String>,
        extraInputs: Map<String, String>
    ): String {
        return try {
            val bodyBuilder = FormBody.Builder()
            val indicesValue = selectedIndices.sortedBy { it.toIntOrNull() ?: 0 }.joinToString(",")
            bodyBuilder.add(payloadParamName, indicesValue)

            for ((k, v) in extraInputs) {
                bodyBuilder.add(k, v)
            }

            val origin = try {
                val uri = java.net.URI(uprotUrl)
                "${uri.scheme}://${uri.host}"
            } catch (e: Exception) {
                "https://uprot.net"
            }

            val req = Request.Builder()
                .url(uprotUrl)
                .header("User-Agent", NetworkClient.USER_AGENT)
                .header("Referer", uprotUrl)
                .header("Origin", origin)
                .post(bodyBuilder.build())
                .build()

            httpClient.newCall(req).execute().use { resp ->
                resp.body?.string().orEmpty()
            }
        } catch (e: Exception) {
            Log.e(TAG, "submitUpCaptcha error: ${e.message}")
            ""
        }
    }

    private fun extractUprotsSuccessLink(html: String): String? {
        // 0. Check for split base64 variables in scripts (e.g. partOne + partTwo or generic variables passed to atob)
        val varMap = mutableMapOf<String, String>()
        Regex("""(?:let|var|const)\s+([a-zA-Z0-9_$]+)\s*=\s*['"]([a-zA-Z0-9+/=]+)['"]""").findAll(html).forEach { match ->
            varMap[match.groupValues[1]] = match.groupValues[2]
        }

        // Check for atob(...) with variable concatenation or string literal concatenation
        val atobCalls = Regex("""atob\s*\(([^)]+)\)""").findAll(html)
        for (call in atobCalls) {
            val expr = call.groupValues[1].trim()
            val tokens = expr.split('+').map { it.trim() }
            val sb = StringBuilder()
            var valid = true
            for (token in tokens) {
                if ((token.startsWith("'") && token.endsWith("'")) || (token.startsWith("\"") && token.endsWith("\""))) {
                    sb.append(token.substring(1, token.length - 1))
                } else if (varMap.containsKey(token)) {
                    sb.append(varMap[token])
                } else {
                    valid = false
                    break
                }
            }
            if (valid && sb.isNotEmpty()) {
                try {
                    val decoded = String(Base64.decode(sb.toString(), Base64.DEFAULT), Charsets.UTF_8).trim()
                    if (decoded.startsWith("http://", ignoreCase = true) ||
                        decoded.startsWith("https://", ignoreCase = true) ||
                        decoded.startsWith("/")
                    ) {
                        Log.d(TAG, "extractUprotsSuccessLink: Successfully resolved atob expression ($expr): $decoded")
                        return decoded
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to decode evaluated atob expr '$expr': ${e.message}")
                }
            }
        }

        // Direct check for partOne / partTwo specifically (in case they don't match standard const/let/var)
        val partOne = Regex("""partOne\s*=\s*['"]([A-Za-z0-9+/=]+)['"]""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
        val partTwo = Regex("""partTwo\s*=\s*['"]([A-Za-z0-9+/=]+)['"]""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
        if (!partOne.isNullOrBlank() && !partTwo.isNullOrBlank()) {
            try {
                val decoded = String(Base64.decode(partOne + partTwo, Base64.DEFAULT), Charsets.UTF_8).trim()
                if (decoded.startsWith("http://", ignoreCase = true) || decoded.startsWith("https://", ignoreCase = true) || decoded.startsWith("/")) {
                    Log.d(TAG, "extractUprotsSuccessLink: Successfully extracted partOne + partTwo URL: $decoded")
                    return decoded
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to decode partOne + partTwo: ${e.message}")
            }
        }

        // 1. Look for element with id="buttok"
        val buttokTagMatch = Regex("""<[^>]+id=["']buttok["'][^>]*>""", RegexOption.IGNORE_CASE).find(html)
        if (buttokTagMatch != null) {
            val tagStr = buttokTagMatch.value

            // 1a. Base64 encoded URL in atob('...')
            val atobMatch = Regex("""atob\(["']([a-zA-Z0-9+/=]+)["']\)""").find(tagStr)
            if (atobMatch != null) {
                try {
                    val decodedBytes = Base64.decode(atobMatch.groupValues[1], Base64.DEFAULT)
                    val decoded = String(decodedBytes, Charsets.UTF_8).trim()
                    if (decoded.startsWith("http", ignoreCase = true) || decoded.startsWith("/")) {
                        Log.d(TAG, "extractUprotsSuccessLink: Successfully extracted atob URL from #buttok: $decoded")
                        return decoded
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to decode atob string in #buttok: ${e.message}")
                }
            }

            // 1b. Check for href="..."
            val hrefMatch = Regex("""href=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(tagStr)
            if (hrefMatch != null) {
                val href = hrefMatch.groupValues[1].trim()
                Log.d(TAG, "extractUprotsSuccessLink: Successfully extracted href from #buttok: $href")
                return href
            }

            // 1c. Check for onclick direct url
            val onclickMatch = Regex("""onclick=["'].*?(https?://[^"'\s]+).*?["']""", RegexOption.IGNORE_CASE).find(tagStr)
            if (onclickMatch != null) {
                val onclickUrl = onclickMatch.groupValues[1].trim()
                Log.d(TAG, "extractUprotsSuccessLink: Successfully extracted onclick URL from #buttok: $onclickUrl")
                return onclickUrl
            }
        }

        // 2. Base64 atob URL in any context associated with buttok
        val atobGeneralMatch = Regex("""id=["']buttok["'][\s\S]*?atob\(["']([a-zA-Z0-9+/=]+)["']\)""", RegexOption.IGNORE_CASE).find(html)
        if (atobGeneralMatch != null) {
            try {
                val decodedBytes = Base64.decode(atobGeneralMatch.groupValues[1], Base64.DEFAULT)
                val decoded = String(decodedBytes, Charsets.UTF_8).trim()
                if (decoded.startsWith("http", ignoreCase = true) || decoded.startsWith("/")) {
                    Log.d(TAG, "extractUprotsSuccessLink: Successfully extracted general atob URL for #buttok: $decoded")
                    return decoded
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to decode general atob string: ${e.message}")
            }
        }

        // 3. Fallback: Any <a> tag containing buttok in attributes or inner content
        val aTags = Regex(
            """<a\s+([^>]*?)>([\s\S]*?)</a>""",
            RegexOption.IGNORE_CASE
        ).findAll(html)

        for (match in aTags) {
            val fullTag = match.groupValues[1] + " " + match.groupValues[2]
            if (fullTag.contains("buttok", ignoreCase = true)) {
                val href = Regex("""href=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(match.groupValues[1])?.groupValues?.get(1)?.trim()
                if (!href.isNullOrBlank()) {
                    Log.d(TAG, "extractUprotsSuccessLink: Successfully extracted href from fallback #buttok <a> tag: $href")
                    return href
                }
            }
        }

        // 4. Fallback: Direct uprots URL match anywhere in HTML/script
        val directUprotsMatch = Regex("""(https?://[^"'\s]+/uprots/[a-zA-Z0-9+/=]+(/[a-zA-Z0-9+/=]+)?)""").find(html)?.groupValues?.get(1)
        if (!directUprotsMatch.isNullOrBlank()) {
            Log.d(TAG, "extractUprotsSuccessLink: Successfully extracted direct uprots URL: $directUprotsMatch")
            return directUprotsMatch
        }

        return null
    }

    private fun resolveMaxstreamLink(
        initialUprotsUrl: String,
        initialReferer: String,
        uprotId: String,
        apiType: String
    ): MaxstreamResolveResult {
        val uprotConfig = getConfig()

        fun buildResultForVideoId(videoId: String, fallbackBase: String? = null): MaxstreamResolveResult {
            if (uprotConfig?.isBlockedVideoId(videoId) == true) {
                Log.w(TAG, "UPCaptcha resolved blacklisted/honeypot videoId='$videoId'! Rejecting.")
                return MaxstreamResolveResult.Failed
            }
            val embedBase = getMaxstreamEmbedBase()?.takeIf { it.isNotBlank() }
                ?: fallbackBase?.takeIf { it.isNotBlank() }
                ?: run {
                    Log.w(TAG, "Cannot format Maxstream URL for videoId='$videoId': embedBase is not available")
                    return MaxstreamResolveResult.Failed
                }
            videoIdToUprotMap[videoId] = Pair(uprotId, apiType)
            val base = if (embedBase.endsWith("/")) embedBase else "$embedBase/"
            val finalUrl = "$base$videoId"
            Log.i(TAG, "Constructed final Maxstream embed URL: $finalUrl")
            return MaxstreamResolveResult.Success(finalUrl)
        }

        var currentUrl = initialUprotsUrl
        var currentReferer = initialReferer
        var hops = 0

        while (hops < 5) {
            hops++
            Log.d(TAG, "Requesting Maxstream uprots URL (hop=$hops): $currentUrl")
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", NetworkClient.USER_AGENT)
                .header("Referer", currentReferer)
                .build()

            var nextLocation: String? = null
            var responseBody = ""

            try {
                noRedirectClient.newCall(req).execute().use { resp ->
                    val loc = resp.header("Location")
                    Log.d(TAG, "Uprots hop=$hops status=${resp.code}, Location='$loc'")
                    if (!loc.isNullOrBlank()) {
                        nextLocation = resolveRelativeUrl(currentUrl, loc)
                    } else {
                        responseBody = resp.body?.string().orEmpty()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error on noRedirectClient for $currentUrl: ${e.message}")
            }

            // If 302 location was found
            if (!nextLocation.isNullOrBlank()) {
                val loc = nextLocation!!
                val videoId = extractMaxstreamVideoId(loc)
                if (!videoId.isNullOrBlank()) {
                    Log.i(TAG, "Extracted Maxstream videoId='$videoId' from Location: $loc")
                    val fallbackBase = runCatching {
                        val baseUri = java.net.URI(loc)
                        if (!baseUri.scheme.isNullOrBlank() && !baseUri.host.isNullOrBlank()) {
                            "${baseUri.scheme}://${baseUri.host}/"
                        } else {
                            null
                        }
                    }.getOrNull()
                    return buildResultForVideoId(videoId, fallbackBase)
                }

                currentReferer = currentUrl
                currentUrl = loc
                continue
            }

            // If 200 OK without Location header, inspect responseBody
            if (responseBody.isNotBlank()) {
                // Check if rate limited
                if (isRateLimited(responseBody)) {
                    Log.w(TAG, "Maxstream returned rate limit exceeded! Aborting Maxstream resolution.")
                    return MaxstreamResolveResult.RateLimited
                }

                // Check if the landing page presents a secondary UPCaptcha challenge
                val secondaryChallenge = parseCaptchaPage(responseBody)?.takeIf { it.cells.isNotEmpty() }
                if (secondaryChallenge != null) {
                    Log.i(TAG, "Page $currentUrl presented a secondary UPCaptcha challenge!")
                    return MaxstreamResolveResult.NeedsCaptcha(secondaryChallenge, currentUrl)
                }

                // Check for nested #buttok link
                val nestedButtonLink = extractUprotsSuccessLink(responseBody)
                if (!nestedButtonLink.isNullOrBlank() && nestedButtonLink != currentUrl) {
                    val resolvedNested = resolveRelativeUrl(currentUrl, nestedButtonLink)
                    Log.d(TAG, "Discovered nested #buttok link in response: $resolvedNested")
                    currentReferer = currentUrl
                    currentUrl = resolvedNested
                    continue
                }

                // Check for JavaScript redirect
                val jsRedirect = Regex(
                    """(?:window\.|document\.)?location(?:\.href|\.replace)?\s*=\s*["']([^"']+)["']""",
                    RegexOption.IGNORE_CASE
                ).find(responseBody)?.groupValues?.get(1)?.trim()
                if (!jsRedirect.isNullOrBlank() && jsRedirect != currentUrl) {
                    val resolved = resolveRelativeUrl(currentUrl, jsRedirect)
                    Log.d(TAG, "Discovered JS redirect in response: $resolved")
                    currentReferer = currentUrl
                    currentUrl = resolved
                    continue
                }

                // Check for Meta refresh redirect
                val metaRefresh = Regex(
                    """<meta\s+[^>]*http-equiv=["']refresh["'][^>]*content=["'][^"']*url=([^"'>\s]+)""",
                    RegexOption.IGNORE_CASE
                ).find(responseBody)?.groupValues?.get(1)?.trim()
                if (!metaRefresh.isNullOrBlank() && metaRefresh != currentUrl) {
                    val resolved = resolveRelativeUrl(currentUrl, metaRefresh)
                    Log.d(TAG, "Discovered meta refresh redirect: $resolved")
                    currentReferer = currentUrl
                    currentUrl = resolved
                    continue
                }

                // Check for video ID directly in HTML body
                val directVideoId = extractVideoIdFromHtml(responseBody)
                if (!directVideoId.isNullOrBlank()) {
                    Log.i(TAG, "Extracted Maxstream videoId='$directVideoId' directly from body HTML")
                    return buildResultForVideoId(directVideoId)
                }
            }

            val bodySnippet = responseBody.take(800).replace("\r", " ").replace("\n", " ").trim()
            Log.w(TAG, "Failed to determine redirect URL from $currentUrl on hop=$hops, body preview: $bodySnippet")
            break
        }
        return MaxstreamResolveResult.Failed
    }

    private fun extractMaxstreamVideoId(url: String): String? {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
        val segments = uri.path.split("/").filter { it.isNotBlank() }
        if (segments.size >= 2) {
            val candidate = segments[1]
            if (candidate.matches(Regex("^[a-zA-Z0-9_-]{8,20}$"))) {
                return candidate
            }
        }
        return segments.firstOrNull { it.matches(Regex("^[a-z0-9]{12}$")) }
    }

    private suspend fun showUpCaptchaDialog(
        uprotUrl: String,
        uprotId: String,
        apiType: String,
        initialChallenge: UpCaptchaChallenge
    ): String? = withContext(Dispatchers.Main) {
        val activity = StreamFlixApp.currentActivity
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            Log.e(TAG, "showUpCaptchaDialog: No active Activity available")
            return@withContext null
        }

        dialogMutex.withLock {
            suspendCancellableCoroutine { continuation ->
                val density = activity.resources.displayMetrics.density
                var currentChallenge = initialChallenge
                var currentTargetUrl = uprotUrl
                val selectedIndices = mutableSetOf<String>()

                val dialogLayout = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((14 * density).toInt(), (10 * density).toInt(), (14 * density).toInt(), (12 * density).toInt())
                    gravity = Gravity.CENTER_HORIZONTAL
                    clipChildren = false
                    clipToPadding = false
                }

                val title = TextView(activity).apply {
                    text = activity.getString(R.string.uprot_dialog_title)
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, (2 * density).toInt())
                }
                dialogLayout.addView(title)

                val subtitle = TextView(activity).apply {
                    text = activity.getString(R.string.uprot_dialog_subtitle)
                    textSize = 11f
                    setTextColor(Color.parseColor("#4CAF50"))
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, (2 * density).toInt())
                }
                dialogLayout.addView(subtitle)

                val description = TextView(activity).apply {
                    text = activity.getString(R.string.uprot_dialog_description)
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#CCCCCC"))
                    gravity = Gravity.CENTER
                    maxWidth = (260 * density).toInt()
                    setPadding(0, 0, 0, (8 * density).toInt())
                }
                dialogLayout.addView(description)

                val headerBanner = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#4a90e2"))
                        cornerRadius = 6 * density
                    }
                    setPadding((10 * density).toInt(), (6 * density).toInt(), (10 * density).toInt(), (6 * density).toInt())
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 0, 0, (6 * density).toInt())
                    }
                }

                val instructionText = TextView(activity).apply {
                    text = if (currentChallenge.keyword.isNotBlank()) {
                        activity.getString(R.string.uprot_dialog_instruction, currentChallenge.keyword.uppercase())
                    } else {
                        activity.getString(R.string.uprot_dialog_instruction_default)
                    }
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                }
                headerBanner.addView(instructionText)
                dialogLayout.addView(headerBanner)

                val errorText = TextView(activity).apply {
                    textSize = 11f
                    setTextColor(Color.parseColor("#FF5252"))
                    setTypeface(null, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    visibility = View.GONE
                    setPadding(0, 0, 0, (4 * density).toInt())
                }
                dialogLayout.addView(errorText)

                val gridContainer = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    clipChildren = false
                    clipToPadding = false
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }
                dialogLayout.addView(gridContainer)

                val buttonLayout = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    clipChildren = false
                    clipToPadding = false
                    setPadding((4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt(), (4 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }

                val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleSmall).apply {
                    visibility = View.GONE
                    val pSize = (24 * density).toInt()
                    layoutParams = LinearLayout.LayoutParams(pSize, pSize).apply {
                        setMargins(0, 0, (10 * density).toInt(), 0)
                    }
                }
                buttonLayout.addView(progressBar)

                val cancelBtnId = View.generateViewId()
                val verifyBtnId = View.generateViewId()

                fun createActionButton(
                    btnId: Int,
                    label: String,
                    textColorHex: String,
                    bold: Boolean,
                    normalColorHex: String,
                    focusedColorHex: String,
                    endMarginDp: Int
                ): Button {
                    fun buildBg(focused: Boolean) = GradientDrawable().apply {
                        setColor(Color.parseColor(if (focused) focusedColorHex else normalColorHex))
                        if (focused) setStroke((2.5f * density).toInt(), Color.WHITE)
                        cornerRadius = 6 * density
                    }
                    return Button(activity).apply {
                        id = btnId
                        text = label
                        textSize = 12f
                        if (bold) setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(textColorHex))
                        isFocusable = true
                        background = buildBg(false)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            (34 * density).toInt()
                        ).apply {
                            setMargins(0, 0, (endMarginDp * density).toInt(), 0)
                        }
                        setOnFocusChangeListener { _, hasFocus ->
                            background = buildBg(hasFocus)
                            scaleX = if (hasFocus) 1.05f else 1.0f
                            scaleY = if (hasFocus) 1.05f else 1.0f
                        }
                    }
                }

                val cancelButton = createActionButton(
                    btnId = cancelBtnId,
                    label = activity.getString(R.string.uprot_btn_cancel),
                    textColorHex = "#CCCCCC",
                    bold = false,
                    normalColorHex = "#2a2a2a",
                    focusedColorHex = "#444444",
                    endMarginDp = 8
                )
                buttonLayout.addView(cancelButton)

                val verifyButton = createActionButton(
                    btnId = verifyBtnId,
                    label = activity.getString(R.string.uprot_btn_verify),
                    textColorHex = "#FFFFFF",
                    bold = true,
                    normalColorHex = "#4a90e2",
                    focusedColorHex = "#357abd",
                    endMarginDp = 2
                )
                buttonLayout.addView(verifyButton)

                dialogLayout.addView(buttonLayout)

                var firstFocusableCell: View? = null

                fun buildGrid(challenge: UpCaptchaChallenge) {
                    gridContainer.removeAllViews()
                    firstFocusableCell = null
                    val rows = challenge.cells.chunked(3)
                    val cellSizePx = (70 * density).toInt()
                    val cellMarginPx = (3 * density).toInt()

                    for ((rowIndex, rowCells) in rows.withIndex()) {
                        val isLastRow = (rowIndex == rows.size - 1)
                        val rowLayout = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER
                            clipChildren = false
                            clipToPadding = false
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply {
                                setMargins(0, cellMarginPx, 0, cellMarginPx)
                            }
                        }

                        for (cell in rowCells) {
                            val cellLayout = FrameLayout(activity).apply {
                                layoutParams = LinearLayout.LayoutParams(cellSizePx, cellSizePx).apply {
                                    setMargins(cellMarginPx, cellMarginPx, cellMarginPx, cellMarginPx)
                                }
                                isFocusable = true
                                isFocusableInTouchMode = false
                                isClickable = true
                                if (isLastRow) {
                                    nextFocusDownId = verifyBtnId
                                }
                            }

                            if (firstFocusableCell == null) {
                                firstFocusableCell = cellLayout
                            }

                            val imageView = ImageView(activity).apply {
                                setImageBitmap(cell.bitmap)
                                scaleType = ImageView.ScaleType.CENTER_CROP
                                layoutParams = FrameLayout.LayoutParams(
                                    FrameLayout.LayoutParams.MATCH_PARENT,
                                    FrameLayout.LayoutParams.MATCH_PARENT
                                )
                                scaleX = if (selectedIndices.contains(cell.index)) 0.88f else 1.0f
                                scaleY = if (selectedIndices.contains(cell.index)) 0.88f else 1.0f
                            }
                            cellLayout.addView(imageView)

                            val overlayView = FrameLayout(activity).apply {
                                background = GradientDrawable().apply {
                                    setColor(Color.parseColor("#334a90e2"))
                                    setStroke((3 * density).toInt(), Color.parseColor("#4a90e2"))
                                    cornerRadius = 3 * density
                                }
                                layoutParams = FrameLayout.LayoutParams(
                                    FrameLayout.LayoutParams.MATCH_PARENT,
                                    FrameLayout.LayoutParams.MATCH_PARENT
                                )
                                visibility = if (selectedIndices.contains(cell.index)) View.VISIBLE else View.GONE
                            }

                            val checkmarkBadge = TextView(activity).apply {
                                text = "✔"
                                textSize = 11f
                                setTypeface(null, Typeface.BOLD)
                                setTextColor(Color.WHITE)
                                gravity = Gravity.CENTER
                                val badgeSize = (18 * density).toInt()
                                background = GradientDrawable().apply {
                                    setColor(Color.parseColor("#4a90e2"))
                                    shape = GradientDrawable.OVAL
                                }
                                layoutParams = FrameLayout.LayoutParams(badgeSize, badgeSize).apply {
                                    gravity = Gravity.TOP or Gravity.START
                                    setMargins((3 * density).toInt(), (3 * density).toInt(), 0, 0)
                                }
                            }
                            overlayView.addView(checkmarkBadge)
                            cellLayout.addView(overlayView)

                            // Focus overlay (drawn on top of image and selection overlay for TV D-pad navigation)
                            val focusOverlay = View(activity).apply {
                                background = GradientDrawable().apply {
                                    setColor(Color.parseColor("#20FFEB3B"))
                                    setStroke((3.5f * density).toInt(), Color.parseColor("#FFEB3B"))
                                    cornerRadius = 4 * density
                                }
                                layoutParams = FrameLayout.LayoutParams(
                                    FrameLayout.LayoutParams.MATCH_PARENT,
                                    FrameLayout.LayoutParams.MATCH_PARENT
                                )
                                visibility = View.GONE
                            }
                            cellLayout.addView(focusOverlay)

                            cellLayout.setOnClickListener {
                                if (selectedIndices.contains(cell.index)) {
                                    selectedIndices.remove(cell.index)
                                    overlayView.visibility = View.GONE
                                    imageView.scaleX = 1.0f
                                    imageView.scaleY = 1.0f
                                } else {
                                    selectedIndices.add(cell.index)
                                    overlayView.visibility = View.VISIBLE
                                    imageView.scaleX = 0.88f
                                    imageView.scaleY = 0.88f
                                }
                                if (errorText.visibility == View.VISIBLE) {
                                    errorText.visibility = View.GONE
                                }
                            }

                            cellLayout.setOnFocusChangeListener { _, hasFocus ->
                                if (hasFocus) {
                                    focusOverlay.visibility = View.VISIBLE
                                    cellLayout.scaleX = 1.15f
                                    cellLayout.scaleY = 1.15f
                                    cellLayout.elevation = 12 * density
                                    cellLayout.translationZ = 12 * density
                                } else {
                                    focusOverlay.visibility = View.GONE
                                    cellLayout.scaleX = 1.0f
                                    cellLayout.scaleY = 1.0f
                                    cellLayout.elevation = 0f
                                    cellLayout.translationZ = 0f
                                }
                            }

                            rowLayout.addView(cellLayout)
                        }
                        gridContainer.addView(rowLayout)
                    }
                }

                buildGrid(currentChallenge)

                val dialog = AlertDialog.Builder(activity)
                    .setView(dialogLayout)
                    .setCancelable(true)
                    .create()

                dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
                    setColor(Color.parseColor("#1e1e1e"))
                    cornerRadius = 12 * density
                })

                cancelButton.setOnClickListener {
                    dialog.dismiss()
                }

                verifyButton.setOnClickListener {
                    if (selectedIndices.isEmpty()) {
                        errorText.text = activity.getString(R.string.uprot_dialog_error_empty)
                        errorText.visibility = View.VISIBLE
                        return@setOnClickListener
                    }

                    verifyButton.isEnabled = false
                    cancelButton.isEnabled = false
                    progressBar.visibility = View.VISIBLE
                    errorText.visibility = View.GONE

                    CoroutineScope(Dispatchers.IO).launch {
                        val responseHtml = submitUpCaptcha(
                            currentTargetUrl,
                            currentChallenge.payloadParamName,
                            selectedIndices.toList(),
                            currentChallenge.extraInputs
                        )

                        if (isRateLimited(responseHtml)) {
                            Log.w(TAG, "Maxstream rate limit exceeded after UPCaptcha submit! Skipping Maxstream.")
                            withContext(Dispatchers.Main) {
                                if (dialog.isShowing) dialog.dismiss()
                                if (continuation.isActive) continuation.resume(null)
                            }
                            return@launch
                        }

                        val successLink = extractUprotsSuccessLink(responseHtml)
                        if (!successLink.isNullOrBlank()) {
                            val resolvedLink = resolveRelativeUrl(currentTargetUrl, successLink)
                            Log.i(TAG, "UPCaptcha verified! Discovered success link: $resolvedLink")
                            when (val resolveResult = resolveMaxstreamLink(resolvedLink, currentTargetUrl, uprotId, apiType)) {
                                is MaxstreamResolveResult.Success -> {
                                    withContext(Dispatchers.Main) {
                                        if (dialog.isShowing) dialog.dismiss()
                                        if (continuation.isActive) continuation.resume(resolveResult.finalEmbedUrl)
                                    }
                                    return@launch
                                }
                                is MaxstreamResolveResult.NeedsCaptcha -> {
                                    Log.i(TAG, "Secondary UPCaptcha challenge required on ${resolveResult.pageUrl}")
                                    withContext(Dispatchers.Main) {
                                        progressBar.visibility = View.GONE
                                        verifyButton.isEnabled = true
                                        cancelButton.isEnabled = true
                                        selectedIndices.clear()

                                        currentChallenge = resolveResult.challenge
                                        currentTargetUrl = resolveResult.pageUrl
                                        instructionText.text = if (resolveResult.challenge.keyword.isNotBlank()) {
                                            activity.getString(R.string.uprot_dialog_instruction, resolveResult.challenge.keyword.uppercase())
                                        } else {
                                            activity.getString(R.string.uprot_dialog_instruction_default)
                                        }
                                        errorText.visibility = View.GONE
                                        buildGrid(resolveResult.challenge)
                                        firstFocusableCell?.requestFocus()
                                    }
                                    return@launch
                                }
                                is MaxstreamResolveResult.RateLimited -> {
                                    Log.w(TAG, "Maxstream access limit exceeded for the past hour. Skipping Maxstream.")
                                    withContext(Dispatchers.Main) {
                                        if (dialog.isShowing) dialog.dismiss()
                                        if (continuation.isActive) continuation.resume(null)
                                    }
                                    return@launch
                                }
                                is MaxstreamResolveResult.Failed -> {
                                    Log.w(TAG, "Failed to resolve Maxstream link from $resolvedLink")
                                    withContext(Dispatchers.Main) {
                                        if (dialog.isShowing) dialog.dismiss()
                                        if (continuation.isActive) continuation.resume(null)
                                    }
                                    return@launch
                                }
                            }
                        }

                        // Check if responseHtml contains a subsequent round of the captcha
                        val roundChallenge = parseCaptchaPage(responseHtml)?.takeIf { it.cells.isNotEmpty() }
                        if (roundChallenge != null) {
                            Log.i(TAG, "UPCaptcha next round challenge received (keyword: '${roundChallenge.keyword}')")
                            withContext(Dispatchers.Main) {
                                progressBar.visibility = View.GONE
                                verifyButton.isEnabled = true
                                cancelButton.isEnabled = true
                                selectedIndices.clear()

                                currentChallenge = roundChallenge
                                instructionText.text = if (roundChallenge.keyword.isNotBlank()) {
                                    activity.getString(R.string.uprot_dialog_instruction, roundChallenge.keyword.uppercase())
                                } else {
                                    activity.getString(R.string.uprot_dialog_instruction_default)
                                }
                                errorText.visibility = View.GONE
                                buildGrid(roundChallenge)
                            }
                            return@launch
                        }

                        // If response did not have a success link nor a subsequent round, check fresh reload or handle failure
                        Log.w(TAG, "UPCaptcha verification failed or wrong images selected. Reloading challenge...")
                        val freshHtml = fetchPage(currentTargetUrl)

                        if (isRateLimited(freshHtml)) {
                            Log.w(TAG, "Maxstream rate limit exceeded when reloading challenge!")
                            withContext(Dispatchers.Main) {
                                if (dialog.isShowing) dialog.dismiss()
                                if (continuation.isActive) continuation.resume(null)
                            }
                            return@launch
                        }

                        val freshSuccessLink = extractUprotsSuccessLink(freshHtml)
                        if (!freshSuccessLink.isNullOrBlank()) {
                            val resolvedLink = resolveRelativeUrl(currentTargetUrl, freshSuccessLink)
                            Log.i(TAG, "UPCaptcha discovered success link on fresh reload: $resolvedLink")
                            when (val resolveResult = resolveMaxstreamLink(resolvedLink, currentTargetUrl, uprotId, apiType)) {
                                is MaxstreamResolveResult.Success -> {
                                    withContext(Dispatchers.Main) {
                                        if (dialog.isShowing) dialog.dismiss()
                                        if (continuation.isActive) continuation.resume(resolveResult.finalEmbedUrl)
                                    }
                                    return@launch
                                }
                                is MaxstreamResolveResult.NeedsCaptcha -> {
                                    withContext(Dispatchers.Main) {
                                        progressBar.visibility = View.GONE
                                        verifyButton.isEnabled = true
                                        cancelButton.isEnabled = true
                                        selectedIndices.clear()

                                        currentChallenge = resolveResult.challenge
                                        currentTargetUrl = resolveResult.pageUrl
                                        instructionText.text = if (resolveResult.challenge.keyword.isNotBlank()) {
                                            activity.getString(R.string.uprot_dialog_instruction, resolveResult.challenge.keyword.uppercase())
                                        } else {
                                            activity.getString(R.string.uprot_dialog_instruction_default)
                                        }
                                        errorText.visibility = View.GONE
                                        buildGrid(resolveResult.challenge)
                                        firstFocusableCell?.requestFocus()
                                    }
                                    return@launch
                                }
                                is MaxstreamResolveResult.RateLimited -> {
                                    Log.w(TAG, "Maxstream access limit exceeded for the past hour. Skipping Maxstream.")
                                    withContext(Dispatchers.Main) {
                                        if (dialog.isShowing) dialog.dismiss()
                                        if (continuation.isActive) continuation.resume(null)
                                    }
                                    return@launch
                                }
                                is MaxstreamResolveResult.Failed -> {
                                    Log.w(TAG, "Failed to resolve Maxstream link from $resolvedLink")
                                    withContext(Dispatchers.Main) {
                                        if (dialog.isShowing) dialog.dismiss()
                                        if (continuation.isActive) continuation.resume(null)
                                    }
                                    return@launch
                                }
                            }
                        }

                        val newChallenge = parseCaptchaPage(freshHtml)

                        withContext(Dispatchers.Main) {
                            progressBar.visibility = View.GONE
                            cancelButton.isEnabled = true
                            selectedIndices.clear()

                            if (newChallenge != null && newChallenge.cells.isNotEmpty()) {
                                verifyButton.isEnabled = true
                                currentChallenge = newChallenge
                                instructionText.text = if (newChallenge.keyword.isNotBlank()) {
                                    activity.getString(R.string.uprot_dialog_instruction, newChallenge.keyword.uppercase())
                                } else {
                                    activity.getString(R.string.uprot_dialog_instruction_default)
                                }
                                errorText.text = activity.getString(R.string.uprot_dialog_error_wrong)
                                errorText.visibility = View.VISIBLE
                                buildGrid(newChallenge)
                                firstFocusableCell?.requestFocus()
                            } else {
                                Log.w(TAG, "UPCaptcha: Verification failed and link was not found. Showing error and closing dialog.")
                                headerBanner.visibility = View.GONE
                                description.visibility = View.GONE
                                gridContainer.visibility = View.GONE
                                verifyButton.visibility = View.GONE
                                progressBar.visibility = View.GONE

                                errorText.textSize = 13.5f
                                errorText.background = GradientDrawable().apply {
                                    setColor(Color.parseColor("#2d1616"))
                                    setStroke((1.5f * density).toInt(), Color.parseColor("#FF5252"))
                                    cornerRadius = 8 * density
                                }
                                errorText.setPadding((16 * density).toInt(), (14 * density).toInt(), (16 * density).toInt(), (14 * density).toInt())
                                val errorLp = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT
                                ).apply {
                                    setMargins(0, (12 * density).toInt(), 0, (16 * density).toInt())
                                }
                                errorText.layoutParams = errorLp
                                errorText.text = activity.getString(R.string.uprot_dialog_error_link_not_found)
                                errorText.visibility = View.VISIBLE

                                buttonLayout.gravity = Gravity.CENTER
                                cancelButton.isEnabled = true
                                cancelButton.text = activity.getString(android.R.string.ok)
                                cancelButton.requestFocus()

                                Handler(Looper.getMainLooper()).postDelayed({
                                    if (dialog.isShowing) dialog.dismiss()
                                    if (continuation.isActive) continuation.resume(null)
                                }, 2500)
                            }
                        }
                    }
                }

                dialog.setOnCancelListener {
                    if (continuation.isActive) continuation.resume(null)
                }

                dialog.setOnDismissListener {
                    if (continuation.isActive) continuation.resume(null)
                }

                dialog.show()
                dialog.window?.let { window ->
                    val dialogWidth = (340 * density).toInt()
                    window.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
                }
                firstFocusableCell?.requestFocus()
            }
        }
    }
}
