package com.dutamovie

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addScore
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

class DutaMovie : MainAPI() {
    companion object {
        private val EPISODE_SEARCH_REGEX = Regex("Episode\\s?([0-9]+)")
        private val SEASON_EP_CLEAN_REGEX = Regex("\\s*(Season|Episode)\\s*.*", RegexOption.IGNORE_CASE)
        private val NON_DIGIT_REGEX = Regex("\\D")
        private val PERMALINK_REGEX = Regex("(?i)Permalink (?:to|ke)\\s*")
        private val PROMO_REGEX = Regex("(?i)kunjungi halaman baru|ketik\\.live|download di sini")
        private val EPISODE_NUM_REGEX = Regex("Episode\\s*(\\d+)")
        private val IMAGE_SIZE_REGEX = Regex("(-\\d*x\\d*)")

        /** Host kanonik situs saat ini. aubergedelavenir.com dan seoulschool.org
         * dialihkan (301) ke arringtonaccuracy.com; dutamovie21.com & algarvebuzz.com
         * kini hanya halaman SEO. */
        private val domains = listOf(
            "https://arringtonaccuracy.com",
            "https://aubergedelavenir.com",
            "https://seoulschool.org",
        )

        /** Domain lama/baru untuk normalisasi URL tersimpan */
        private val KNOWN_HOSTS = listOf(
            "seoulschool.org",
            "algarvebuzz.com",
            "dutamovie21.com",
            "aubergedelavenir.com",
            "arringtonaccuracy.com",
        )

        private fun hostOf(url: String): String? = runCatching { URI(url).host }.getOrNull()
    }

    override var mainUrl = domains.first()
    override var name = "Dutamovie"
    override val hasMainPage = true
    override var lang = "id"
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AsianDrama
    )

    override val mainPage = mainPageOf(
        "box-office/page/%d/" to "Box Office",
        "serial-tv/page/%d/" to "TV Series",
        "country/indonesia/page/%d/" to "Indonesia",
        "country/japan/page/%d/" to "Japan",
        "country/korea/page/%d/" to "Korea",
        "country/china/page/%d/" to "China",
        "country/philippines/page/%d/" to "Philipines",
        "country/thailand/page/%d/" to "Thailand",
        "animasi/page/%d/" to "Animations",
    )

    /** Fetch dokumen dengan fallback multi-domain.
     * Kegagalan sementara tidak boleh meracuni cache: semua kandidat tetap dicoba
     * pada pemanggilan berikutnya, dan error terakhir dilewatkan ke pemanggil. */
    private suspend fun fetchDocument(url: String): Document {
        var lastError: Throwable? = null
        val candidates = LinkedHashSet<String>()
        candidates.add(url)

        val primaryHost = hostOf(url)
        domains.forEach { domain ->
            val mirrorHost = hostOf(domain) ?: return@forEach
            if (mirrorHost == primaryHost) return@forEach
            val mirrorUrl = if (primaryHost.isNullOrEmpty()) {
                domain
            } else {
                url.replace(primaryHost, mirrorHost)
            }
            candidates.add(mirrorUrl)
        }

        for (candidate in candidates) {
            val doc = runCatching {
                app.get(candidate, timeout = 15_000L).document
            }.getOrElse {
                lastError = it
                null
            } ?: continue

            hostOf(candidate)?.let { mainUrl = "https://$it" }
            return doc
        }

        throw ErrorLoadingException(
            "Semua domain Dutamovie tidak dapat diakses" +
                lastError?.message?.let { ": $it" }.orEmpty()
        )
    }

    /** Normalisasi URL lama (seoulschool.org dll) ke domain aktif */
    private fun normalizeUrl(url: String): String {
        val host = hostOf(url) ?: return url
        if (host in KNOWN_HOSTS && !url.startsWith(mainUrl)) {
            return url.replace("https://$host", mainUrl).replace("http://$host", mainUrl)
        }
        return url
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val document = fetchDocument("$mainUrl/${request.data.format(page)}")
        val items = document.select("article.item").mapNotNull { it.toSearchItem() }
        return newHomePageResponse(request.name, items)
    }

    private fun Element.toSearchItem(): SearchResponse? {
        val title = selectFirst("h2.entry-title > a")?.text()?.trim() ?: return null
        val href = fixUrl(selectFirst("h2.entry-title > a")?.attr("href")
            ?: selectFirst("a")?.attr("href") ?: return null)
        val poster = fixUrlNull(selectFirst("a > img")?.getImageAttr())?.fixImageQuality()
        val quality = select("div.gmr-qual, div.gmr-quality-item > a")
            .text().trim().replace("-", "")
        val ratingText = selectFirst("div.gmr-rating-item")?.ownText()?.trim()

        return if (quality.isEmpty()) {
            val episode = EPISODE_SEARCH_REGEX.find(title)
                ?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: select("div.gmr-numbeps > span").text().toIntOrNull()

            newAnimeSearchResponse(title, href, TvType.TvSeries) {
                posterUrl = poster
                addSub(episode)
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                posterUrl = poster
                addQuality(quality)
                this.score = Score.from10(ratingText?.toDoubleOrNull())
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val document = fetchDocument("$mainUrl?s=$encodedQuery&post_type[]=post&post_type[]=tv")
        return document.select("article.item-infinite, article.item").mapNotNull { it.toSearchItem() }
    }

    override suspend fun load(url: String): LoadResponse {
        val safeUrl = normalizeUrl(url)
        val document = fetchDocument(safeUrl)

        val title = document.selectFirst("h1.entry-title")?.text()
            ?.replace(SEASON_EP_CLEAN_REGEX, "")?.trim()
            .orEmpty()

        val poster = fixUrlNull(document.selectFirst("figure.pull-left > img")?.getImageAttr())
            ?.fixImageQuality()
        val tags = document.select("div.gmr-moviedata a").map { it.text() }
        val year = document.select(
            "div.gmr-moviedata strong:containsOwn(Tahun:) > a, div.gmr-moviedata strong:containsOwn(Year:) > a"
        ).text().trim().toIntOrNull()
        val tvType = if (safeUrl.contains("/tv/") || safeUrl.contains("/eps/")) {
            TvType.TvSeries
        } else {
            TvType.Movie
        }
        // Situs menyisipkan promo <p> di dalam aside; ambil paragraf sinopsis yang
        // benar-benar berisi teks, bukan banner "Kunjungi halaman baru ...".
        val description = document.select("div[itemprop=description] p")
            .map { it.text().trim() }
            .firstOrNull { it.length > 30 && !PROMO_REGEX.containsMatchIn(it) }
        val trailer = document.selectFirst("ul.gmr-player-nav li a.gmr-trailer-popup")?.attr("href")
        val rating = document.selectFirst("div.gmr-meta-rating span[itemprop=ratingValue]")
            ?.text()?.trim()
        val actors = document.select("span[itemprop=actors] a").map { it.text() }
        // Durasi ada di div.gmr-duration-item[property=duration], bukan di span.gmr-moviedata.
        // Batasi di dalam description agar tidak mengambil durasi film rekomendasi.
        val duration = document.selectFirst("div[itemprop=description] [property=duration]")
            ?.text()?.replace(NON_DIGIT_REGEX, "")?.toIntOrNull()
        val recommendations = document.select("article.item.col-md-20").mapNotNull { it.toSearchItem() }
        return if (tvType == TvType.TvSeries) {
            val episodes = parseEpisodes(document, poster)

            newTvSeriesLoadResponse(title, safeUrl, TvType.TvSeries, episodes) {
                posterUrl = poster
                this.year = year
                plot = description
                this.tags = tags
                addScore(rating)
                addActors(actors)
                this.recommendations = recommendations
                this.duration = duration ?: 0
                addTrailer(trailer)
            }
        } else {
            newMovieLoadResponse(title, safeUrl, TvType.Movie, safeUrl) {
                posterUrl = poster
                this.year = year
                plot = description
                this.tags = tags
                addScore(rating)
                addActors(actors)
                this.recommendations = recommendations
                this.duration = duration ?: 0
                addTrailer(trailer)
            }
        }
    }

    private fun parseEpisodes(document: Document, poster: String?): List<Episode> {
        return document.select("div.vid-episodes a, div.gmr-listseries a")
            .mapNotNull { eps ->
                val href = fixUrl(eps.attr("href"))
                val rawTitle = eps.attr("title").takeIf { it.isNotBlank() } ?: eps.text()
                val cleanTitle = rawTitle.replaceFirst(PERMALINK_REGEX, "").trim()

                val epNum = EPISODE_NUM_REGEX.find(cleanTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: cleanTitle.split(" ").lastOrNull()?.filter { it.isDigit() }?.toIntOrNull()

                val formattedName = epNum?.let { "Episode $it" } ?: cleanTitle

                newEpisode(href) {
                    this.name = formattedName
                    this.episode = epNum
                    this.posterUrl = poster
                }
            }.filter { it.episode != null }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val safeData = normalizeUrl(data)
        val baseUrl = getBaseUrl(safeData)
        val referer = "$baseUrl/"

        val document = try {
            fetchDocument(safeData)
        } catch (_: Exception) {
            return false
        }

        var linksFound = 0
        val linkCallback: (ExtractorLink) -> Unit = { link ->
            linksFound++
            callback(link)
        }

        suspend fun loadIframe(src: String) {
            // Halaman series menyimpan trailer YouTube di .gmr-embed-responsive;
            // itu bukan sumber streaming.
            if (!src.contains("youtube", ignoreCase = true) &&
                !src.contains("youtu.be", ignoreCase = true)
            ) {
                loadExtractor(httpsify(src), referer, subtitleCallback, linkCallback)
            }
        }

        for (iframe in document.select("div.gmr-embed-responsive iframe")) {
            val src = iframe.getIframeAttr() ?: continue
            loadIframe(src)
        }

        val id = document.selectFirst("div#muvipro_player_content_id")?.attr("data-id")
        if (!id.isNullOrEmpty()) {
            document.select("div.tab-content-ajax").forEach { ele ->
                val server = runCatching {
                    app.post(
                        "$baseUrl/wp-admin/admin-ajax.php",
                        data = mapOf(
                            "action" to "muvipro_player_content",
                            "tab" to ele.attr("id"),
                            "post_id" to id
                        ),
                        timeout = 15_000L
                    ).document.selectFirst("iframe")?.getIframeAttr()?.let(::httpsify)
                }.getOrNull()
                if (!server.isNullOrEmpty()) loadIframe(server)
            }
        } else {
            val tabs = document.select("ul.muvipro-player-tabs li a")
                .map { fixUrl(it.attr("href")) }
                .filter { it != safeData }

            for (tabUrl in tabs) {
                val tabDoc = runCatching {
                    app.get(tabUrl, timeout = 15_000L).document
                }.getOrNull() ?: continue
                for (iframe in tabDoc.select("div.gmr-embed-responsive iframe")) {
                    val src = iframe.getIframeAttr() ?: continue
                    loadIframe(src)
                }
            }
        }

        // Jangan mengklaim berhasil jika tidak satupun extractor menghasilkan link.
        return linksFound > 0
    }

    private fun Element.getImageAttr(): String = when {
        hasAttr("data-src") -> attr("abs:data-src")
        hasAttr("data-lazy-src") -> attr("abs:data-lazy-src")
        hasAttr("srcset") -> attr("abs:srcset").substringBefore(" ")
        else -> attr("abs:src")
    }

    private fun Element?.getIframeAttr(): String? =
        this?.attr("data-litespeed-src").takeIf { !it.isNullOrEmpty() } ?: this?.attr("src")

    private fun String?.fixImageQuality(): String? {
        if (this == null) return null
        val findResult = IMAGE_SIZE_REGEX.find(this)?.value ?: return this
        return replace(findResult, "")
    }

    private fun getBaseUrl(url: String): String = runCatching {
        URI(url).let { "${it.scheme}://${it.host}" }
    }.getOrDefault(mainUrl)
}
