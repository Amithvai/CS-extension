package com.anichin

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.StreamWishExtractor
import com.lagradost.cloudstream3.extractors.VidHidePro
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper.Companion.generateM3u8
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLDecoder

/**
 * Extractor untuk host yang teramati di halaman episode anichin.moe saat
 * audit 2026-12 tetapi sebelumnya tidak terdaftar di plugin Anichin.
 *
 * Odysee & DTube diporting dari AnimexinProvider (ExtractorsHosts.kt) —
 * format URL embed Anichin identik (Odysee membawa signature+signature_ts,
 * DTube memakai uuid yang sama-sama dilayani api.d.tube).
 */

// ---------------------------------------------------------------------------
// Odysee (LBRY)
// ---------------------------------------------------------------------------

/**
 * Odysee via LBRY proxy — embed URL Anichin menyertakan `signature` +
 * `signature_ts` yang wajib untuk m=get.
 * POST https://api.na-backend.odysee.com/api/v1/proxy?m=get ->
 * { result: { streaming_url } } (mp4 signed di secure.odycdn.com)
 */
class Odysee : ExtractorApi() {
    override val name = "Odysee"
    override val mainUrl = "https://odysee.com"
    override val requiresReferer = false

    private companion object {
        val API = "https://api.na-backend.odysee.com/api/v1/proxy?m=get"
        // URL live berbentuk /%24/embed/<claim> — slash setelah $/%24 wajib
        // ada (audit Animexin 2026-12; porting dari AnimexinProvider).
        val PATH_REGEX = Regex("""/(?:\$|%24)/embed/([^?]*)""")
        val SIG_REGEX = Regex("""(?:\?|&)signature=([^&]+)""")
        val SIG_TS_REGEX = Regex("""(?:\?|&)signature_ts=([^&]+)""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val claimPath = PATH_REGEX.find(url)?.groupValues?.get(1)
            ?.let { URLDecoder.decode(it, "UTF-8") }
            ?: throw ErrorLoadingException("Odysee: claim tidak ditemukan di URL")
        val signature = SIG_REGEX.find(url)?.groupValues?.get(1)
            ?: throw ErrorLoadingException("Odysee: signature hilang di URL")
        val signatureTs = SIG_TS_REGEX.find(url)?.groupValues?.get(1)
            ?: throw ErrorLoadingException("Odysee: signature_ts hilang di URL")

        val body = mapOf(
            "jsonrpc" to "2.0",
            "method" to "get",
            "id" to 1,
            "params" to mapOf(
                "uri" to "lbry://$claimPath",
                "save_file" to false,
                "signature" to signature,
                "signature_ts" to signatureTs,
            ),
        )

        val response = app.post(API, json = body, timeout = 30_000L)
        if (!response.isSuccessful) {
            throw ErrorLoadingException("Odysee: HTTP ${response.code}")
        }

        val parsed = tryParseJson<OdyseeRpcResponse>(response.text)
            ?: throw ErrorLoadingException("Odysee: gagal parse response LBRY")
        val streamingUrl = parsed.result?.streamingUrl
            ?: throw ErrorLoadingException("Odysee: streaming_url tidak tersedia")

        callback(
            newExtractorLink(
                source = name,
                name = name,
                url = streamingUrl,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = mainUrl
                quality = Qualities.Unknown.value
            }
        )
    }

    data class OdyseeRpcResponse(val result: OdyseeGetResult? = null)
    data class OdyseeGetResult(
        @JsonProperty("streaming_url") val streamingUrl: String? = null
    )
}

// ---------------------------------------------------------------------------
// DTube
// ---------------------------------------------------------------------------

/**
 * play.d.tube — player DTube (via https://api.d.tube/videos/{id})
 * Response JSON berisi video_url master.m3u8 di nas1/nas2.d.tube.
 */
class DTube : ExtractorApi() {
    override val name = "DTube"
    override val mainUrl = "https://play.d.tube"
    override val requiresReferer = false

    private companion object {
        val ID_REGEX = Regex("""[?&]v=([^&]+)""")
        val API = "https://api.d.tube/videos"
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val id = ID_REGEX.find(url)?.groupValues?.get(1)?.ifBlank { null }
            ?: throw ErrorLoadingException("DTube: id video tidak ditemukan")

        val response = app.get("$API/$id", timeout = 15_000L).text
        val meta = tryParseJson<DTubeMeta>(response)
            ?: throw ErrorLoadingException("DTube: gagal parse metadata")

        val videoUrl = meta.videoUrl
            ?: throw ErrorLoadingException("DTube: video tidak tersedia (status ${meta.status})")

        var linkFound = false
        try {
            generateM3u8(name, videoUrl, mainUrl).forEach {
                callback(it)
                linkFound = true
            }
        } catch (_: Exception) {
            // Lanjut ke emit master mentah di bawah.
        }

        if (!linkFound) {
            callback(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = videoUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = mainUrl
                    quality = Qualities.Unknown.value
                }
            )
        }
    }

    data class DTubeMeta(
        // API api.d.tube memakai snake_case ("video_url" terverifikasi live).
        @JsonProperty("video_url") val videoUrl: String? = null,
        val title: String? = null,
        val status: String? = null
    )
}

// ---------------------------------------------------------------------------
// StreamWish / VidHidePro — subclass domain dari extractor core
// ---------------------------------------------------------------------------

/** Mirror StreamWish yang teramati di Anichin (label "StreamWish"). */
class WishfastTop : StreamWishExtractor() {
    override var name = "StreamWish"
    override var mainUrl = "https://wishfast.top"
}

/** Mirror VidHide (label "VidHide") yang teramati di Anichin. */
class VidHideMorencius : VidHidePro() {
    override var name = "VidHide"
    override var mainUrl = "https://morencius.com"
}

/** Mirror Filelions (label "Filelions") yang teramati di Anichin. */
class FilelionsOnline : VidHidePro() {
    override var name = "Filelions"
    override var mainUrl = "https://filelions.online"
}

/**
 * Extractor untuk link Mega (mega.nz/embed/ID#KEY, mega.nz/file/ID#KEY,
 * atau format lama mega.nz/#!ID!KEY) via Cloudflare Worker proxy.
 * Tidak melakukan pre-fetch ke worker agar tidak memicu limit bandwidth Mega (509).
 */
class MegaStream : ExtractorApi() {
    override val name = "Mega"
    override val mainUrl = "https://mega.nz"
    override val requiresReferer = false

    companion object {
        private const val WORKER_BASE = "https://mega-stream-worker.xr3ed-edge.workers.dev"
        private val MEGA_NEW_REGEX = Regex("""mega\.nz/(?:file|embed)/([A-Za-z0-9_-]+)#([A-Za-z0-9_-]+)""")
        private val MEGA_OLD_REGEX = Regex("""mega\.(?:co\.)?nz/#!([A-Za-z0-9_-]+)!([A-Za-z0-9_-]+)""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val match = MEGA_NEW_REGEX.find(url) ?: MEGA_OLD_REGEX.find(url) ?: return
        val id = match.groupValues[1]
        val key = match.groupValues[2]
        val streamUrl = "$WORKER_BASE/stream/$id/$key"

        callback.invoke(
            newExtractorLink(name, name, streamUrl, ExtractorLinkType.VIDEO) {
                this.quality = Qualities.Unknown.value
            }
        )
    }
}
