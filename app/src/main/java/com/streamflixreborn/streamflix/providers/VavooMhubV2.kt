package com.streamflixreborn.streamflix.providers

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** VAVOO_MHUB_V2_DISCOVERY_V1: discover API services independently of the website. */
internal object VavooMhubV2 {
    private data class Services(val expires: Long, val routes: Map<String, HttpUrl>)
    private val cache = mutableMapOf<String, Services>()

    private fun read(client: OkHttpClient, url: HttpUrl): Pair<HttpUrl, JSONObject> {
        val request = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "MediaHubMX/2").build()
        return client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Vavoo v2 HTTP ${response.code}" }
            response.request.url to JSONObject(response.body?.string().orEmpty())
        }
    }

    @Synchronized
    private fun services(client: OkHttpClient, base: String): Map<String, HttpUrl> {
        val key = base.trimEnd('/')
        cache[key]?.takeIf { it.expires > System.currentTimeMillis() }?.let { return it.routes }
        val routes = mutableMapOf<String, HttpUrl>()
        runCatching {
            val root = (key + "/mhub-addon.json").toHttpUrlOrNull() ?: return@runCatching
            val (finalUrl, manifest) = read(client, root)
            val directory = finalUrl.resolve("./") ?: return@runCatching
            fun accept(url: HttpUrl, info: JSONObject) {
                if (info.optInt("specVersion") < 2) return
                val resources = info.optJSONArray("resources") ?: return
                val types = info.optJSONArray("types")
                val names = (0 until resources.length()).map { resources.optString(it) }
                val live = types != null && (0 until types.length()).any { types.optString(it) == "live" }
                if (live && "catalog" in names) routes["live"] = url
                if ("source" in names) routes["vod"] = url
            }
            accept(directory, manifest)
            val children = manifest.optJSONArray("addons")
            if (children != null) for (i in 0 until minOf(children.length(), 8)) {
                val child = children.optJSONObject(i) ?: continue
                if (!child.optBoolean("enabled", true)) continue
                val href = child.optString("url").takeIf { it.isNotBlank() } ?: continue
                val childRoot = directory.resolve(href.trimEnd('/') + "/") ?: continue
                if (childRoot.host != directory.host || childRoot.scheme != "https") continue
                runCatching {
                    val (landed, info) = read(client, childRoot.resolve("mhub-addon.json")!!)
                    accept(landed.resolve("./")!!, info)
                }
                if (routes.keys.containsAll(listOf("live", "vod"))) break
            }
        }
        if (cache.size >= 32) cache.clear()
        cache[key] = Services(System.currentTimeMillis() + if (routes.isEmpty()) 30_000L else 600_000L, routes)
        return routes
    }

    fun supports(client: OkHttpClient, base: String): Boolean {
        if (services(client, base).isNotEmpty()) return true
        for (prefix in listOf("mediahubmx", "mediaurl")) {
            val supported = runCatching {
                val payload = "{\"language\":\"de\",\"region\":\"DE\"}"
                val request = Request.Builder().url(base.trimEnd('/') + "/$prefix.json")
                    .header("User-Agent", if (prefix == "mediahubmx") "MediaHubMX/2" else "MediaUrl/2")
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) false else {
                        val info = JSONObject(response.body?.string().orEmpty())
                        info.optString("id").isNotBlank() && info.optJSONArray("catalogs") != null
                    }
                }
            }.getOrDefault(false)
            if (supported) return true
        }
        return false
    }

    fun request(client: OkHttpClient, base: String, kind: String, action: String, data: JSONObject): String? = runCatching {
        val root = services(client, base)[kind] ?: return@runCatching null
        val url = root.newBuilder()
        when (action) {
            "catalog" -> {
                url.addPathSegments("catalog/live/channels.json")
                for (key in listOf("search", "sort", "cursor")) {
                    if (data.has(key) && !data.isNull(key)) url.addQueryParameter(key, data.get(key).toString())
                }
                val group = data.optJSONObject("filter")?.optString("group").orEmpty()
                if (group.isNotBlank()) url.addQueryParameter("filter[group]", if (group == "GERMANY") "Germany" else group)
            }
            "source" -> {
                val ids = data.optJSONObject("ids") ?: return@runCatching null
                val tmdb = ids.optString("tmdb_id")
                if (!tmdb.matches(Regex("[0-9]+"))) return@runCatching null
                val series = data.optString("type") == "series"
                var id = "tmdb:$tmdb"
                if (series) {
                    val episode = data.optJSONObject("episode") ?: return@runCatching null
                    id += ":${episode.getInt("season")}:${episode.getInt("episode")}"
                }
                url.addPathSegment("source").addPathSegment(if (series) "series" else "video").addPathSegment("$id.json")
            }
            "resolve" -> {
                var target = data.optString("url")
                val old = target.toHttpUrlOrNull()
                if (kind == "live" && old != null && old.encodedPath.matches(Regex("/vavoo-iptv/play/[0-9]+/?"))) {
                    target = root.resolve("play/" + old.pathSegments.last { it.isNotBlank() })!!.toString()
                }
                url.addPathSegment("resolve").addQueryParameter("url", target)
            }
            else -> return@runCatching null
        }
        for (key in listOf("language", "region")) {
            data.optString(key).takeIf { it.isNotBlank() }?.let { url.addQueryParameter(key, it) }
        }
        val result = read(client, url.build()).second
        if (action == "catalog") {
            val items = result.optJSONArray("items") ?: error("Missing channel items")
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val ids = item.optJSONObject("ids") ?: JSONObject()
                if (!ids.has("id")) ids.put("id", item.optString("id", item.optString("url")))
                item.put("ids", ids)
            }
        }
        result.toString()
    }.getOrNull()
}
