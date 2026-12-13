package com.moviebox

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.nicehttp.RequestBodyTypes
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody

class MovieboxProvider : MainAPI() {
    override var mainUrl = "https://movieboxhd.net"
    private val apiUrl = "https://h5-api.aoneroom.com/wefeed-h5api-bff"
    private val defaultPlayerUrl = "https://mzfi.me"
    override val instantLinkLoading = true
    override var name = "MovieBox"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "id"
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AsianDrama
    )

    // Hybrid catalog menus: trending + filter (with channelId and optional country)
    // paginate deep while avoiding short curated ranking lists that go stale.
    override val mainPage: List<MainPageData> = mainPageOf(
        "trending:ONEROOM_MOVIE" to "Trending Movies",
        "filter:1" to "Movies",
        "filter:2" to "TV Series",
        "filter:7" to "Short Drama",
        "filter:1:Indonesia" to "Indonesian Movies",
        "filter:2:Indonesia" to "Indonesian Series",
        "filter:2:Korea" to "K-Drama",
        "filter:2:China" to "C-Drama",
        "filter:2:Japan" to "J-Drama",
        "filter:2:Thailand" to "Thai-Drama",
        "trending:ONEROOM_ANIMATION" to "Anime & Animation",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val parts = request.data.split(":")
        val kind = parts.firstOrNull().orEmpty()
        val value = parts.getOrNull(1).orEmpty()
        val items = when (kind) {
            "filter" -> {
                val channelId = value.toIntOrNull() ?: 1
                val country = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
                val payload = buildMap<String, Any> {
                    put("channelId", channelId)
                    put("page", page)
                    put("perPage", 28)
                    if (country != null) put("country", country)
                }
                val body = payload.toJson().toRequestBody(RequestBodyTypes.JSON.toMediaTypeOrNull())
                app.post("$apiUrl/subject/filter", requestBody = body, timeout = TIMEOUT)
                    .text.let { AppUtils.tryParseJson<Media>(it) }?.data?.items
            }
            "trending" -> {
                app.get("$apiUrl/subject/trending?tabId=$value&page=$page&perPage=18", timeout = TIMEOUT)
                    .text.let { AppUtils.tryParseJson<Media>(it) }?.data?.subjectList
            }
            else -> {
                app.get("$apiUrl/ranking-list/content?id=$value&page=$page&perPage=12", timeout = TIMEOUT)
                    .text.let { AppUtils.tryParseJson<Media>(it) }?.data?.subjectList
            }
        }?.map { it.toSearchResponse(this) }
            ?: throw ErrorLoadingException("No Data Found")
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    private inline fun <T> safeRun(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    // Search requires a guest JWT that the site obtains from the x-user response
    // header on any anonymous API call; cache it for the session.
    @Volatile
    private var guestToken: String? = null

    private suspend fun ensureGuestToken(forceRefresh: Boolean = false): String? {
        if (!forceRefresh) {
            guestToken?.let { return it }
        }
        return safeRun {
            val res = app.get("$apiUrl/country-code", timeout = TIMEOUT)
            val raw = res.headers["x-user"] ?: return@safeRun null
            AppUtils.tryParseJson<TokenUser>(raw)?.token?.also { guestToken = it }
        }
    }

    private suspend fun fetchSearch(query: String, token: String?): Media? {
        val headers = buildMap {
            put("content-type", "application/json")
            put("Accept", "application/json")
            put("X-Client-Info", CLIENT_INFO_HEADER)
            put("x-request-lang", "en")
            token?.let { put("Authorization", "Bearer $it") }
        }
        return app.post(
            "$apiUrl/subject/search",
            requestBody = mapOf(
                "keyword" to query,
                "page" to 1,
                "perPage" to 20,
                "subjectType" to 0,
            ).toJson().toRequestBody(RequestBodyTypes.JSON.toMediaTypeOrNull()),
            headers = headers,
            timeout = TIMEOUT,
        ).text.let { AppUtils.tryParseJson<Media>(it) }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        var token = ensureGuestToken()
        var response = safeRun { fetchSearch(query, token) }
        if ((response == null || (response.code != null && response.code != 0)) && token != null) {
            guestToken = null
            token = ensureGuestToken(forceRefresh = true)
            response = safeRun { fetchSearch(query, token) }
        }
        if (response == null) {
            throw ErrorLoadingException("Gagal menghubungi server pencarian MovieBox")
        }
        if (response.code != null && response.code != 0) {
            throw ErrorLoadingException(response.message?.takeIf { it.isNotBlank() } ?: "Pencarian gagal (${response.code})")
        }
        return response.data?.items
            ?.distinctBy { it.detailPath ?: it.subjectId }
            ?.map { it.toSearchResponse(this) }
            ?: emptyList()
    }

    override suspend fun load(url: String): LoadResponse {
        val detailPath = url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
        if (detailPath.isBlank()) throw ErrorLoadingException("Invalid URL")

        val response = app.get("$apiUrl/detail?detailPath=$detailPath", timeout = TIMEOUT)
            .text.let { AppUtils.tryParseJson<MediaDetail>(it) }
        if (response?.code != null && response.code != 0) {
            throw ErrorLoadingException(response.message?.takeIf { it.isNotBlank() } ?: "Gagal memuat detail (${response.code})")
        }
        val document = response?.data ?: throw ErrorLoadingException("Failed to load details")
        val subject = document.subject ?: throw ErrorLoadingException("Subject not found")
        val subjectId = subject.subjectId.orEmpty()
        val title = subject.title ?: ""
        val poster = subject.cover?.url
        val tags = subject.genre?.split(",")?.map { it.trim() }
        val year = subject.releaseDate?.take(4)?.toIntOrNull()
        val mappedType = mapTvType(subject.subjectType)
        val hasSeriesEpisodes = document.resource?.seasons?.any { (it.maxEp ?: 0) > 0 } == true
        val tvType = if (mappedType != TvType.TvSeries && hasSeriesEpisodes) TvType.TvSeries else mappedType
        val description = subject.description
        val trailer = subject.trailer?.videoAddress?.url
        val rating = subject.imdbRatingValue?.toDoubleOrNull()
        val actors = document.stars?.mapNotNull { cast ->
            val name = cast.name ?: return@mapNotNull null
            ActorData(Actor(name, cast.avatarUrl), roleString = cast.character)
        }?.distinctBy { it.actor }
        val recommendations = if (subjectId.isNotEmpty()) {
            safeRun {
                app.get("$apiUrl/subject/detail-rec?subjectId=$subjectId&page=1&perPage=12", timeout = TIMEOUT)
                    .text.let { AppUtils.tryParseJson<Media>(it) }
                    ?.data?.items
                    ?.map { it.toSearchResponse(this@MovieboxProvider) }
            }
        } else {
            null
        }

        return if (tvType == TvType.TvSeries) {
            val episodes = document.resource?.seasons?.mapNotNull { season ->
                val maxEp = season.maxEp ?: return@mapNotNull null
                val episodeNumbers = if (season.allEp.isNullOrEmpty()) {
                    (1..maxEp).toList()
                } else {
                    season.allEp.split(",").mapNotNull { it.trim().toIntOrNull() }.filter { it in 1..maxEp }
                }
                episodeNumbers.map { ep ->
                    newEpisode(LoadData(subjectId, season.se, ep, detailPath).toJson()) {
                        this.season = season.se
                        this.episode = ep
                    }
                }
            }?.flatten().orEmpty()
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.year = year
                this.plot = description
                this.tags = tags
                this.score = Score.from10(rating)
                this.actors = actors
                this.recommendations = recommendations
                addTrailer(trailer, addRaw = true)
            }
        } else {
            newMovieLoadResponse(title, url, tvType, LoadData(subjectId, detailPath = detailPath).toJson()) {
                this.posterUrl = poster
                this.year = year
                this.plot = description
                this.tags = tags
                this.score = Score.from10(rating)
                this.actors = actors
                this.recommendations = recommendations
                addTrailer(trailer, addRaw = true)
            }
        }
    }

    // The player domain is served dynamically; the SPA referer must match it exactly
    // (host + /spa/videoPlayPage/movies/<detailPath>?id=<subjectId>&...) or the play
    // API silently returns empty streams.
    @Volatile
    private var playerBase: String? = null

    private suspend fun ensurePlayerBase(): String {
        playerBase?.let { return it }
        val fetched = safeRun {
            app.get("$apiUrl/media-player/get-domain", timeout = TIMEOUT)
                .text.let { AppUtils.tryParseJson<DomainResponse>(it) }?.data
                ?.trimEnd('/')?.takeIf { it.startsWith("http") }
        }
        if (fetched != null) {
            playerBase = fetched
            return fetched
        }
        return defaultPlayerUrl
    }

    private fun resolveMaxQuality(resolutions: String?): Int {
        val highest = resolutions
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.maxOrNull()
            ?.toString()
            ?: resolutions
        return getQualityFromName(highest)
    }

    private fun buildStreamHeaders(source: Media.Data.Stream): Map<String, String> {
        val cookie = source.signCookie?.takeIf { it.isNotBlank() } ?: return emptyMap()
        val headerKey = source.signHeaderKey?.takeIf { it.isNotBlank() } ?: "Cookie"
        return mapOf(headerKey to cookie)
    }

    private fun buildStreamLabel(baseName: String, codec: String?): String {
        val tag = codec?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return baseName
        return "$baseName [$tag]"
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = coroutineScope {
        val media = AppUtils.tryParseJson<LoadData>(data) ?: throw ErrorLoadingException("Gagal memuat data video")
        val mediaId = media.id.orEmpty()
        val detailPath = media.detailPath.orEmpty()
        if (mediaId.isEmpty() || detailPath.isEmpty()) {
            throw ErrorLoadingException("Data video tidak lengkap")
        }
        val season = media.season ?: 0
        val episode = media.episode ?: 0
        val base = ensurePlayerBase()
        val referer = "$base$SPA_VIDEO_PAGE/$detailPath?id=$mediaId&detailSe=&detailEp=&lang=en&type=%2Fmovie%2Fdetail"
        val playHeaders = mapOf(
            "Accept" to "application/json",
            "Origin" to base,
            "X-Client-Info" to CLIENT_INFO_HEADER,
            "X-Source" to "",
            "x-request-lang" to "en",
            "X-No-High-Risk-Restrict" to "0",
        )

        val play = safeRun {
            app.get(
                "$base/wefeed-h5api-bff/subject/play" +
                    "?subjectId=$mediaId&se=$season&ep=$episode&detailPath=$detailPath" +
                    "&streamSignType=1&supportCodecs%5Bhevc%5D=1&supportCodecs%5Bh264%5D=1",
                headers = playHeaders,
                referer = referer,
                timeout = TIMEOUT,
            ).text.let { AppUtils.tryParseJson<Media>(it) }?.data
        }

        val mp4Streams = play?.streams.orEmpty().filter { !it.url.isNullOrBlank() }
        val hlsStreams = play?.hls.orEmpty().filter { !it.url.isNullOrBlank() }
        val dashStreams = play?.dash.orEmpty().filter { !it.url.isNullOrBlank() }
        if (mp4Streams.isEmpty() && hlsStreams.isEmpty() && dashStreams.isEmpty()) {
            val downloadData = safeRun {
                app.get(
                    "$apiUrl/subject/download?subjectId=$mediaId&se=$season&ep=$episode&detailPath=$detailPath",
                    headers = mapOf(
                        "Accept" to "*/*",
                        "Origin" to DOWNLOAD_ORIGIN,
                    ),
                    referer = DOWNLOAD_REFERER,
                    timeout = TIMEOUT,
                ).text.let { AppUtils.tryParseJson<Media>(it) }?.data
            }
            val downloads = downloadData?.downloads.orEmpty().filter { !it.url.isNullOrBlank() }
            if (downloads.isNotEmpty()) {
                downloadData?.captions.orEmpty().forEach { subtitle ->
                    val url = subtitle.url ?: return@forEach
                    subtitleCallback.invoke(newSubtitleFile(subtitle.lanName.orEmpty(), url))
                }
                downloads.forEach { item ->
                    val url = item.url ?: return@forEach
                    val linkType = when {
                        url.contains(".mpd", ignoreCase = true) -> ExtractorLinkType.DASH
                        url.contains(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
                        url.contains(".mp4", ignoreCase = true) || url.contains(".mkv", ignoreCase = true) -> ExtractorLinkType.VIDEO
                        else -> INFER_TYPE
                    }
                    callback.invoke(
                        newExtractorLink(
                            this@MovieboxProvider.name,
                            if (item.resolution != null) "${this@MovieboxProvider.name} ${item.resolution}p" else this@MovieboxProvider.name,
                            url,
                            linkType,
                        ) {
                            this.referer = DOWNLOAD_REFERER
                            this.headers = mapOf(
                                "Referer" to DOWNLOAD_REFERER,
                                "Origin" to DOWNLOAD_ORIGIN,
                            )
                            this.quality = item.resolution?.let { getQualityFromName(it.toString()) } ?: Qualities.Unknown.value
                        }
                    )
                }
                return@coroutineScope true
            }

            val reason = when {
                play == null && downloadData == null -> "Gagal menghubungi server streaming MovieBox"
                play?.vipLocked == true || downloadData?.vipLocked == true -> "Konten ini terkunci VIP di MovieBox"
                play?.limited == true -> "Batas pemutaran MovieBox tercapai (${play.limitedCode.orEmpty()})"
                downloadData?.limited == true -> "Batas pemutaran MovieBox tercapai (${downloadData.limitedCode.orEmpty()})"
                else -> "Stream tidak tersedia di MovieBox"
            }
            throw ErrorLoadingException(reason)
        }

        val captionJob = async {
            val captionStream = hlsStreams.firstOrNull() ?: dashStreams.firstOrNull() ?: mp4Streams.firstOrNull()
            val streamId = captionStream?.id ?: return@async
            val format = captionStream.format ?: return@async
            safeRun {
                app.get(
                    "$apiUrl/subject/caption?format=$format&id=$streamId&subjectId=$mediaId&detailPath=$detailPath",
                    referer = "$base/",
                    timeout = TIMEOUT,
                ).text.let { AppUtils.tryParseJson<Media>(it) }?.data?.captions
            }.orEmpty().forEach { subtitle ->
                val url = subtitle.url ?: return@forEach
                subtitleCallback.invoke(newSubtitleFile(subtitle.lanName.orEmpty(), url))
            }
        }

        var emitted = false
        mp4Streams.forEach { source ->
            val url = source.url ?: return@forEach
            val streamHeaders = buildStreamHeaders(source)
            callback.invoke(
                newExtractorLink(
                    this@MovieboxProvider.name,
                    buildStreamLabel(this@MovieboxProvider.name, source.codecName),
                    url,
                    ExtractorLinkType.VIDEO,
                ) {
                    this.referer = "$base/"
                    this.quality = resolveMaxQuality(source.resolutions)
                    if (streamHeaders.isNotEmpty()) this.headers = streamHeaders
                }
            )
            emitted = true
        }
        hlsStreams.forEach { source ->
            val url = source.url ?: return@forEach
            val streamHeaders = buildStreamHeaders(source)
            callback.invoke(
                newExtractorLink(
                    "${this@MovieboxProvider.name} HLS",
                    buildStreamLabel("${this@MovieboxProvider.name} HLS", source.codecName),
                    url,
                    ExtractorLinkType.M3U8,
                ) {
                    this.referer = "$base/"
                    this.quality = resolveMaxQuality(source.resolutions)
                    if (streamHeaders.isNotEmpty()) this.headers = streamHeaders
                }
            )
            emitted = true
        }
        dashStreams.forEach { source ->
            val url = source.url ?: return@forEach
            val streamHeaders = buildStreamHeaders(source)
            callback.invoke(
                newExtractorLink(
                    "${this@MovieboxProvider.name} DASH",
                    buildStreamLabel("${this@MovieboxProvider.name} DASH", source.codecName),
                    url,
                    ExtractorLinkType.DASH,
                ) {
                    this.referer = "$base/"
                    this.quality = resolveMaxQuality(source.resolutions)
                    if (streamHeaders.isNotEmpty()) this.headers = streamHeaders
                }
            )
            emitted = true
        }
        captionJob.await()
        emitted
    }

    data class LoadData(
        val id: String? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val detailPath: String? = null,
    )

    companion object {
        private const val TIMEOUT = 15_000L
        private const val SPA_VIDEO_PAGE = "/spa/videoPlayPage/movies"
        private const val CLIENT_INFO_HEADER = """{"timezone":"Asia/Jakarta"}"""
        private const val DOWNLOAD_ORIGIN = "https://videodownloader.site"
        private const val DOWNLOAD_REFERER = "https://videodownloader.site/"

        fun mapTvType(subjectType: Int?): TvType = when (subjectType) {
            1 -> TvType.Movie
            2, 7 -> TvType.TvSeries
            else -> TvType.Movie
        }
    }
}

// -- API response models --

data class TokenUser(
    @JsonProperty("token") val token: String? = null,
)

data class DomainResponse(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("data") val data: String? = null,
)

data class Media(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("data") val data: Data? = null,
) {
    data class Data(
        @JsonProperty("subjectList") val subjectList: List<Items>? = null,
        @JsonProperty("items") val items: List<Items>? = null,
        @JsonProperty("streams") val streams: List<Stream>? = null,
        @JsonProperty("dash") val dash: List<Stream>? = null,
        @JsonProperty("hls") val hls: List<Stream>? = null,
        @JsonProperty("downloads") val downloads: List<DownloadItem>? = null,
        @JsonProperty("captions") val captions: List<Caption>? = null,
        @JsonProperty("hasResource") val hasResource: Boolean? = null,
        @JsonProperty("limited") val limited: Boolean? = null,
        @JsonProperty("limitedCode") val limitedCode: String? = null,
        @JsonProperty("vipLocked") val vipLocked: Boolean? = null,
    ) {
        data class Stream(
            @JsonProperty("id") val id: String? = null,
            @JsonProperty("format") val format: String? = null,
            @JsonProperty("url") val url: String? = null,
            @JsonProperty("resolutions") val resolutions: String? = null,
            @JsonProperty("signCookie") val signCookie: String? = null,
            @JsonProperty("signHeaderKey") val signHeaderKey: String? = null,
            @JsonProperty("codecName") val codecName: String? = null,
            @JsonProperty("vipLocked") val vipLocked: Boolean? = null,
        )

        data class DownloadItem(
            @JsonProperty("id") val id: String? = null,
            @JsonProperty("url") val url: String? = null,
            @JsonProperty("resolution") val resolution: Int? = null,
            @JsonProperty("size") val size: String? = null,
        )

        data class Caption(
            @JsonProperty("lan") val lan: String? = null,
            @JsonProperty("lanName") val lanName: String? = null,
            @JsonProperty("url") val url: String? = null,
        )
    }
}

data class MediaDetail(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("data") val data: Data? = null,
) {
    data class Data(
        @JsonProperty("subject") val subject: Items? = null,
        @JsonProperty("stars") val stars: List<Star>? = null,
        @JsonProperty("resource") val resource: Resource? = null,
    ) {
        data class Star(
            @JsonProperty("name") val name: String? = null,
            @JsonProperty("character") val character: String? = null,
            @JsonProperty("avatarUrl") val avatarUrl: String? = null,
        )

        data class Resource(
            @JsonProperty("seasons") val seasons: List<Season>? = null,
        ) {
            data class Season(
                @JsonProperty("se") val se: Int? = null,
                @JsonProperty("maxEp") val maxEp: Int? = null,
                @JsonProperty("allEp") val allEp: String? = null,
            )
        }
    }
}

data class Items(
    @JsonProperty("subjectId") val subjectId: String? = null,
    @JsonProperty("subjectType") val subjectType: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("releaseDate") val releaseDate: String? = null,
    @JsonProperty("duration") val duration: Long? = null,
    @JsonProperty("genre") val genre: String? = null,
    @JsonProperty("cover") val cover: Cover? = null,
    @JsonProperty("imdbRatingValue") val imdbRatingValue: String? = null,
    @JsonProperty("countryName") val countryName: String? = null,
    @JsonProperty("trailer") val trailer: Trailer? = null,
    @JsonProperty("detailPath") val detailPath: String? = null,
) {
    data class Cover(@JsonProperty("url") val url: String? = null)

    data class Trailer(
        @JsonProperty("videoAddress") val videoAddress: VideoAddress? = null,
    ) {
        data class VideoAddress(@JsonProperty("url") val url: String? = null)
    }
}

private fun Items.toSearchResponse(provider: MovieboxProvider): SearchResponse {
    val path = detailPath ?: subjectId
    return provider.newMovieSearchResponse(
        title ?: "",
        "${provider.mainUrl}/moviedetail/$path",
        MovieboxProvider.mapTvType(subjectType),
        false,
    ) {
        this.posterUrl = cover?.url
    }
}
