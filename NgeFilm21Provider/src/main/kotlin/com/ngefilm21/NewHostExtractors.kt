package com.ngefilm21

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.VidHidePro
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.getPacked
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class Morencius : VidHidePro() {
    override var name = "Morencius"
    override var mainUrl = "https://morencius.com"
}

class VidHidePre : VidHidePro() {
    override var name = "VidHide"
    override var mainUrl = "https://vidhidepre.com"
}

class Callistanise : VidHidePro() {
    override var name = "VidHide"
    override var mainUrl = "https://callistanise.com"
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
        try {
            val response = app.get(url, referer = referer ?: mainUrl, timeout = 15_000L)
            if (response.code !in 200..299) return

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
                M3u8Helper.generateM3u8(
                    name,
                    m3u8Url,
                    referer = actualReferer,
                    headers = headers
                ).forEach(callback)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // StreamHG gagal — lewati
        }
    }
}

open class Hgcloud : StreamHG() {
    override val name = "Hgcloud"
    override val mainUrl = "https://hgcloud.to"

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val code = Regex("""/e/([^/?#]+)""").find(url)?.groupValues?.getOrNull(1)
        val target = if (!code.isNullOrBlank()) {
            "https://hanerix.com/e/$code"
        } else {
            url.replace(mainUrl, "https://hanerix.com")
        }
        super.getUrl(target, referer ?: "https://hanerix.com/", subtitleCallback, callback)
    }
}

class Hglink : Hgcloud() {
    override val name = "Hglink"
    override val mainUrl = "https://hglink.to"
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class GdSource(
    @JsonProperty("file") val file: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("label") val label: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class GdTrack(
    @JsonProperty("file") val file: String? = null,
    @JsonProperty("label") val label: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class GdApiResponse(
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("sources") val sources: List<GdSource>? = null,
    @JsonProperty("tracks") val tracks: List<GdTrack>? = null
)

class GdPlayer : ExtractorApi() {
    override val name = "GDPlayer"
    override val mainUrl = "https://gdplayer.to"
    override val requiresReferer = true

    companion object {
        private const val UA_MOBILE =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
        private const val GD_SECRET = "V8xK2mP9qR4wT6yA3bN7cJ5dF1gH0eL"
        private val KAKEN_REGEX = Regex("""window\.kaken\s*=\s*"([^"]+)"""")
        private val TS_REGEX = Regex("""window\.__ts\s*=\s*"([^"]+)"""")
        private val NC_REGEX = Regex("""window\.__nc\s*=\s*"([^"]+)"""")
        private val SG_REGEX = Regex("""window\.__sg\s*=\s*"([^"]+)"""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val embedResp = app.get(
                url,
                headers = mapOf(
                    "User-Agent" to UA_MOBILE,
                    "Referer" to (referer ?: "$mainUrl/")
                ),
                timeout = 15_000L
            )
            if (embedResp.code !in 200..299) return
            val html = embedResp.text

            val kaken = KAKEN_REGEX.find(html)?.groupValues?.get(1) ?: return
            val ts = TS_REGEX.find(html)?.groupValues?.get(1) ?: return
            val nc = NC_REGEX.find(html)?.groupValues?.get(1) ?: return
            val sg = SG_REGEX.find(html)?.groupValues?.get(1) ?: return

            val apiResp = app.get(
                "$mainUrl/api/?$kaken",
                headers = mapOf(
                    "User-Agent" to UA_MOBILE,
                    "Referer" to url,
                    "Origin" to mainUrl,
                    "X-Requested-With" to "XMLHttpRequest",
                    "X-Ts" to ts,
                    "X-Nc" to nc,
                    "X-Sg" to sg
                ),
                timeout = 15_000L
            )
            if (apiResp.code !in 200..299) return
            val body = apiResp.text.trim()
            if (body.isEmpty()) return

            val jsonStr = if (body.startsWith("{")) {
                body
            } else {
                decryptGdResponse(body, "$GD_SECRET$ts$nc") ?: return
            }

            val parsed = tryParseJson<GdApiResponse>(jsonStr) ?: return
            val seenFiles = HashSet<String>()
            parsed.sources.orEmpty().forEach { src ->
                val file = src.file?.trim()
                if (file.isNullOrEmpty() || !seenFiles.add(file)) return@forEach
                val label = src.label?.takeIf { it.isNotBlank() } ?: "Default"
                val linkType = if (src.type.equals("hls", ignoreCase = true) || file.contains(".m3u8")) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                }
                callback.invoke(
                    newExtractorLink(name, "$name $label", file, linkType) {
                        this.referer = "$mainUrl/"
                        this.headers = mapOf("User-Agent" to UA_MOBILE)
                        this.quality = getQualityFromName(label)
                    }
                )
            }

            parsed.tracks.orEmpty().forEach { track ->
                val file = track.file?.trim()
                if (!file.isNullOrEmpty()) {
                    subtitleCallback.invoke(newSubtitleFile(track.label ?: "Subtitle", file))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // GDPlayer gagal — lewati
        }
    }

    private fun decryptGdResponse(base64Text: String, password: String): String? {
        return try {
            val raw = Base64.decode(base64Text, Base64.DEFAULT)
            if (raw.size <= 16) return null
            val salt = raw.copyOfRange(0, 16)
            val ct = raw.copyOfRange(16, raw.size)
            val dk = pbkdf2HmacSha256(password.toByteArray(Charsets.UTF_8), salt, 10_000, 48)
            val key = SecretKeySpec(dk.copyOfRange(0, 32), "AES")
            val iv = IvParameterSpec(dk.copyOfRange(32, 48))
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, key, iv)
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun pbkdf2HmacSha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        dkLen: Int
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val hashLen = mac.macLength
        val blocks = (dkLen + hashLen - 1) / hashLen
        val out = ByteArray(blocks * hashLen)
        val intBuf = ByteArray(4)

        for (block in 1..blocks) {
            intBuf[0] = (block ushr 24).toByte()
            intBuf[1] = (block ushr 16).toByte()
            intBuf[2] = (block ushr 8).toByte()
            intBuf[3] = block.toByte()

            mac.reset()
            mac.update(salt)
            mac.update(intBuf)
            var u = mac.doFinal()
            val t = u.copyOf()

            for (iter in 2..iterations) {
                mac.reset()
                u = mac.doFinal(u)
                for (j in t.indices) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            System.arraycopy(t, 0, out, (block - 1) * hashLen, hashLen)
        }
        return out.copyOfRange(0, dkLen)
    }
}
