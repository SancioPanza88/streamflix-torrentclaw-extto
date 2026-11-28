package com.streamflixreborn.streamflix.extractors

import androidx.media3.common.MimeTypes
import com.streamflixreborn.streamflix.models.Video
import java.net.URI
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.converter.scalars.ScalarsConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Url

class AbyssExtractor : Extractor() {

    override val name = "Abyss"
    override val mainUrl = "https://abyssplayer.com"
    override val aliasUrls = listOf("https://mload.cam", "https://mloadm.cam", "https://playhydrax.com", "https://abysscdn.com")

    private val service = Service.build(mainUrl)

    override suspend fun extract(link: String): Video {
        val referer = URI(link).let { "${it.scheme}://${it.host}/" }

        val html = service.getPage(url = link, referer = "$mainUrl/")

        val datas = Regex("""const datas = "([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: throw Exception("Abyss: datas not found in page")

        val response = service.decode(body = DecodeRequest(text = datas))

        val best = response.result.sources
            .filter { it.status }
            .maxByOrNull { it.size }
            ?: throw Exception("Abyss: no valid sources found")

        return Video(
            source = best.url,
            headers = mapOf(
                "Referer" to referer,
                "Sec-Fetch-Mode" to "cors",
            ),
            type = MimeTypes.VIDEO_MP4,
        )
    }

    private data class DecodeRequest(
        val text: String,
    )

    private data class DecodeResponse(
        val status: Int,
        val result: Result,
    ) {
        data class Result(
            val sources: List<Source>,
        )

        data class Source(
            val url: String,
            val size: Long,
            val type: String,
            val codec: String,
            val status: Boolean,
        )
    }

    private interface Service {

        companion object {
            fun build(baseUrl: String): Service {
                val retrofit = Retrofit.Builder()
                    .baseUrl(baseUrl)
                    .addConverterFactory(ScalarsConverterFactory.create())
                    .addConverterFactory(GsonConverterFactory.create())
                    .build()

                return retrofit.create(Service::class.java)
            }
        }

        @GET
        suspend fun getPage(
            @Url url: String,
            @Header("Referer") referer: String,
        ): String

        @POST("https://enc-dec.app/api/dec-abyss")
        suspend fun decode(
            @Body body: DecodeRequest,
        ): DecodeResponse
    }
}
