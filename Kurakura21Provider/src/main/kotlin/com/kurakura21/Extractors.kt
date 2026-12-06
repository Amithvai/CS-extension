package com.kurakura21

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@JsonIgnoreProperties(ignoreUnknown = true)
data class Kr21VideoResponse(
    @JsonProperty("playback") val playback: Kr21Playback? = null,
    @JsonProperty("tracks") val tracks: List<Kr21Track>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class Kr21Playback(
    @JsonProperty("iv") val iv: String? = null,
    @JsonProperty("payload") val payload: String? = null,
    @JsonProperty("key_parts") val keyParts: List<String>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class Kr21DecryptedPlayback(
    @JsonProperty("sources") val sources: List<Kr21Source>? = null,
    @JsonProperty("tracks") val tracks: List<Kr21Track>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class Kr21Source(
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("height") val height: Int? = null,
    @JsonProperty("mime_type") val mimeType: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class Kr21Track(
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("file") val file: String? = null,
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("lang") val lang: String? = null,
    @JsonProperty("kind") val kind: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class K21CdnPlayResponse(
    @JsonProperty("src") val src: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("subs") val subs: List<K21CdnSub>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class K21CdnSub(
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("url") val url: String? = null,
)

/** Extractor for Byse Frontend (`kr21.click`). */
class Kr21 : ExtractorApi() {
    override val name = "Kr21"
    override val mainUrl = "https://kr21.click"
    override val requiresReferer = true

    companion object {
        private val CODE_REGEX = Regex("""/(?:e|v|d)/([a-zA-Z0-9]+)""")
        private const val B64_FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val code = CODE_REGEX.find(url)?.groupValues?.getOrNull(1) ?: return
            val response = app.get(
                "$mainUrl/api/videos/$code",
                headers = mapOf(
                    "Referer" to url,
                    "Origin" to mainUrl,
                    "Accept" to "application/json",
                    "User-Agent" to USER_AGENT
                ),
                timeout = 15_000L
            )
            if (response.code !in 200..299) return

            val videoResp = tryParseJson<Kr21VideoResponse>(response.text) ?: return
            val playback = videoResp.playback ?: return
            val ivB64 = playback.iv ?: return
            val payloadB64 = playback.payload ?: return
            val keyParts = playback.keyParts ?: return

            val decodedParts = keyParts.mapNotNull { part ->
                runCatching { Base64.decode(part, B64_FLAGS) }.getOrNull()
            }
            val key16Parts = decodedParts.filter { it.size == 16 }
            val candidateKeys = when {
                key16Parts.size >= 2 -> listOf(
                    key16Parts[0] + key16Parts[1],
                    key16Parts[1] + key16Parts[0]
                )
                decodedParts.size == 2 -> listOf(
                    decodedParts[0] + decodedParts[1],
                    decodedParts[1] + decodedParts[0]
                ).filter { it.size in listOf(16, 24, 32) }
                else -> emptyList()
            }
            if (candidateKeys.isEmpty()) return

            val ivBytes = Base64.decode(ivB64, B64_FLAGS)
            val cipherBytes = Base64.decode(payloadB64, B64_FLAGS)

            var decryptedJson: String? = null
            for (keyBytes in candidateKeys) {
                try {
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, ivBytes))
                    decryptedJson = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Try next key order
                }
            }
            if (decryptedJson == null) return

            val decrypted = tryParseJson<Kr21DecryptedPlayback>(decryptedJson) ?: return
            val streamHeaders = mapOf(
                "Origin" to mainUrl,
                "Referer" to "$mainUrl/",
                "User-Agent" to USER_AGENT
            )

            decrypted.sources.orEmpty().forEach { source ->
                val srcUrl = source.url?.takeIf { it.isNotBlank() } ?: return@forEach
                val isHls = srcUrl.contains(".m3u8", ignoreCase = true) ||
                    source.mimeType?.contains("mpegurl", ignoreCase = true) == true
                if (isHls) {
                    val generated = M3u8Helper.generateM3u8(
                        name,
                        srcUrl,
                        referer = "$mainUrl/",
                        headers = streamHeaders
                    )
                    if (generated.isNotEmpty()) {
                        generated.forEach(callback)
                    } else {
                        callback.invoke(
                            newExtractorLink(
                                name,
                                "$name ${source.label.orEmpty()}".trim(),
                                srcUrl,
                                ExtractorLinkType.M3U8
                            ) {
                                this.referer = "$mainUrl/"
                                this.headers = streamHeaders
                                this.quality = source.height ?: getQualityFromName(source.label)
                            }
                        )
                    }
                } else {
                    callback.invoke(
                        newExtractorLink(
                            name,
                            "$name ${source.label.orEmpty()}".trim(),
                            srcUrl,
                            INFER_TYPE
                        ) {
                            this.referer = "$mainUrl/"
                            this.quality = source.height ?: getQualityFromName(source.label)
                        }
                    )
                }
            }

            val allTracks = (videoResp.tracks.orEmpty() + decrypted.tracks.orEmpty())
            allTracks.forEach { track ->
                if (track.kind.equals("thumbnails", ignoreCase = true)) return@forEach
                val subUrl = track.url?.takeIf { it.isNotBlank() }
                    ?: track.file?.takeIf { it.isNotBlank() }
                    ?: return@forEach
                val label = track.label?.takeIf { it.isNotBlank() }
                    ?: track.lang?.takeIf { it.isNotBlank() }
                    ?: "Subtitle"
                subtitleCallback.invoke(newSubtitleFile(label, subUrl))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Skip cleanly on network/decryption failure
        }
    }
}

/** Extractor for F4Stream / Falcon Player (`k21cdn.click`). */
class K21Cdn : ExtractorApi() {
    override val name = "K21Cdn"
    override val mainUrl = "https://k21cdn.click"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val pageReferer = referer ?: "https://kurakura21.com/"
            val embedResp = app.get(url, referer = pageReferer, timeout = 15_000L)
            if (embedResp.code !in 200..299) return

            val playerEl = embedResp.document.selectFirst("div[data-player]") ?: return
            val apiPath = playerEl.attr("data-api").takeIf { it.isNotBlank() }
                ?: playerEl.attr("data-video-id").takeIf { it.isNotBlank() }?.let { "/api/play/$it" }
                ?: return

            val encodedRef = URLEncoder.encode(pageReferer, "UTF-8")
            val sep = if (apiPath.contains("?")) "&" else "?"
            val apiUrl = "$mainUrl$apiPath${sep}n=1&ad=1&ab=0&r=$encodedRef"

            val apiHeaders = mapOf(
                "Referer" to url,
                "Origin" to mainUrl,
                "Accept" to "*/*",
                "Sec-Fetch-Dest" to "empty",
                "Sec-Fetch-Mode" to "cors",
                "Sec-Fetch-Site" to "same-origin",
                "User-Agent" to USER_AGENT
            )

            val apiResp = app.get(apiUrl, headers = apiHeaders, timeout = 15_000L)
            if (apiResp.code !in 200..299) return

            val playData = tryParseJson<K21CdnPlayResponse>(apiResp.text) ?: return
            val hlsUrl = playData.src?.takeIf { it.isNotBlank() }
                ?: playData.url?.takeIf { it.isNotBlank() }?.let {
                    if (it.startsWith("http", ignoreCase = true)) it else "$mainUrl$it"
                }
                ?: return

            val streamHeaders = mapOf(
                "Origin" to mainUrl,
                "Referer" to "$mainUrl/",
                "User-Agent" to USER_AGENT
            )
            val generated = M3u8Helper.generateM3u8(
                name,
                hlsUrl,
                referer = "$mainUrl/",
                headers = streamHeaders
            )
            if (generated.isNotEmpty()) {
                generated.forEach(callback)
            } else {
                callback.invoke(
                    newExtractorLink(
                        name,
                        name,
                        hlsUrl,
                        ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = streamHeaders
                    }
                )
            }

            playData.subs.orEmpty().forEach { sub ->
                val subUrl = sub.url?.takeIf { it.isNotBlank() } ?: return@forEach
                val resolvedSub = if (subUrl.startsWith("http", ignoreCase = true)) subUrl else "$mainUrl$subUrl"
                subtitleCallback.invoke(newSubtitleFile(sub.label?.takeIf { it.isNotBlank() } ?: "Subtitle", resolvedSub))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Skip cleanly on network/API failure
        }
    }
}

/**
 * Best-effort safe extractor for `turtle4up.top`.
 * Checks `/api/stream?s=<id>` for any direct m3u8 source; skips cleanly if protected.
 */
class Turtle4up : ExtractorApi() {
    override val name = "Turtle4up"
    override val mainUrl = "https://turtle4up.top"
    override val requiresReferer = true

    companion object {
        private val ID_REGEX = Regex("""turtle4up\.top/(?:e/|v/)?([a-zA-Z0-9_-]+)""")
        private val M3U8_REGEX = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val id = ID_REGEX.find(url)?.groupValues?.getOrNull(1) ?: return
            val resp = app.get(
                "$mainUrl/api/stream?s=$id",
                headers = mapOf(
                    "Referer" to url,
                    "Origin" to mainUrl,
                    "Accept" to "application/json, */*",
                    "User-Agent" to USER_AGENT
                ),
                timeout = 15_000L
            )
            if (resp.code !in 200..299) return

            M3U8_REGEX.findAll(resp.text).forEach { match ->
                M3u8Helper.generateM3u8(
                    name,
                    match.value,
                    referer = "$mainUrl/",
                    headers = mapOf(
                        "Referer" to "$mainUrl/",
                        "Origin" to mainUrl,
                        "User-Agent" to USER_AGENT
                    )
                ).forEach(callback)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Skip cleanly when host is protected
        }
    }
}
