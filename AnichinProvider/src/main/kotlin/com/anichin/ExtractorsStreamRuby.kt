package com.anichin

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI

open class StreamRuby : ExtractorApi() {
    companion object {
        private val EMBED_ID_REGEX = "embed-([a-zA-Z0-9]+)\\.html".toRegex()
        private val M3U8_FILE_REGEX = Regex("""file:\s*"([^"]*\.m3u8[^"]*)""")

        /** Origin (scheme://host[:port]) dari URL embed — host StreamRuby bisa berganti domain. */
        private fun originOf(url: String, fallback: String): String = runCatching {
            val uri = URI(url)
            val scheme = uri.scheme ?: "https"
            val port = if (uri.port != -1) ":${uri.port}" else ""
            "$scheme://${uri.host}$port"
        }.getOrDefault(fallback)
    }

    override val name = "StreamRuby"
    override val mainUrl = "https://rubyvidhub.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val id = EMBED_ID_REGEX.find(url)?.groupValues?.get(1)
            ?: throw ErrorLoadingException("StreamRuby: id embed tidak ditemukan di $url")
        // POST /dl dikirim ke host dari URL embed itu sendiri (bukan mainUrl
        // yang dikunci): mirror seperti nuvorel.top punya endpoint yang sama
        // di domainnya sendiri.
        val origin = originOf(url, mainUrl)
        val response = app.post(
            "$origin/dl", data = mapOf(
                "op" to "embed",
                "file_code" to id,
                "auto" to "1",
                "referer" to "",
            ), referer = referer, timeout = 15_000L
        )
        val script = if (!getPacked(response.text).isNullOrEmpty()) {
            getAndUnpack(response.text)
        } else {
            response.document.selectFirst("script:containsData(sources:)")?.data()
        }
        var m3u8 = script?.let { M3U8_FILE_REGEX.find(it)?.groupValues?.getOrNull(1) }

        if (m3u8 == null) {
            // Sebagian mirror (mis. nuvorel.top) menyajikan sumber JWPlayer
            // langsung pada halaman embed (GET) tanpa POST /dl.
            val embedText = runCatching {
                app.get(url, headers = mapOf("User-Agent" to USER_AGENT), referer = referer, timeout = 15_000L).text
            }.getOrNull()
            m3u8 = embedText?.let { M3U8_FILE_REGEX.find(it)?.groupValues?.getOrNull(1) }
        }

        val link = m3u8 ?: throw ErrorLoadingException("StreamRuby: m3u8 tidak ditemukan (host $origin)")
        callback.invoke(newExtractorLink(
            source = this.name,
            name = this.name,
            url  = link,
            type = ExtractorLinkType.M3U8,
            {
                quality = Qualities.Unknown.value
                this.referer = "$origin/"
            }
        ))
    }
}

// streamruby.net sudah NXDOMAIN (mati permanen). svilla.com adalah mirror
// hidup dari layanan StreamRuby yang sama (endpoint POST /dl op=embed).
// (Nama class lama "svanila"/"svilla" tertukar terhadap host-nya — diganti
// agar sesuai domain yang benar-benar dilayani.)
class SvillaStreamRuby : StreamRuby() {
    override var name = "svilla"
    override var mainUrl = "https://svilla.com"
}

class StreamrubyCom : StreamRuby() {
    override var name = "streamruby"
    override var mainUrl = "https://streamruby.com"
}

/** Mirror StreamRuby yang teramati di halaman episode Anichin saat audit 2026-12. */
class NuvorelStreamRuby : StreamRuby() {
    override var name = "StreamRuby"
    override var mainUrl = "https://nuvorel.top"
}
