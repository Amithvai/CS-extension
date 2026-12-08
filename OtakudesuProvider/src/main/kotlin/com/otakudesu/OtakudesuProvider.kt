package com.otakudesu

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addKitsuId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId

import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class OtakudesuProvider : MainAPI() {
    override var mainUrl = "https://otakudesu.blog"
    override var name = "OtakuDesu"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true

    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA
    )

    companion object {
        // Host download/stream yang tidak punya extractor (butuh captcha/akun)
        // atau tidak didukung CloudStream — dilewati berdasarkan nama link.
        val mirrorBlackList = arrayOf(
            "Otakufiles", // host mati
            "Viking",     // vikingfile.com: butuh Turnstile captcha
            "Zippy",      // zippyshare: host mati permanen
            "Racaty",     // racaty: host mati
            "Hxfile",     // hxfile: host mati / tidak didukung
            "MegaUp",     // megaup: butuh captcha / tidak didukung
        )
        private val NON_DIGIT_REGEX = Regex("\\D")
        private val YEAR_REGEX = Regex("\\d, (\\d*)")
        private val EPISODE_SLUG_REGEX = Regex("Episode\\s?(\\d+)")
        private val HTML_TAG_REGEX = Regex("<.*?>")
        private val DATA_ACTION_REGEX = Regex("""data:\s*\{\s*action:\s*"([^"]+)"\s*\}""")
        private val NONCE_ACTION_REGEX = Regex("""(?<!nonce[^}]{0,30},)action:\s*"([a-f0-9]+)"\s*\}""")
        private val EMBED_ACTION_REGEX = Regex("""nonce[^,]*,\s*action:\s*"([a-f0-9]+)"""")
        private val NONCE_ACTION2_REGEX = Regex("""nonce:[^,]+,action:"([^"]+)"""")
        private val QUALITY_PIXEL_REGEX = Regex("(\\d{3,4})[pP]")

        fun getType(t: String): TvType = when {
            t.contains("OVA", true) || t.contains("Special", true) -> TvType.OVA
            t.contains("Movie", true) -> TvType.AnimeMovie
            else -> TvType.Anime
        }

        fun getStatus(t: String): ShowStatus = when (t) {
            "Completed" -> ShowStatus.Completed
            "Ongoing" -> ShowStatus.Ongoing
            else -> ShowStatus.Completed
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/ongoing-anime/page/" to "Ongoing Anime",
        "$mainUrl/complete-anime/page/" to "Complete Anime"
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val response = try {
            app.get(request.data + page, timeout = 15_000L)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ErrorLoadingException("Gagal memuat halaman: ${e.message}")
        }
        if (response.code !in 200..299) {
            throw ErrorLoadingException("Gagal memuat halaman (HTTP ${response.code})")
        }
        val document = response.document
        val home = document.select("div.venz > ul > li").mapNotNull {
            it.toSearchResult()
        }
        val hasNext = document.selectFirst("a.next.page-numbers, .pagination .next") != null
        return newHomePageResponse(request.name, home, hasNext = hasNext)
    }

    private fun Element.toSearchResult(): AnimeSearchResponse? {
        val title = this.selectFirst("h2.jdlflm")?.text()?.trim() ?: return null
        val href = this.selectFirst("a")?.attr("href") ?: return null
        val posterUrl = this.select("div.thumbz > img").attr("src")
        val epNum = this.selectFirst("div.epz")?.ownText()?.replace(NON_DIGIT_REGEX, "")?.trim()
            ?.toIntOrNull()
        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
            addSub(epNum)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            app.get("$mainUrl/?s=$encodedQuery&post_type=anime", timeout = 15_000L).document.select("ul.chivsrc > li")
                .mapNotNull {
                    val title = it.selectFirst("h2 > a")?.ownText()?.trim() ?: return@mapNotNull null
                    val href = it.selectFirst("h2 > a")?.attr("href") ?: return@mapNotNull null
                    val posterUrl = it.selectFirst("img")?.attr("src") ?: ""
                    newAnimeSearchResponse(title, href, TvType.Anime) {
                        this.posterUrl = posterUrl
                    }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }


    override suspend fun load(url: String): LoadResponse {
        val response = try {
            app.get(url, timeout = 15_000L)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ErrorLoadingException("Gagal memuat detail anime: ${e.message}")
        }
        if (response.code !in 200..299) {
            throw ErrorLoadingException("Gagal memuat detail anime (HTTP ${response.code})")
        }
        val document = response.document
        val infoRows = document.select("div.infozingle > p")

        val title = infoRows.firstOrNull { it.text().contains("Judul", true) }
            ?.selectFirst("span")?.ownText()?.trim()?.removePrefix(":")?.trim()
            ?: "Unknown Title"
        val poster = document.selectFirst("div.fotoanime > img")?.attr("src")
        val tags = infoRows.firstOrNull { it.text().contains("Genre", true) }
            ?.select("span > a")?.map { it.text() } ?: emptyList()
        val type = getType(
            infoRows.firstOrNull { it.text().contains("Tipe", true) }
                ?.selectFirst("span")?.ownText()?.trim()?.removePrefix(":")?.trim() ?: "tv"
        )

        val year = YEAR_REGEX.find(
            infoRows.firstOrNull { it.text().contains("Rilis", true) }
                ?.selectFirst("span")?.text().orEmpty()
        )?.groupValues?.get(1)?.toIntOrNull()
        val status = getStatus(
            infoRows.firstOrNull { it.text().contains("Status", true) }
                ?.selectFirst("span")?.ownText()?.trim()?.removePrefix(":")?.trim() ?: "Completed"
        )
        val description = document.select("div.sinopc > p").text()

        // Optimasi kecepatan: metadata tracker (APIHolder + api.ani.zip) bersifat
        // opsional (hanya untuk judul EN/JP, poster HD, sinopsis per-episode).
        // Jalankan dengan timeout pendek agar tidak memblokir tampilnya
        // poster/plot utama dari Otakudesu sendiri.
        var animeMetaData: MetaAnimeData? = null
        var kitsuid: String? = null
        val tracker = withTimeoutOrNull(8_000L) {
            coroutineScope {
                val trackerDeferred = async {
                    try {
                        APIHolder.getTracker(listOf(title), TrackerType.getTypes(type), year, true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                val t = trackerDeferred.await()
                val mId = t?.malId
                if (mId != null) {
                    val syncMetaData = try {
                        app.get("https://api.ani.zip/mappings?mal_id=$mId", timeout = 6_000L).text
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (syncMetaData != null) {
                        animeMetaData = tryParseJson<MetaAnimeData>(syncMetaData)
                        kitsuid = animeMetaData?.mappings?.kitsuId
                    }
                }
                t
            }
        }
        val malId = tracker?.malId

        // Poster utama: prioritaskan poster Otakudesu (sudah tersedia & cepat),
        // tracker hanya dipakai bila poster lokal tidak ada.
        val backgroundposter = animeMetaData?.images?.find { it.coverType == "Fanart" }?.url ?: tracker?.cover

        val episodeLists = document.select("div.episodelist")
        val episodesContainer = episodeLists.firstOrNull { el ->
            el.selectFirst("span.monktit")?.text()?.contains("Episode List", ignoreCase = true) == true
        } ?: episodeLists.firstOrNull { el ->
            el.select("ul > li > a").any { it.attr("href").contains("/episode/", ignoreCase = true) }
        } ?: episodeLists.getOrNull(1) ?: episodeLists.firstOrNull()
        val episodes = episodesContainer?.select("ul > li")?.amap { element ->
            val name = element.selectFirst("a")?.text() ?: return@amap null
            val epRegex = EPISODE_SLUG_REGEX
            val epMatch = epRegex.find(name)
            var episodeNum = epMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
            val fallbackName = epMatch?.groupValues?.getOrNull(0) ?: name
            val link = fixUrl(element.selectFirst("a")?.attr("href") ?: return@amap null)

            if (type == TvType.AnimeMovie && episodeNum == null) {
                episodeNum = 1
            }

            val episodeKey = episodeNum?.toString()
            val metaEp = if (episodeKey != null) animeMetaData?.episodes?.get(episodeKey) else null

            val epOverview = metaEp?.overview
            val finalOverview = if (!epOverview.isNullOrBlank()) {
                epOverview
            } else {
                "Synopsis not yet available."
            }

            newEpisode(link) { 
                this.name = if (type == TvType.AnimeMovie) {
                    animeMetaData?.titles?.get("en") ?: animeMetaData?.titles?.get("ja") ?: title
                } else {
                    metaEp?.title?.get("en") ?: metaEp?.title?.get("ja") ?: fallbackName
                }
                this.episode = episodeNum
                this.score = Score.from10(metaEp?.rating)
                this.posterUrl = metaEp?.image ?: animeMetaData?.images?.firstOrNull()?.url ?: ""
                this.description = finalOverview
                this.addDate(metaEp?.airDateUtc)
                this.runTime = metaEp?.runtime
            }
        }?.filterNotNull()?.reversed() ?: emptyList()

        val recommendations =
            document.select("div.isi-recommend-anime-series > div.isi-konten").mapNotNull {
                val recName = it.selectFirst("span.judul-anime > a")?.text() ?: return@mapNotNull null
                val recHref = it.selectFirst("a")?.attr("href") ?: return@mapNotNull null
                val recPosterUrl = it.selectFirst("a > img")?.attr("src") ?: ""
                newAnimeSearchResponse(recName, recHref, TvType.Anime) {
                    this.posterUrl = recPosterUrl
                }
            }

        val apiDescription = animeMetaData?.description?.replace(HTML_TAG_REGEX, "")
        val rawPlot = apiDescription ?: animeMetaData?.episodes?.get("1")?.overview
        
        val finalPlot = if (!rawPlot.isNullOrBlank()) {
            rawPlot
        } else {
            description
        }

        return newAnimeLoadResponse(title, url, type) {
            this.engName = animeMetaData?.titles?.get("en") ?: title
            this.japName = animeMetaData?.titles?.get("ja") ?: animeMetaData?.titles?.get("x-jat")
            // Poster: pakai poster Otakudesu (host lokal, cepat). Tracker image hanya
            // fallback bila poster lokal tidak ada.
            this.posterUrl = poster ?: tracker?.image
            this.backgroundPosterUrl = backgroundposter
            this.year = year
            addEpisodes(DubStatus.Subbed, episodes)
            this.showStatus = status
            this.plot = finalPlot
            this.tags = tags
            this.recommendations = recommendations
            addMalId(malId)
            addAniListId(tracker?.aniId?.toIntOrNull())
            if (kitsuid != null) addKitsuId(kitsuid)
        }
    }


    data class ResponseSources(
        @JsonProperty("id") val id: String,
        @JsonProperty("i") val i: String,
        @JsonProperty("q") val q: String,
    )

    data class ResponseData(
        @JsonProperty("data") val data: String
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = try {
            app.get(data, timeout = 15_000L)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw ErrorLoadingException("Gagal memuat video")
        }
        if (response.code !in 200..299) {
            throw ErrorLoadingException("Gagal memuat video (HTTP ${response.code})")
        }
        val document = response.document

        val found = AtomicBoolean(false)
        val seenUrls = ConcurrentHashMap.newKeySet<String>()
        val wrappedCallback: (ExtractorLink) -> Unit = { link ->
            if (seenUrls.add(link.url)) {
                found.set(true)
                callback(link)
            }
        }

        runAllAsync(
            {
                val scriptData = document.select("script:containsData(__x__nonce)").firstOrNull()?.data()
                    ?: document.select("script:containsData(mirrorstream)").firstOrNull()?.data()
                    ?: document.select("script:containsData(admin-ajax)").lastOrNull()?.data()
                    ?: ""

                val embedAction = EMBED_ACTION_REGEX.find(scriptData)
                    ?.groupValues?.getOrNull(1)
                    ?: NONCE_ACTION2_REGEX.find(scriptData)?.groupValues?.getOrNull(1)
                val nonceAction = DATA_ACTION_REGEX.find(scriptData)?.groupValues?.getOrNull(1)
                    ?: NONCE_ACTION_REGEX.find(scriptData)?.groupValues?.getOrNull(1)
                        ?.takeIf { it != embedAction }

                if (nonceAction != null && embedAction != null) {
                    val nonceResp = try {
                        app.post(
                            "$mainUrl/wp-admin/admin-ajax.php",
                            data = mapOf("action" to nonceAction),
                            referer = data,
                            timeout = 15_000L
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    val nonce = nonceResp?.takeIf { it.code in 200..299 }?.text
                        ?.let { tryParseJson<ResponseData>(it) }?.data
                        ?: return@runAllAsync

                    document.select("div.mirrorstream > ul > li").amap { li ->
                        val dataContent = li.select("a").attr("data-content")
                        if (dataContent.isNotBlank()) {
                            val decodedData = runCatching { base64Decode(dataContent) }.getOrNull() ?: return@amap null
                            val res = tryParseJson<ResponseSources>(decodedData) ?: return@amap null

                            val embedResp = try {
                                app.post(
                                    "${mainUrl}/wp-admin/admin-ajax.php",
                                    data = mapOf(
                                        "id" to res.id,
                                        "i" to res.i,
                                        "q" to res.q,
                                        "nonce" to nonce,
                                        "action" to embedAction
                                    ),
                                    referer = data,
                                    timeout = 15_000L
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                            val embedData = embedResp?.takeIf { it.code in 200..299 }?.text
                                ?.let { tryParseJson<ResponseData>(it) }?.data
                                ?: return@amap null

                            val decodedEmbed = runCatching { base64Decode(embedData) }.getOrNull() ?: return@amap null
                            val sources = Jsoup.parse(decodedEmbed).select("iframe").attr("src")
                            if (sources.isNotBlank()) {
                                loadCustomExtractor(sources, data, subtitleCallback, wrappedCallback, getQuality(res.q))
                            }
                        }
                    }
                }
            },
            {
                // Current episodes can expose the first player directly while the
                // mirror list is loaded asynchronously. Keep that player usable.
                document.select("#embed_holder iframe, .player-embed iframe, iframe[src]")
                    .mapNotNull { it.attr("abs:src").takeIf(String::isNotBlank) }
                    .distinct()
                    .amap { source -> loadCustomExtractor(source, data, subtitleCallback, wrappedCallback) }
            },
            {
                document.select("div.download li").map { ele ->
                    val quality = getQuality(ele.select("strong").text())
                    ele.select("a").map {
                        it.attr("href") to it.text()
                    }.filter {
                        // Blacklist dicek berdasarkan NAMA link (Mega/Viking/Otakufiles/dll),
                        // bukan URL — link ter-proteksi link.desustream.com tidak mengandung nama host.
                        !inBlacklist(it.second) && quality != Qualities.P360.value
                    }.amap {
                        // link.desustream.com & desudrive.com me-redirect (302) ke host final
                        val link = resolveRedirectUrl(it.first, "$mainUrl/") ?: return@amap null
                        loadCustomExtractor(
                            link,
                            data,
                            subtitleCallback,
                            wrappedCallback,
                            quality
                        )
                    }
                }
            }
        )

        return found.get()
    }

    private suspend fun resolveRedirectUrl(url: String, referer: String): String? {
        var currentUrl = url
        repeat(5) {
            if (currentUrl.contains("mega.nz/", ignoreCase = true) ||
                currentUrl.contains("mega.co.nz/", ignoreCase = true)
            ) {
                return currentUrl
            }
            val response = try {
                app.get(currentUrl, referer = referer, allowRedirects = false, timeout = 15_000L)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return null
            }
            if (response.code in 300..399) {
                val location = response.headers["Location"] ?: response.headers["location"] ?: return null
                currentUrl = runCatching { URI(currentUrl).resolve(location).toString() }.getOrElse { return null }
            } else {
                return if (response.code in 200..299) currentUrl else null
            }
        }
        return currentUrl
    }

    private suspend fun loadCustomExtractor(
        url: String,
        referer: String? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        quality: Int = Qualities.Unknown.value,
    ) {
        if (quality == Qualities.Unknown.value) {
            loadExtractor(url, referer, subtitleCallback, callback)
            return
        }
        val collected = CopyOnWriteArrayList<ExtractorLink>()
        loadExtractor(url, referer, subtitleCallback) { link ->
            collected.add(link)
        }
        for (link in collected) {
            callback(
                newExtractorLink(
                    link.name,
                    link.name,
                    link.url,
                    link.type
                ) {
                    this.referer = link.referer
                    this.quality = if (quality != Qualities.Unknown.value) quality else link.quality
                    this.headers = link.headers
                    this.extractorData = link.extractorData
                }
            )
        }
    }

    private fun inBlacklist(host: String?): Boolean {
        return mirrorBlackList.any { host?.contains(it, true) == true }
    }

    private fun getQuality(str: String?): Int {
        return QUALITY_PIXEL_REGEX.find(str ?: "")?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Qualities.Unknown.value
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MetaImage(
        @JsonProperty("coverType") val coverType: String?,
        @JsonProperty("url") val url: String?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MetaEpisode(
        @JsonProperty("episode") val episode: String?,
        @JsonProperty("airDateUtc") val airDateUtc: String?,
        @JsonProperty("runtime") val runtime: Int?,
        @JsonProperty("image") val image: String?,
        @JsonProperty("title") val title: Map<String, String>?,
        @JsonProperty("overview") val overview: String?,
        @JsonProperty("rating") val rating: String?,
        @JsonProperty("finaleType") val finaleType: String?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MetaAnimeData(
        @JsonProperty("titles") val titles: Map<String, String>?,
        @JsonProperty("description") val description: String?,
        @JsonProperty("images") val images: List<MetaImage>?,
        @JsonProperty("episodes") val episodes: Map<String, MetaEpisode>?,
        @JsonProperty("mappings") val mappings: MetaMappings? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MetaMappings(
        @JsonProperty("themoviedb_id") val themoviedbId: Int? = null,
        @JsonProperty("kitsu_id") val kitsuId: String? = null
    )
}

