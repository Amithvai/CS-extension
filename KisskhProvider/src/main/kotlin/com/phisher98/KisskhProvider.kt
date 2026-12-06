package com.phisher98

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.mvvm.safeApiCall
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.URLEncoder
import java.util.ArrayList

class KisskhProvider : MainAPI() {
    companion object {
        private const val KEY_FETCH_API = "https://script.google.com/macros/s/AKfycbzn8B31PuDxzaMa9_CQ0VGEDasFqfzI5bXvjaIZH4DM8DNq9q6xj1ALvZNz_JT3jF0suA/exec?id="
        private const val SUB_FETCH_API = "https://script.google.com/macros/s/AKfycbyq6hTj0ZhlinYC6xbggtgo166tp6XaDKBCGtnYk8uOfYBUFwwxBui0sGXiu_zIFmA/exec?id="
        private const val API_TIMEOUT = 20_000L
        private const val KEY_TIMEOUT = 12_000L
        private const val KEY_FETCH_RETRIES = 2
        private const val API_VERSION = "2.8.10"
        private val KEY_CACHE = mutableMapOf<String, String>()
        private val NON_ALPHANUM_REGEX = Regex("[^a-zA-Z0-9]")
        private val HTTP_STATUS_REGEX = Regex("""(?:\(|HTTP\s+)(\d{3})\b""")

        private fun httpErrorCode(e: Throwable): Int? =
            HTTP_STATUS_REGEX.find(e.message ?: "")?.groupValues?.get(1)?.toIntOrNull()

        /** 4xx = penolakan per-request (mis. "Legal Issues!" untuk judul tertentu).
         *  Bukan indikator domain mati, jangan masuk negative cache. */
        private fun isClientError(e: Throwable): Boolean =
            httpErrorCode(e)?.let { it in 400..499 } ?: false

        /** Domain mirror Kisskh, urutan prioritas (semua sinkron, verifikasi 2026-10).
         *  kisskh.is = domain resmi baru (pengumuman Facebook KissKH, pindah dari kisskh.nl) */
        private val domains = listOf(
            "https://kisskh.is",
            "https://kisskh.co",
            "https://kisskh.do",
            "https://kisskh.ovh",
            "https://kisskh.id",
        )

        private val KNOWN_HOSTS =
            listOf("kisskh.is", "kisskh.ovh", "kisskh.co", "kisskh.do", "kisskh.id")

        private val deadDomains = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private const val DEAD_TTL_MS = 10 * 60 * 1000L

        private fun isDead(host: String?): Boolean {
            if (host == null) return false
            val markedAt = deadDomains[host] ?: return false
            if (System.currentTimeMillis() - markedAt > DEAD_TTL_MS) {
                deadDomains.remove(host)
                return false
            }
            return true
        }

        private fun markDead(host: String?) {
            if (host != null) deadDomains[host] = System.currentTimeMillis()
        }

        private fun hostOf(url: String): String? = runCatching { java.net.URI(url).host }.getOrNull()
    }

    override var mainUrl = domains.first()
    override var name = "Kisskh"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.AsianDrama,
        TvType.Anime
    )

    /** Fetch teks dengan fallback multi-domain + negative cache.
     *  Error 4xx (mis. HTTP 400 "Legal Issues!") adalah penolakan per-judul/per-request:
     *  jangan menandai domain mati, karena itu akan melumpuhkan seluruh provider. */
    private suspend fun fetchApiText(url: String, referer: String? = null): String {
        val host = hostOf(url)
        var clientError: Exception? = null
        var lastError: Exception? = null

        if (host == null || !isDead(host)) {
            try {
                val text = app.get(url, referer = referer, timeout = API_TIMEOUT).text
                // Respons kosong (mis. endpoint Sub tanpa subtitle) bukan tanda domain mati.
                if (text.isNotBlank()) return text
            } catch (e: Exception) {
                lastError = e
                if (isClientError(e)) clientError = e else if (host != null) markDead(host)
            }
        }

        for (domain in domains) {
            val mirrorHost = hostOf(domain) ?: continue
            if (mirrorHost == host || isDead(mirrorHost)) continue
            val mirrorUrl = if (host != null) url.replace(host, mirrorHost) else url
            try {
                val text = app.get(mirrorUrl, referer = referer, timeout = API_TIMEOUT).text
                if (text.isNotBlank()) {
                    mainUrl = domain
                    return text
                }
            } catch (e: Exception) {
                lastError = e
                if (isClientError(e)) clientError = e else markDead(mirrorHost)
            }
        }

        throw ErrorLoadingException(
            if (clientError != null)
                "Kisskh menolak permintaan (HTTP ${httpErrorCode(clientError)}): ${clientError.message}"
            else
                "Semua domain Kisskh tidak dapat diakses: ${lastError?.message ?: "respons kosong"}"
        )
    }

    /** Normalisasi URL lama ke domain aktif */
    private fun normalizeUrl(url: String): String {
        val host = hostOf(url) ?: return url
        if (host in KNOWN_HOSTS && !url.startsWith(mainUrl)) {
            return url.replace("https://$host", mainUrl).replace("http://$host", mainUrl)
        }
        return url
    }

    /** Pemetaan terverifikasi 2026-10: type 0=All 1=Drama/Kshow 2=Movie Asia 3=Anime 4=Hollywood;
     *  country 0=All 1=China 2=Korea 3=Japan 4=Hong Kong 5=Thailand;
     *  status 0=All 1=Ongoing 2=Completed; order 1=Popular 2=Latest Update */
    override val mainPage = mainPageOf(
        "&sub=0&country=0&status=0&order=2" to "Latest Update",
        "&type=1&sub=0&country=2&status=1&order=2" to "Ongoing Kdrama",
        "&type=1&sub=0&country=2&status=0&order=1" to "Popular Kdrama",
        "&type=1&sub=0&country=1&status=0&order=1" to "Popular Cdrama",
        "&type=1&sub=0&country=3&status=0&order=1" to "J-Drama",
        "&type=1&sub=0&country=5&status=0&order=1" to "Thai Drama",
        "&type=3&sub=0&country=0&status=0&order=1" to "Anime",
        "&type=2&sub=0&country=0&status=0&order=1" to "Asian Movies",
        "&type=4&sub=0&country=0&status=0&order=1" to "Hollywood",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val res = fetchApiText("$mainUrl/api/DramaList/List?page=$page${request.data}")
            .let { tryParseJson<Responses>(it) }
        val data = res?.data
        val home = data?.mapNotNull { media -> media.toSearchResponse() }
            ?: throw ErrorLoadingException("Invalid JSON response")
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = home,
                isHorizontalImages = true
            ),
            hasNext = data.size >= 10
        )
    }

    private fun Media.toSearchResponse(): SearchResponse? {

        return newAnimeSearchResponse(
            title ?: return null,
            "$title/$id",
            TvType.TvSeries,
        ) {
            this.posterUrl = thumbnail
            addSub(episodesCount)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val searchResponse =
            fetchApiText("$mainUrl/api/DramaList/Search?q=$encodedQuery&type=0", referer = "$mainUrl/")
        return tryParseJson<ArrayList<Media>>(searchResponse)?.mapNotNull { media ->
            media.toSearchResponse()
        } ?: throw ErrorLoadingException("Invalid JSON response")
    }

    private fun getTitle(str: String): String {
        return str.replace(NON_ALPHANUM_REGEX, "-")
    }

    override suspend fun load(url: String): LoadResponse? {
        val safeUrl = normalizeUrl(url)
        val urlParts = safeUrl.split("/")
        if (urlParts.size < 2) throw ErrorLoadingException("Invalid URL format")
        val contentId = urlParts.last()
        val titleSlug = urlParts.dropLast(1).lastOrNull() ?: ""
        val res = fetchApiText(
            "$mainUrl/api/DramaList/Drama/$contentId?isq=false",
            referer = "$mainUrl/Drama/$titleSlug?id=$contentId"
        ).let { tryParseJson<MediaDetail>(it) }
            ?: throw ErrorLoadingException("Invalid JSON response")

        val episodes = res.episodes?.map { eps ->
            val number = eps.number?.toInt()
            newEpisode(Data(res.title, number, res.id, eps.id).toJson()) {
                this.episode = number
            }
        } ?: throw ErrorLoadingException("No episodes found")

        return newTvSeriesLoadResponse(
            res.title ?: return null,
            safeUrl,
            when {
                res.type == "Movie" -> TvType.Movie
                res.type == "Anime" -> TvType.Anime
                episodes.size == 1 -> TvType.Movie
                else -> TvType.TvSeries
            },
            episodes
        ) {
            this.posterUrl = res.thumbnail
            this.year = res.releaseDate?.split("-")?.first()?.toIntOrNull()
            this.plot = res.description
            this.tags = listOf("${res.country}", "${res.status}", "${res.type}")
            this.showStatus = when (res.status) {
                "Completed" -> ShowStatus.Completed
                "Ongoing" -> ShowStatus.Ongoing
                else -> null
            }
        }
    }

    private fun getLanguage(sub: Subtitle): String {
        return when {
            !sub.land.isNullOrBlank() -> sub.land
            !sub.label.isNullOrBlank() -> when (sub.label) {
                "Indonesia" -> "id"
                "English" -> "en"
                "Arabic" -> "ar"
                "Khmer" -> "km"
                "Malay" -> "ms"
                else -> sub.label
            }
            else -> "en"
        }
    }

    private fun inferQuality(url: String): Int {
        val lowerUrl = url.lowercase()
        return when {
            // Standard quality markers
            lowerUrl.contains("2160p") || lowerUrl.contains("4k") || lowerUrl.contains("v2160") -> Qualities.P2160.value
            lowerUrl.contains("1080p") || lowerUrl.contains("v1080") || lowerUrl.contains("fullhd") -> Qualities.P1080.value
            lowerUrl.contains("720p") || lowerUrl.contains("v720") || lowerUrl.contains("v765") -> Qualities.P720.value
            lowerUrl.contains("480p") || lowerUrl.contains("v480") -> Qualities.P480.value
            lowerUrl.contains("360p") || lowerUrl.contains("v360") -> Qualities.P360.value
            // Default to 720p for kisskh streams
            lowerUrl.contains("hls") || lowerUrl.contains("cdnvideo") -> Qualities.P720.value
            else -> Qualities.P720.value
        }
    }

    private suspend fun fetchKey(apiUrl: String): String {
        val cached = KEY_CACHE[apiUrl]
        if (cached != null) return cached

        var lastException: Exception? = null
        repeat(KEY_FETCH_RETRIES) { attempt ->
            try {
                // Google Script mengembalikan 302 ke googleusercontent.com.
                // OkHttp di CloudStream follow redirect otomatis, tapi kadang butuh
                // request kedua; kita coba .text langsung (OkHttp sudah follow-redirect).
                val key = app.get(apiUrl, timeout = KEY_TIMEOUT).text
                    .let { tryParseJson<Key>(it) }?.key
                if (!key.isNullOrEmpty()) {
                    KEY_CACHE[apiUrl] = key
                    return key
                }
            } catch (e: Exception) {
                lastException = e
                // Retry cepat tanpa delay panjang (Google Script kadang butuh 1 retry)
                if (attempt < KEY_FETCH_RETRIES - 1) {
                    delay(300L)
                }
            }
        }
        throw ErrorLoadingException(
            "Failed to fetch key after $KEY_FETCH_RETRIES attempts: ${lastException?.message ?: "Empty key"}"
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val loadData = tryParseJson<Data>(data) ?: throw ErrorLoadingException("Gagal memuat data")

        return coroutineScope {
            // Kedua key diambil bersamaan (async sebelum await), bukan berurutan.
            val videoKeyDeferred = async {
                fetchKey("$KEY_FETCH_API${loadData.epsId}&version=$API_VERSION")
            }
            // Subtitle key opsional: kegagalannya tidak boleh memblokir pemutaran.
            val subKeyDeferred = async {
                runCatching { fetchKey("$SUB_FETCH_API${loadData.epsId}&version=$API_VERSION") }.getOrNull()
            }

            var found = false
            val linkCallback: (ExtractorLink) -> Unit = { link ->
                found = true
                callback.invoke(link)
            }

            val emitSource: suspend (String?) -> Unit = { link ->
                if (!link.isNullOrBlank()) {
                    safeApiCall {
                        when {
                            // Type 2 = widget countdown untuk episode yang belum tayang, bukan video.
                            link.contains("tickcounter.com", true) -> Unit
                            link.contains(".m3u8", true) || link.contains(".mp4", true) -> {
                                val isHls = link.contains(".m3u8", true)
                                linkCallback(
                                    newExtractorLink(
                                        this@KisskhProvider.name,
                                        this@KisskhProvider.name,
                                        fixUrl(link),
                                        INFER_TYPE
                                    ) {
                                        this.referer = "$mainUrl/"
                                        this.quality = inferQuality(link)
                                        if (isHls) this.headers = mapOf(
                                            "Referer" to "$mainUrl/",
                                            "Origin" to mainUrl
                                        )
                                    }
                                )
                            }
                            // Kirim URL utuh: format ThirdParty sekarang memuat parameter
                            // `caption_1=https://...` yang dulu terpotong oleh substringBefore("=http").
                            else -> loadExtractor(link, "$mainUrl/", subtitleCallback, linkCallback)
                        }
                    }
                }
            }

            val videoKey = videoKeyDeferred.await()
            val episodeUrl = "$mainUrl/api/DramaList/Episode/${loadData.epsId}.png?err=false&ts=&time=&kkey=$videoKey"
            val episodeReferer = "$mainUrl/Drama/${getTitle(loadData.title ?: "")}/Episode-${loadData.eps}?id=${loadData.id}&ep=${loadData.epsId}&page=0&pageSize=100"

            val source = runCatching { fetchApiText(episodeUrl, referer = episodeReferer) }
                .getOrNull()
                ?.let { tryParseJson<Sources>(it) }

            if (source != null) {
                // Type 2 menandakan episode terkunci: Video berisi countdown, lewati.
                if (source.type != 2) {
                    emitSource(source.video)
                    emitSource(source.videoTmp)
                }
                emitSource(source.thirdParty)
            }

            // Subtitle opsional — jangan gagalkan pemutaran bila subKey null
            subKeyDeferred.await()?.let { subKey ->
                runCatching { processSubtitles(subKey, loadData.epsId, subtitleCallback) }
            }

            // Sukses hanya bila benar-benar ada link yang di-emit.
            found
        }
    }

    private suspend fun processSubtitles(subKey: String, epsId: Int?, subtitleCallback: (SubtitleFile) -> Unit) {
        fetchApiText("$mainUrl/api/Sub/$epsId?kkey=$subKey").let { res ->
            tryParseJson<List<Subtitle>>(res)?.forEach { sub ->
                val src = sub.src ?: return@forEach
                subtitleCallback.invoke(
                    newSubtitleFile(
                        getLanguage(sub),
                        src
                    )
                )
            }
        }
    }
// SubDecryptor Code from Thanks to https://github.com/Kohi-den/extensions-source/blob/515590ecfec6af2b915d23508266536f7f5a3ab8/src/en/kisskh/src/eu/kanade/tachiyomi/animeextension/en/kisskh/SubDecryptor.kt

    private val CHUNK_REGEX1 by lazy { Regex("^\\d+$", RegexOption.MULTILINE) }
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
        return object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                val request = chain.request().newBuilder().build()
                val response = chain.proceed(request)
                if (response.request.url.toString().contains(".txt")) {
                    val contentType = response.body.contentType()
                    val responseBody = response.body.string()
                    val chunks = responseBody.split(CHUNK_REGEX1)
                        .filter(String::isNotBlank)
                        .map(String::trim)
                    val decrypted = chunks.mapIndexed { index, chunk ->
                        val parts = chunk.split("\n")
                        val text = parts.drop(1)
                        val d = text.map { decrypt(it) }.joinToString("\n")
                        arrayOf<Any>(index + 1, parts.first(), d).joinToString("\n")
                    }.joinToString("\n\n")
                    val newBody = decrypted.toResponseBody(contentType)
                    return response.newBuilder().body(newBody).build()
                }
                return response
            }
        }
    }


    data class Data(
        val title: String?,
        val eps: Int?,
        val id: Int?,
        val epsId: Int?,
    )

    data class Sources(
        @JsonProperty("Video") val video: String?,
        @JsonProperty("Video_tmp") val videoTmp: String?,
        @JsonProperty("ThirdParty") val thirdParty: String?,
        @JsonProperty("Type") val type: Int?,
        @JsonProperty("dataSaver") val dataSaver: String?,
    )

    data class Subtitle(
        @JsonProperty("src") val src: String?,
        @JsonProperty("label") val label: String?,
        @JsonProperty("land") val land: String?,
    )

    data class Responses(
        @JsonProperty("data") val data: ArrayList<Media>? = arrayListOf(),
    )

    data class Media(
        @JsonProperty("episodesCount") val episodesCount: Int?,
        @JsonProperty("thumbnail") val thumbnail: String?,
        @JsonProperty("id") val id: Int?,
        @JsonProperty("title") val title: String?,
    )

    data class Episodes(
        @JsonProperty("id") val id: Int?,
        // API Kisskh mengirim nomor episode sebagai float (mis. 4.0).
        @JsonProperty("number") val number: Double?,
        @JsonProperty("sub") val sub: Int?,
    )

    data class MediaDetail(
        @JsonProperty("description") val description: String?,
        @JsonProperty("releaseDate") val releaseDate: String?,
        @JsonProperty("status") val status: String?,
        @JsonProperty("type") val type: String?,
        @JsonProperty("country") val country: String?,
        @JsonProperty("episodes") val episodes: ArrayList<Episodes>? = arrayListOf(),
        @JsonProperty("thumbnail") val thumbnail: String?,
        @JsonProperty("id") val id: Int?,
        @JsonProperty("title") val title: String?,
    )

    data class Key(
        val id: String,
        val version: String,
        val key: String,
    )
}
