package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.Extension
import dev.brahmkshatriya.echo.dsl.extension
import dev.brahmkshatriya.echo.extension.AnikotoUtils.toWsrvUrl
import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.ChoiceOption
import dev.brahmkshatriya.echo.models.ItemAction
import dev.brahmkshatriya.echo.models.Lyrics
import dev.brahmkshatriya.echo.models.QuickSearchItem
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toImageSource
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLQueryComponent
import kotlinx.serialization.json.Json

@Extension("anikoto")
val anikoto = extension {
    val domain by settings.choice(
        key = "preferred_domain",
        title = "Preferred Domain",
        options = DOMAINS.map { ChoiceOption(it, it.removePrefix("https://")) },
        default = DOMAINS.first(),
        summary = "Active mirror domain for Anikoto",
    )
    val preferredQuality by settings.choice(
        key = "preferred_quality",
        title = "Preferred Quality",
        options = QUALITY_OPTIONS.map { ChoiceOption(it, it) },
        default = "1080p",
        summary = "Preferred video playback quality",
    )
    val preferredServer by settings.choice(
        key = "preferred_server",
        title = "Preferred Server",
        options = SERVER_OPTIONS.map { ChoiceOption(it, it) },
        default = "HD-1",
        summary = "Preferred video streaming server",
    )
    val preferredLang by settings.choice(
        key = "preferred_lang",
        title = "Preferred Audio/Sub",
        options = listOf(
            ChoiceOption("Sub", "Sub (Japanese)"),
            ChoiceOption("Dub", "Dub (English)"),
            ChoiceOption("All", "Show All"),
        ),
        default = "Sub",
        summary = "Preferred audio language (Sub / Dub)",
    )
    val showFillerTag by settings.switch(
        key = "append_filler_tag",
        title = "Show Filler Tag in Episode Titles",
        default = true,
        summary = "Adds '(Filler)' to episode names when available.",
    )
    val hideFiller by settings.switch(
        key = "hide_filler",
        title = "Hide Filler Episodes",
        default = false,
        summary = "Hides detected filler episodes from episode list.",
    )

    val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    val extractor = AnikotoExtractor(http, json)
    val aniZipCache = mutableMapOf<String, AniZipResponseDto>()
    val aniSkipCache = mutableMapOf<String, AniSkipResponseDto>()

    fun baseUrl(): String = domain.value.removeSuffix("/")

    suspend fun httpGet(url: String, ajax: Boolean = false, referer: String? = null): String {
        val base = baseUrl()
        val response = http.get(url) {
            header("User-Agent", AnikotoExtractor.USER_AGENT)
            header("Referer", referer ?: "$base/")
            if (ajax) {
                header("Accept", "application/json, text/javascript, */*; q=0.01")
                header("X-Requested-With", "XMLHttpRequest")
            }
        }
        check(response.status.value in 200..299) { "HTTP ${response.status.value} for $url" }
        return response.bodyAsText()
    }

    suspend fun fetchAniZip(malId: String): AniZipResponseDto? {
        aniZipCache[malId]?.let { return it }
        return runCatching {
            val response = http.get("https://api.ani.zip/mappings?mal_id=$malId")
            if (response.status.value !in 200..299) null
            else json.decodeFromString<AniZipResponseDto>(response.bodyAsText()).also {
                aniZipCache[malId] = it
            }
        }.getOrNull()
    }

    suspend fun fetchAniSkip(malId: String, epNum: Int): AniSkipResponseDto? {
        val key = "$malId:$epNum"
        aniSkipCache[key]?.let { return it }
        return runCatching {
            val url = "https://api.aniskip.com/v2/skip-times/$malId/$epNum" +
                "?types[]=op&types[]=ed&types[]=mixed-op&types[]=mixed-ed&types[]=recap&episodeLength=0"
            val response = http.get(url)
            if (response.status.value !in 200..299) null
            else json.decodeFromString<AniSkipResponseDto>(response.bodyAsText()).also {
                aniSkipCache[key] = it
            }
        }.getOrNull()
    }

    fun sortStreamables(streamables: List<Streamable>): List<Streamable> {
        val lang = preferredLang.value
        val server = preferredServer.value
        return streamables.sortedWith(
            compareByDescending<Streamable> { s ->
                when {
                    lang == "Sub" && "(Sub)" in s.label.orEmpty() -> 2
                    lang == "Dub" && "(Dub)" in s.label.orEmpty() -> 2
                    else -> 1
                }
            }.thenByDescending { s ->
                if (s.label.orEmpty().contains(server, ignoreCase = true)) 2 else 0
            }
        )
    }

    fun sortSubtitles(subtitles: List<Streamable>): List<Streamable> =
        subtitles.sortedWith(
            compareByDescending { s ->
                val title = s.label.orEmpty().lowercase()
                when {
                    title.startsWith("english") || title == "en" || title == "eng" -> 3
                    "english" in title -> 2
                    else -> 1
                }
            }
        )

    fun List<Album>.toItems(): List<StandardFeedItem> = map { StandardFeedItem.Media(it) }

    home {
        feed {
            tabs(
                "most-viewed" to "Most Viewed",
                "latest-updated" to "Latest Updates",
                "new-release" to "New Releases",
                "status/currently-airing" to "Currently Airing",
                "status/finished-airing" to "Finished Airing",
                "status/not-yet-aired" to "Upcoming",
            )
            page { tab, cursor ->
                val page = cursor?.toIntOrNull() ?: 1
                val path = tab?.id ?: "most-viewed"
                val base = baseUrl()
                val html = httpGet("$base/$path?page=$page")
                val (albums, hasNext) = HtmlParsers.parseAnimeListing(html, base)
                albums.toItems().toFeedPage(nextCursor = if (hasNext) (page + 1).toString() else null)
            }
        }
    }

    search {
        suggestions {
            load { query ->
                if (query.isBlank()) return@load emptyList<QuickSearchItem>()
                val base = baseUrl()
                val vrf = AnikotoUtils.vrfEncrypt(query)
                val q = query.encodeURLQueryComponent()
                val html = httpGet("$base/filter?keyword=$q&page=1&vrf=$vrf")
                HtmlParsers.parseAnimeListing(html, base).first.take(8)
                    .map { QuickSearchItem.Media(it) }
            }
            delete { }
        }
        feed { query ->
            page { _, cursor ->
                val page = cursor?.toIntOrNull() ?: 1
                val base = baseUrl()
                val vrf = if (query.isNotBlank()) AnikotoUtils.vrfEncrypt(query) else ""
                val q = query.encodeURLQueryComponent()
                val html = httpGet("$base/filter?keyword=$q&page=$page&vrf=$vrf")
                val (albums, hasNext) = HtmlParsers.parseAnimeListing(html, base)
                albums.toItems().toFeedPage(nextCursor = if (hasNext) (page + 1).toString() else null)
            }
        }
    }

    albums {
        load { album ->
            val base = baseUrl()
            val url = if (album.id.startsWith("http")) album.id else "$base${album.id}"
            val html = httpGet(url)
            HtmlParsers.parseAnimeDetails(html, album, base)
        }
        tracks { album, _ ->
            val base = baseUrl()
            val loaded = if (album.extras["animeId"] != null) album else {
                val url = if (album.id.startsWith("http")) album.id else "$base${album.id}"
                HtmlParsers.parseAnimeDetails(httpGet(url), album, base)
            }
            val animeId = loaded.extras["animeId"] ?: return@tracks emptyList<Track>().toFeedPage()
            val animeUrl = loaded.id.substringBefore("?").substringBefore("#")
            val vrf = AnikotoUtils.vrfEncrypt(animeId)
            val body = httpGet(
                "$base/ajax/episode/list/$animeId?vrf=$vrf",
                ajax = true,
                referer = "$base$animeUrl",
            )
            val resultHtml = json.decodeFromString<ResultResponseDto>(body).result
            val rawEpisodes = HtmlParsers.parseEpisodes(resultHtml)
            val effectiveMalId = rawEpisodes.firstNotNullOfOrNull { it.malId } ?: loaded.extras["mal_id"]
            val aniZipMeta = effectiveMalId?.let { fetchAniZip(it) }

            val hide = hideFiller.value
            val tagFiller = showFillerTag.value

            rawEpisodes
                .filter { !hide || !it.isFiller }
                .map { ep ->
                    val aniZipEp = aniZipMeta?.episodes?.get(ep.num)
                    val aniZipTitle = aniZipEp?.getEnglishOrRomajiTitle()
                    val fillerSuffix = if (ep.isFiller && tagFiller) " (Filler)" else ""
                    val cleanNum = ep.num.removeSuffix(".0")
                    val fullTitle = when {
                        !aniZipTitle.isNullOrBlank() -> "$cleanNum. $aniZipTitle$fillerSuffix"
                        ep.title.isNotBlank() && !ep.title.equals("Episode ${ep.num}", ignoreCase = true) && ep.title != ep.num ->
                            "$cleanNum. ${ep.title}$fillerSuffix"
                        else -> "Episode $cleanNum$fillerSuffix"
                    }
                    val epCover = toWsrvUrl(aniZipEp?.image, base)?.toImageSource() ?: loaded.cover
                    val epDesc = aniZipEp?.overview ?: aniZipEp?.summary
                    val epDuration = (aniZipEp?.runtime ?: aniZipEp?.length)?.let { it * 60_000L }
                    val mal = ep.malId ?: effectiveMalId

                    Track(
                        id = ep.ids,
                        title = fullTitle,
                        type = Track.Type.Video,
                        album = loaded,
                        cover = epCover,
                        artists = loaded.artists,
                        durationMs = epDuration,
                        description = epDesc,
                        actions = setOf(ItemAction.Share),
                        extras = buildMap {
                            put("ids", ep.ids)
                            put("epNum", ep.num)
                            put("animeUrl", animeUrl)
                            mal?.let { put("mal_id", it) }
                            if (ep.slug.isNotEmpty()) put("slug", ep.slug)
                            if (ep.timestamp.isNotEmpty()) put("ts", ep.timestamp)
                            if (epDesc != null) put("overview", epDesc)
                        },
                    )
                }
                .distinctBy { it.id }
                .sortedBy { it.extras["epNum"]?.toDoubleOrNull() ?: 0.0 }
                .toFeedPage()
        }
        feed { album ->
            page { _, _ ->
                val base = baseUrl()
                val animeId = album.extras["animeId"]
                val currentPath = album.id.substringBefore("?").substringBefore("#")
                val shelves = mutableListOf<StandardFeedItem>()

                if (animeId != null) {
                    val watchOrder = runCatching {
                        val body = httpGet(
                            "$base/api/watch-order/$animeId",
                            ajax = true,
                            referer = "$base$currentPath",
                        )
                        val resultHtml = json.decodeFromString<ResultResponseDto>(body).result
                        HtmlParsers.parseWatchOrder(resultHtml, currentPath, base)
                    }.getOrDefault(emptyList())
                    if (watchOrder.isNotEmpty()) {
                        shelves.add(
                            StandardFeedItem.Section(
                                id = "watch-order",
                                title = "Watch Order & Seasons",
                                items = watchOrder,
                            )
                        )
                    }
                }

                val recommended = runCatching {
                    val url = if (currentPath.startsWith("http")) currentPath else "$base$currentPath"
                    HtmlParsers.parseRecommended(httpGet(url), currentPath, base)
                }.getOrDefault(emptyList())
                if (recommended.isNotEmpty()) {
                    shelves.add(
                        StandardFeedItem.Section(
                            id = "recommended",
                            title = "Recommended Anime",
                            items = recommended,
                        )
                    )
                }

                shelves.toFeedPage()
            }
        }
    }

    tracks {
        load { track ->
            val base = baseUrl()
            val ids = track.extras["ids"] ?: track.id
            val animeUrl = track.extras["animeUrl"] ?: track.album?.id.orEmpty()
            val epNum = track.extras["epNum"] ?: "1"
            val epUrl = "$animeUrl/ep-$epNum"

            val servers = mutableListOf<Streamable>()
            val body = runCatching {
                httpGet(
                    "$base/ajax/server/list?servers=${ids.encodeURLQueryComponent()}",
                    ajax = true,
                    referer = "$base$epUrl",
                )
            }.getOrNull()

            if (body != null) {
                runCatching {
                    val html = json.decodeFromString<ResultResponseDto>(body).result
                    HtmlParsers.parseServers(html).forEach { srv ->
                        val label = if (srv.isDub) "🇬🇧 ${srv.name} (Dub)" else "🇯🇵 ${srv.name} (Sub)"
                        servers.add(
                            Streamable(
                                id = srv.linkId,
                                kind = Streamable.Kind.Video,
                                quality = if (srv.name.contains("HD", true)) 1080 else 720,
                                label = label,
                                extras = mapOf(
                                    "serverId" to srv.linkId,
                                    "serverName" to srv.name,
                                    "epUrl" to epUrl,
                                    "isMapper" to "false",
                                ),
                            )
                        )
                    }
                }
            }

            val malId = track.extras["mal_id"]
            val slug = track.extras["slug"]
            val ts = track.extras["ts"]
            if (!malId.isNullOrBlank() && !slug.isNullOrBlank() && !ts.isNullOrBlank()) {
                extractor.fetchMapperServers(MAPPER_URL, base, malId, slug, ts).forEach { (key, dto) ->
                    dto.sub?.url?.takeIf { it.isNotBlank() }?.let { link ->
                        servers.add(
                            Streamable(
                                id = "mapper_sub_$key",
                                kind = Streamable.Kind.Video,
                                quality = 1080,
                                label = "🇯🇵 Mapper: $key (H-Sub)",
                                extras = mapOf(
                                    "embedUrl" to link,
                                    "serverName" to key,
                                    "epUrl" to epUrl,
                                    "isMapper" to "true",
                                ),
                            )
                        )
                    }
                    dto.dub?.url?.takeIf { it.isNotBlank() }?.let { link ->
                        servers.add(
                            Streamable(
                                id = "mapper_dub_$key",
                                kind = Streamable.Kind.Video,
                                quality = 1080,
                                label = "🇬🇧 Mapper: $key (A-Dub)",
                                extras = mapOf(
                                    "embedUrl" to link,
                                    "serverName" to key,
                                    "epUrl" to epUrl,
                                    "isMapper" to "true",
                                ),
                            )
                        )
                    }
                }
            }

            val sortedServers = sortStreamables(servers.distinctBy { it.id })
            val subtitles = mutableListOf<Streamable>()

            val primary = sortedServers.firstOrNull { "(Sub)" in it.label.orEmpty() }
                ?: sortedServers.firstOrNull { it.extras["isMapper"] != "true" }
                ?: sortedServers.firstOrNull()
            if (primary != null) {
                runCatching {
                    val embedUrl = if (primary.extras["isMapper"] == "true") {
                        primary.extras["embedUrl"]
                    } else {
                        extractor.getEmbedData(base, primary.id, epUrl)?.url
                    }
                    if (!embedUrl.isNullOrBlank()) {
                        extractor.extract(embedUrl, primary.label.orEmpty(), "$base/")?.let {
                            subtitles.addAll(it.subtitles)
                        }
                    }
                }
            }

            track.copy(streamables = sortedServers + sortSubtitles(subtitles.distinctBy { it.id }))
        }
        stream { _, streamable ->
            if (streamable.kind == Streamable.Kind.Subtitle) {
                val subUrl = streamable.extras["url"] ?: streamable.id
                val format = when {
                    subUrl.endsWith(".srt", ignoreCase = true) -> StreamMedia.Subtitle.SubtitleFormat.Srt
                    subUrl.endsWith(".ass", ignoreCase = true) || subUrl.endsWith(".ssa", ignoreCase = true) ->
                        StreamMedia.Subtitle.SubtitleFormat.Ass
                    else -> StreamMedia.Subtitle.SubtitleFormat.Vtt
                }
                return@stream StreamMedia.Subtitle(
                    url = subUrl,
                    format = format,
                    language = streamable.extras["label"]?.ifBlank { null },
                )
            }

            val base = baseUrl()
            val isMapper = streamable.extras["isMapper"] == "true"
            val serverName = streamable.extras["serverName"] ?: "Server"
            val epUrl = streamable.extras["epUrl"].orEmpty()

            val embedUrl = if (isMapper) {
                streamable.extras["embedUrl"] ?: error("Missing embed URL for $serverName")
            } else {
                extractor.getEmbedData(base, streamable.id, epUrl)?.url
                    ?: error("Failed to resolve embed stream for server $serverName")
            }

            val extracted = extractor.extract(embedUrl, serverName, "$base/")
                ?: error("No playable video sources found for $serverName")
            extracted.toStreamMedia()
        }
    }

    lyrics {
        forTrack { track, _ ->
            val list = mutableListOf<Lyrics>()
            val desc = track.description?.takeIf { it.isNotBlank() } ?: track.extras["overview"]
            if (!desc.isNullOrBlank()) {
                list.add(
                    Lyrics(
                        id = "synopsis_${track.id}",
                        title = "Episode Synopsis",
                        subtitle = track.title,
                        content = Lyrics.Simple(desc),
                    )
                )
            }

            val malId = track.extras["mal_id"]
            val epNum = track.extras["epNum"]?.toDoubleOrNull()?.toInt()
            if (malId != null && epNum != null) {
                val skip = fetchAniSkip(malId, epNum)
                if (skip != null && skip.found && skip.results.isNotEmpty()) {
                    val lines = skip.results.sortedBy { it.interval.startTime }.map { res ->
                        val name = when (res.skipType.lowercase()) {
                            "op" -> "Opening"
                            "ed" -> "Ending"
                            "mixed-op" -> "Mixed Opening"
                            "mixed-ed" -> "Mixed Ending"
                            "recap" -> "Recap"
                            else -> res.skipType.replaceFirstChar { it.uppercase() }
                        }
                        val start = (res.interval.startTime * 1000).toLong()
                        val end = (res.interval.endTime * 1000).toLong()
                        Lyrics.LineLyric(start, maxOf(end, start + 1_000), "▶ $name")
                    }
                    list.add(
                        Lyrics(
                            id = "chapters_${track.id}",
                            title = "Episode Segments & OP/ED",
                            subtitle = "AniSkip Markers",
                            content = Lyrics.Line(lines),
                        )
                    )
                }
            }

            list.toFeedPage()
        }
        load { it }
    }

    actions {
        share { item ->
            val base = baseUrl()
            when (item) {
                is Album -> if (item.id.startsWith("http")) item.id else "$base${item.id}"
                is Track -> {
                    val animeUrl = item.extras["animeUrl"] ?: item.album?.id.orEmpty()
                    val epNum = item.extras["epNum"] ?: "1"
                    "$base$animeUrl/ep-$epNum"
                }
                else -> base
            }
        }
    }
}

private const val MAPPER_URL = "https://mapper.nekostream.site/api"

private val DOMAINS = listOf(
    "https://anikototv.bz",
    "https://anikoto.cz",
    "https://anikoto.me",
    "https://anikoto.net",
    "https://anikototv.se",
)
private val QUALITY_OPTIONS = listOf("1080p", "720p", "480p", "360p", "Auto")
private val SERVER_OPTIONS = listOf("HD-1", "Vidstream-2", "VidCloud-1", "Kiwi-Stream", "VidPlay-1")
