package com.ngefilm21

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicBoolean

private data class RpmResponse(
    val source: String? = null,
    val hlsVideoTiktok: String? = null,
    val cfNative: String? = null,
)

private data class RpmResolveResponse(
    val ok: Boolean? = null,
    val url: String? = null,
)

private fun String.cleanSlashes(): String = replace("\\/", "/")

class Ngefilm21Provider : MainAPI() {
    override var mainUrl = domains.first()
    override var name = "NgeFilm21"
    override val hasMainPage = true
    override var lang = "id"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    companion object {
        private const val UA_BROWSER = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
        private const val RPM_KEY = "6b69656d7469656e6d75613931316361"
        private const val RPM_IV = "313233343536373839306f6975797472"
        private const val RPM_PLAYER_DOMAIN = "playerngefilm21.rpmlive.online"

        /** Domain mirror NgeFilm21, urutan prioritas.
         * new37/new38 (lama) sekarang 301 → new39.ngefilm.site. */
        private val domains = listOf(
            "https://new39.ngefilm.site",
            "https://new38.ngefilm.site",
            "https://new37.ngefilm.site",
        )

        /** Pola host lama/baru untuk normalisasi URL tersimpan */
        private val NGEFILM_HOST_REGEX = Regex("""^https?://new\d+\.ngefilm\.site""", RegexOption.IGNORE_CASE)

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

        private val REGEX_RESIZE = Regex("""-\d+x\d+""")
        private val REGEX_RPM_ID = Regex("""rpmlive\.online.*?[#&?]id=([a-zA-Z0-9]+)|rpmlive\.online.*?#([a-zA-Z0-9]+)""")
        private val REGEX_KRAKEN_SOURCE = Regex("""<source[^>]+src=["'](https:[^"']+)["']""")
        private val REGEX_KRAKEN_VIDEO = Regex("""src=["'](https:[^"']+/play/video/[^"']+)["']""")
        private val REGEX_EP_NUMBER = Regex("""(?:eps|episode)\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val REGEX_SEASON_NUMBER = Regex("""\bS(\d+)\b""", RegexOption.IGNORE_CASE)
        private val REGEX_ANY_NUMBER = Regex("""(\d+)""")
        private val REGEX_NON_HEX = Regex("[^0-9a-fA-F]")

        private val ABYSS = AbyssExtractor()
    }

    /** Fetch dokumen dengan fallback multi-domain + negative cache */
    private suspend fun fetchDocument(url: String, headers: Map<String, String> = emptyMap()): Document {
        val host = hostOf(url)
        if (!isDead(host)) {
            val doc = try {
                val resp = app.get(url, headers = headers, timeout = 15_000L)
                if (resp.code in 200..299) resp.document else null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (doc != null) return doc
            markDead(host)
        }
        for (domain in domains) {
            val mirrorHost = hostOf(domain) ?: continue
            if (mirrorHost == host || isDead(mirrorHost)) continue
            val mirrorUrl = when {
                NGEFILM_HOST_REGEX.containsMatchIn(url) -> NGEFILM_HOST_REGEX.replaceFirst(url, domain)
                !host.isNullOrEmpty() -> url.replaceFirst(host, mirrorHost)
                else -> continue
            }
            val doc = try {
                val resp = app.get(mirrorUrl, headers = headers, timeout = 15_000L)
                if (resp.code in 200..299) resp.document else null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (doc != null) {
                mainUrl = domain
                return doc
            }
            markDead(mirrorHost)
        }
        throw ErrorLoadingException("Semua domain NgeFilm21 tidak dapat diakses")
    }

    /** Normalisasi URL lama (new37/new38 dll) ke domain aktif */
    private fun normalizeUrl(url: String): String {
        if (NGEFILM_HOST_REGEX.containsMatchIn(url) && !url.startsWith(mainUrl)) {
            return NGEFILM_HOST_REGEX.replaceFirst(url, mainUrl)
        }
        return url
    }

    private fun Element.getImageAttr(): String? {
        var url = this.attr("data-src").ifEmpty { this.attr("src") }
        if (url.isEmpty()) {
            val srcset = this.attr("srcset")
            if (srcset.isNotEmpty()) {
                url = srcset.split(",").firstOrNull()?.trim()?.split(" ")?.firstOrNull() ?: ""
            }
        }
        return if (url.isNotEmpty()) {
            httpsify(url).replace(REGEX_RESIZE, "")
        } else null
    }

    /** Menu utama v2 — 7 kategori sesuai keputusan: homepage, top rating,
     * series, dan negara utama. (Tahun/Genre/Live Streaming tidak dipakai.)
     * CATATAN: path genre memakai /Genre/ kapital; huruf kecil 404. */
    private val categories = listOf(
        Pair("Latest Update", ""),
        Pair("Top Rating", "?s=&search=advanced&post_type=&index=&orderby=rating&genre=&movieyear=&country=&quality="),
        Pair("Semua Series", "?s=&search=advanced&post_type=tv&index=&orderby=&genre=&movieyear=&country=&quality="),
        Pair("Drama Korea", "?s=&search=advanced&post_type=tv&index=&orderby=&genre=drama&movieyear=&country=korea&quality="),
        Pair("Series Indonesia", "?s=&search=advanced&post_type=tv&index=&orderby=&genre=&movieyear=&country=indonesia&quality="),
        Pair("Indonesia", "/country/indonesia"),
        Pair("Barat (USA)", "/country/usa"),
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val homeItems = coroutineScope {
            categories.map { (title, urlPath) ->
                async {
                    val finalUrl = if (urlPath.isEmpty()) {
                        "$mainUrl/page/$page/"
                    } else if (urlPath.contains("?")) {
                        val split = urlPath.split("?")
                        "$mainUrl/page/$page/?${split[1]}"
                    } else {
                        "$mainUrl$urlPath/page/$page/"
                    }

                    try {
                        val document = fetchDocument(finalUrl)
                        val items = document.select("article.item-infinite").mapNotNull { it.toSearchResult() }
                        if (items.isNotEmpty()) HomePageList(title, items) else null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }
        if (homeItems.isEmpty() && page == 1) {
            throw ErrorLoadingException("Gagal memuat halaman utama NgeFilm21")
        }
        return newHomePageResponse(homeItems, hasNext = homeItems.isNotEmpty())
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val title = this.selectFirst(".entry-title a")?.text() ?: return null
        val href = this.selectFirst(".entry-title a")?.attr("href") ?: return null
        val qualityText = this.selectFirst(".gmr-quality-item")?.text()?.trim() ?: "HD"
        val poster = selectFirst(".content-thumbnail img")?.getImageAttr()
        return if (href.contains("/tv/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                addQuality(qualityText)
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                addQuality(qualityText)
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        return fetchDocument("$mainUrl/?s=$encoded&post_type[]=post&post_type[]=tv")
            .select("article.item-infinite").mapNotNull { it.toSearchResult() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val safeUrl = normalizeUrl(url)
        val document = fetchDocument(safeUrl)
        val title = document.selectFirst("h1.entry-title")?.text()?.trim() ?: return null
        val poster = document.selectFirst(".gmr-movie-data figure img")?.getImageAttr()
        val plotText = document.selectFirst("div.entry-content[itemprop='description'] p")?.text()?.trim()
            ?: document.selectFirst("div.entry-content p")?.text()?.trim()
            ?: document.selectFirst("meta[property='og:description']")?.attr("content")
        val yearText = document.selectFirst(".gmr-moviedata a[href*='year']")?.text()?.toIntOrNull()
        val ratingText = document.selectFirst("[itemprop='ratingValue']")?.text()?.trim()
        val tagsList = document.select(".gmr-moviedata a[href*='Genre'], .gmr-moviedata a[href*='genre']")
            .map { it.text() }
            .distinct()
        val actorsList = document.select("[itemprop='actors'] a").map { it.text() }
        val trailerUrl = document.selectFirst("a.gmr-trailer-popup")?.attr("href")

        val epElements = document.select(".gmr-listseries a").filter { it.attr("href").contains("/eps/") }
        val isSeries = epElements.isNotEmpty()
        val type = if (isSeries) TvType.TvSeries else TvType.Movie

        if (isSeries) {
            val episodes = epElements.mapNotNull {
                val href = it.attr("href")
                if (href.isBlank()) return@mapNotNull null
                newEpisode(href) {
                    val epText = it.text()
                    this.name = it.attr("title").removePrefix("Permalink ke ")
                    this.season = REGEX_SEASON_NUMBER.find(epText)?.groupValues?.get(1)?.toIntOrNull()
                    this.episode = REGEX_EP_NUMBER.find(epText)?.groupValues?.get(1)?.toIntOrNull()
                        ?: REGEX_ANY_NUMBER.findAll(epText).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
                }
            }
            return newTvSeriesLoadResponse(title, safeUrl, type, episodes) {
                applyCommonMetadata(poster, plotText, yearText, ratingText, tagsList, actorsList, trailerUrl)
            }
        } else {
            return newMovieLoadResponse(title, safeUrl, type, safeUrl) {
                applyCommonMetadata(poster, plotText, yearText, ratingText, tagsList, actorsList, trailerUrl)
            }
        }
    }

    private fun LoadResponse.applyCommonMetadata(
        poster: String?,
        plotText: String?,
        yearText: Int?,
        ratingText: String?,
        tagsList: List<String>,
        actorsList: List<String>,
        trailerUrl: String?
    ) {
        this.posterUrl = poster
        this.plot = plotText
        this.year = yearText
        this.score = Score.from10(ratingText)
        this.tags = tagsList
        this.actors = actorsList.map { ActorData(Actor(it)) }
        if (!trailerUrl.isNullOrEmpty()) this.trailers.add(TrailerData(trailerUrl, null, false))
    }

    private fun extractIframeEmbeds(doc: Document): List<String> {
        return doc.select("iframe[src], iframe[data-litespeed-src], iframe[data-src]")
            .mapNotNull { iframe ->
                val raw = iframe.attr("data-litespeed-src")
                    .ifBlank { iframe.attr("data-src") }
                    .ifBlank { iframe.attr("src") }
                    .trim()
                when {
                    raw.startsWith("//") -> "https:$raw"
                    raw.startsWith("http://") || raw.startsWith("https://") -> raw
                    else -> null
                }
            }
            .filter { url ->
                !url.contains("googletagmanager", ignoreCase = true) &&
                    !url.contains("google.com", ignoreCase = true) &&
                    !url.contains("youtube", ignoreCase = true) &&
                    !url.contains("facebook", ignoreCase = true)
            }
            .distinct()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val safeData = normalizeUrl(data)
            val document = fetchDocument(safeData, headers = mapOf("User-Agent" to UA_BROWSER))

            // Kumpulkan URL semua server:
            //  - tab server "Server 1..N" berupa link ?player=N (theme muvipro baru)
            //  - fallback: halaman itu sendiri (server 1 default)
            val playerLinks = linkedSetOf<String>()
            document.select("ul.muvipro-player-tabs li a, .muvipro-player-tabs a").forEach { a ->
                val href = a.attr("href")
                if (href.isNotBlank()) {
                    playerLinks.add(if (href.startsWith("http")) normalizeUrl(href) else "$mainUrl${if (href.startsWith("/")) href else "/$href"}")
                }
            }
            // Server 1 = halaman itu sendiri (tanpa ?player=)
            playerLinks.add(safeData)
            // Beberapa tema menyediakan server via ?player=N tanpa link eksplisit
            if (playerLinks.size <= 1) {
                (2..6).forEach { n -> playerLinks.add("$safeData?player=$n") }
            }

            val anyFound = AtomicBoolean(false)
            val trackedCallback: (ExtractorLink) -> Unit = { link ->
                anyFound.set(true)
                callback.invoke(link)
            }

            val embedPairs = linkedMapOf<String, String>()
            // Ekstrak Server 1 langsung dari document tanpa fetch ulang
            extractIframeEmbeds(document).forEach { embedUrl ->
                embedPairs.putIfAbsent(embedUrl, safeData)
            }

            val otherTabs = playerLinks.map { normalizeUrl(it) }.filter { it != safeData }.distinct()
            val otherEmbeds = coroutineScope {
                otherTabs.map { tabUrl ->
                    async {
                        try {
                            val resp = app.get(
                                tabUrl,
                                headers = mapOf("User-Agent" to UA_BROWSER, "Referer" to safeData),
                                timeout = 12_000L
                            )
                            if (resp.code in 200..299) {
                                extractIframeEmbeds(resp.document).map { it to tabUrl }
                            } else {
                                emptyList()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                }.awaitAll().flatten()
            }
            otherEmbeds.forEach { (embedUrl, tabUrl) ->
                embedPairs.putIfAbsent(embedUrl, tabUrl)
            }

            coroutineScope {
                embedPairs.entries.map { (embedUrl, refererUrl) ->
                    async {
                        try {
                            when {
                                embedUrl.contains("rpmlive.online", ignoreCase = true) -> {
                                    val id = REGEX_RPM_ID.find(embedUrl)
                                        ?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }
                                    if (!id.isNullOrEmpty()) {
                                        extractRpm(id, trackedCallback, subtitleCallback)
                                    }
                                }
                                embedUrl.contains("abyss", ignoreCase = true) -> {
                                    ABYSS.getUrl(embedUrl, refererUrl, subtitleCallback, trackedCallback)
                                }
                                embedUrl.contains("krakenfiles", ignoreCase = true) -> {
                                    extractKrakenManual(embedUrl, trackedCallback)
                                }
                                else -> {
                                    loadExtractor(embedUrl, refererUrl, subtitleCallback, trackedCallback)
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Server gagal — lanjut ke server lain
                        }
                    }
                }.awaitAll()
            }
            anyFound.get()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ErrorLoadingException) {
            throw e
        } catch (e: Exception) {
            throw ErrorLoadingException(e.message ?: "Gagal memuat video")
        }
    }

    private suspend fun extractRpm(
        id: String,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Boolean {
        return try {
            val headers = mapOf(
                "Host" to RPM_PLAYER_DOMAIN,
                "User-Agent" to UA_BROWSER,
                "Referer" to "https://$RPM_PLAYER_DOMAIN/",
                "Origin" to "https://$RPM_PLAYER_DOMAIN",
                "X-Requested-With" to "XMLHttpRequest"
            )
            val domain = mainUrl.removePrefix("https://").removePrefix("http://").removeSuffix("/")
            val videoApi = "https://$RPM_PLAYER_DOMAIN/api/v1/video?id=$id&w=1920&h=1080&r=$domain"
            val apiResp = app.get(videoApi, headers = headers, timeout = 12_000L)
            if (apiResp.code in 200..299) {
                val encryptedRes = apiResp.text
                val jsonStr = if (encryptedRes.isBlank()) ""
                else if (encryptedRes.trim().startsWith("{")) encryptedRes else decryptAES(encryptedRes)
                if (jsonStr.isNotBlank()) {
                    var emitted = false
                    tryParseJson<RpmResponse>(jsonStr)?.let { data ->
                        data.source?.let { link ->
                            callback.invoke(newExtractorLink("RPM Live", "RPM Live", link.cleanSlashes(), ExtractorLinkType.M3U8) {
                                this.referer = "https://$RPM_PLAYER_DOMAIN/"
                            })
                            emitted = true
                        }
                        data.hlsVideoTiktok?.let { link ->
                            callback.invoke(newExtractorLink("RPM Live (Backup)", "RPM Live (Backup)", "https://$RPM_PLAYER_DOMAIN${link.cleanSlashes()}", ExtractorLinkType.M3U8) {
                                this.referer = "https://$RPM_PLAYER_DOMAIN/"
                            })
                            emitted = true
                        }
                        // HLS native ber-token di domain player (cfNative)
                        data.cfNative?.let { link ->
                            callback.invoke(newExtractorLink("RPM Live (Cloudflare)", "RPM Live (Cloudflare)", link.cleanSlashes(), ExtractorLinkType.M3U8) {
                                this.referer = "https://$RPM_PLAYER_DOMAIN/"
                            })
                            emitted = true
                        }
                    }
                    if (emitted) return true
                }
            }

            // Fallback endpoint baru RPM Live (/api/public/resolve?file1=<id>)
            val resolveResp = app.get(
                "https://$RPM_PLAYER_DOMAIN/api/public/resolve?file1=$id",
                headers = mapOf(
                    "User-Agent" to UA_BROWSER,
                    "Referer" to "https://$RPM_PLAYER_DOMAIN/"
                ),
                timeout = 12_000L
            )
            if (resolveResp.code in 200..299) {
                val resolved = tryParseJson<RpmResolveResponse>(resolveResp.text)?.url
                if (!resolved.isNullOrBlank()) {
                    loadExtractor(resolved, "https://$RPM_PLAYER_DOMAIN/", subtitleCallback, callback)
                    return true
                }
            }
            false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // RPM extractor failed — player might use a different server
            false
        }
    }

    private suspend fun extractKrakenManual(url: String, callback: (ExtractorLink) -> Unit): Boolean {
        return try {
            val resp = app.get(url, headers = mapOf("User-Agent" to UA_BROWSER, "Referer" to mainUrl), timeout = 12_000L)
            if (resp.code !in 200..299) return false
            val text = resp.text
            val videoUrl = REGEX_KRAKEN_SOURCE.find(text)?.groupValues?.get(1)
                ?: REGEX_KRAKEN_VIDEO.find(text)?.groupValues?.get(1)
            if (videoUrl == null) return false
            callback.invoke(newExtractorLink("Krakenfiles", "Krakenfiles", videoUrl.replace("&amp;", "&").replace("\\", ""), ExtractorLinkType.VIDEO) {
                this.referer = url
                this.headers = mapOf("User-Agent" to UA_BROWSER)
            })
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Krakenfiles extractor gagal — lewati
            false
        }
    }

    private fun decryptAES(text: String): String {
        if (text.isEmpty()) return ""
        return try {
            val cleanHex = text.replace(REGEX_NON_HEX, "")
            if (cleanHex.length % 2 != 0) return ""
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(hexToBytes(RPM_KEY), "AES"), IvParameterSpec(hexToBytes(RPM_IV)))
            String(cipher.doFinal(hexToBytes(cleanHex)))
        } catch (e: Exception) { "" }
    }

    private fun hexToBytes(s: String): ByteArray {
        val len = s.length
        if (len % 2 != 0) return ByteArray(0)
        val data = ByteArray(len / 2)
        for (i in 0 until len step 2) {
            val hi = Character.digit(s[i], 16)
            val lo = Character.digit(s[i + 1], 16)
            if (hi == -1 || lo == -1) return ByteArray(0)
            data[i / 2] = ((hi shl 4) + lo).toByte()
        }
        return data
    }
}
