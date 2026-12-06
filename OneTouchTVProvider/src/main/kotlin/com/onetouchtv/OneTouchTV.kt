package com.onetouchtv

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.net.URI
import java.net.URLEncoder

class OneTouchTV : MainAPI() {
    companion object {
        /** Domain API OneTouchTV (devcorp.me), urutan prioritas.
         * Semua mirror mengembalikan payload terenkripsi yang sama. */
        private val apiDomains = listOf(
            "https://api3.devcorp.me",
            "https://api2.devcorp.me",
            "https://api.devcorp.me",
            "https://onetouchtv.devcorp.me",
        )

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

        private fun hostOf(url: String): String? = runCatching { URI(url).host }.getOrNull()
    }

    override var mainUrl = apiDomains.first()
    override var name = "OneTouchTV"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    override val mainPage = mainPageOf(
        "vod/home" to "Home",
        "vod/movie?page=%d" to "Movie",
        "vod/filter?type=drama&page=%d" to "Drama",
        "vod/filter?type=show&page=%d" to "Variety Show",
        "vod/filter?country=korean&type=drama&page=%d" to "Korean Drama",
        "vod/filter?country=korean&type=movie&page=%d" to "Korean Movie",
        "vod/filter?country=chinese&type=drama&page=%d" to "Chinese Drama",
        "vod/filter?country=chinese&type=movie&page=%d" to "Chinese Movie",
        "vod/filter?country=thai&page=%d" to "Thai",
        "vod/filter?country=japanese&page=%d" to "Japanese",
        "vod/filter?country=filipino&page=%d" to "Filipino"
    )

    /**
     * Fetch teks dari API dengan fallback multi-domain + negative cache.
     * URL yang masuk harus memakai mainUrl saat ini.
     */
    private suspend fun fetchApiText(url: String): String {
        val host = hostOf(url)
        if (!isDead(host)) {
            val res = runCatching { app.get(url, referer = "$mainUrl/", timeout = 15_000L) }.getOrNull()
            if (res != null && res.isSuccessful) {
                val text = res.text
                if (text.isNotBlank()) return text
            }
            markDead(host)
        }
        val parsedUri = runCatching { URI(url) }.getOrNull()
        val pathWithQuery = buildString {
            append(parsedUri?.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
            parsedUri?.rawQuery?.let { append("?").append(it) }
        }
        for (domain in apiDomains) {
            val mirrorHost = hostOf(domain) ?: continue
            if (mirrorHost == host || isDead(mirrorHost)) continue
            val mirrorUrl = if (host != null) url.replaceFirst(host, mirrorHost) else "$domain$pathWithQuery"
            val res = runCatching { app.get(mirrorUrl, referer = "$domain/", timeout = 15_000L) }.getOrNull()
            if (res != null && res.isSuccessful) {
                val text = res.text
                if (text.isNotBlank()) {
                    mainUrl = domain
                    return text
                }
            }
            markDead(mirrorHost)
        }
        deadDomains.clear()
        throw ErrorLoadingException("Semua API OneTouchTV tidak dapat diakses")
    }

    /** Normalisasi URL lama ke domain aktif */
    private fun normalizeUrl(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val host = uri.host ?: return url
        val known = apiDomains.any { hostOf(it) == host }
        if (!known) return url
        val activeUri = runCatching { URI(mainUrl) }.getOrNull() ?: return url
        if (uri.scheme == activeUri.scheme && host == activeUri.host) return url
        val pathWithQuery = buildString {
            append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
            uri.rawQuery?.let { append("?").append(it) }
        }
        return "$mainUrl$pathWithQuery"
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/vod/search?page=$page&keyword=$encodedQuery"
        val responseText = try {
            fetchApiText(url)
        } catch (e: Exception) {
            throw ErrorLoadingException("Failed to fetch search data: ${e.message}")
        }
        val decryptedJson = try {
            decryptString(responseText)
        } catch (e: Exception) {
            throw ErrorLoadingException("Failed to decrypt search response: ${e.message}")
        }
        val results: List<SearchResult> = if (decryptedJson.trim().startsWith("[")) {
            tryParseJson<Array<SearchResult>>(decryptedJson)?.toList()
        } else {
            tryParseJson<Search>(decryptedJson)?.result
        } ?: throw ErrorLoadingException("Failed to parse search results")
        if (results.isEmpty()) return null
        val mapped = results.mapNotNull { result ->
            val id = result.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            newTvSeriesSearchResponse(
                result.title ?: "Unknown",
                "$mainUrl/vod/$id/detail",
                inferTvType(result.type)
            ) { posterUrl = result.image?.normalizeImageUrl() }
        }
        if (mapped.isEmpty()) return null
        return newSearchResponseList(mapped, hasNext = results.size >= 30)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$mainUrl/${request.data.format(page)}"
        val rawResponse = try {
            fetchApiText(url)
        } catch (e: Exception) {
            throw ErrorLoadingException("Failed to fetch ${request.name}: ${e.message}")
        }
        val decryptedJson = try {
            decryptString(rawResponse)
        } catch (e: Exception) {
            throw ErrorLoadingException("Failed to decrypt ${request.name} response: ${e.message}")
        }
        if (decryptedJson.isBlank()) throw ErrorLoadingException("${request.name}: empty response after decryption")

        return if (request.name == "Home") {
            val parser = tryParseJson<MediaResult>(decryptedJson)
                ?: throw ErrorLoadingException("Failed to parse home page data")
            val allMedia = buildList {
                addAll(parser.randomSlideShow ?: emptyList())
                addAll(parser.recents ?: emptyList())
            }
            val uniqueMedia = allMedia.distinctBy { it.id2 ?: it.id ?: it.title }
            val filteredMedia = uniqueMedia.filter { media ->
                settingsForProvider.enableAdult || !(media.type?.contains("RAW", ignoreCase = true) ?: false)
            }
            val groupedByCountry = filteredMedia.groupBy { it.country?.trim()?.lowercase() ?: "unknown" }
            val homeLists = groupedByCountry.mapNotNull { (country, items) ->
                if (items.size > 4) {
                    HomePageList(
                        name = country.replaceFirstChar { it.uppercase() },
                        list = items.map { it.toSearchResponse(mainUrl) },
                        isHorizontalImages = false
                    )
                } else null
            }
            newHomePageResponse(list = homeLists, hasNext = false)
        } else {
            val items = tryParseJson<Array<SearchResult>>(decryptedJson)?.toList()
                ?: throw ErrorLoadingException("Failed to parse ${request.name} data")
            val tvType = if (request.name.endsWith("Movie")) TvType.Movie else TvType.TvSeries
            newHomePageResponse(
                list = listOf(HomePageList(
                    name = request.name,
                    list = items.mapNotNull { item ->
                        val id = item.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        newTvSeriesSearchResponse(item.title ?: "Unknown", "$mainUrl/vod/$id/detail", tvType) {
                            posterUrl = item.image?.normalizeImageUrl()
                        }
                    },
                    isHorizontalImages = false
                )),
                hasNext = items.size >= 30
            )
        }
    }

    private fun inferTvType(type: String?): TvType =
        if (type?.equals("movie", ignoreCase = true) == true) TvType.Movie else TvType.TvSeries

    private fun MediaItem.toSearchResponse(mainUrl: String): SearchResponse =
        newTvSeriesSearchResponse(title ?: "Unknown", "$mainUrl/vod/${id2 ?: id ?: "0"}/detail", inferTvType(type)) {
            posterUrl = image?.normalizeImageUrl()
        }

    /**
     * Normalisasi URL gambar agar bisa dimuat cepat:
     *  - media.themoviedb.org → image.tmdb.org (menghindari 301 redirect)
     *  - i.mydramalist.com → pakai varian kecil (350px) supaya ringan
     */
    private fun String.normalizeImageUrl(): String {
        var url = this
        if (url.contains("media.themoviedb.org")) {
            url = url.replace("media.themoviedb.org", "image.tmdb.org")
        }
        // mydramalist: 4f = ukuran penuh, 4c/_4c = medium. Pakai medium agar ringan.
        if (url.contains("i.mydramalist.com")) {
            url = url.replace(Regex("_4f(\\.(jpg|jpeg|png|webp))"), "_4c$1")
        }
        return url
    }

    override suspend fun load(url: String): LoadResponse {
        val safeUrl = normalizeUrl(url)
        val rawResponse = try {
            fetchApiText(safeUrl)
        } catch (e: Exception) {
            throw ErrorLoadingException("Failed to fetch details: ${e.message}")
        }
        val decryptedJson = try {
            decryptString(rawResponse)
        } catch (e: Exception) {
            throw ErrorLoadingException("Failed to decrypt detail response: ${e.message}")
        }
        val parser = tryParseJson<LoadData>(decryptedJson) ?: throw ErrorLoadingException("Failed to parse detail data")
        if (parser.title.isNullOrBlank() && parser.id.isNullOrBlank() && parser.id2.isNullOrBlank()) {
            throw ErrorLoadingException("Detail tidak ditemukan")
        }
        val title = parser.title ?: "Unknown"
        val poster = parser.image?.normalizeImageUrl() ?: ""
        val backgroundPoster = parser.poster?.normalizeImageUrl()
            ?.takeIf { it.isNotBlank() && it != "null" } ?: poster
        val description = parser.description ?: ""
        val year = parser.year?.toIntOrNull()
        val status = when (parser.status?.trim()?.lowercase()) {
            "finished airing", "completed" -> ShowStatus.Completed
            "ongoing" -> ShowStatus.Ongoing
            "upcoming" -> null
            else -> ShowStatus.Completed
        }
        val actors = parser.actors.map { ActorData(Actor(it.name ?: "", it.image ?: "")) }
        val tags = parser.genres.map { it.replaceFirstChar(Char::uppercase) }
        val isMovie = parser.type?.equals("movie", ignoreCase = true) == true
        val isUpcoming = parser.status.equals("upcoming", ignoreCase = true)
        val episodes = parser.episodes.mapNotNull { ep ->
            val identifier = ep.identifier ?: return@mapNotNull null
            val playId = ep.playId ?: return@mapNotNull null
            newEpisode("$mainUrl/vod/$identifier/episode/$playId") { name = "Episode ${ep.episode ?: "?"}" }
        }
        // API sering mengembalikan movies dengan daftar episode kosong, tetapi
        // /vod/{id}/episode/1 tetap menyajikan stream (source "kisskh"). Tanpa
        // fallback ini, mayoritas film tampil kosong dan tidak bisa diputar.
        val playableEpisodes = if (episodes.isNotEmpty() || isUpcoming) {
            episodes
        } else {
            val vid = parser.id2 ?: parser.id
            if (vid == null) emptyList() else listOf(
                newEpisode("$mainUrl/vod/$vid/episode/1") {
                    name = if (isMovie) "Movie" else "Episode 1"
                }
            )
        }
        val recommendation = fetchRecommendations()
        if (isMovie && playableEpisodes.size == 1) {
            return newMovieLoadResponse(title, safeUrl, TvType.Movie, playableEpisodes.first().data) {
                this.backgroundPosterUrl = backgroundPoster
                this.posterUrl = poster
                this.plot = description
                this.tags = tags
                this.year = year
                this.score = Score.from10(parser.rating?.toDoubleOrNull())
                this.duration = parser.runtime
                this.actors = actors
                this.recommendations = recommendation
            }
        }
        return newTvSeriesLoadResponse(
            title,
            safeUrl,
            if (isMovie) TvType.Movie else TvType.TvSeries,
            playableEpisodes.reversed()
        ) {
            this.backgroundPosterUrl = backgroundPoster
            this.posterUrl = poster
            this.plot = description
            this.tags = tags
            this.showStatus = status
            this.year = year
            this.score = Score.from10(parser.rating?.toDoubleOrNull())
            this.duration = parser.runtime
            this.actors = actors
            this.recommendations = recommendation
        }
    }

    private suspend fun fetchRecommendations(): List<SearchResponse> {
        return try {
            val rawTopResponse = fetchApiText("$mainUrl/vod/top")
            val topJson = decryptString(rawTopResponse)
            val topParser = tryParseJson<OneTouchTVParser>(topJson) ?: return emptyList()
            buildList {
                topParser.day?.forEach { add(it.toSearchResponse()) }
                topParser.week?.forEach { add(it.toSearchResponse()) }
                topParser.month?.forEach { add(it.toSearchResponse()) }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun OneTouchTVParser.TopMedia.toSearchResponse(): SearchResponse =
        newTvSeriesSearchResponse(title ?: "Unknown", "$mainUrl/vod/${id2 ?: id ?: "0"}/detail", inferTvType(type)) {
            posterUrl = image?.normalizeImageUrl()
        }

    private fun resolveLinkType(type: String?): ExtractorLinkType? =
        when (type?.trim()?.lowercase()) {
            "hls", "m3u8" -> ExtractorLinkType.M3U8
            "dash", "mpd" -> ExtractorLinkType.DASH
            "mp4", "video" -> ExtractorLinkType.VIDEO
            else -> INFER_TYPE
        }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = coroutineScope {
        val safeData = normalizeUrl(data)
        val primaryResult = runCatching {
            val raw = fetchApiText(safeData)
            val dec = decryptString(raw)
            parseSourcesAndTracks(dec)
        }

        val proxyUrl = if (safeData.contains("/vod/")) safeData.replaceFirst("/vod/", "/web/vod/") else null
        val proxyResult = if (proxyUrl != null) {
            runCatching {
                val raw = fetchApiText(proxyUrl)
                val dec = decryptString(raw)
                parseSourcesAndTracks(dec)
            }
        } else null

        if (primaryResult.isFailure && (proxyResult == null || proxyResult.isFailure)) {
            val err = primaryResult.exceptionOrNull()
            throw ErrorLoadingException("Failed to load episode links: ${err?.message}")
        }

        val (primarySources, primaryTracks) = primaryResult.getOrNull() ?: (emptyList<SourceItem>() to emptyList())
        val (proxySources, proxyTracks) = proxyResult?.getOrNull() ?: (emptyList<SourceItem>() to emptyList())

        // API mengirim tiap bahasa subtitle dua kali (file berbeda, isi sama).
        val rawTracks = primaryTracks.ifEmpty { proxyTracks }
        val tracks = rawTracks.distinctBy { "${it.name}|${it.code ?: it.file}" }
        launch {
            tracks.forEach { track ->
                val file = track.file?.takeIf { it.isNotBlank() } ?: return@forEach
                subtitleCallback(newSubtitleFile(track.name ?: "Unknown", file))
            }
        }

        val emittedUrls = HashSet<String>()
        var emittedCount = 0

        for (src in primarySources) {
            val url = src.url?.takeIf { it.isNotBlank() } ?: continue
            if (!emittedUrls.add(url)) continue
            val sourceName = src.name?.replaceFirstChar { it.uppercase() } ?: "Source"
            // Jangan pasang Referer default: CDN seperti loklok (akm-cdn-play.hitv.ltd)
            // menolak request dengan 403 bila ada Referer asing. Hanya teruskan Referer
            // jika memang dikirim oleh API.
            val headers = java.util.TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER).apply {
                put(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                )
                src.headers?.forEach { (k, v) -> put(k, v) }
            }
            callback(newExtractorLink(sourceName, sourceName, url, resolveLinkType(src.type)) {
                this.quality = getQualityFromName(src.quality ?: "")
                this.referer = headers["Referer"] ?: ""
                this.headers = headers
            })
            emittedCount++
        }

        for (src in proxySources) {
            val url = src.url?.takeIf { it.isNotBlank() } ?: continue
            if (!emittedUrls.add(url)) continue
            val sourceName = "${src.name?.replaceFirstChar { it.uppercase() } ?: "Source"} (Proxy)"
            callback(newExtractorLink(sourceName, sourceName, url, resolveLinkType(src.type)) {
                this.quality = getQualityFromName(src.quality ?: "")
                this.referer = ""
            })
            emittedCount++
        }

        emittedCount > 0
    }
}
