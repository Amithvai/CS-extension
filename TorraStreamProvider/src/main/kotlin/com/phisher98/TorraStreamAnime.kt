package com.phisher98

import android.content.SharedPreferences
import android.util.Base64
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.runAllAsync
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.SyncIdName
import com.lagradost.cloudstream3.syncproviders.SyncRepo
import com.lagradost.cloudstream3.syncproviders.providers.AniListApi.CoverImage
import com.lagradost.cloudstream3.syncproviders.providers.AniListApi.LikePageInfo
import com.lagradost.cloudstream3.syncproviders.providers.AniListApi.RecommendationConnection
import com.lagradost.cloudstream3.syncproviders.providers.AniListApi.SeasonNextAiringEpisode
import com.lagradost.cloudstream3.syncproviders.providers.AniListApi.Title
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.nicehttp.RequestBodyTypes
import com.phisher98.TorraStream.Companion.Knaben
import com.phisher98.TorraStream.Companion.Meteorfortheweebs
import com.phisher98.TorraStream.Companion.TorrentioAnimeAPI
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Calendar

open class TorraStreamAnime(private val sharedPref: SharedPreferences) : MainAPI() {
    override var name = "TorraStream-Anime"
    override var mainUrl = "https://anilist.co"
    override var supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
    override var lang = "en"
    override val supportedSyncNames = setOf(SyncIdName.Anilist)
    override val hasMainPage = true
    override val hasQuickSearch = false
    private val repo = SyncRepo(AccountManager.aniListApi)
    private val apiUrl = "https://graphql.anilist.co"
    private val anilistAPI = "https://graphql.anilist.co"
    private val mediaLimit = 20
    private val isAdult = false
    private val headerJSON =
        mapOf("Accept" to "application/json", "Content-Type" to "application/json")
    private val torrentioDebian= "https://torrentio.strem.fun"
    private val TorrentsDB = "https://torrentsdb.com"

    private fun Any.toStringData(): String {
        return this.toJson()
    }

    private suspend fun anilistAPICall(
        query: String,
        variables: Map<String, Any?>? = null
    ): AnilistAPIResponse? {
        val body = if (variables != null) {
            mapOf("query" to query, "variables" to variables)
                .toJson()
                .toRequestBody(RequestBodyTypes.JSON.toMediaTypeOrNull())
        } else null
        val test = runCatching {
            if (body != null) {
                app.post(apiUrl, headers = headerJSON, requestBody = body, timeout = 15_000L)
            } else {
                app.post(apiUrl, headers = headerJSON, data = mapOf("query" to query), timeout = 15_000L)
            }
        }.getOrNull() ?: return null
        return runCatching {
            test.text.let { tryParseJson<AnilistAPIResponse>(it) }
        }.getOrNull()
    }

    private fun Media.toSearchResponse(): SearchResponse {
        val title = this.title.english ?: this.title.romaji ?: ""
        val url = "$mainUrl/anime/${this.id}"
        val posterUrl = this.coverImage.large
        val rating = this.averageScore
        return newAnimeSearchResponse(title, url, TvType.Anime) {
            this.posterUrl = posterUrl
            this.score= Score.from100(rating)
        }
    }

    private suspend fun MainPageRequest.toSearchResponseList(
        page: Int
    ): Pair<List<SearchResponse>, Boolean> {
        val res = anilistAPICall(this.data.replace("###", "$page"))
        val data = res?.data?.page?.media?.map { it.toSearchResponse() }
            ?: return emptyList<SearchResponse>() to false
        val hasNextPage = res.data.page.pageInfo.hasNextPage ?: false
        return data to hasNextPage
    }
    private val currentYear = Calendar.getInstance().get(Calendar.YEAR)
    private val currentSeason = when (Calendar.getInstance().get(Calendar.MONTH)) {
        in 0..2 -> "WINTER"
        in 3..5 -> "SPRING"
        in 6..8 -> "SUMMER"
        else -> "FALL"
    }

    override val mainPage =
        mainPageOf(
            "query (\$page: Int = ###, \$sort: [MediaSort] = [TRENDING_DESC, POPULARITY_DESC], \$isAdult: Boolean = $isAdult) { Page(page: \$page, perPage: $mediaLimit) { pageInfo { total perPage currentPage lastPage hasNextPage } media(sort: \$sort, isAdult: \$isAdult, type: ANIME) { id idMal season seasonYear format episodes chapters averageScore title { english romaji } coverImage { extraLarge large medium } synonyms nextAiringEpisode { timeUntilAiring episode } } } }" to
                    "Trending Now",
            "query (\$page: Int = ###, \$seasonYear: Int = $currentYear, \$sort: [MediaSort] = [TRENDING_DESC, POPULARITY_DESC], \$isAdult: Boolean = $isAdult) { Page(page: \$page, perPage: $mediaLimit) { pageInfo { total perPage currentPage lastPage hasNextPage } media(sort: \$sort, seasonYear: \$seasonYear, season: $currentSeason, isAdult: \$isAdult, type: ANIME) { id idMal season seasonYear format episodes chapters averageScore title { english romaji } coverImage { extraLarge large medium } synonyms nextAiringEpisode { timeUntilAiring episode } } } }" to
                    "Popular This Season",
            "query (\$page: Int = ###, \$sort: [MediaSort] = [POPULARITY_DESC], \$isAdult: Boolean = $isAdult) { Page(page: \$page, perPage: $mediaLimit) { pageInfo { total perPage currentPage lastPage hasNextPage } media(sort: \$sort, isAdult: \$isAdult, type: ANIME) { id idMal season seasonYear format episodes chapters averageScore title { english romaji } coverImage { extraLarge large medium } synonyms nextAiringEpisode { timeUntilAiring episode } } } }" to
                    "All Time Popular",
            "query (\$page: Int = ###, \$sort: [MediaSort] = [SCORE_DESC], \$isAdult: Boolean = $isAdult) { Page(page: \$page, perPage: $mediaLimit) { pageInfo { total perPage currentPage lastPage hasNextPage } media(sort: \$sort, isAdult: \$isAdult, type: ANIME) { id idMal season seasonYear format episodes chapters averageScore title { english romaji } coverImage { extraLarge large medium } synonyms nextAiringEpisode { timeUntilAiring episode } } } }" to
                    "Top 100 Anime",
            "Personal" to "Personal"
        )

    override suspend fun search(query: String): List<SearchResponse>? {
        val res = anilistAPICall(
            "query (\$search: String) { Page(page: 1, perPage: $mediaLimit) { pageInfo { total perPage currentPage lastPage hasNextPage } media(search: \$search, isAdult: $isAdult, type: ANIME) { id idMal season seasonYear format episodes chapters averageScore title { english romaji } coverImage { extraLarge large medium } synonyms nextAiringEpisode { timeUntilAiring episode } } } }",
            variables = mapOf("search" to query)
        )
        return res?.data?.page?.media?.map { it.toSearchResponse() }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.name.contains("Personal")) {
            repo.authUser()
                ?: return newHomePageResponse(
                    "Login required for personal content.",
                    emptyList<SearchResponse>(),
                    false
                )
            val homePageList =
                runCatching { repo.library().getOrNull() }.getOrNull()?.allLibraryLists.orEmpty().mapNotNull {
                    if (it.items.isEmpty()) return@mapNotNull null
                    val libraryName =
                        it.name.asString(activity ?: return@mapNotNull null)
                    HomePageList("${request.name}: $libraryName", it.items)
                }
            return newHomePageResponse(homePageList, false)
        } else {
            val data = request.toSearchResponseList(page)
            return newHomePageResponse(request.name, data.first, data.second)
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = url.removeSuffix("/").substringAfterLast("/")
        val data = runCatching {
            anilistAPICall(
                "query (\$id: Int = $id) { Media(id: \$id, type: ANIME) { id idMal title { romaji english } startDate { year } genres description averageScore status bannerImage coverImage { extraLarge large medium } episodes format nextAiringEpisode { episode } airingSchedule { nodes { episode } } recommendations { edges { node { id mediaRecommendation { id title { romaji english } coverImage { extraLarge large medium } } } } } } }"
            )?.data?.media
        }.getOrNull() ?: return null

        val aniId = id.toIntOrNull() ?: data.id
        val ids = AniIds(aniId, data.idMal)
        val posterurl = data.coverImage.extraLarge
        val backgroundUrl = data.bannerImage

        val jpTitle = data.title.romaji
        val syncMetaData = runCatching {
            app.get("https://api.ani.zip/mappings?anilist_id=${ids.id}", timeout = 10_000L).text
        }.getOrNull().orEmpty()
        val animeMetaData = tryParseJson<MetaAnimeData>(syncMetaData)
        val logoposter = animeMetaData?.images?.find { it.coverType == "Clearlogo" }?.url

        val href = LinkData(
            malId = ids.idMal,
            aniId = ids.id,
            title = data.getTitle(),
            jpTitle = jpTitle,
            year = data.startDate.year,
            isAnime = true
        ).toStringData()

        fun resolveTitle(epData: MetaEpisode?): String {
            val jsonTitle = epData?.title?.get("en")
                ?: epData?.title?.get("ja")
                ?: epData?.title?.get("x-jat")
                ?: animeMetaData?.titles?.get("en")
                ?: animeMetaData?.titles?.get("ja")
                ?: animeMetaData?.titles?.get("x-jat")
                ?: ""
            return jsonTitle.ifBlank { "Episode ${epData?.episode ?: ""}" }
        }

        fun createEpisode(i: Int): Episode {
            val epData = animeMetaData?.episodes?.get(i.toString())
            val linkData = LinkData(
                malId = ids.idMal,
                aniId = ids.id,
                title = data.getTitle(),
                jpTitle = jpTitle,
                year = data.startDate.year,
                season = 1,
                episode = i,
                isAnime = true,
            ).toStringData()

            return newEpisode(linkData) {
                this.season = 1
                this.episode = i
                this.name = resolveTitle(epData)
                this.posterUrl = epData?.image ?: animeMetaData?.images?.firstOrNull()?.url ?: ""
                this.description = epData?.overview ?: "No summary available"
                this.score = Score.from10(epData?.rating)
                this.runTime = epData?.runtime
                this.addDate(epData?.airDateUtc)
            }
        }

        val episodes = (1..data.totalEpisodes()).map { createEpisode(it) }

        return if (data.format?.contains("Movie",ignoreCase = true) == true) {
            newMovieLoadResponse(data.getTitle(), url, TvType.AnimeMovie, href) {
                id.toIntOrNull()?.let { addAniListId(it) }
                addMalId(ids.idMal)
                this.year = data.startDate.year
                this.plot = data.description
                this.backgroundPosterUrl = backgroundUrl ?: animeMetaData?.images?.firstOrNull { it.coverType == "Fanart" }?.url ?: data.bannerImage
                this.posterUrl = posterurl ?: animeMetaData?.images
                    ?.firstOrNull { it.coverType.equals("Poster", ignoreCase = true) }
                    ?.url
                    ?: data.getCoverImage()
                try { this.logoUrl = logoposter } catch(_:Throwable){}
                this.tags = data.genres
            }
        } else {
            newAnimeLoadResponse(data.getTitle(), url, TvType.Anime) {
                id.toIntOrNull()?.let { addAniListId(it) }
                addMalId(ids.idMal)
                addEpisodes(DubStatus.Subbed, episodes)
                this.year = data.startDate.year
                this.plot = data.description
                this.backgroundPosterUrl =
                    animeMetaData?.images?.firstOrNull { it.coverType == "Fanart" }?.url
                        ?: data.bannerImage
                this.posterUrl = animeMetaData?.images
                    ?.firstOrNull { it.coverType.equals("Poster", ignoreCase = true) }
                    ?.url
                    ?: data.getCoverImage()
                try { this.logoUrl = logoposter } catch(_:Throwable){}
                this.tags = data.genres
                this.showStatus = getStatus(data.status)
                this.recommendations = data.recommendations?.edges
                    ?.mapNotNull { edge ->
                        val recommendation = edge.node.mediaRecommendation ?:return@mapNotNull null
                        val title = recommendation.title?.english
                            ?: recommendation.title?.romaji
                            ?:  "Unknown"
                        val recommendationUrl = "$mainUrl/anime/${recommendation.id}"
                        newAnimeSearchResponse(title, recommendationUrl, TvType.Anime).apply {
                            this.posterUrl = recommendation.coverImage?.large
                        }
                    }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {

        val provider = sharedPref.getString("debrid_provider", null)
        val key = sharedPref.getString("debrid_key", null)
        val mediaData = tryParseJson<LinkData>(data) ?: throw ErrorLoadingException("Gagal memuat data video")
        var episode = mediaData.episode
        val aniid = mediaData.aniId
        var kitsuId = -1
        var type = TvType.TvSeries
        var anidbEid: Int? = null
        var imdbId: String? = null

        try {
            val anijson = app.get("https://api.ani.zip/mappings?anilist_id=$aniid", timeout = 10_000L).text
            val aniData = tryParseJson<AniZipData>(anijson)
            val mappings = aniData?.mappings
            if (mappings != null) {
                kitsuId = mappings.kitsuId ?: -1
                imdbId = mappings.imdbId
                val rawtype = mappings.type ?: ""
                if (rawtype.contains("MOVIE", ignoreCase = true)) {
                    type = TvType.Movie
                    episode = 1
                }
            }
            anidbEid = try { getAnidbEid(anijson, episode) } catch (_: Exception) { null }

        } catch (e: Exception) {
            logError(e)
        }

        val debianapiUrl = buildTorrentioApiUrl(sharedPref, torrentioDebian)
        val meteorUrl = buildMeteorUrl(sharedPref, Meteorfortheweebs)

        val filtered = filteredCallback(sharedPref, callback)
        val debrid = provider?.lowercase()
        // Knaben mengindeks rilisan nyaa/1337x yang umumnya memakai judul romaji
        val knabenTitle = mediaData.jpTitle?.takeIf { it.isNotBlank() } ?: mediaData.title

        when {
            isDebridService(provider) && !key.isNullOrEmpty() && (kitsuId != -1 || aniid != null) -> {
                val meteorId = if (kitsuId != -1) kitsuId else aniid
                val meteorPrefix = if (kitsuId != -1) "kitsu" else "anilist"
                runAllAsync(
                    { if (debrid != null && debrid in TORRENTIO_SUPPORTED_DEBRID && kitsuId != -1) invokeTorrentioAnimeDebian(debianapiUrl, type, kitsuId, episode, callback, filtered) },
                    { if (debrid != null && debrid in METEOR_SUPPORTED_DEBRID) invokeMeteorAnimeDebian(meteorUrl, type, meteorId, episode, callback, filtered, meteorPrefix) },
                    { if (!imdbId.isNullOrBlank()) invokeSubtitleAPI(imdbId, if (type == TvType.Movie) null else 1, episode, subtitleCallback) }
                )
            }
            provider == "AIO Streams" && !key.isNullOrEmpty() && !imdbId.isNullOrBlank() -> {
                val seasonNum = if (type == TvType.Movie) null else 1
                runAllAsync(
                    { invokeAIOStreamsDebian(key, imdbId, seasonNum, episode, callback, filtered) },
                    { invokeSubtitleAPI(imdbId, seasonNum, episode, subtitleCallback) }
                )
            }
            else -> {
                runAllAsync(
                    { invokeAnimetosho(anidbEid, filtered) },
                    { if (kitsuId != -1) invokeTorrentioAnimeType(TorrentioAnimeAPI, type, kitsuId, episode, filtered) },
                    { if (kitsuId != -1) invokeTorrentsDBAnime(TorrentsDB, kitsuId, if (type == TvType.Movie) null else 1, episode, callback, filtered) },
                    { invokeKnaben(Knaben, true, knabenTitle, mediaData.year, if (type == TvType.Movie) null else 1, episode, callback, filtered) },
                    { if (!imdbId.isNullOrBlank()) invokeSubtitleAPI(imdbId, if (type == TvType.Movie) null else 1, episode, subtitleCallback) }
                )
            }
        }


        return true
    }

    data class AnilistAPIResponse(
        @param:JsonProperty("data") val data: AnilistData,
    ) {
        data class AnilistData(
            @param:JsonProperty("Page") val page: AnilistPage?,
            @param:JsonProperty("Media") val media: anilistMedia?,
        ) {
            data class AnilistPage(
                @param:JsonProperty("pageInfo") val pageInfo: LikePageInfo,
                @param:JsonProperty("media") val media: List<Media>,
            )
        }

        data class anilistMedia(
            @param:JsonProperty("id") val id: Int,
            @param:JsonProperty("idMal") val idMal: Int? = null,
            @param:JsonProperty("startDate") val startDate: StartDate = StartDate(),
            @param:JsonProperty("episodes") val episodes: Int? = null,
            @param:JsonProperty("title") val title: Title,
            @param:JsonProperty("season") val season: String? = null,
            @param:JsonProperty("genres") val genres: List<String>? = emptyList(),
            @param:JsonProperty("averageScore") val averageScore: Int? = null,
            @param:JsonProperty("status") val status: String? = null,
            @param:JsonProperty("description") val description: String? = null,
            @param:JsonProperty("coverImage") val coverImage: CoverImage,
            @param:JsonProperty("bannerImage") val bannerImage: String? = null,
            @param:JsonProperty("nextAiringEpisode") val nextAiringEpisode: SeasonNextAiringEpisode? = null,
            @param:JsonProperty("airingSchedule") val airingSchedule: AiringScheduleNodes? = null,
            @param:JsonProperty("recommendations") val recommendations: RecommendationConnection? = null,
            @param:JsonProperty("format") val format: String? = null,
        ) {
            data class StartDate(@param:JsonProperty("year") val year: Int? = null)

            data class AiringScheduleNodes(
                @param:JsonProperty("nodes") val nodes: List<SeasonNextAiringEpisode>?
            )

            fun totalEpisodes(): Int {
                return nextAiringEpisode?.episode?.minus(1)
                    ?: episodes ?: airingSchedule?.nodes?.getOrNull(0)?.episode
                    ?: 0
            }

            fun getTitle(): String {
                return title.english ?: title.romaji ?: ""
            }

            fun getCoverImage(): String? {
                return coverImage.extraLarge ?: coverImage.large ?: coverImage.medium
            }
        }
    }

    data class LinkData(
        @param:JsonProperty("simklId") val simklId: Int? = null,
        @param:JsonProperty("traktId") val traktId: Int? = null,
        @param:JsonProperty("imdbId") val imdbId: String? = null,
        @param:JsonProperty("tmdbId") val tmdbId: Int? = null,
        @param:JsonProperty("tvdbId") val tvdbId: Int? = null,
        @param:JsonProperty("type") val type: String? = null,
        @param:JsonProperty("season") val season: Int? = null,
        @param:JsonProperty("episode") val episode: Int? = null,
        @param:JsonProperty("aniId") val aniId: Int? = null,
        @param:JsonProperty("malId") val malId: Int? = null,
        @param:JsonProperty("title") val title: String? = null,
        @param:JsonProperty("year") val year: Int? = null,
        @param:JsonProperty("orgTitle") val orgTitle: String? = null,
        @param:JsonProperty("isAnime") val isAnime: Boolean = false,
        @param:JsonProperty("airedYear") val airedYear: Int? = null,
        @param:JsonProperty("lastSeason") val lastSeason: Int? = null,
        @param:JsonProperty("epsTitle") val epsTitle: String? = null,
        @param:JsonProperty("jpTitle") val jpTitle: String? = null,
        @param:JsonProperty("date") val date: String? = null,
        @param:JsonProperty("airedDate") val airedDate: String? = null,
        @param:JsonProperty("isAsian") val isAsian: Boolean = false,
        @param:JsonProperty("isBollywood") val isBollywood: Boolean = false,
        @param:JsonProperty("isCartoon") val isCartoon: Boolean = false,
        @param:JsonProperty("isDub") val isDub: Boolean = false,
    )


    data class Media(
        @param:JsonProperty("id") val id: Int,
        @param:JsonProperty("idMal") val idMal: Int? = null,
        @param:JsonProperty("season") val season: String? = null,
        @param:JsonProperty("seasonYear") val seasonYear: Int? = null,
        @param:JsonProperty("format") val format: String? = null,
        @param:JsonProperty("averageScore") val averageScore: Int? = null,
        @param:JsonProperty("episodes") val episodes: Int? = null,
        @param:JsonProperty("title") val title: Title,
        @param:JsonProperty("description") val description: String? = null,
        @param:JsonProperty("coverImage") val coverImage: CoverImage,
        @param:JsonProperty("synonyms") val synonyms: List<String>? = emptyList(),
        @param:JsonProperty("nextAiringEpisode") val nextAiringEpisode: SeasonNextAiringEpisode? = null,
    )

    private suspend fun tmdbToAnimeId(title: String?, year: Int?, type: TvType): AniIds {
        if (title.isNullOrBlank()) return AniIds(null, null)

        val query = """
        query (
          ${'$'}page: Int = 1
          ${'$'}search: String
          ${'$'}sort: [MediaSort] = [POPULARITY_DESC, SCORE_DESC]
          ${'$'}type: MediaType
          ${'$'}season: MediaSeason
          ${'$'}seasonYear: Int
          ${'$'}format: [MediaFormat]
        ) {
          Page(page: ${'$'}page, perPage: 20) {
            media(
              search: ${'$'}search
              sort: ${'$'}sort
              type: ${'$'}type
              season: ${'$'}season
              seasonYear: ${'$'}seasonYear
              format_in: ${'$'}format
            ) {
              id
              idMal
            }
          }
        }
    """.trimIndent()

        val variables = mutableMapOf(
            "search" to title,
            "sort" to listOf("SEARCH_MATCH"),
            "type" to "ANIME",
            "format" to listOf(
                if (type == TvType.AnimeMovie) "MOVIE" else "TV",
                "ONA",
                "OVA"
            )
        )

        val data = mapOf(
            "query" to query,
            "variables" to variables
        ).toJson().toRequestBody(RequestBodyTypes.JSON.toMediaTypeOrNull())

        val res = app.post(anilistAPI, requestBody = data, timeout = 15_000L).text
            .let { tryParseJson<AniSearch>(it) }
            ?.data
            ?.let { it.Page?.media ?: it.media }
            ?.firstOrNull()

        return AniIds(res?.id, res?.idMal)
    }

    data class AniIds(val id: Int? = null, val idMal: Int? = null)

    data class AniMedia(
        @param:JsonProperty("id") val id: Int? = null,
        @param:JsonProperty("idMal") val idMal: Int? = null
    )

    data class AniPage(
        @param:JsonProperty("media") val media: ArrayList<AniMedia> = arrayListOf()
    )

    data class AniData(
        @param:JsonProperty("Page") val Page: AniPage? = null,
        @param:JsonProperty("media") val media: ArrayList<AniMedia>? = null
    )

    data class AniSearch(
        @param:JsonProperty("data") val data: AniData? = null
    )

    fun getStatus(t: String?): ShowStatus {
        return when {
            t?.contains("Returning", ignoreCase = true) == true -> ShowStatus.Ongoing
            t?.contains("RELEASING", ignoreCase = true) == true -> ShowStatus.Ongoing
            else -> ShowStatus.Completed
        }
    }
}
