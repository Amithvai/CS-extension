package com.kingbokep

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

class KingbokepProvider : MainAPI() {
    override var mainUrl = "https://kingbokep.tv"
    override var name = "KingBokep"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.NSFW)

    override val mainPage = mainPageOf(
        "" to "Terbaru",
    )

    companion object {
        private const val PAGE_SIZE = 24
        private val M3U8_FALLBACK_REGEX = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""")
        private val PLAYLIST_PARAM_REGEX = Regex("""(?:^|[?&])playlist=([^&]+)""")
        private val DURATION_REGEX = Regex("""\b(\d{1,2}:)?\d{1,2}:\d{2}\b""")
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/" else "$mainUrl/page/$page/"
        val doc = try {
            val resp = app.get(url, timeout = 15_000L)
            if (resp.code !in 200..299) {
                return newHomePageResponse(request.name, emptyList(), false)
            }
            resp.document
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return newHomePageResponse(request.name, emptyList(), false)
        }

        val items = doc.select("li.video-card").mapNotNull { it.toSearchResponse() }
        val hasNext = doc.selectFirst("a[href*=\"/page/${page + 1}/\"]") != null || items.size >= PAGE_SIZE
        return newHomePageResponse(
            HomePageList(request.name, items, isHorizontalImages = true),
            hasNext = hasNext,
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val doc = try {
            val resp = app.get("$mainUrl/search/?keyword=$encoded", timeout = 15_000L)
            if (resp.code !in 200..299) return emptyList()
            resp.document
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }

        return doc.select("li.video-card").mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val targetUrl = fixUrl(url)
        val resp = try {
            app.get(targetUrl, timeout = 15_000L)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ErrorLoadingException("Gagal memuat halaman: ${e.message}")
        }
        if (resp.code !in 200..299) {
            throw ErrorLoadingException("HTTP ${resp.code} saat memuat $targetUrl")
        }

        val doc = resp.document
        val title = doc.selectFirst("h1.catalog-title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ErrorLoadingException("Judul tidak ditemukan")

        val poster = doc.selectFirst("video#bokep-player")?.attr("poster")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }

        val tags = doc.select("ul[aria-label=\"Kategori\"] a.chip")
            .mapNotNull { it.text().trim().takeIf(String::isNotBlank) }

        val durationText = doc.select("span:has(> span.sr-only:contains(Durasi))")
            .text()
            .let { DURATION_REGEX.find(it)?.value }
        val durationMinutes = parseDurationMinutes(durationText)

        val recommendations = doc.select("section li.video-card")
            .mapNotNull { it.toSearchResponse() }

        return newMovieLoadResponse(title, targetUrl, TvType.NSFW, targetUrl) {
            this.posterUrl = poster?.let { fixUrl(it) }
            if (tags.isNotEmpty()) this.tags = tags
            if (durationMinutes != null) this.duration = durationMinutes
            if (recommendations.isNotEmpty()) this.recommendations = recommendations
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val targetUrl = fixUrl(data)
        val resp = try {
            app.get(targetUrl, timeout = 15_000L)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
        if (resp.code !in 200..299) return false

        val doc = resp.document
        val streamUrls = LinkedHashSet<String>()

        doc.selectFirst("video#bokep-player")?.attr("data-src")?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { streamUrls.add(fixUrl(it)) }

        doc.selectFirst("video source[src]")?.attr("src")?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { streamUrls.add(fixUrl(it)) }

        doc.selectFirst("ratata-ta")?.attr("data-dwurl")?.let { dwUrl ->
            extractPlaylistFromDwUrl(dwUrl)?.let { streamUrls.add(fixUrl(it)) }
        }

        if (streamUrls.isEmpty()) {
            M3U8_FALLBACK_REGEX.findAll(resp.text).forEach { match ->
                streamUrls.add(match.value)
            }
        }

        var found = false
        val headers = mapOf(
            "Origin" to mainUrl,
            "User-Agent" to USER_AGENT,
        )

        for (streamUrl in streamUrls) {
            val generated = try {
                M3u8Helper.generateM3u8(
                    name,
                    streamUrl,
                    referer = "$mainUrl/",
                    headers = headers,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }

            if (generated.isNotEmpty()) {
                generated.forEach(callback)
                found = true
            } else {
                callback.invoke(
                    newExtractorLink(name, name, streamUrl, ExtractorLinkType.M3U8) {
                        this.referer = "$mainUrl/"
                        this.headers = headers
                        this.quality = Qualities.Unknown.value
                    }
                )
                found = true
            }
        }

        // Fallback untuk iframe host eksternal jika sewaktu-waktu muncul
        val iframes = doc.select("iframe[src], iframe[data-src]")
        for (iframe in iframes) {
            val rawSrc = iframe.attr("data-src").ifBlank { iframe.attr("src") }.trim()
            if (rawSrc.isEmpty() || rawSrc.startsWith("/download/") || rawSrc.startsWith("about:")) continue
            val iframeUrl = fixUrl(rawSrc)
            try {
                if (loadExtractor(iframeUrl, targetUrl, subtitleCallback, callback)) {
                    found = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Lewati iframe gagal
            }
        }

        return found
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val link = selectFirst("a[href]") ?: return null
        val href = link.attr("href").trim()
        if (href.isEmpty()) return null

        val title = selectFirst("span.video-card-title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: link.attr("title").trim().takeIf { it.isNotEmpty() && !it.equals("Video", ignoreCase = true) }
            ?: return null

        val img = selectFirst("img")
        val rawPoster = img?.attr("data-src")?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("data:image") }
            ?: img?.attr("src")?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("data:image") }

        return newMovieSearchResponse(title, fixUrl(href), TvType.NSFW) {
            this.posterUrl = rawPoster?.let { fixUrl(it) }
        }
    }

    private fun extractPlaylistFromDwUrl(dwUrl: String): String? {
        val encoded = PLAYLIST_PARAM_REGEX.find(dwUrl)?.groupValues?.getOrNull(1) ?: return null
        return runCatching { URLDecoder.decode(encoded, "UTF-8") }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.startsWith("http") }
    }

    private fun parseDurationMinutes(durationStr: String?): Int? {
        if (durationStr.isNullOrBlank()) return null
        val parts = durationStr.split(":").mapNotNull { it.toIntOrNull() }
        val totalSeconds = when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> return null
        }
        if (totalSeconds <= 0) return null
        return maxOf(1, (totalSeconds + 30) / 60)
    }
}
