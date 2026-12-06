package com.kurakura21

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addQuality
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.httpsify
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.CancellationException
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

class Kurakura21Provider : MainAPI() {
    override var mainUrl = "https://kurakura21.com"
    override var name = "Kurakura21"
    override val hasMainPage = true
    override var lang = "id"
    override val supportedTypes = setOf(TvType.NSFW)

    companion object {
        private val IMAGE_SIZE_REGEX = Regex("""-\d+x\d+(?=\.\w+$)""")
        private val YEAR_REGEX = Regex("""\b(\d{4})\b""")
        private val EPISODE_NUM_REGEX = Regex("""(?:eps|episode)\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val KR21_EXTRACTOR = Kr21()
        private val K21CDN_EXTRACTOR = K21Cdn()
    }

    override val mainPage = mainPageOf(
        "page/%d/" to "Terbaru",
        "genre/jav-sub-indo/page/%d/" to "JAV Sub Indo",
        "genre/jav-english-sub/page/%d/" to "JAV EngSub",
        "genre/indo-18/page/%d/" to "Indo 18++",
        "genre/barat-18/page/%d/" to "Barat 18+",
        "genre/korea-18/page/%d/" to "Korea 18+",
        "genre/cina-18/page/%d/" to "Cina 18+",
        "genre/hentai/page/%d/" to "Hentai",
        "genre/bioskop/page/%d/" to "Bioskop",
        "tv/page/%d/" to "TV Series",
    )

    private suspend fun fetchDocument(url: String): Document {
        val resp = try {
            app.get(url, timeout = 15_000L)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ErrorLoadingException("Gagal memuat halaman: ${e.message}")
        }
        if (resp.code !in 200..299) {
            throw ErrorLoadingException("HTTP ${resp.code} saat memuat $url")
        }
        return resp.document
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page == 1 && request.data == "page/%d/") {
            "$mainUrl/"
        } else {
            "$mainUrl/${request.data.format(page)}"
        }
        val document = fetchDocument(url)
        val items = document.select("article.item").mapNotNull { it.toSearchItem() }
        val hasNext = document.selectFirst("ul.page-numbers a.next") != null
        return newHomePageResponse(HomePageList(request.name, items), hasNext)
    }

    private fun Element.toSearchItem(): SearchResponse? {
        val linkEl = selectFirst("h2.entry-title a") ?: selectFirst("a[itemprop=url]") ?: return null
        val title = linkEl.text().trim().takeIf { it.isNotEmpty() } ?: return null
        val href = fixUrl(linkEl.attr("href").takeIf { it.isNotBlank() } ?: return null)
        val poster = selectFirst("div.content-thumbnail img, img")?.getImageAttr()?.fixImageQuality()
        val quality = selectFirst(".gmr-quality-item")?.text()?.trim()

        return newMovieSearchResponse(title, href, TvType.NSFW) {
            this.posterUrl = poster
            if (!quality.isNullOrBlank()) {
                addQuality(quality)
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val document = fetchDocument("$mainUrl/?s=$encoded&post_type[]=post&post_type[]=tv")
        return document.select("article.item").mapNotNull { it.toSearchItem() }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = fetchDocument(url)

        val title = document.selectFirst("h1.entry-title")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: throw ErrorLoadingException("Judul tidak ditemukan")

        val poster = document.selectFirst("figure.pull-left img, .gmr-movie-data img")
            ?.getImageAttr()
            ?.fixImageQuality()
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()

        val description = document.select("div[itemprop=description] p")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .takeIf { it.isNotEmpty() }

        var year: Int? = null
        val tags = mutableListOf<String>()
        val actors = mutableListOf<Actor>()

        document.select("div.gmr-moviedata").forEach { row ->
            val rowText = row.text()
            when {
                rowText.startsWith("Genre:", ignoreCase = true) -> {
                    row.select("a").mapTo(tags) { it.text().trim() }
                }
                rowText.startsWith("Year:", ignoreCase = true) -> {
                    year = YEAR_REGEX.find(rowText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                }
                rowText.startsWith("Cast:", ignoreCase = true) -> {
                    row.select("a").mapNotNullTo(actors) { el ->
                        el.text().trim().takeIf { it.isNotEmpty() }?.let { Actor(it) }
                    }
                }
            }
        }

        if (year == null) {
            year = YEAR_REGEX.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }

        val episodes: List<Episode> = document.select("div.gmr-listseries a")
            .mapNotNull { el ->
                val epHref = el.attr("href").trim()
                if (epHref.isBlank() || epHref == url || !epHref.contains("/eps/", ignoreCase = true)) {
                    return@mapNotNull null
                }
                val epText = el.text().trim()
                epHref to epText
            }
            .mapIndexed { index, (epHref, epText) ->
                val epNum = EPISODE_NUM_REGEX.find(epText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: EPISODE_NUM_REGEX.find(epHref)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: (index + 1)
                newEpisode(fixUrl(epHref)) {
                    this.name = epText.ifBlank { "Episode $epNum" }
                    this.episode = epNum
                    this.posterUrl = poster
                }
            }

        val recommendations = document.select("div.gmr-related-post article.item, div.idmuvi-rp article.item")
            .mapNotNull { it.toSearchItem() }

        return if (episodes.isNotEmpty()) {
            newTvSeriesLoadResponse(title, url, TvType.NSFW, episodes) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.tags = tags.distinct()
                this.recommendations = recommendations
                if (actors.isNotEmpty()) addActors(actors)
            }
        } else {
            newMovieLoadResponse(title, url, TvType.NSFW, url) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.tags = tags.distinct()
                this.recommendations = recommendations
                if (actors.isNotEmpty()) addActors(actors)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val baseUrl = getBaseUrl(data)
        val referer = "$baseUrl/"

        val document = try {
            fetchDocument(data)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }

        val iframeUrls = linkedSetOf<String>()

        document.select("div.gmr-embed-responsive iframe").forEach { iframe ->
            iframe.getIframeAttr()?.takeIf { it.isNotBlank() }?.let { iframeUrls.add(it) }
        }

        val postId = document.selectFirst("div#muvipro_player_content_id")?.attr("data-id")
        if (!postId.isNullOrBlank()) {
            document.select("div.tab-content-ajax").forEach { tabEl ->
                val tabId = tabEl.attr("id").takeIf { it.isNotBlank() } ?: return@forEach
                val iframeSrc = try {
                    app.post(
                        "$baseUrl/wp-admin/admin-ajax.php",
                        data = mapOf(
                            "action" to "muvipro_player_content",
                            "tab" to tabId,
                            "post_id" to postId
                        ),
                        headers = mapOf(
                            "X-Requested-With" to "XMLHttpRequest",
                            "Origin" to baseUrl
                        ),
                        referer = data,
                        timeout = 15_000L
                    ).document.selectFirst("iframe")?.getIframeAttr()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (!iframeSrc.isNullOrBlank()) {
                    iframeUrls.add(iframeSrc)
                }
            }
        } else {
            val tabUrls = document.select("ul.muvipro-player-tabs li a")
                .mapNotNull { it.attr("href").trim().takeIf { href -> href.isNotBlank() && !href.startsWith("#") } }
                .map { fixUrl(it) }
                .filter { it != data }

            for (tabUrl in tabUrls) {
                val tabDoc = try {
                    app.get(tabUrl, referer = data, timeout = 15_000L).document
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } ?: continue
                tabDoc.select("div.gmr-embed-responsive iframe").forEach { iframe ->
                    iframe.getIframeAttr()?.takeIf { it.isNotBlank() }?.let { iframeUrls.add(it) }
                }
            }
        }

        var linksFound = 0
        val linkCallback: (ExtractorLink) -> Unit = { link ->
            linksFound++
            callback(link)
        }

        for (src in iframeUrls) {
            if (src.contains("youtube", ignoreCase = true) || src.contains("youtu.be", ignoreCase = true)) {
                continue
            }
            val httpsUrl = httpsify(src)
            try {
                when {
                    httpsUrl.contains("kr21.click", ignoreCase = true) ->
                        KR21_EXTRACTOR.getUrl(httpsUrl, referer, subtitleCallback, linkCallback)
                    httpsUrl.contains("k21cdn.click", ignoreCase = true) ->
                        K21CDN_EXTRACTOR.getUrl(httpsUrl, referer, subtitleCallback, linkCallback)
                    else ->
                        loadExtractor(httpsUrl, referer, subtitleCallback, linkCallback)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Skip failing extractor so other servers still run
            }
        }

        return linksFound > 0
    }

    private fun Element.getImageAttr(): String? = when {
        hasAttr("data-src") -> attr("abs:data-src")
        hasAttr("data-lazy-src") -> attr("abs:data-lazy-src")
        hasAttr("srcset") -> attr("abs:srcset").substringBefore(" ")
        else -> attr("abs:src")
    }.takeIf { it.isNotBlank() }

    private fun Element.getIframeAttr(): String? =
        attr("data-litespeed-src").takeIf { it.isNotBlank() }
            ?: attr("data-src").takeIf { it.isNotBlank() }
            ?: attr("src").takeIf { it.isNotBlank() }

    private fun String?.fixImageQuality(): String? =
        this?.let { fixUrlNull(IMAGE_SIZE_REGEX.replace(it, "")) }

    private fun getBaseUrl(url: String): String = runCatching {
        URI(url).let { "${it.scheme}://${it.host}" }
    }.getOrDefault(mainUrl)
}
