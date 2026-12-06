package com.phisher98

import com.phisher98.TorraStream.Companion.AnimetoshoAPI
import com.phisher98.TorraStream.Companion.SubtitlesAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import java.util.Locale

private object RegexPatterns {
    val QUALITY_2160_1080_720 = "(2160p|1080p|720p)".toRegex(RegexOption.IGNORE_CASE)
    val QUALITY_FULL = "(2160p|1080p|720p|WEBRip|WEB-DL|x265|x264|10bit|HEVC|H264)".toRegex(RegexOption.IGNORE_CASE)
    val SEEDER = "👤\\s*(\\d+)".toRegex()
    val PROVIDER = "⚙️\\s*([^\\n]+)".toRegex()
    val PROVIDER_ESCAPE = "⚙️\\s*([^\\\\]+)".toRegex()
    val SIZE = Regex("""(\d+(?:[.,]\d+)?)\s*(GB|MB)""", RegexOption.IGNORE_CASE)
    val SEEDERS_NUM = Regex("""(\d+)$""")
    val CACHE_BRACKET = Regex("""\[(.*?)]""")
    val CACHE_PAREN = Regex("""\((.*?)\)""")
    val TAGS_BRACKET = "\\[(.*?)]".toRegex()
    val SPACE_PLUS = "\\s+".toRegex()
    val RESOLUTION = Regex("""\d{3,4}p""")
    val AUDIO_ICON = Regex("""🔊\s*(.*)""")
    val FILE_SIZE = Regex("Size:\\s*([^|\\n]+)")
    val SEEDERS = Regex("Seeders:\\s*(\\d+)")
    val QUALITY_REGEX = Regex("""\b(4K|2160p|1080p|720p|WEB[-\s]?DL|BluRay|HDRip|DVDRip)\b""", RegexOption.IGNORE_CASE)
}

suspend fun invokeTorrentio(
    mainUrl: String,
    id: String? = null,
    season: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
    filtered: (ExtractorLink) -> Unit
) {
    if (id.isNullOrBlank()) return
    val torrentioAPI: String = mainUrl
    val url = if (season == null) {
        "$torrentioAPI/stream/movie/$id.json"
    } else {
        "$torrentioAPI/stream/series/$id:$season:$episode.json"
    }
    val headers = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
        "User-Agent" to "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
    )
    val res = runCatching {
        app.get(url, headers = headers, timeout = 15_000L).text.let { tryParseJson<TorrentioResponse>(it) }
    }.getOrNull() ?: return
    res.streams.forEach { stream ->
        val hash = stream.infoHash?.takeIf { it.isNotBlank() } ?: return@forEach
        val formattedTitleName = stream.title
            ?.let { title ->
                val qualityTermsRegex = RegexPatterns.QUALITY_FULL
                val tagsList = qualityTermsRegex.findAll(title).map { it.value.uppercase() }.toList()
                val tags = tagsList.distinct().joinToString(" | ")
                val size = RegexPatterns.SIZE.find(title)
                    ?.let { m -> "📦 ${m.groupValues[1].replace(',', '.')} ${m.groupValues[2].uppercase()}" }
                val seeder = RegexPatterns.SEEDER.find(title)?.groupValues?.get(1) ?: "0"
                val provider = RegexPatterns.PROVIDER.find(title)?.groupValues?.get(1)?.trim() ?: "Unknown"

                listOfNotNull(
                    "Torrentio",
                    tags.takeIf { it.isNotBlank() },
                    size,
                    "Seeder: $seeder",
                    "Provider: $provider"
                ).joinToString(" | ")
            }

        val qualityMatch = RegexPatterns.QUALITY_2160_1080_720
            .find(stream.title ?: "")
            ?.value
            ?.lowercase()

        val magnet = generateMagnetLink(hash, stream.title ?: stream.name)

        filtered.invoke(
            newExtractorLink(
                "Torrentio",
                formattedTitleName ?: stream.name ?: "",
                url = magnet,
                INFER_TYPE
            ) {
                this.referer = ""
                this.quality = getQualityFromName(qualityMatch)
            }
        )
    }
}


suspend fun invokeTorrentioDebian(
    mainUrl: String,
    id: String? = null,
    season: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
    filtered: (ExtractorLink) -> Unit
) {
    if (id.isNullOrBlank()) return
    val url = if (season == null) {
        "$mainUrl/stream/movie/$id.json"
    } else {
        "$mainUrl/stream/series/$id:$season:$episode.json"
    }
    val res = runCatching {
        app.get(url, timeout = 15_000L).text.let { tryParseJson<DebianRoot>(it) }
    }.getOrNull() ?: return
    res.streams.forEach { stream ->
        // Lewati pseudo-stream error Torrentio (mis. "Torrentio\nPutio error"
        // dengan mp4 failed_access sebagai url) agar tidak muncul sebagai sumber
        if (stream.url.isBlank() || stream.name.contains("error", true) ||
            stream.url.contains("/videos/failed", true)
        ) return@forEach
        val fileUrl = stream.url

        val size = RegexPatterns.SIZE
            .find(stream.title)
            ?.let { m -> "${m.groupValues[1].replace(',', '.')} ${m.groupValues[2].uppercase()}" }

        val seedersNum = RegexPatterns.SEEDERS_NUM.find(stream.title)?.groupValues?.get(1)

        val name = stream.behaviorHints.filename ?: stream.title.substringBefore("\n")
        val cache = RegexPatterns.CACHE_BRACKET.find(stream.name)?.groupValues?.get(1)
        val formattedName = name
            .substringBeforeLast('.')
            .replace('.', ' ')
            .trim()

        val parts = listOfNotNull(
            size?.let { "📦 $it" },
            seedersNum?.let { "🌱 $it" }
        )

        val suffix = if (parts.isNotEmpty()) " | ${parts.joinToString(" | ")}" else ""

        val finalTitle = "Torrentio+ | [$cache] | $formattedName$suffix"

        filtered.invoke(
            newExtractorLink(
                "Torrentio+ [$cache]",
                finalTitle,
                url = fileUrl,
                INFER_TYPE
            ) {
                this.referer = ""
                this.quality = getIndexQuality(stream.name)
            }
        )
    }
}


suspend fun invokeTorrentioAnimeDebian(
    mainUrl: String,
    type: TvType,
    id: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
    filtered: (ExtractorLink) -> Unit
) {
    if (id == null || id <= 0) return
    val url = if (type == TvType.Movie) {
        "$mainUrl/stream/movie/kitsu:$id.json"
    } else {
        "$mainUrl/stream/series/kitsu:$id:$episode.json"
    }
    val res = runCatching {
        app.get(url, timeout = 15_000L).text.let { tryParseJson<DebianRoot>(it) }
    }.getOrNull() ?: return
    res.streams.forEach { stream ->
        if (stream.url.isBlank() || stream.name.contains("error", true) ||
            stream.url.contains("/videos/failed", true)
        ) return@forEach
        val fileUrl = stream.url

        val size = RegexPatterns.SIZE
            .find(stream.title)
            ?.let { m -> "${m.groupValues[1].replace(',', '.')} ${m.groupValues[2].uppercase()}" }

        val seedersNum = RegexPatterns.SEEDERS_NUM.find(stream.title)?.groupValues?.get(1)

        val name = stream.behaviorHints.filename ?: stream.title.substringBefore("\n")
        val cache = RegexPatterns.CACHE_BRACKET.find(stream.name)?.groupValues?.get(1)
        val formattedName = name
            .substringBeforeLast('.')
            .replace('.', ' ')
            .trim()

        val parts = listOfNotNull(
            size?.let { "📦 $it" },
            seedersNum?.let { "🌱 $it" }
        )

        val suffix = if (parts.isNotEmpty()) " | ${parts.joinToString(" | ")}" else ""

        val finalTitle = "Torrentio+ Anime | [$cache] | $formattedName$suffix"

        filtered.invoke(
            newExtractorLink(
                "Torrentio+ [$cache]",
                finalTitle,
                url = fileUrl,
                INFER_TYPE
            ) {
                this.referer = ""
                this.quality = getIndexQuality(stream.name)
            }
        )
    }
}


suspend fun invokeTorrentioAnimeType(
    mainUrl: String,
    type: TvType,
    id: Int? = null,
    episode: Int? = null,
    filtered: (ExtractorLink) -> Unit
) {
    if (id == null || id <= 0) return
    val url = if (type == TvType.Movie) {
        "$mainUrl/stream/movie/kitsu:$id.json"
    } else {
        "$mainUrl/stream/series/kitsu:$id:$episode.json"
    }
    val headers = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
        "User-Agent" to "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
    )
    val res = runCatching {
        app.get(url, headers = headers, timeout = 15_000L).text.let { tryParseJson<TorrentioResponse>(it) }
    }.getOrNull() ?: return
    res.streams.forEach { stream ->
        val hash = stream.infoHash?.takeIf { it.isNotBlank() } ?: return@forEach
        val formattedTitleName = stream.title
            ?.let { title ->
                val qualityTermsRegex = RegexPatterns.QUALITY_FULL
                val tagsList = qualityTermsRegex.findAll(title).map { it.value.uppercase() }.toList()
                val tags = tagsList.distinct().joinToString(" | ")
                val size = RegexPatterns.SIZE.find(title)
                    ?.let { m -> "📦 ${m.groupValues[1].replace(',', '.')} ${m.groupValues[2].uppercase()}" }
                val seeder = RegexPatterns.SEEDER.find(title)?.groupValues?.get(1) ?: "0"
                val provider = RegexPatterns.PROVIDER.find(title)?.groupValues?.get(1)?.trim() ?: "Unknown"

                listOfNotNull(
                    "Torrentio",
                    tags.takeIf { it.isNotBlank() },
                    size,
                    "Seeder: $seeder",
                    "Provider: $provider"
                ).joinToString(" | ")
            }

        val qualityMatch = RegexPatterns.QUALITY_2160_1080_720
            .find(stream.title ?: "")
            ?.value
            ?.lowercase()

        val magnet = generateMagnetLink(hash, stream.title ?: stream.name)
        filtered.invoke(
            newExtractorLink(
                "Torrentio",
                formattedTitleName ?: stream.name ?: "",
                url = magnet,
                INFER_TYPE
            ) {
                this.referer = ""
                this.quality = getQualityFromName(qualityMatch)
            }
        )

    }
}

suspend fun invokeSubtitleAPI(
    id: String? = null,
    season: Int? = null,
    episode: Int? = null,
    subtitleCallback: (SubtitleFile) -> Unit,
) {
    if (id.isNullOrBlank()) return
    val url = if (season == null) {
        "$SubtitlesAPI/subtitles/movie/$id.json"
    } else {
        "$SubtitlesAPI/subtitles/series/$id:$season:$episode.json"
    }
    val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
    )
    val res = runCatching {
        app.get(url, headers = headers, timeout = 10_000L).text.let { tryParseJson<SubtitlesAPI>(it) }
    }.getOrNull() ?: return
    res.subtitles?.amap { it ->
        val suburl = it.url?.takeIf { u -> u.isNotBlank() } ?: return@amap
        val lan = getLanguage(it.lang) ?: "Unknown"
        subtitleCallback.invoke(
            newSubtitleFile(
                lan.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase(Locale.getDefault()) else c.toString() },
                suburl
            )
        )
    }
}

suspend fun invokeAnimetosho(
    id: Int? = null,
    filtered: (ExtractorLink) -> Unit
) {
    if (id == null || id <= 0) return
    val url = "$AnimetoshoAPI/json?eid=$id"
    val parsedList = runCatching {
        app.get(url, timeout = 10_000L).text.let { tryParseJson<Array<AnimetoshoItem>>(it) }?.toList()
    }.getOrNull() ?: emptyList()
    parsedList.sortedByDescending { it.seeders ?: 0L }.forEach { item ->
        val magnet = item.magnetUri?.takeIf { it.isNotBlank() } ?: return@forEach
        val torrentName = item.torrentName ?: item.title ?: "Animetosho"
        val tags = RegexPatterns.TAGS_BRACKET.findAll(torrentName)
            .map { match -> "[${match.groupValues[1]}]" }
            .joinToString(" | ")
        val sizeStr = item.totalSize?.takeIf { it > 0L }?.let { bytes ->
            val gb = bytes / (1024.0 * 1024.0 * 1024.0)
            if (gb >= 1.0) "📦 %.2f GB".format(Locale.US, gb)
            else "📦 %.0f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
        }
        val seeder = item.seeders ?: 0L
        val formattedTitleName = listOfNotNull(
            "Animetosho",
            tags.takeIf { it.isNotBlank() },
            sizeStr,
            "Seeder: $seeder"
        ).joinToString(" | ")

        filtered.invoke(
            newExtractorLink(
                "Animetosho",
                formattedTitleName,
                url = magnet,
                INFER_TYPE
            ) {
                this.referer = ""
                this.quality = getIndexQuality(torrentName)
            }
        )
    }
}

suspend fun invokeTorrentioAnime(
    mainUrl: String,
    id: Int? = null,
    season: Int? = null,
    episode: Int? = null,
    filtered: (ExtractorLink) -> Unit
) {
    if (id == null || id <= 0) return
    val torrentioAPI: String = mainUrl
    val url = if (season == null) {
        "$torrentioAPI/stream/movie/kitsu:$id.json"
    } else {
        "$torrentioAPI/stream/series/kitsu:$id:$episode.json"
    }
    val headers = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
        "User-Agent" to "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
    )
    val res = runCatching {
        app.get(url, headers = headers, timeout = 15_000L).text.let { tryParseJson<TorrentioResponse>(it) }
    }.getOrNull() ?: return
    res.streams.forEach { stream ->
        val hash = stream.infoHash?.takeIf { it.isNotBlank() } ?: return@forEach
        val magnet = generateMagnetLink(hash, stream.title ?: stream.name)
        val formattedTitleName = stream.title
            ?.let { title ->
                val tags = RegexPatterns.TAGS_BRACKET.findAll(title)
                    .map { match -> "[${match.groupValues[1]}]" }
                    .joinToString(" | ")
                val size = RegexPatterns.SIZE.find(title)
                    ?.let { m -> "📦 ${m.groupValues[1].replace(',', '.')} ${m.groupValues[2].uppercase()}" }
                val seeder = RegexPatterns.SEEDER.find(title)?.groupValues?.get(1) ?: "0"
                val provider = RegexPatterns.PROVIDER.find(title)?.groupValues?.get(1)?.trim() ?: "Unknown"
                listOfNotNull(
                    "Torrentio",
                    tags.takeIf { it.isNotBlank() },
                    size,
                    "Seeder: $seeder",
                    "Provider: $provider"
                ).joinToString(" | ")
            }

        filtered.invoke(
            newExtractorLink(
                "Torrentio ",
                formattedTitleName ?: "Torrentio",
                url = magnet,
                INFER_TYPE
            ) {
                this.referer = ""
                this.quality = getIndexQuality(stream.name)
            }
        )
    }
}

suspend fun invokeAIOStreamsDebian(
    mainUrl: String,
    id: String? = null,
    season: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
    filtered: (ExtractorLink) -> Unit
) {
    if (id.isNullOrEmpty()) return

    val base = mainUrl.substringBeforeLast("/manifest.json")
    val url = if (season == null) {
        "$base/stream/movie/$id.json"
    } else {
        "$base/stream/series/$id:$season:$episode.json"
    }

    val res = runCatching {
        app.get(url, timeout = 15_000L).text.let { tryParseJson<AIODebian>(it) }
    }.getOrNull() ?: return

    res.streams.forEach { stream ->
        val streamUrl = stream.url ?: return@forEach

        val nameSource = listOfNotNull(stream.name, stream.description).joinToString(" ")
        val qualityMatch = RegexPatterns.QUALITY_REGEX.find(nameSource)?.value ?: "Unknown"
        val quality = getIndexQuality(qualityMatch)

        val linkName = (stream.name ?: stream.behaviorHints?.filename ?: "[AIO Streams]")

        val link = newExtractorLink(
            "AIO Streams",
            linkName,
            streamUrl,
            INFER_TYPE
        ) {
            this.referer = ""
            this.quality = quality
        }

        filtered.invoke(link)
    }
}

suspend fun invokeKnaben(
    knaben: String,
    isAnime: Boolean,
    title: String? = null,
    year: Int? = null,
    season: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
    filtered: (ExtractorLink) -> Unit
) {
    val isTv = season != null
    val host = knaben.trimEnd('/')

    val baseQuery = buildString {
        val queryText = title?.takeIf { it.isNotBlank() } ?: return@buildString

        append(
            queryText
                .trim()
                .replace(RegexPatterns.SPACE_PLUS, "+")
        )

        if (isTv && episode != null) {
            append("+S${season.toString().padStart(2, '0')}")
            append("E${episode.toString().padStart(2, '0')}")
        } else if (!isTv && year != null) {
            append("+$year")
        }
    }

    if (baseQuery.isBlank()) return

    val category = when {
        isAnime -> "6000000"
        isTv -> "2000000"
        else -> "3000000"
    }

    for (page in 1..2) {
        val url = "$host/search/$baseQuery/$category/$page/seeders"

        val doc = try {
            app.get(url, timeout = 15_000L).document
        } catch (e: Exception) {
            continue
        }

        doc.select("tr.text-nowrap.border-start, tr[class*=border-start]").forEach { row ->
            val infoTd = row.selectFirst("td:nth-child(2)") ?: row.selectFirst("td:nth-of-type(2)") ?: return@forEach

            val titleElement = infoTd.selectFirst("a[title]") ?: infoTd.selectFirst("a") ?: return@forEach
            val rawTitle = titleElement.attr("title").ifBlank { titleElement.text() }

            val magnet = infoTd.selectFirst("a[href^=magnet:?]")?.attr("href")
                ?: infoTd.selectFirst("a[href*=magnet]")?.attr("href") ?: return@forEach

            val source = row
                .selectFirst("td.d-sm-none.d-xl-table-cell a")
                ?.text()
                ?.trim()
                .orEmpty()
                .ifBlank {
                    row.select("td").lastOrNull()?.selectFirst("a")?.text()?.trim().orEmpty()
                }

            val tds = row.select("td")
            val sizeText = tds.getOrNull(2)?.text().orEmpty()
            val seedsText = tds.getOrNull(4)?.text().orEmpty()
            val seeds = seedsText.toIntOrNull() ?: 0
            val qualityMatch = RegexPatterns.QUALITY_2160_1080_720
                .find(rawTitle)
                ?.value
            val formattedTitleName = buildString {
                append("Knaben | ")
                append(rawTitle)

                if (seeds > 0) {
                    append(" | Seeds: ")
                    append(seeds)
                }

                if (sizeText.isNotBlank()) {
                    append(" | ")
                    append(sizeText)
                }

                if (source.isNotBlank()) {
                    append(" | ")
                    append(source)
                }
            }

            filtered.invoke(
                newExtractorLink(
                    "Knaben",
                    formattedTitleName.ifBlank { rawTitle },
                    url = magnet,
                    type = INFER_TYPE
                ) {
                    this.quality = getQualityFromName(qualityMatch)
                }
            )
        }
    }
}



suspend fun invokeTorrentsDB(
    mainUrl: String,
    id: String? = null,
    season: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
    filtered: (ExtractorLink) -> Unit
) {
    if (id.isNullOrBlank()) return

    val url = if (season == null) "$mainUrl/stream/movie/$id.json"
    else "$mainUrl/stream/series/$id:$season:$episode.json"

    val headers = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
        "User-Agent" to "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
    )

    val response = runCatching {
        app.get(url, headers = headers, timeout = 12_000L).text
            .let { tryParseJson<TorrentsDBResponse>(it) }
    }.getOrNull() ?: return

    response.streams?.amap { stream ->
        val hash = stream.infoHash?.takeIf { it.isNotBlank() } ?: return@amap
        val title = stream.title.orEmpty()
        val qualityMatch = RegexPatterns.QUALITY_2160_1080_720
            .find(title)?.value?.lowercase()
        val tags = RegexPatterns.QUALITY_FULL.findAll(title).map { it.value.uppercase() }.distinct().joinToString(" | ")
        val size = RegexPatterns.SIZE.find(title)
            ?.let { m -> "📦 ${m.groupValues[1].replace(',', '.')} ${m.groupValues[2].uppercase()}" }
        val seeder = RegexPatterns.SEEDER.find(title)?.groupValues?.getOrNull(1) ?: "0"
        val provider = RegexPatterns.PROVIDER.find(title)?.groupValues?.getOrNull(1)?.trim() ?: "Unknown"
        val formattedTitle = listOfNotNull(
            "TorrentsDB",
            tags.takeIf { it.isNotBlank() },
            size,
            "Seeder: $seeder",
            "Provider: $provider"
        ).joinToString(" | ")
        val magnet = generateMagnetLink(hash, stream.title ?: stream.name)

        filtered.invoke(
            newExtractorLink(
                "TorrentsDB",
                formattedTitle,
                magnet,
                INFER_TYPE
            ) {
                this.referer = ""
                this.quality = getQualityFromName(qualityMatch)
            }
        )
    }
}

suspend fun invokeTorrentsDBAnime(
    mainUrl: String,
    id: Int? = null,
    season: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
    filtered: (ExtractorLink) -> Unit
) {
    if (id == null || id <= 0) return

    val url = if(season == null) {
        "$mainUrl/stream/movie/kitsu:$id.json"
    }
    else {
        "$mainUrl/stream/series/kitsu:$id:$episode.json"
    }

    val headers = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
        "User-Agent" to "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
    )

    val response = runCatching {
        app.get(url, headers = headers, timeout = 12_000L).text
            .let { tryParseJson<TorrentsDBResponse>(it) }
    }.getOrNull() ?: return

    response.streams?.amap { stream ->
        val hash = stream.infoHash?.takeIf { it.isNotBlank() } ?: return@amap
        val title = stream.title.orEmpty()
        val qualityMatch = RegexPatterns.QUALITY_2160_1080_720
            .find(title)?.value?.lowercase()
        val tags = RegexPatterns.QUALITY_FULL.findAll(title).map { it.value.uppercase() }.distinct().joinToString(" | ")
        val size = RegexPatterns.SIZE.find(title)
            ?.let { m -> "📦 ${m.groupValues[1].replace(',', '.')} ${m.groupValues[2].uppercase()}" }
        val seeder = RegexPatterns.SEEDER.find(title)?.groupValues?.getOrNull(1) ?: "0"
        val provider = RegexPatterns.PROVIDER.find(title)?.groupValues?.getOrNull(1)?.trim() ?: "Unknown"
        val formattedTitle = listOfNotNull(
            "TorrentsDB",
            tags.takeIf { it.isNotBlank() },
            size,
            "Seeder: $seeder",
            "Provider: $provider"
        ).joinToString(" | ")
        val magnet = generateMagnetLink(hash, stream.title ?: stream.name)

        filtered.invoke(
            newExtractorLink(
                "TorrentsDB",
                formattedTitle,
                magnet,
                INFER_TYPE
            ) {
                this.referer = ""
                this.quality = getQualityFromName(qualityMatch)
            }
        )
    }
}

suspend fun invokeMeteorDebian(
    mainUrl: String,
    id: String? = null,
    season: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
    filtered: (ExtractorLink) -> Unit
) {
    if (id.isNullOrBlank()) return

    val url = if (season == null) {
        "$mainUrl/stream/movie/$id.json"
    } else {
        "$mainUrl/stream/series/$id:$season:$episode.json"
    }

    val res = runCatching {
        app.get(url, timeout = 15_000L).text.let { tryParseJson<MeteorRoot>(it) }
    }.getOrNull() ?: return

    res.streams?.forEach { stream ->
        val fileUrl = stream.url?.takeIf { it.isNotBlank() } ?: return@forEach
        val streamName = stream.name.orEmpty()
        // Lewati pseudo-stream error Meteor ("Meteor - Service unavailable" /
        // "Meteor - Invalid API key") — biasanya tidak punya field url
        if (streamName.contains("unavailable", true) ||
            streamName.contains("invalid", true)
        ) return@forEach

        val desc = stream.description.orEmpty()
        val size = stream.behaviorHints?.videoSize?.let {
            "%.1f GB".format(it / 1024.0 / 1024.0 / 1024.0)
        }

        val name = stream.behaviorHints?.filename ?: desc.substringAfter("📄 ").substringBefore("\n")

        val formattedName = name
            .substringBeforeLast('.')
            .replace('.', ' ')
            .trim()

        val resolution = RegexPatterns.RESOLUTION.find(streamName)?.value
        val audio = RegexPatterns.AUDIO_ICON.find(desc)?.groupValues?.getOrNull(1)

        val parts = listOfNotNull(
            resolution?.let { "🎞 $it" },
            size?.let { "📦 $it" },
            audio?.let { "🔊 $audio" }
        )

        val cache = RegexPatterns.CACHE_BRACKET
            .find(streamName)
            ?.groupValues
            ?.getOrNull(1)

        val suffix = if (parts.isNotEmpty()) " | ${parts.joinToString(" | ")}" else ""

        val finalTitle = "Meteor | [${cache ?: "??"}] | $formattedName$suffix"

        filtered.invoke(
            newExtractorLink(
                "Meteor [${cache ?: ""}]",
                finalTitle,
                fileUrl,
                INFER_TYPE
            ) {
                referer = ""
                quality = getIndexQuality(streamName)
            }
        )
    }
}

suspend fun invokeMeteorAnimeDebian(
    mainUrl: String,
    type: TvType,
    id: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
    filtered: (ExtractorLink) -> Unit,
    idPrefix: String = "kitsu"
) {
    if (id == null || id <= 0) return

    val url = if (type == TvType.Movie) {
        "$mainUrl/stream/movie/$idPrefix:$id.json"
    } else {
        "$mainUrl/stream/series/$idPrefix:$id:$episode.json"
    }

    val res = runCatching {
        app.get(url, timeout = 15_000L).text.let { tryParseJson<MeteorRoot>(it) }
    }.getOrNull() ?: return

    res.streams?.forEach { stream ->
        val fileUrl = stream.url?.takeIf { it.isNotBlank() } ?: return@forEach
        val streamName = stream.name.orEmpty()
        // Lewati pseudo-stream error Meteor (lihat invokeMeteorDebian)
        if (streamName.contains("unavailable", true) ||
            streamName.contains("invalid", true)
        ) return@forEach

        val desc = stream.description.orEmpty()
        val size = stream.behaviorHints?.videoSize?.let {
            "%.1f GB".format(it / 1024.0 / 1024.0 / 1024.0)
        }

        val name = stream.behaviorHints?.filename
            ?: desc.substringAfter("📄 ").substringBefore("\n")

        val formattedName = name
            .substringBeforeLast('.')
            .replace('.', ' ')
            .trim()

        val resolution = RegexPatterns.RESOLUTION.find(streamName)?.value
        val audio = RegexPatterns.AUDIO_ICON.find(desc)?.groupValues?.getOrNull(1)
        val cache = RegexPatterns.CACHE_BRACKET.find(streamName)?.groupValues?.getOrNull(1)

        val parts = listOfNotNull(
            resolution?.let { "🎞 $it" },
            size?.let { "📦 $it" },
            audio?.let { "🔊 $audio" }
        )

        val suffix = if (parts.isNotEmpty()) " | ${parts.joinToString(" | ")}" else ""

        val finalTitle = "Meteor Anime | ${cache?.let { "[$it] | " } ?: ""}$formattedName$suffix"

        filtered.invoke(
            newExtractorLink(
                "Meteor${cache?.let { " [$it]" } ?: ""}",
                finalTitle,
                fileUrl,
                INFER_TYPE
            ) {
                referer = ""
                quality = getIndexQuality(streamName)
            }
        )
    }
}
