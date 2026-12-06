package com.anichin

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class AnichinProvider : MainAPI() {
    companion object {
        private val NON_DIGIT_REGEX = Regex("\\D")
        private val YEAR_REGEX = Regex("(\\d{4})")

        /**
         * Domain Anichin, urutan prioritas.
         *
         * PERUBAHAN 2026-10-23:
         * anichin.moe (situs utama, dibuka lewat landing page anichin.care)
         * sudah TIDAK lagi memblokir semua UA — sekarang hanya memblokir UA
         * non-browser (termasuk "okhttp/..." default OkHttp CloudStream) dengan
         * HTTP 403. Dengan UA browser, katalog / halaman / iframe / mirror
         * option semuanya ditembal HTTP 200.
         *
         * Konsekuensinya:
         *  - Setiap request ke host Anichin WAJIB menyertakan header UA browser
         *    (lihat SITE_HEADERS; dipakai di fetchDocument & loadAnichinPlayer).
         *  - anichin.moe kembali jadi domain utama; anichin.id tetap disimpan
         *    sebagai mirror fallback (tema animestream yang sama).
         *
         * PERUBAHAN 2026-12 (audit live):
         *  - anichin.id BUKAN lagi mirror katalog: root-nya kini hanya landing
         *    JS pengarah ke anichin.my, dan path katalog (/anime/?status=…)
         *    balas 404. anichin.my sendiri strukturnya berbeda (/series/…,
         *    bukan /anime/…) sehingga tidak bisa jadi fallback drop-in.
         *  - Domain resmi lain yang diumumkan situs (my.id/vip/top/dev/xyz/
         *    club/site) juga di-probe ulang: tidak ada yang menyajikan
         *    katalog tema /anime/ yang sama (404/400/525/200 tanpa kartu).
         *  - Karena itu fallback dibuat jujur: hanya anichin.moe yang
         *    terverifikasi. Bila .moe mati, fetchDocument melempar
         *    ErrorLoadingException yang jelas alih-alih diam-diam berpindah
         *    ke host yang pasti gagal. Tambahkan domain di sini hanya bila
         *    sudah terverifikasi menyajikan struktur /anime/ yang sama.
         */
        private val domains = listOf(
            "https://anichin.moe",
        )

        /**
         * Path katalog per domain — struktur tiap mirror berbeda:
         *  - anichin.moe & anichin.id (theme animestream, sama):
         *    /anime/?status=...&order=update&page=N
         *    (status lowercase juga valid; query page di posisi mana pun tetap jalan)
         *  - jalur /ongoing/page/N/ & /completed/page/N/ dari theme themesia lama
         *    dipertahankan sebagai fallback terakhir (sekarang 301 → path baru,
         *    tapi masih valid bila suatu saat mirror mengganti tema lagi).
         *
         * Urutan query mengikuti persis link menu situs supaya paginasi
         * (?page=N&status=...) di-generate dengan format yang sama.
         */
        private val ONGOING_PATHS = listOf(
            "anime/?status=ongoing&page=%d",
            "anime/?status=Ongoing&type=&order=update&page=%d",
            "ongoing/page/%d/",
        )
        private val COMPLETED_PATHS = listOf(
            "anime/?status=completed&page=%d",
            "anime/?status=Completed&type=&order=update&page=%d",
            "completed/page/%d/",
        )
        private val LATEST_PATHS = listOf(
            "anime/?status=&type=&order=update&page=%d",
            "seri/?page=%d&status=&type=&order=",
        )

        /** Negative-cache domain yang gagal (DNS/403/timeout): skip selama 10 menit */
        private val deadDomains = java.util.concurrent.ConcurrentHashMap<String, Long>()

        /** Cache hasil probe poster (wsrv/Photon) per URL asli — hindari GET berulang untuk URL yang sama */
        private val posterProbeCache = java.util.concurrent.ConcurrentHashMap<String, String>()

        private val MOVIE_WORD_REGEX = Regex("\\bMovie\\b", RegexOption.IGNORE_CASE)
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

        /**
         * Semua domain lama/baru Anichin yang pernah dipakai provider ini.
         * Dipakai HANYA untuk menormalisasi URL navigasi lama ke host aktif
         * dan memproksikan gambar — bukan daftar fallback katalog (lihat
         * [domains]). anichin.my sengaja TIDAK dimasukkan: struktur path-nya
         * berbeda (/series/…), menormalisasi URL-nya ke .moe akan rusak.
         */
        private val KNOWN_HOSTS = listOf(
            "anichin.cafe", "anichin.moe", "anichin.care", "anichin.id",
            "anichin.site", "anichin.club", "anichin.stream",
            "anichin.my.id", "anichin.vip", "anichin.top", "anichin.dev", "anichin.xyz"
        )

        /** UA dan header wajib untuk host Anichin — tanpa UA browser → HTTP 403 */
        private val SITE_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private val SITE_HEADERS = mapOf("User-Agent" to SITE_UA)

        /**
         * Header untuk load gambar langsung dari host Anichin.
         * CATATAN: host Anichin menolak (403) request tanpa UA dan juga menolak
         * UA default OkHttp milik CloudStream. Karena itu gambar dialihkan lewat
         * proxy Jetpack Photon (lihat toProxiedPoster); header ini hanya dipakai
         * sebagai jalur alternatif bila proxy mati.
         */
        private val POSTER_HEADERS = mapOf(
            "Referer" to "https://anichin.moe/",
            "User-Agent" to SITE_UA
        )
    }

    override var mainUrl = domains.first()
    override var name = "Anichin"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.Cartoon,
    )

    // Path diisi per-request lewat mainPageData (lihat getMainPage) karena
    // tiap mirror memakai struktur path berbeda. Nilai di bawah hanya penanda.
    override val mainPage = mainPageOf(
        "LATEST" to "Latest",
        "ONGOING" to "Ongoing",
        "COMPLETED" to "Completed",
    )

    /**
     * Fetch dokumen dengan fallback multi-domain.
     * Jika host gagal (DNS/403/timeout), host akan di-mark dead 10 menit
     * lalu dicoba mirror berikutnya. mainUrl ikut di-update ke mirror yang hidup.
     *
     * Catatan: penggantian host memakai URI agar hanya bagian authority yang
     * berubah — replace() mentah bisa merusak path yang kebetulan memuat
     * string host.
     */
    /** Hasil satu percobaan fetch: dokumen sukses, atau kode HTTP/exception penyebab gagal */
    private data class FetchAttempt(val document: Document?, val httpCode: Int?, val error: Exception?)

    private suspend fun fetchAttempt(url: String, referer: String?): FetchAttempt {
        return try {
            val response = app.get(url, headers = SITE_HEADERS, referer = referer, timeout = 15_000L)
            if (response.isSuccessful) {
                FetchAttempt(response.document, response.code, null)
            } else {
                // Halaman error HTTP (mis. 403 Cloudflare) TIDAK dianggap dokumen sukses.
                FetchAttempt(null, response.code, null)
            }
        } catch (e: Exception) {
            FetchAttempt(null, null, e)
        }
    }

    /**
     * Host hanya boleh ditandai dead untuk kegagalan yang menunjukkan host
     * memang tidak bisa dipakai (exception jaringan/DNS/timeout, 403, 429,
     * 5xx). 404 untuk satu path tidak boleh meracuni host selama 10 menit —
     * path/next-path yang valid bisa jadi masih bisa dari host yang sama.
     */
    private fun shouldMarkDead(code: Int?, error: Exception?): Boolean {
        if (error != null) return true
        if (code == null) return false
        return code == 403 || code == 429 || code >= 500
    }

    private suspend fun fetchDocument(url: String, referer: String? = null): Document {
        val host = hostOf(url)
        var lastCode: Int? = null
        var lastError: Exception? = null
        if (!isDead(host)) {
            val attempt = fetchAttempt(url, referer)
            if (attempt.document != null) return attempt.document
            lastCode = attempt.httpCode
            lastError = attempt.error
            if (shouldMarkDead(attempt.httpCode, attempt.error)) markDead(host)
        }
        for (domain in domains) {
            val mirrorHost = hostOf(domain) ?: continue
            if (mirrorHost == host || isDead(mirrorHost)) continue
            val mirrorUrl = replaceHost(url, mirrorHost) ?: continue
            val attempt = fetchAttempt(mirrorUrl, referer)
            if (attempt.document != null) {
                mainUrl = domain
                return attempt.document
            }
            lastCode = attempt.httpCode
            lastError = attempt.error
            if (shouldMarkDead(attempt.httpCode, attempt.error)) markDead(mirrorHost)
        }
        val reason = lastCode?.let { "HTTP $it" } ?: lastError?.message ?: "tidak diketahui"
        throw ErrorLoadingException("Semua domain Anichin tidak dapat diakses ($reason)")
    }

    /** Ganti hanya host pada URL, biarkan path/query utuh */
    private fun replaceHost(url: String, newHost: String): String? = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme ?: "https"
        URI(scheme, uri.userInfo, newHost, uri.port, uri.path, uri.query, uri.fragment).toString()
    }.getOrNull()

    /**
     * Normalisasi URL lama ke domain aktif — HANYA untuk keperluan navigasi
     * halaman (load/loadLinks), bukan untuk gambar (lihat toProxiedPoster).
     *
         * PENTING: hanya host yang ada di [KNOWN_HOSTS] yang diganti, dan hanya
         * bila target domain memang aktif. URL mirror lama dipetakan ke mainUrl
         * (anichin.moe) supaya halaman yang sama tetap terbuka di host aktif.
         */
    private fun normalizeUrl(url: String): String {
        val host = hostOf(url) ?: return url
        if (host in KNOWN_HOSTS && !url.startsWith(mainUrl)) {
            val newHost = hostOf(mainUrl) ?: return url
            return replaceHost(url, newHost) ?: url
        }
        return url
    }

    private fun Element.getImageAttr(): String? {
        // Ambil src mentah (bisa relatif) — prioritas data-src > src.
        // Atribut "abs:" tidak bisa diandalkan karena base URI dokumen tidak
        // selalu di-set CloudStream saat parsing, jadi di-resolve manual.
        val raw = when {
            hasAttr("data-src") -> attr("data-src")
            hasAttr("data-lazy-src") -> attr("data-lazy-src")
            hasAttr("srcset") -> attr("srcset").substringBefore(" ").trim()
            else -> attr("src")
        }
        return absolutize(raw)
    }

    /** Resolve URL gambar relatif (mis. "/wp-content/...") menjadi absolut */
    private fun absolutize(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.startsWith("data:")) return null
        return when {
            value.startsWith("http://") || value.startsWith("https://") -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith("/") -> "$mainUrl$value"
            else -> "$mainUrl/$value"
        }
    }

    /**
     * Alihkan URL gambar Anichin lewat proxy gambar publik.
     *
     * Kenapa WAJIB pakai proxy:
     *  - host Anichin MEMBLOKIR UA default OkHttp milik CloudStream (403),
     *    dan CloudStream tidak punya API untuk memaksa header pada image loader.
     *
     * PERUBAHAN 2026-10-23 (poster tidak muncul di halaman detail):
     *  - i0.wp.com (Photon) bertele-tele untuk gambar anichin.moe: sering balas
     *    400 "parameters not valid" walau gambarnya hidup (cold-cache / origin
     *      block yang tidak konsisten). Poster catalog yang pakai photon polos
     *    jadi kerap tidak muncul 1 dari 2 kali.
     *  - Jadi proxy UTAMA sekarang wsrv.nl (images.weserv.nl) — stabil 200
     *    untuk semua gambar yang dites. Photon tinggal cadangan.
     *
     * PENTING: host gambar TIDAK boleh dinormalisasi ke mainUrl. Setiap mirror
     * menyimpan file di host-nya masing-masing — memaksa path anichin.id ke
     * anichin.moe menghasilkan 301/400 (sudah diverifikasi). Jadi pakai host
     * asli dari URL gambar apa adanya.
     *
     * Hanya gambar dari host Anichin yang diproksikan; host lain (mis. TMDB)
     * dibiarkan apa adanya.
     */
    private fun toProxiedPoster(url: String?): String? {
        val value = url?.takeIf { it.isNotBlank() } ?: return null
        val host = hostOf(value) ?: return value
        if (host !in KNOWN_HOSTS) return value
        // Pakai host asli gambar (jangan normalizeUrl) agar path tetap valid.
        return "https://wsrv.nl/?url=${URLEncoder.encode(value, "UTF-8")}"
    }

    /**
     * Varian cadangan: proxy Jetpack Photon (i0.wp.com).
     * Dipakai bila wsrv.nl sedang bermasalah.
     * Format: https://i0.wp.com/<host>/<path>
     */
    private fun toPhotonPoster(url: String?): String? {
        val value = url?.takeIf { it.isNotBlank() } ?: return null
        val host = hostOf(value) ?: return value
        if (host !in KNOWN_HOSTS) return value
        val withoutScheme = value.removePrefix("https://").removePrefix("http://")
        return "https://i0.wp.com/$withoutScheme"
    }

    /**
     * Pilih URL poster final: wsrv.nl dulu, Photon bila wsrv sedang bermasalah.
     *
     * Kedua proxy bisa lambat/404 sesaat, jadi masing-masing di-probe HEAD/GET
     * ringan (timeout pendek) sebelum dipakai. Bila keduanya gagal, tetap
     * kembalikan wsrv supaya ada kesempatan dirender (fallback terakhir).
     */
    private suspend fun resolvePoster(originalUrl: String?): String? {
        val original = originalUrl?.takeIf { it.isNotBlank() } ?: return null
        val host = hostOf(original) ?: return original
        if (host !in KNOWN_HOSTS) return original

        // Cache per URL asli: load() memanggil resolvePoster untuk poster dan
        // background yang sering URL-nya sama — jangan probe dua kali.
        posterProbeCache[original]?.let { return it }

        val wsrv = toProxiedPoster(original) ?: return original
        val photon = toPhotonPoster(original)

        val wsrvOk = runCatching {
            app.get(wsrv, timeout = 6_000L).isSuccessful
        }.getOrDefault(false)
        if (wsrvOk) {
            posterProbeCache[original] = wsrv
            return wsrv
        }

        val photonOk = photon != null && runCatching {
            app.get(photon, timeout = 6_000L).isSuccessful
        }.getOrDefault(false)
        val result = photon?.takeIf { photonOk } ?: wsrv
        posterProbeCache[original] = result
        return result
    }

    private fun getStatus(status: String?): ShowStatus? {
        return when {
            status?.contains("ongoing", true) == true -> ShowStatus.Ongoing
            status?.contains("completed", true) == true -> ShowStatus.Completed
            else -> null
        }
    }

    private fun getType(type: String?): TvType {
        return when {
            type?.contains("movie", true) == true -> TvType.AnimeMovie
            else -> TvType.Anime
        }
    }

    private fun Element.toSearchResult(): AnimeSearchResponse? {
        val anchor = selectFirst(".bsx > a, h2.entry-title a, .tt a") ?: return null
        val href = anchor.attr("href").ifBlank { anchor.attr("abs:href") }
        val title = anchor.attr("title").ifBlank {
            selectFirst("h2[itemprop=headline], .tt h2, .tt")?.text()?.trim().orEmpty()
        }
        if (title.isBlank() || href.isBlank()) return null

        val poster = toProxiedPoster(selectFirst("img")?.getImageAttr())
        val episode = selectFirst(".epx")?.text()?.replace(NON_DIGIT_REGEX, "")?.toIntOrNull()
        // .typez di katalog selalu "Donghua" (termasuk kartu film), jadi film
        // juga dikenali dari kata "Movie" pada judul kartu.
        val type = getType(selectFirst(".typez")?.text()).let {
            if (it == TvType.Anime && MOVIE_WORD_REGEX.containsMatchIn(title)) TvType.AnimeMovie else it
        }

        return newAnimeSearchResponse(title, fixUrl(href), type) {
            posterUrl = poster
            // Proxy Photon tidak butuh header; header tetap dipasang untuk
            // jaga-jaga bila suatu saat proxy dinonaktifkan.
            posterHeaders = POSTER_HEADERS
            addSub(episode)
        }
    }

    /**
     * Ambil daftar katalog. Kita coba semua varian path yang cocok untuk
     * section ini sampai salah satu menghasilkan artikel (varian /anime/…
     * adalah yang hidup di anichin.moe saat ini; varian /ongoing|completed/…
     * dan /seri/… dipertahankan sebagai fallback tema lama). Domain aktif
     * (mainUrl) dipakai lebih dulu.
     */
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val candidates = when (request.data) {
            "ONGOING" -> ONGOING_PATHS
            "COMPLETED" -> COMPLETED_PATHS
            else -> LATEST_PATHS
        }

        var lastError: Exception? = null
        var fetchedAnyDocument = false
        for (pathTemplate in candidates) {
            val path = pathTemplate.replace("%d", page.toString())
            val document = try {
                fetchDocument("$mainUrl/$path")
            } catch (e: Exception) {
                lastError = e
                continue
            }
            fetchedAnyDocument = true
            val results = document.select(".listupd article").mapNotNull { it.toSearchResult() }
            if (results.isNotEmpty()) {
                // Deteksi halaman berikutnya dari blok .hpage (theme animestream).
                // Link next selalu berformat "?page=<N+1>..." — kalau tidak ada
                // berarti ini halaman terakhir (mis. Completed yang cuma 1 halaman).
                val nextPage = page + 1
                val hasNext = document.select(".hpage a[href], .pagination a[href]")
                    .any { it.attr("href").contains("page=$nextPage") }
                return newHomePageResponse(
                    HomePageList(request.name, results),
                    hasNext = hasNext
                )
            }
        }
        // Semua path kandidat gagal di-fetch (domain mati/403/timeout): jangan
        // pura-pura section kosong — lempar error aslinya. Halaman yang
        // berhasil diunduh tetapi memang kosong (page di luar rentang) tetap
        // dikembalikan sebagai list kosong.
        if (!fetchedAnyDocument) {
            val error = lastError
            if (error is ErrorLoadingException) throw error
            throw ErrorLoadingException(error?.message ?: "Katalog Anichin tidak dapat dimuat")
        }
        return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        // Sengaja TIDAK menelan exception menjadi emptyList: bedakan "tidak
        // ada hasil" dari "semua domain mati" (ErrorLoadingException dari
        // fetchDocument dibiarkan naik ke UI CloudStream).
        val document = fetchDocument("$mainUrl/?s=${URLEncoder.encode(query, "UTF-8")}")
        return document.select(".listupd article").mapNotNull { it.toSearchResult() }
    }

    override suspend fun load(url: String): LoadResponse {
        val safeUrl = normalizeUrl(url)
        val document = fetchDocument(safeUrl)
        val title = document.selectFirst(".entry-title, h1.entry-title, .post-title h1, [itemprop*=name] h1")?.text()?.trim()
            ?: throw ErrorLoadingException("Title not found")
        val poster = resolvePoster(
            document.selectFirst(".thumb img, .bigcontent .thumb img")?.getImageAttr()
                // og:image kini relatif ("/wp-content/…") — fallback ini juga wajib di-absolutize.
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.let { absolutize(it) }
        )
        // Banner/background halaman detail: pakai poster yang sama bila tidak ada
        // gambar khusus (theme animestream tidak menyediakan fanart terpisah).
        // PERUBAHAN 2026-10-23: og:image anichin.moe sekarang path RELATIVE
        // ("/wp-content/...") — wajib di-absolutize, kalau tidak poster/banner
        // halaman detail tidak akan muncul.
        val backgroundPoster = resolvePoster(
            document.selectFirst("meta[property=og:image]")?.attr("content")?.let { absolutize(it) }
        ) ?: poster
        val description = document.selectFirst(".entry-content[itemprop=description]")?.text()?.trim()
            ?: document.selectFirst(".desc")?.text()?.trim()
        val tags = document.select(".genxed a").map { it.text() }
        val status = getStatus(document.select(".spe span").firstOrNull { it.text().contains("Status:", true) }?.text())
        // Label tahun di .spe kini Bahasa Indonesia ("Tanggal rilis: Apr 23, 2021");
        // "Released:" dipertahankan sebagai fallback tema lama.
        val year = YEAR_REGEX.find(
            document.select(".spe span").firstOrNull {
                it.text().contains("Tanggal rilis:", true) || it.text().contains("Released:", true)
            }?.text().orEmpty()
        )?.groupValues?.getOrNull(1)?.toIntOrNull()

        // Episode list: support theme themesia (.eplister) + fallback lain.
        // Penting: ambil href absolut via fixUrl agar tidak bergantung attr abs: (jsoup abs
        // hanya valid bila base URI diketahui; di sini kita normalisasi manual).
        val episodes = document.select(".eplister ul li a, .episode-list a, [id*=episode] li a").mapNotNull { element ->
            val rawHref = element.attr("href").ifBlank { element.attr("abs:href") }
            if (rawHref.isBlank()) return@mapNotNull null
            val numText = element.selectFirst(".epl-num")?.text()?.trim().orEmpty()
            // Entri pengumuman jadwal (mis. .epl-num "HIATUS") bukan episode — lewati.
            // Entri "MOVIE" legit dan TIDAK boleh terfilter.
            if (numText.contains("HIATUS", true)) return@mapNotNull null
            val number = numText.replace(NON_DIGIT_REGEX, "").toIntOrNull()
                ?: if (numText.contains("MOVIE", true)) 1 else null
            val name = element.selectFirst(".epl-title")?.text()?.trim()
            newEpisode(fixUrl(rawHref)) {
                this.episode = number
                this.name = name
                this.posterUrl = poster
            }
        }.reversed()

        // Heading rekomendasi kini Bahasa Indonesia ("Rekomendasi Series");
        // versi Inggris dipertahankan untuk tema lama.
        val recommendations = document.select(
            ".bixbox:has(h3:contains(Rekomendasi Series)) .listupd article, " +
                ".bixbox:has(h3:contains(Recommended Series)) .listupd article"
        ).mapNotNull { it.toSearchResult() }

        // Film di situs bertipe "Donghua" pada .spe, pembedanya entri episode
        // "MOVIE" / Tipe: Movie — jangan selalu TvType.Anime.
        val isMovie = document.select(".eplister .epl-num").any { it.text().contains("MOVIE", true) } ||
            document.select(".spe span").any {
                it.text().contains("Tipe:", true) && it.text().contains("movie", true)
            }

        return newAnimeLoadResponse(title, safeUrl, if (isMovie) TvType.AnimeMovie else TvType.Anime) {
            posterUrl = poster
            posterHeaders = POSTER_HEADERS
            backgroundPosterUrl = backgroundPoster
            plot = description
            this.tags = tags
            this.year = year
            showStatus = status
            this.recommendations = recommendations
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val safeData = normalizeUrl(data)
            val document = fetchDocument(safeData)
            val links = linkedSetOf<String>()

            // 1) Iframe utama (#embed_holder / .player-embed) — ambil src apa adanya
            document.select("#embed_holder iframe[src], .player-embed iframe[src], [id*=player] iframe[src]")
                .mapTo(links) { it.attr("src").ifBlank { it.attr("abs:src") } }

            // 2) Server mirror: base64-encoded HTML berisi iframe
            document.select("select.mirror option[value], .mobius option[value]").amap { option ->
                val decoded = decodeServerHash(option.attr("value")) ?: return@amap
                Jsoup.parse(decoded).select("iframe[src]").mapTo(links) { it.attr("src") }
            }

            // Host yang diketahui tidak bisa diputar extractor mana pun di
            // CloudStream (mega.nz — preseden Sama di provider lain repo ini)
            // dilewati secara eksplisit, bukan dicoba lalu gagal diam-diam.
            val skippedHosts = Collections.synchronizedSet(linkedSetOf<String>())
            val playableLinks = links.filter { link ->
                val host = hostOf(fixUrl(link)) ?: link
                if (host.contains("mega.nz")) {
                    skippedHosts.add("mega.nz (tidak ada extractor)")
                    false
                } else {
                    true
                }
            }

            if (playableLinks.isEmpty()) {
                throw ErrorLoadingException(
                    if (skippedHosts.isNotEmpty()) {
                        "Tidak ada server video yang dapat diputar (dilewati: ${skippedHosts.joinToString(", ")})"
                    } else {
                        "Tidak ada server video di halaman ini"
                    }
                )
            }

            // Keberhasilan diukur dari jumlah link yang BENAR-BENAR ter-emit,
            // bukan dari tidak-adanya exception: loadExtractor/extractor yang
            // gagal sering hanya return diam-diam tanpa callback sama sekali.
            val emitted = AtomicInteger(0)
            val failures = Collections.synchronizedSet(linkedSetOf<String>())
            playableLinks.filter { it.isNotBlank() }.amap { link ->
                val fixedLink = fixUrl(link)
                val hostLabel = hostOf(fixedLink) ?: fixedLink
                val localEmitted = AtomicInteger(0)
                val localCallback: (ExtractorLink) -> Unit = { extractorLink ->
                    localEmitted.incrementAndGet()
                    emitted.incrementAndGet()
                    callback(extractorLink)
                }
                try {
                    when {
                        // Player lama (mati) tetap didukung bila muncul kembali
                        fixedLink.contains("anichin.stream") -> {
                            loadAnichinStream(fixedLink, localCallback)
                        }
                        // Player lama: anichin-player.web.id membungkus Dailymotion
                        fixedLink.contains("anichin-player.web.id") -> {
                            loadAnichinPlayer(fixedLink, localCallback, subtitleCallback)
                        }
                        else -> {
                            // Nilai balik loadExtractor sengaja diabaikan — penghitung
                            // callback di atas adalah sumber kebenaran keberhasilan.
                            loadExtractor(fixedLink, safeData, subtitleCallback, localCallback)
                        }
                    }
                    if (localEmitted.get() == 0) {
                        failures.add("$hostLabel: tidak ada link yang terekstrak")
                    }
                } catch (e: Exception) {
                    failures.add("$hostLabel: ${e.message ?: e.javaClass.simpleName}")
                }
            }

            if (emitted.get() == 0) {
                throw ErrorLoadingException(
                    "Tidak ada link streaming yang berhasil diekstrak. Kegagalan: ${failures.joinToString("; ")}"
                )
            }
            true
        } catch (e: ErrorLoadingException) {
            throw e
        } catch (e: Exception) {
            throw ErrorLoadingException(e.message ?: "Gagal memuat video")
        }
    }

    // Player anichin.stream (lama) memakai JWPlayer dengan sumber HLS di path /hls/<id>.m3u8
    // yang nilainya sama dengan parameter ?id= pada iframe embed.
    private suspend fun loadAnichinStream(url: String, callback: (ExtractorLink) -> Unit): Boolean {
        val streamId = URI(url).rawQuery
            ?.split("&")
            ?.firstOrNull { it.startsWith("id=") }
            ?.substring(3)
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?.takeIf { it.isNotBlank() }
            ?: return false

        callback.invoke(
            newExtractorLink("Anichin", "Anichin", "https://anichin.stream/hls/$streamId.m3u8", ExtractorLinkType.M3U8) {
                this.referer = "https://anichin.stream/"
            }
        )
        return true
    }

    /**
     * Player Anichin yang dibungkus halaman perantara
     * (anichin-player.web.id/index.php?video=<id>) — dipakai anichin.moe.
     *
     * Strategi:
     *  1. Fetch halaman perantara (butuh Referer host Anichin, jika tidak → 403)
     *  2. Ambil src iframe (biasanya geo.dailymotion.com / ok.ru)
     *  3. Serahkan ke loadExtractor
     *  4. Fallback: rakit URL Dailymotion dari parameter ?video=
     *
     * Catatan: anichin.id TIDAK memakai perantara ini — iframe-nya sudah
     * langsung geo.dailymotion.com sehingga ditangani loadExtractor di
     * loadLinks tanpa melewati fungsi ini.
     */
    private suspend fun loadAnichinPlayer(
        url: String,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Boolean {
        val videoId = URI(url).rawQuery
            ?.split("&")
            ?.firstOrNull { it.startsWith("video=") }
            ?.substringAfter("=")
            ?.takeIf { it.isNotBlank() }

        val doc = runCatching {
            app.get(url, headers = SITE_HEADERS, referer = "$mainUrl/", timeout = 15_000L).document
        }.getOrNull()

        // Diukur dari callback nyata: loadExtractor yang gagal tidak selalu
        // melempar exception, jadi "tidak melempar" bukan bukti berhasil —
        // dan fallback Dailymotion di bawah hanya tercapai bila iframe gagal.
        val emitted = AtomicInteger(0)
        val countingCallback: (ExtractorLink) -> Unit = {
            emitted.incrementAndGet()
            callback(it)
        }

        val iframeSrc = doc?.selectFirst("iframe[src]")?.attr("src")
        if (!iframeSrc.isNullOrBlank()) {
            runCatching {
                loadExtractor(fixUrl(iframeSrc), "$mainUrl/", subtitleCallback, countingCallback)
            }
            if (emitted.get() > 0) return true
        }

        // Fallback: rakit URL Dailymotion langsung dari parameter ?video=
        if (videoId == null) return emitted.get() > 0
        runCatching {
            loadExtractor(
                "https://geo.dailymotion.com/player.html?video=$videoId",
                "$mainUrl/",
                subtitleCallback,
                countingCallback
            )
        }
        return emitted.get() > 0
    }

    private fun decodeServerHash(hash: String): String? {
        return try {
            String(Base64.decode(hash.trim(), Base64.DEFAULT))
        } catch (_: Throwable) {
            null
        }
    }
}
