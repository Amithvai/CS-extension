package com.kuronime

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addKitsuId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.RequestBodyTypes
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Document
import java.math.BigInteger
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class KuronimeProvider : MainAPI() {
    override var mainUrl = "https://kuronime.sbs"
    override var name = "Kuronime"
    override val hasQuickSearch = true
    override val hasMainPage = true
    override var lang = "id"
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA
    )

    companion object {
        private const val TMDB_API_KEY = "98ae14df2b8d8f8f8136499daf79f0e0"
        private const val ANIZIP_API = "https://api.ani.zip/mappings"
        private const val B64_URL_FLAGS = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        private val HTML_TAG_REGEX = Regex("<.*?>")

        fun getType(t: String): TvType {
            return if (t.contains("OVA", true) || t.contains("Special", true)) TvType.OVA
            else if (t.contains("Movie", true)) TvType.AnimeMovie
            else TvType.Anime
        }

        fun getStatus(t: String): ShowStatus {
            return when (t.trim().lowercase()) {
                "completed" -> ShowStatus.Completed
                "ongoing" -> ShowStatus.Ongoing
                else -> ShowStatus.Completed
            }
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/anime/page/%d?status=ongoing" to "Ongoing Anime",
        "$mainUrl/anime/page/%d?status=completed" to "Complete Anime",
        "$mainUrl/anime/page/%d" to "Latest Anime",
        "$mainUrl/anime/page/%d?type=movie" to "Movies",
        "$mainUrl/anime/page/%d?type=ova" to "OVA"
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = request.data.replace("%d", page.toString())
        val document = app.get(url, timeout = 15_000L).document
        val pageData = tryParseJson<InertiaPage<ArchiveProps>>(extractInertiaJson(document))
            ?: throw ErrorLoadingException("Failed to parse archive page data")

        val props = pageData.props ?: ArchiveProps()
        val home = props.anime.mapNotNull { it.toSearchResult() }
        val currentPage = props.pagination?.page ?: page
        val lastPage = props.pagination?.lastPage ?: page

        return newHomePageResponse(
            HomePageList(
                name = request.name,
                list = home
            ),
            hasNext = home.isNotEmpty() && currentPage < lastPage
        )
    }

    private fun InertiaAnimeItem.toSearchResult(): AnimeSearchResponse? {
        val itemTitle = title?.takeIf { it.isNotBlank() } ?: return null
        val itemHref = href?.takeIf { it.isNotBlank() } ?: return null
        val tvType = getType(type ?: "")
        val releasedEpisodes = episodes?.released

        return newAnimeSearchResponse(itemTitle, fixUrl(itemHref), tvType) {
            this.posterUrl = poster
            addSub(releasedEpisodes)
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun search(query: String): List<SearchResponse>? {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val resp = app.get(
            "$mainUrl/api/rs/search?q=$encodedQuery",
            headers = mapOf(
                "Accept" to "application/json",
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to "$mainUrl/"
            ),
            timeout = 15_000L
        )
        if (!resp.isSuccessful) {
            throw ErrorLoadingException("Search failed with HTTP ${resp.code}")
        }
        return tryParseJson<SearchApiResponse>(resp.text)?.anime?.mapNotNull {
            it.toSearchResult()
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, timeout = 15_000L).document
        val pageData = tryParseJson<InertiaPage<AnimeDetailProps>>(extractInertiaJson(document))
            ?: throw ErrorLoadingException("Failed to parse anime detail data")

        val props = pageData.props
        val anime = props?.anime ?: throw ErrorLoadingException("Anime data not found")

        val title = anime.title?.takeIf { it.isNotBlank() } ?: throw ErrorLoadingException("Anime title missing")
        val poster = anime.poster
        val banner = anime.banner
        val tags = anime.genres.mapNotNull { it.label?.takeIf { l -> l.isNotBlank() } }
        val type = getType(anime.type ?: "")
        val trailer = anime.trailer
        val year = anime.year
        val status = getStatus(anime.status ?: "")
        val description = anime.description ?: ""

        val tracker = runCatching {
            APIHolder.getTracker(listOf(title), TrackerType.getTypes(type), year, true)
        }.getOrNull()
        val malId = tracker?.malId

        var animeMetaData: MetaAnimeData? = null
        var tmdbid: Int? = null
        var kitsuid: String? = null

        if (malId != null) {
            runCatching {
                val syncMetaData = app.get("$ANIZIP_API?mal_id=$malId", timeout = 15_000L).text
                animeMetaData = tryParseJson<MetaAnimeData>(syncMetaData)
                tmdbid = animeMetaData?.mappings?.themoviedbId
                kitsuid = animeMetaData?.mappings?.kitsuId
            }
        }

        val logoUrl = fetchTmdbLogoUrl(
            tmdbAPI = "https://api.themoviedb.org/3",
            apiKey = TMDB_API_KEY,
            type = type,
            tmdbId = tmdbid,
            appLangCode = "en"
        )

        val backgroundposter = animeMetaData?.images?.find { it.coverType == "Fanart" }?.url
            ?: tracker?.cover
            ?: banner

        val episodes = props.episodes.amap { ep ->
            val epHref = ep.href?.takeIf { it.isNotBlank() } ?: return@amap null
            val link = fixUrl(epHref)
            val epNum = if (type == TvType.AnimeMovie && (ep.number == null || ep.number == 0)) {
                1
            } else {
                ep.number
            }

            val episodeKey = epNum?.toString()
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
                    metaEp?.title?.get("en")
                        ?: metaEp?.title?.get("ja")
                        ?: ep.title
                        ?: "Episode ${epNum ?: ""}".trim()
                }
                this.episode = epNum
                this.score = Score.from10(metaEp?.rating)
                this.posterUrl = metaEp?.image ?: animeMetaData?.images?.firstOrNull()?.url ?: ""
                this.description = finalOverview
                this.addDate(metaEp?.airDateUtc)
                this.runTime = metaEp?.runtime
            }
        }.filterNotNull()

        val apiDescription = animeMetaData?.description?.replace(HTML_TAG_REGEX, "")
        val rawPlot = apiDescription ?: animeMetaData?.episodes?.get("1")?.overview
        val finalPlot = if (!rawPlot.isNullOrBlank()) rawPlot else description

        val recommendations = props.recommended.mapNotNull { it.toSearchResult() }

        return newAnimeLoadResponse(title, url, type) {
            this.engName = animeMetaData?.titles?.get("en") ?: anime.english ?: title
            this.japName = animeMetaData?.titles?.get("ja")
                ?: animeMetaData?.titles?.get("x-jat")
                ?: anime.japanese
            this.posterUrl = tracker?.image ?: poster
            this.backgroundPosterUrl = backgroundposter
            try { this.logoUrl = logoUrl } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
            this.year = year
            addEpisodes(DubStatus.Subbed, episodes)
            this.showStatus = status
            this.plot = finalPlot
            addTrailer(trailer)
            this.tags = tags
            this.recommendations = recommendations
            addMalId(malId)
            addAniListId(tracker?.aniId?.toIntOrNull())
            try { addKitsuId(kitsuid) } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val req = app.get(data, timeout = 15_000L)
        val document = req.document
        val currentBaseUrl = getBaseUrl(req.url)
        val slug = runCatching { URI(req.url).path.trim('/') }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: URI(data).path.trim('/')

        val htmlEl = document.selectFirst("html")
        val cookiePrefix = htmlEl?.attr("data-cookie-prefix")?.takeIf { it.isNotBlank() } ?: "app"
        val keyNamespace = htmlEl?.attr("data-key-namespace")?.takeIf { it.isNotBlank() } ?: "web-anime"

        val cookies = req.cookies.toMutableMap()
        refreshCsrfToken(currentBaseUrl, req.url, cookies)

        val streamJson = ecdhPost(
            url = "$currentBaseUrl/api/v1/episodes/$slug/stream",
            purpose = "stream",
            extraBody = emptyMap(),
            keyNamespace = keyNamespace,
            referer = req.url,
            baseUrl = currentBaseUrl,
            cookiePrefix = cookiePrefix,
            cookies = cookies
        ) ?: return false

        val stream = tryParseJson<StreamResponse>(streamJson) ?: return false
        val foundAny = AtomicBoolean(false)
        val emit: (ExtractorLink) -> Unit = { link ->
            foundAny.set(true)
            callback(link)
        }

        runAllAsync(
            {
                val primaryUrl = stream.url?.takeIf { it.isNotBlank() } ?: return@runAllAsync
                try {
                    M3u8Helper.generateM3u8(
                        this.name,
                        primaryUrl,
                        "$currentBaseUrl/",
                        headers = mapOf("Origin" to currentBaseUrl)
                    ).forEach(emit)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            },
            {
                val bloggerEndpoint = stream.blogger?.endpoint?.takeIf { it.isNotBlank() }
                    ?: return@runAllAsync
                try {
                    val bloggerJson = ecdhGet(bloggerEndpoint, "blogger", keyNamespace)
                        ?: return@runAllAsync
                    val bloggerResp = tryParseJson<BloggerResponse>(bloggerJson)
                        ?: return@runAllAsync
                    bloggerResp.sources.forEach { src ->
                        val linkUrl = src.link?.takeIf { it.isNotBlank() } ?: return@forEach
                        val label = src.label?.trim().orEmpty()
                        val qualityValue = when (label.uppercase()) {
                            "HD" -> Qualities.P720.value
                            "SD" -> Qualities.P480.value
                            else -> getQualityFromName(label)
                        }
                        val displayName = if (label.isNotEmpty()) "$name Blogger $label" else "$name Blogger"
                        emit(
                            newExtractorLink(
                                "$name Blogger",
                                displayName,
                                linkUrl,
                                ExtractorLinkType.VIDEO
                            ) {
                                this.quality = qualityValue
                            }
                        )
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            },
            {
                try {
                    val embedHosts = mutableSetOf<String>()
                    stream.mirrors.forEach { mirror ->
                        val host = mirror.host?.takeIf { it.isNotBlank() } ?: return@forEach
                        embedHosts += host.lowercase()
                        mirror.sources.forEach { source ->
                            val label = source.label?.takeIf { it.isNotBlank() } ?: return@forEach
                            val mirrorJson = ecdhPost(
                                url = "$currentBaseUrl/api/v1/episodes/$slug/mirror",
                                purpose = "mirror",
                                extraBody = mapOf(
                                    "kind" to "embed",
                                    "host" to host,
                                    "label" to label
                                ),
                                keyNamespace = keyNamespace,
                                referer = req.url,
                                baseUrl = currentBaseUrl,
                                cookiePrefix = cookiePrefix,
                                cookies = cookies
                            ) ?: return@forEach
                            val resolvedUrl = tryParseJson<MirrorUrlResponse>(mirrorJson)?.url
                                ?.takeIf { it.isNotBlank() }
                                ?: return@forEach
                            loadFixedExtractor(
                                resolvedUrl,
                                label,
                                "$currentBaseUrl/",
                                subtitleCallback,
                                emit
                            )
                        }
                    }

                    stream.downloads.forEach { dl ->
                        val label = dl.label?.takeIf { it.isNotBlank() } ?: return@forEach
                        dl.links.forEach { link ->
                            val host = link.host?.takeIf { it.isNotBlank() } ?: return@forEach
                            if (host.lowercase() in embedHosts) return@forEach
                            val mirrorJson = ecdhPost(
                                url = "$currentBaseUrl/api/v1/episodes/$slug/mirror",
                                purpose = "mirror",
                                extraBody = mapOf(
                                    "kind" to "download",
                                    "host" to host,
                                    "label" to label
                                ),
                                keyNamespace = keyNamespace,
                                referer = req.url,
                                baseUrl = currentBaseUrl,
                                cookiePrefix = cookiePrefix,
                                cookies = cookies
                            ) ?: return@forEach
                            val resolvedUrl = tryParseJson<MirrorUrlResponse>(mirrorJson)?.url
                                ?.takeIf { it.isNotBlank() }
                                ?: return@forEach
                            loadFixedExtractor(
                                resolvedUrl,
                                label,
                                "$currentBaseUrl/",
                                subtitleCallback,
                                emit
                            )
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        )

        return foundAny.get()
    }

    private fun extractInertiaJson(document: Document): String {
        return document.selectFirst("script[data-page=app]")?.data()
            ?.takeIf { it.isNotBlank() }
            ?: throw ErrorLoadingException("Inertia page data not found")
    }

    private suspend fun refreshCsrfToken(
        baseUrl: String,
        referer: String,
        cookies: MutableMap<String, String>
    ) {
        runCatching {
            val resp = app.get(
                "$baseUrl/api/v1/csrf-token",
                headers = mapOf(
                    "Accept" to "application/json",
                    "X-Requested-With" to "XMLHttpRequest",
                    "Referer" to referer
                ),
                cookies = cookies,
                timeout = 15_000L
            )
            cookies.putAll(resp.cookies)
        }
    }

    private fun extractXsrfToken(cookies: Map<String, String>, cookiePrefix: String): String {
        val raw = cookies["$cookiePrefix-xsrf"] ?: cookies["XSRF-TOKEN"] ?: return ""
        return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
    }

    private suspend fun ecdhPost(
        url: String,
        purpose: String,
        extraBody: Map<String, String>,
        keyNamespace: String,
        referer: String,
        baseUrl: String,
        cookiePrefix: String,
        cookies: MutableMap<String, String>
    ): String? {
        val keyPair = generateEcKeyPair()
        val clientPubRaw = encodeUncompressedPoint(keyPair.public as ECPublicKey)
        val bodyMap = extraBody + ("k" to b64UrlEncode(clientPubRaw))
        val jsonBody = bodyMap.toJson()

        suspend fun sendOnce(): com.lagradost.nicehttp.NiceResponse {
            val xsrf = extractXsrfToken(cookies, cookiePrefix)
            val resp = app.post(
                url,
                requestBody = jsonBody.toRequestBody(RequestBodyTypes.JSON.toMediaTypeOrNull()),
                headers = mapOf(
                    "Accept" to "application/json",
                    "X-Requested-With" to "XMLHttpRequest",
                    "X-XSRF-TOKEN" to xsrf,
                    "Origin" to baseUrl,
                    "Referer" to referer
                ),
                cookies = cookies,
                timeout = 15_000L
            )
            cookies.putAll(resp.cookies)
            return resp
        }

        var resp = sendOnce()
        if (resp.code == 419) {
            refreshCsrfToken(baseUrl, referer, cookies)
            resp = sendOnce()
        }
        if (resp.code == 428 || !resp.isSuccessful) {
            return null
        }

        val envelope = tryParseJson<EncryptedEnvelope>(resp.text)
        return if (envelope != null && envelope.v == 1 && !envelope.k.isNullOrBlank() && !envelope.n.isNullOrBlank() && !envelope.c.isNullOrBlank()) {
            decryptEnvelope(envelope, keyPair, clientPubRaw, keyNamespace, purpose)
        } else {
            resp.text
        }
    }

    private suspend fun ecdhGet(
        url: String,
        purpose: String,
        keyNamespace: String
    ): String? {
        val keyPair = generateEcKeyPair()
        val clientPubRaw = encodeUncompressedPoint(keyPair.public as ECPublicKey)
        val sep = if (url.contains('?')) '&' else '?'
        val fullUrl = "$url${sep}k=${b64UrlEncode(clientPubRaw)}"

        val resp = app.get(
            fullUrl,
            headers = mapOf("Accept" to "application/json"),
            timeout = 15_000L
        )
        if (!resp.isSuccessful) return null

        val envelope = tryParseJson<EncryptedEnvelope>(resp.text)
        return if (envelope != null && envelope.v == 1 && !envelope.k.isNullOrBlank() && !envelope.n.isNullOrBlank() && !envelope.c.isNullOrBlank()) {
            decryptEnvelope(envelope, keyPair, clientPubRaw, keyNamespace, purpose)
        } else {
            resp.text
        }
    }

    private fun generateEcKeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        return gen.generateKeyPair()
    }

    private fun b64UrlEncode(bytes: ByteArray): String {
        return Base64.encodeToString(bytes, B64_URL_FLAGS)
    }

    private fun b64UrlDecode(text: String): ByteArray {
        return Base64.decode(text, B64_URL_FLAGS)
    }

    private fun toFixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(32)
        if (raw.size == 32) return raw
        if (raw.size > 32) {
            System.arraycopy(raw, raw.size - 32, out, 0, 32)
        } else {
            System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
        }
        return out
    }

    private fun encodeUncompressedPoint(pub: ECPublicKey): ByteArray {
        val x = toFixed32(pub.w.affineX)
        val y = toFixed32(pub.w.affineY)
        return ByteArray(65).apply {
            this[0] = 0x04
            System.arraycopy(x, 0, this, 1, 32)
            System.arraycopy(y, 0, this, 33, 32)
        }
    }

    private fun decodeUncompressedPoint(bytes: ByteArray, params: ECParameterSpec): ECPublicKey {
        require(bytes.size == 65 && bytes[0] == 0x04.toByte()) { "Invalid EC point" }
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        val spec = ECPublicKeySpec(ECPoint(x, y), params)
        return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
    }

    private fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int = 32
    ): ByteArray {
        val extractMac = Mac.getInstance("HmacSHA256")
        extractMac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = extractMac.doFinal(ikm)

        val expandMac = Mac.getInstance("HmacSHA256")
        expandMac.init(SecretKeySpec(prk, "HmacSHA256"))
        expandMac.update(info)
        expandMac.update(0x01.toByte())
        val okm = expandMac.doFinal()
        return okm.copyOf(length)
    }

    private fun decryptEnvelope(
        envelope: EncryptedEnvelope,
        keyPair: KeyPair,
        clientPubRaw: ByteArray,
        keyNamespace: String,
        purpose: String
    ): String {
        val clientPub = keyPair.public as ECPublicKey
        val serverPub = decodeUncompressedPoint(b64UrlDecode(envelope.k!!), clientPub.params)

        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(keyPair.private)
        ka.doPhase(serverPub, true)
        val shared = ka.generateSecret()

        val info = "$keyNamespace-response-v1:$purpose".toByteArray(Charsets.UTF_8)
        val aesKey = hkdfSha256(shared, clientPubRaw, info, 32)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(aesKey, "AES"),
            GCMParameterSpec(128, b64UrlDecode(envelope.n!!))
        )
        cipher.updateAAD("v1:$purpose".toByteArray(Charsets.UTF_8))
        val plaintext = cipher.doFinal(b64UrlDecode(envelope.c!!))
        return String(plaintext, Charsets.UTF_8)
    }

    private suspend fun loadFixedExtractor(
        url: String? = null,
        quality: String? = null,
        referer: String? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val targetUrl = url ?: return
        val extracted = mutableListOf<ExtractorLink>()
        loadExtractor(targetUrl, referer, subtitleCallback) { link ->
            extracted.add(link)
        }
        extracted.forEach { link ->
            callback(
                newExtractorLink(
                    link.name,
                    link.name,
                    link.url,
                    link.type,
                ) {
                    this.referer = link.referer
                    this.headers = link.headers
                    this.extractorData = link.extractorData
                    this.quality = getQualityFromName(quality)
                }
            )
        }
    }

    private fun getBaseUrl(url: String): String {
        return runCatching {
            URI(url).let { "${it.scheme}://${it.host}" }
        }.getOrDefault(mainUrl)
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class InertiaPage<T>(
        @JsonProperty("component") val component: String? = null,
        @JsonProperty("props") val props: T? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ArchiveProps(
        @JsonProperty("anime") val anime: List<InertiaAnimeItem> = emptyList(),
        @JsonProperty("pagination") val pagination: InertiaPagination? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class InertiaPagination(
        @JsonProperty("page") val page: Int? = null,
        @JsonProperty("lastPage") val lastPage: Int? = null,
        @JsonProperty("total") val total: Int? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SearchApiResponse(
        @JsonProperty("anime") val anime: List<InertiaAnimeItem> = emptyList()
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class InertiaEpisodesCount(
        @JsonProperty("released") val released: Int? = null,
        @JsonProperty("total") val total: Int? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class InertiaLabelHref(
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("href") val href: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class InertiaAnimeItem(
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("href") val href: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("banner") val banner: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("year") val year: Int? = null,
        @JsonProperty("episodes") val episodes: InertiaEpisodesCount? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("english") val english: String? = null,
        @JsonProperty("japanese") val japanese: String? = null,
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("trailer") val trailer: String? = null,
        @JsonProperty("genres") val genres: List<InertiaLabelHref> = emptyList()
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class InertiaEpisodeItem(
        @JsonProperty("number") val number: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("href") val href: String? = null,
        @JsonProperty("filler") val filler: Boolean? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class AnimeDetailProps(
        @JsonProperty("anime") val anime: InertiaAnimeItem? = null,
        @JsonProperty("episodes") val episodes: List<InertiaEpisodeItem> = emptyList(),
        @JsonProperty("recommended") val recommended: List<InertiaAnimeItem> = emptyList()
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EncryptedEnvelope(
        @JsonProperty("v") val v: Int? = null,
        @JsonProperty("k") val k: String? = null,
        @JsonProperty("n") val n: String? = null,
        @JsonProperty("c") val c: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class StreamResponse(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("mirrors") val mirrors: List<StreamMirrorHost> = emptyList(),
        @JsonProperty("downloads") val downloads: List<StreamDownloadGroup> = emptyList(),
        @JsonProperty("blogger") val blogger: StreamBlogger? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class StreamMirrorHost(
        @JsonProperty("host") val host: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("sources") val sources: List<StreamMirrorSource> = emptyList()
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class StreamMirrorSource(
        @JsonProperty("label") val label: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class StreamDownloadGroup(
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("links") val links: List<StreamDownloadLink> = emptyList()
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class StreamDownloadLink(
        @JsonProperty("host") val host: String? = null,
        @JsonProperty("name") val name: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class StreamBlogger(
        @JsonProperty("endpoint") val endpoint: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class BloggerResponse(
        @JsonProperty("sources") val sources: List<BloggerSource> = emptyList()
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class BloggerSource(
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("link") val link: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MirrorUrlResponse(
        @JsonProperty("url") val url: String? = null
    )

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

data class TmdbImagesResponse(
    val logos: List<TmdbLogo>? = null
)

data class TmdbLogo(
    @param:JsonProperty("aspect_ratio") val aspectRatio: Double? = null,
    val height: Int? = null,
    @param:JsonProperty("iso_639_1") val iso6391: String? = null,
    @param:JsonProperty("file_path") val filePath: String? = null,
    @param:JsonProperty("vote_average") val voteAverage: Double? = null,
    @param:JsonProperty("vote_count") val voteCount: Int? = null,
    val width: Int? = null
)

suspend fun fetchTmdbLogoUrl(
    tmdbAPI: String,
    apiKey: String,
    type: TvType,
    tmdbId: Int?,
    appLangCode: String?
): String? {
    if (tmdbId == null) return null

    val url = if (type == TvType.AnimeMovie)
        "$tmdbAPI/movie/$tmdbId/images?api_key=$apiKey"
    else
        "$tmdbAPI/tv/$tmdbId/images?api_key=$apiKey"

    val imageResponse = runCatching {
        app.get(url, timeout = 15_000L).text.let { tryParseJson<TmdbImagesResponse>(it) }
    }.getOrNull() ?: return null
    val logos = imageResponse.logos?.filter { !it.filePath.isNullOrBlank() } ?: return null

    val lang = appLangCode?.trim()?.lowercase()

    fun path(o: TmdbLogo) = o.filePath ?: ""
    fun isSvg(o: TmdbLogo) = path(o).endsWith(".svg", true)
    fun urlOf(o: TmdbLogo) = "https://image.tmdb.org/t/p/w500${path(o)}"

    var svgFallback: TmdbLogo? = null

    for (logo in logos) {
        val p = path(logo)
        if (p.isBlank()) continue

        val l = logo.iso6391?.trim()?.lowercase()
        if (l == lang) {
            if (!isSvg(logo)) return urlOf(logo)
            if (svgFallback == null) svgFallback = logo
        }
    }
    svgFallback?.let { return urlOf(it) }

    var best: TmdbLogo? = null
    var bestSvg: TmdbLogo? = null

    fun voted(o: TmdbLogo) = (o.voteAverage ?: 0.0) > 0 && (o.voteCount ?: 0) > 0
    fun better(a: TmdbLogo?, b: TmdbLogo): Boolean {
        if (a == null) return true
        val aAvg = a.voteAverage ?: 0.0
        val aCnt = a.voteCount ?: 0
        val bAvg = b.voteAverage ?: 0.0
        val bCnt = b.voteCount ?: 0
        return bAvg > aAvg || (bAvg == aAvg && bCnt > aCnt)
    }

    for (logo in logos) {
        if (!voted(logo)) continue
        if (isSvg(logo)) {
            if (better(bestSvg, logo)) bestSvg = logo
        } else {
            if (better(best, logo)) best = logo
        }
    }

    best?.let { return urlOf(it) }
    bestSvg?.let { return urlOf(it) }
    return null
}
