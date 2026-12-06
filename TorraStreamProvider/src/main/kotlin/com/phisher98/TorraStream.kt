package com.phisher98

import android.content.SharedPreferences
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.APIHolder.unixTimeMS
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addKitsuId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.runAllAsync
import com.lagradost.cloudstream3.syncproviders.SyncIdName
import com.lagradost.cloudstream3.toNewSearchResponseList
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.phisher98.BuildConfig
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Locale

class TorraStream(private val sharedPref: SharedPreferences) : TmdbProvider() {
    override var name = "TorraStream"
    override var mainUrl = "https://torrentio.strem.fun"
    override var supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama, TvType.Torrent)
    override var lang = "en"
    override val supportedSyncNames = setOf(SyncIdName.Trakt)
    override val hasMainPage = true
    override val hasQuickSearch = true

    companion object {
        private const val Cinemeta = BuildConfig.CINEMETA_URL
        const val SubtitlesAPI = "https://opensubtitles-v3.strem.io"
        // Verifikasi 2026-10: feed.animetosho.xyz sekarang hanya 308-redirect ke
        // feed.animetosho.net (domain kanonik terkini). Pakai .net langsung.
        const val AnimetoshoAPI = "https://feed.animetosho.net"
        const val TorrentioAnimeAPI = "https://torrentio.strem.fun/providers=nyaasi,animetosho,tokyotosho,anidex,nekobt%7Csort=seeders"
        // CATATAN (verifikasi 2026-10): ThePirateBay+ addon (thepiratebay-plus.strem.fun)
        // dan Stremio addon TorBox (stremio.torbox.app / torbox.stremio.app) sudah
        // NXDOMAIN, sedangkan instance pengganti yang ada (TPB beamup, MediaFusion
        // publik, Peerflix elfhosted) mati/wajib konfigurasi. Dihapus dari kode.
        // Torrentio sendiri sudah meng-scrape ThePirateBay, dan TorBox tetap bisa
        // dipakai sebagai debrid lewat jalur Torrentio/Meteor.
        val TRACKER_LIST_URL = listOf(
            "https://raw.githubusercontent.com/ngosang/trackerslist/refs/heads/master/trackers_best.txt",
            "https://raw.githubusercontent.com/ngosang/trackerslist/refs/heads/master/trackers_best_ip.txt",
        )

        private const val TRACKER_CACHE_TTL = 6 * 60 * 60 * 1000L

        @Volatile
        private var cachedTrackers: Set<String>? = null
        @Volatile
        private var trackersLastFetched: Long = 0L

        suspend fun getCachedTrackers(): Set<String> {
            if (cachedTrackers != null && System.currentTimeMillis() - trackersLastFetched < TRACKER_CACHE_TTL) {
                return cachedTrackers!!
            }
            val fetched = TRACKER_LIST_URL.amap { url ->
                runCatching {
                    app.get(url, timeout = 15_000L).text
                        .lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && !it.startsWith("#") }
                        .toList()
                }.getOrElse { emptyList() }
            }.flatten().toMutableSet()
            if (fetched.isNotEmpty()) {
                cachedTrackers = fetched
                trackersLastFetched = System.currentTimeMillis()
                return fetched
            }
            return cachedTrackers ?: emptySet()
        }
        const val Knaben = "https://knaben.org"
        private const val TorrentsDB = "https://torrentsdb.com"
        const val Meteorfortheweebs ="https://meteorfortheweebs.midnightignite.me"
        private const val tmdbAPI = "https://api.themoviedb.org/3"
        private const val apiKey = BuildConfig.TMDB_API_KEY

        fun getType(t: String?): TvType {
            return when (t) {
                "movie" -> TvType.Movie
                else -> TvType.TvSeries
            }
        }
    }

    override val mainPage = mainPageOf(
        "$tmdbAPI/trending/all/day?api_key=$apiKey&region=US" to "Trending",
        "$tmdbAPI/trending/movie/week?api_key=$apiKey&region=US&with_original_language=en" to "Popular Movies",
        "$tmdbAPI/trending/tv/week?api_key=$apiKey&region=US&with_original_language=en" to "Popular TV Shows",
        "$tmdbAPI/tv/airing_today?api_key=$apiKey&region=US&with_original_language=en" to "Airing Today TV Shows",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_networks=213" to "Netflix",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_networks=1024" to "Amazon",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_networks=2739" to "Disney+",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_networks=453" to "Hulu",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_networks=2552" to "Apple TV+",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_networks=49" to "HBO",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_networks=4330" to "Paramount+",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_networks=3353" to "Peacock",
        "$tmdbAPI/discover/movie?api_key=$apiKey&language=en-US&page=1&sort_by=popularity.desc&with_origin_country=IN&release_date.gte=${getDate().lastWeekStart}&release_date.lte=${getDate().today}" to "Trending Indian Movies",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_keywords=210024|222243&sort_by=popularity.desc&air_date.lte=${getDate().today}&air_date.gte=${getDate().today}" to "Airing Today Anime",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_keywords=210024|222243&sort_by=popularity.desc&air_date.lte=${getDate().nextWeek}&air_date.gte=${getDate().today}" to "On The Air Anime",
        "$tmdbAPI/discover/movie?api_key=$apiKey&with_keywords=210024|222243" to "Anime Movies",
        "$tmdbAPI/movie/top_rated?api_key=$apiKey&region=US" to "Top Rated Movies",
        "$tmdbAPI/tv/top_rated?api_key=$apiKey&region=US" to "Top Rated TV Shows",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_original_language=ko" to "Korean Shows",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_genres=99" to "Documentary",
        "$tmdbAPI/discover/movie?api_key=$apiKey&with_original_language=id&sort_by=popularity.desc" to "Film Indonesia",
        "$tmdbAPI/discover/tv?api_key=$apiKey&with_original_language=id&sort_by=popularity.desc" to "TV Indonesia",
    )

    private fun getImageUrl(link: String?): String? {
        if (link == null) return null
        return if (link.startsWith("/")) "https://image.tmdb.org/t/p/original$link" else link
    }

    override suspend fun getMainPage(
        page: Int, request: MainPageRequest
    ): HomePageResponse {
        val adultQuery =
            if (settingsForProvider.enableAdult) "" else "&without_keywords=190370|13059|226161|195669"
        val type = if (request.data.contains("/movie")) "movie" else "tv"
        val home = runCatching {
            app.get("${request.data}$adultQuery&page=$page", timeout = 15_000L).text
                .let { tryParseJson<Results>(it) }?.results?.mapNotNull { media ->
                    media.toSearchResponse(type)
                }
        }.getOrNull()
        return newHomePageResponse(request.name, home ?: emptyList())
    }

    private fun Media.toSearchResponse(type: String? = null): SearchResponse? {
        if (mediaType == "person") return null
        return newMovieSearchResponse(
            title ?: name ?: originalTitle ?: return null,
            Data(id = id, type = mediaType ?: type).toJson(),
            TvType.Movie,
        ) {
            this.posterUrl = getImageUrl(posterPath)
            this.score= Score.from10(voteAverage?.toString())
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query,1)?.items

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val encodedQuery = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        return runCatching {
            app.get(
                "$tmdbAPI/search/multi?api_key=$apiKey&language=en-US&query=$encodedQuery&page=$page&include_adult=${settingsForProvider.enableAdult}",
                timeout = 15_000L
            ).text.let { tryParseJson<Results>(it) }?.results?.mapNotNull { media ->
                media.toSearchResponse()
            }?.toNewSearchResponseList()
        }.getOrNull()
    }


    override suspend fun load(url: String): LoadResponse? {
        val data = tryParseJson<Data>(url) ?: return null
        val type = getType(data.type)
        val resUrl = if (type == TvType.Movie) {
            "$tmdbAPI/movie/${data.id}?api_key=$apiKey&append_to_response=keywords,credits,external_ids,videos,recommendations"
        } else {
            "$tmdbAPI/tv/${data.id}?api_key=$apiKey&append_to_response=keywords,credits,external_ids,videos,recommendations"
        }
        val res = runCatching {
            app.get(resUrl, timeout = 15_000L).text.let { tryParseJson<MediaDetail>(it) }
        }.getOrNull() ?: return null

        val title = res.title ?: res.name ?: return null
        val poster = getImageUrl(res.posterPath)
        val bgPoster = getImageUrl(res.backdropPath)
        val releaseDate = res.releaseDate ?: res.firstAirDate
        val year = releaseDate?.split("-")?.first()?.toIntOrNull()
        val genres = res.genres?.mapNotNull { it.name }
        val isCartoon = genres?.contains("Animation") ?: false
        val isAnime = isCartoon && (res.original_language == "zh" || res.original_language == "ja")
        val isAsian = !isAnime && (res.original_language == "zh" || res.original_language == "ko")
        val isBollywood = res.production_countries?.any { it.name == "India" } ?: false


        val keywords = res.keywords?.results?.mapNotNull { it.name }.orEmpty()
            .ifEmpty { res.keywords?.keywords?.mapNotNull { it.name } }

        val actors = res.credits?.cast?.mapNotNull { cast ->
            ActorData(
                Actor(
                    cast.name ?: cast.originalName ?: return@mapNotNull null,
                    getImageUrl(cast.profilePath)
                ), roleString = cast.character
            )
        } ?: emptyList()

        val recommendations = res.recommendations?.results?.mapNotNull { media -> media.toSearchResponse() }

        val trailer = res.videos?.results
            ?.firstOrNull { it.type.equals("Trailer", ignoreCase = true) && !it.key.isNullOrBlank() }
            ?.key
            ?.let { "https://www.youtube.com/watch?v=$it" }

        val comingSoonFlag = when (res.status?.lowercase()) {
            "released" -> false
            "post production", "in production", "planned" -> true
            else -> isUpcoming(releaseDate) // fallback
        }

        val logoUrl = fetchTmdbLogoUrl(
            tmdbAPI = tmdbAPI,
            apiKey = apiKey,
            type = type,
            tmdbId = res.id,
            appLangCode = "en"
        )
        val animeType = if (data.type?.contains("tv", ignoreCase = true) == true) "series" else "movie"
        val imdbId = res.external_ids?.imdb_id.orEmpty()
        val cineRes = runCatching {
            app.get("$Cinemeta/meta/$animeType/$imdbId.json", timeout = 15_000L).text.let { tryParseJson<CinemetaRes>(it) }
        }.getOrNull()

        return if (type == TvType.TvSeries) {
            val episodes = runCatching {
                res.seasons?.amap { season ->
                    runCatching {
                        val mediaType = data.type ?: "tv"
                        app.get("$tmdbAPI/$mediaType/${data.id}/season/${season.seasonNumber}?api_key=$apiKey", timeout = 15_000L).text
                            .let { tryParseJson<MediaDetailEpisodes>(it) }?.episodes?.map { eps ->
                                newEpisode(LoadData(
                                    title,
                                    year,
                                    isAnime,
                                    res.external_ids?.imdb_id,
                                    eps.seasonNumber,
                                    eps.episodeNumber
                                ).toJson())
                                {
                                    this.name = eps.name + if (isUpcoming(eps.airDate)) " • [UPCOMING]" else ""
                                    this.season = eps.seasonNumber
                                    this.episode = eps.episodeNumber
                                    this.posterUrl = getImageUrl(eps.stillPath)
                                    this.score = Score.from10(eps.voteAverage)
                                    this.description = eps.overview
                                    this.addDate(eps.airDate)
                                }
                            }.orEmpty()
                    }.getOrNull() ?: emptyList()
                }?.flatten()
            }.getOrNull() ?: listOf()

            if (isAnime) {
                val animeVideos = cineRes?.meta?.videos?.filter { it.season != 0 } ?: emptyList()
                val jpTitle = res.alternative_titles?.results?.find { it.iso_3166_1 == "JP" }?.title
                    ?: cineRes?.meta?.name
                val syncMetaData = runCatching {
                    app.get("https://api.ani.zip/mappings?imdb_id=$imdbId", timeout = 10_000L).text
                }.getOrNull().orEmpty()
                val animeMetaData = tryParseJson<MetaAnimeData>(syncMetaData)
                val kitsuid = animeMetaData?.mappings?.kitsuid
                fun buildEpisodeList(isDub: Boolean) = animeVideos.map { video ->
                    val videoYear = video.released?.split("-")?.firstOrNull()?.toIntOrNull()
                        ?: cineRes?.meta?.year?.toIntOrNull() ?: 0

                    newEpisode(
                        LinkData(
                            id = data.id,
                            imdbId = imdbId,
                            tvdbId = res.external_ids?.tvdb_id,
                            type = data.type,
                            season = video.season,
                            episode = video.episode,
                            title = title,
                            year = videoYear,
                            orgTitle = "",
                            isAnime = true,
                            airedYear = year,
                            epsTitle = video.title,
                            jpTitle = jpTitle,
                            date = video.released,
                            airedDate = res.releaseDate ?: res.firstAirDate,
                            isAsian = isAsian,
                            isBollywood = isBollywood,
                            isCartoon = isCartoon,
                            alttitle = res.title,
                            nametitle = res.name,
                            isDub = isDub
                        ).toJson()
                    ) {
                        this.name = video.title + if (isUpcoming(video.released)) " • [UPCOMING]" else ""
                        this.season = video.season
                        this.episode = video.episode
                        this.posterUrl = video.thumbnail
                        this.description = video.overview
                        addDate(video.released)
                    }
                }

                return newAnimeLoadResponse(title, url, TvType.Anime) {
                    val animeEpisodes = if (animeVideos.isNotEmpty()) buildEpisodeList(isDub = false) else episodes
                    addEpisodes(DubStatus.Subbed, animeEpisodes)
                    this.posterUrl = poster
                    this.backgroundPosterUrl = bgPoster
                    try { this.logoUrl = logoUrl } catch(_:Throwable){}
                    this.year = year
                    this.plot = res.overview
                    this.tags = keywords?.map { it.replaceFirstChar { c -> c.titlecase() } }
                        ?.takeIf { it.isNotEmpty() } ?: genres
                    this.score = Score.from10((res.vote_average as? Double)?.toString())
                    this.showStatus = getStatus(res.status)
                    this.recommendations = recommendations
                    this.actors = actors
                    addTrailer(trailer)
                    try { addKitsuId(kitsuid) } catch(_:Throwable){}
                    this.contentRating = cineRes?.meta?.appExtras?.certification
                    addImdbId(imdbId)
                }
            }

            newTvSeriesLoadResponse(
                title, url, TvType.TvSeries, episodes
            ) {
                this.posterUrl = poster
                this.backgroundPosterUrl = bgPoster
                try { this.logoUrl = logoUrl } catch(_:Throwable){}
                this.year = year
                this.plot = res.overview
                this.tags =  keywords.takeIf { !it.isNullOrEmpty() } ?: genres
                this.score = Score.from10((res.vote_average as? Double)?.toString())
                this.showStatus = getStatus(res.status)
                this.recommendations = recommendations
                this.actors = actors
                this.contentRating = cineRes?.meta?.appExtras?.certification
                addTrailer(trailer)
                addImdbId(res.external_ids?.imdb_id)
            }
        } else {
            val movieAniZipJson = runCatching {
                app.get("https://api.ani.zip/mappings?imdb_id=$imdbId", timeout = 10_000L).text
            }.getOrNull()
            newMovieLoadResponse(
                title,
                url,
                TvType.Movie,
                LoadData(res.title,year,isAnime,res.external_ids?.imdb_id, aniZipJson = movieAniZipJson).toJson()
            ) {
                this.posterUrl = poster
                this.comingSoon = comingSoonFlag
                this.backgroundPosterUrl = bgPoster
                try { this.logoUrl = logoUrl } catch(_:Throwable){}
                this.year = year
                this.plot = res.overview
                this.duration = res.runtime
                this.tags = keywords.takeIf { !it.isNullOrEmpty() } ?: genres
                this.score = Score.from10((res.vote_average as? Double)?.toString())
                this.recommendations = recommendations
                this.actors = actors
                this.contentRating = cineRes?.meta?.appExtras?.certification
                addTrailer(trailer)
                addImdbId(res.external_ids?.imdb_id)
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
        val dataObj = tryParseJson<LoadData>(data) ?: throw ErrorLoadingException("Gagal memuat data video")
        val isAnime = dataObj.isAnime
        val title = dataObj.title
        val season = dataObj.season
        var episode = dataObj.episode
        val id = dataObj.imdbId
        val year = dataObj.year
        val anijson = dataObj.aniZipJson ?: if (isAnime && !id.isNullOrBlank()) {
            runCatching {
                app.get("https://api.ani.zip/mappings?imdb_id=$id", timeout = 10_000L).text
            }.getOrNull().orEmpty()
        } else ""
        val aniData = tryParseJson<AniZipData>(anijson)
        val mappings = aniData?.mappings
        val kitsuId = mappings?.kitsuId

        val isMovie = mappings
            ?.type
            ?.contains("MOVIE", ignoreCase = true) == true

        episode = if (isMovie) 1 else episode
        val anidbEid = getAnidbEid(anijson, episode) ?: 0

        val torrentioapiUrl = buildTorrentioApiUrl(sharedPref, mainUrl)
        val nonDebridTorrentioUrl = buildTorrentioApiUrl(sharedPref, mainUrl, includeDebrid = false)
        val meteorUrl = buildMeteorUrl(sharedPref, Meteorfortheweebs)
        val filtered = filteredCallback(sharedPref, callback)
        val debrid = provider?.lowercase()
        val knabenTitle = dataObj.jpTitle?.takeIf { it.isNotBlank() } ?: title

        when {
            isDebridService(provider) && !key.isNullOrEmpty() -> {
                runAllAsync(
                    { if (debrid != null && debrid in TORRENTIO_SUPPORTED_DEBRID) invokeTorrentioDebian(torrentioapiUrl, id, season, episode, callback, filtered) },
                    { if (debrid != null && debrid in METEOR_SUPPORTED_DEBRID) invokeMeteorDebian(meteorUrl, id, season, episode, callback, filtered) },
                    { invokeSubtitleAPI(id, season, episode, subtitleCallback) }
                )
            }
            provider == "AIO Streams" && !key.isNullOrEmpty() -> {
                runAllAsync(
                    { invokeAIOStreamsDebian(key, id, season, episode, callback, filtered) },
                    { invokeSubtitleAPI(id, season, episode, subtitleCallback) }
                )
            }
            else -> {
                if (isAnime) {
                    runAllAsync(
                        { invokeTorrentio(nonDebridTorrentioUrl, id, season, episode, callback, filtered) },
                        { invokeAnimetosho(anidbEid, filtered) },
                        { if (kitsuId != null) invokeTorrentioAnime(TorrentioAnimeAPI, kitsuId, season, episode, filtered) },
                        { if (kitsuId != null) invokeTorrentsDBAnime(TorrentsDB, kitsuId, season, episode, callback, filtered) },
                        { invokeKnaben(Knaben, isAnime, knabenTitle, year, season, episode, callback, filtered) },
                        { invokeSubtitleAPI(id, season, episode, subtitleCallback) }
                    )
                } else {
                    runAllAsync(
                        { invokeTorrentio(nonDebridTorrentioUrl, id, season, episode, callback, filtered) },
                        { invokeTorrentsDB(TorrentsDB, id, season, episode, callback, filtered) },
                        { invokeKnaben(Knaben, isAnime, knabenTitle, year, season, episode, callback, filtered) },
                        { invokeSubtitleAPI(id, season, episode, subtitleCallback) }
                    )
                }
            }
        }
        return true
    }

    private fun getStatus(t: String?): ShowStatus {
        return when (t?.lowercase()) {
            "returning series", "continuing" -> ShowStatus.Ongoing
            else -> ShowStatus.Completed
        }
    }


    private fun isUpcoming(dateString: String?): Boolean {
        return try {
            val format = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            val dateTime = dateString?.let { format.parse(it)?.time } ?: return false
            unixTimeMS < dateTime
        } catch (t: Throwable) {
            logError(t)
            false
        }
    }
}

data class AniZipData(
    val mappings: AniZipMappings? = null
)
data class AniZipMappings(
    @param:JsonProperty("kitsu_id") val kitsuId: Int? = null,
    val type: String? = null,
    @param:JsonProperty("imdb_id") val imdbId: String? = null
)

suspend fun generateMagnetLink(
    hash: String?,
    name: String? = null,
): String {
    require(hash?.isNotBlank() == true)

    val trackers = TorraStream.getCachedTrackers()

    return buildString {
        append("magnet:?xt=urn:btih:").append(hash)
        if (!name.isNullOrBlank()) {
            append("&dn=")
            append(URLEncoder.encode(name, StandardCharsets.UTF_8.name()))
        }

        trackers
            .take(10)
            .forEach { tracker ->
                append("&tr=")
                append(URLEncoder.encode(tracker, StandardCharsets.UTF_8.name()))
            }
    }
}
