package com.klikxxi

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.extractors.LuluStream
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.M3u8Helper.Companion.generateM3u8
import java.net.URI
import java.net.URLDecoder


class Hexload : ExtractorApi() {
    override val name = "Hexload"
    override val mainUrl = "https://hexload.com"
    override val requiresReferer = true

    private data class HexloadResponse(
        @JsonProperty("msg") val msg: String? = null,
        @JsonProperty("result") val result: HexloadResult? = null,
        @JsonProperty("status") val status: Int? = null
    )

    private data class HexloadResult(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("md5") val md5: String? = null,
        @JsonProperty("size") val size: String? = null,
        @JsonProperty("thumb_url") val thumbUrl: String? = null,
        @JsonProperty("image_url") val imageUrl: String? = null,
        @JsonProperty("content_type") val contentType: String? = null,
        @JsonProperty("file_name") val fileName: String? = null
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val fileId = Regex("embed-(\\w+)").find(url)?.groupValues?.get(1) ?: return

        val response = runCatching {
            app.post(
                "$mainUrl/download",
                data = mapOf(
                    "op" to "download3",
                    "id" to fileId,
                    "ajax" to "1",
                    "method_free" to "1"
                ),
                headers = mapOf(
                    "Referer" to "$mainUrl/embed-$fileId",
                    "Origin" to mainUrl,
                    "Accept" to "application/json, text/javascript, */*; q=0.01",
                    "X-Requested-With" to "XMLHttpRequest"
                ),
                timeout = 15_000L
            )
        }.getOrNull()
        if (response == null || !response.isSuccessful) return

        val data = tryParseJson<HexloadResponse>(response.text) ?: return
        val videoUrl = data.result?.url ?: return

        val quality = data.result.fileName?.let { fileName ->
            when {
                fileName.contains("-FHD", ignoreCase = true) || fileName.contains("1080") -> "1080p"
                fileName.contains("-HD", ignoreCase = true) ||
                    fileName.contains("-H.", ignoreCase = true) ||
                    fileName.contains("720") -> "720p"
                fileName.contains("480") -> "480p"
                else -> "720p"
            }
        } ?: "720p"

        callback.invoke(
            newExtractorLink(
                name,
                name,
                videoUrl,
            ) {
                this.referer = referer ?: url
                this.quality = getQualityFromName(quality)
            }
        )
    }
}


/** Server lama: embed https://luluvido.com/e/<code> (keluarga LuluStream). */
class LuluVido : LuluStream() {
    override val name = "LuluVido"
    override val mainUrl = "https://luluvido.com"
}

/** Server 4 saat ini: https://lplaygo.com/e/<code> — klon Lulustream. */
class Lplaygo : LuluStream() {
    override val name = "Lplaygo"
    override val mainUrl = "https://lplaygo.com"
}

class Luluvid : LuluStream() {
    override val name = "Luluvid"
    override val mainUrl = "https://luluvid.com"
}

class Veev : LuluStream() {
    override val name = "Veev"
    override val mainUrl = "https://veev.to"
}

open class StreamHG : ExtractorApi() {
    companion object {
        private val M3U8_REGEX = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""")
    }

    override val name = "StreamHG"
    override val mainUrl = "https://placeholder.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val embedUrl = getEmbedUrl(url)
        if (embedUrl.isEmpty()) return

        val response = runCatching {
            app.get(embedUrl, referer = referer ?: mainUrl, timeout = 15_000L)
        }.getOrNull()
        if (response == null || !response.isSuccessful) return

        val packed = getPacked(response.text)
        val script = if (!packed.isNullOrEmpty()) {
            val unpacked = getAndUnpack(response.text)
            if (unpacked.contains("var links")) unpacked.substringAfter("var links") else unpacked
        } else {
            response.document.selectFirst("script:containsData(sources:)")?.data()
        } ?: return

        val actualReferer = referer ?: mainUrl
        val headers = mapOf(
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "cross-site",
            "Origin" to actualReferer,
            "User-Agent" to USER_AGENT
        )

        M3U8_REGEX.findAll(script).forEach { match ->
            val m3u8Url = match.value
            if (!isValidStreamingUrl(m3u8Url)) return@forEach
            generateM3u8(
                name,
                fixUrl(m3u8Url),
                referer = actualReferer,
                headers = headers
            ).forEach(callback)
        }
    }

    protected open fun getEmbedUrl(url: String): String = when {
        url.contains("/d/") -> url.replace("/d/", "/v/")
        url.contains("/download/") -> url.replace("/download/", "/v/")
        url.contains("/file/") -> url.replace("/file/", "/v/")
        url.contains("/f/") -> url.replace("/f/", "/v/")
        else -> url
    }

    private fun isValidStreamingUrl(url: String): Boolean {
        val queryStart = url.indexOf('?')
        if (queryStart == -1) return true
        val query = url.substring(queryStart)
        if (query.startsWith("?=")) return false
        val hasT = query.contains("?t=") || query.contains("&t=")
        val hasS = query.contains("&s=")
        val hasE = query.contains("&e=")
        val hasF = query.contains("&f=")
        return hasT && hasS && hasE && hasF
    }
}

/**
 * Server 5: hanerix.com/e/<code>.
 * Ini keluarga StreamHG/Lulustream (JW player + sources ter-pack), BUKAN StreamWish.
 */
open class Hanerix : StreamHG() {
    override val name = "Hanerix"
    override val mainUrl = "https://hanerix.com"
}

/**
 * hgcloud.to/e/<code> sekarang hanya halaman loader JS tanpa sumber langsung.
 * Embed aslinya dibuka di hanerix.com dengan kode yang sama, jadi teruskan ke sana.
 */
class Hgcloud : Hanerix() {
    override val name = "Hgcloud"
    override val mainUrl = "https://hgcloud.to"

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val code = Regex("/e/([^/?#]+)").find(url)?.groupValues?.getOrNull(1)
        val target = if (!code.isNullOrBlank()) {
            "https://hanerix.com/e/$code"
        } else {
            url.replace(mainUrl, "https://hanerix.com")
        }
        super.getUrl(target, referer ?: "https://hanerix.com/", subtitleCallback, callback)
    }
}

/**
 * Server 1: https://streamasia.live/e/<id>.
 * Halaman /e/ hanya wrapper yang berisi iframe /player/?...&src=/api/tg-stream?... .
 * Parameter src (URL-encoded) adalah playlist m3u8 master (relatif terhadap domain).
 */
class StreamAsia : ExtractorApi() {
    override val name = "StreamAsia"
    override val mainUrl = "https://streamasia.live"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val embed = runCatching {
            app.get(url, referer = referer ?: mainUrl, timeout = 15_000L)
        }.getOrNull()
        if (embed == null || !embed.isSuccessful) return

        val baseUrl = runCatching {
            val uri = URI(embed.url)
            "${uri.scheme}://${uri.authority}"
        }.getOrDefault(mainUrl)

        val nested = embed.document.selectFirst("iframe[src]")?.attr("src")
            ?: embed.document.selectFirst("iframe[data-litespeed-src]")?.attr("data-litespeed-src")
            ?: return

        val playerUrl = when {
            nested.startsWith("http", ignoreCase = true) -> nested
            nested.startsWith("/") -> "$baseUrl$nested"
            else -> "$baseUrl/$nested"
        }

        val rawSrc = Regex("[?&]src=([^&#\"']+)").find(playerUrl)?.groupValues?.getOrNull(1)
            ?: runCatching {
                app.get(playerUrl, referer = url, timeout = 15_000L).document
                    .selectFirst("script:containsData(streamSrc)")?.data()
                    ?.let {
                        Regex("streamSrc\\s*[:=]\\s*[\"']([^\"']+)")
                            .find(it)?.groupValues?.getOrNull(1)
                    }
            }.getOrNull()
            ?: return

        val decoded = runCatching { URLDecoder.decode(rawSrc, "UTF-8") }.getOrDefault(rawSrc)
        val streamUrl = when {
            decoded.startsWith("http", ignoreCase = true) -> decoded
            decoded.startsWith("/") -> "$baseUrl$decoded"
            else -> "$baseUrl/$decoded"
        }

        val playlist = runCatching {
            app.get(streamUrl, referer = playerUrl, timeout = 15_000L).text
        }.getOrNull()
        if (playlist.isNullOrBlank() || !playlist.contains("#EXTM3U")) return

        generateM3u8(
            name,
            streamUrl,
            referer = playerUrl,
            headers = mapOf("Referer" to playerUrl, "Origin" to baseUrl)
        ).forEach(callback)
    }
}

/**
 * Wrapper player klikxxi.strp2p.site/#<id> dan klikxxi.upns.one/#<id>.
 * Keduanya me-resolve URL target via GET /api/public/resolve?file1=<id>.
 */
open class KlikxxiResolveExtractor : ExtractorApi() {
    override val name = "KlikxxiResolve"
    override val mainUrl = "https://klikxxi.strp2p.site"
    override val requiresReferer = true

    private data class ResolveResponse(
        @JsonProperty("url") val url: String? = null
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val fileId = url.substringAfter("#", "").substringBefore("&").trim()
        if (fileId.isBlank()) return

        val response = runCatching {
            app.get(
                "$mainUrl/api/public/resolve?file1=$fileId",
                referer = "$mainUrl/",
                timeout = 12_000L
            )
        }.getOrNull()
        if (response == null || !response.isSuccessful) return

        val resolvedUrl = tryParseJson<ResolveResponse>(response.text)?.url
            ?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: return

        loadExtractor(resolvedUrl, "$mainUrl/", subtitleCallback, callback)
    }
}

class KlikxxiStrp2p : KlikxxiResolveExtractor() {
    override val name = "KlikxxiStrp2p"
    override val mainUrl = "https://klikxxi.strp2p.site"
}

class KlikxxiUpns : KlikxxiResolveExtractor() {
    override val name = "KlikxxiUpns"
    override val mainUrl = "https://klikxxi.upns.one"
}

