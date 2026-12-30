package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.ItemAction
import dev.brahmkshatriya.echo.models.toImageSource

internal data class RawEpisode(
    val num: String,
    val ids: String,
    val title: String,
    val isFiller: Boolean,
    val malId: String?,
    val slug: String,
    val timestamp: String,
)

internal data class RawServer(
    val linkId: String,
    val name: String,
    val isDub: Boolean,
)

internal object HtmlParsers {

    fun parseAnimeListing(html: String, baseUrl: String): Pair<List<Album>, Boolean> {
        val albums = mutableListOf<Album>()
        val itemSplits = html.split(ITEM_SPLIT_REGEX).drop(1)
        for (block in itemSplits) {
            val chunk = block.take(2500)
            val nameMatch = A_NAME_REGEX.find(chunk) ?: continue
            val rawHref = nameMatch.groupValues[1].ifEmpty { nameMatch.groupValues[3] }
            val rawTitle = nameMatch.groupValues[2].ifEmpty { nameMatch.groupValues[4] }
            val href = rawHref
                .substringBefore("?")
                .replace(EP_SUFFIX_REGEX, "")
                .trim()
            val title = stripTags(rawTitle).trim()
            if (href.isBlank() || title.isBlank()) continue

            val posterUrl = IMG_TAG_REGEX.find(chunk)?.groupValues?.get(0)?.let { imgTag ->
                attr(imgTag, "data-src")?.ifBlank { null } ?: attr(imgTag, "src")
            }
            val cover = AnikotoUtils.toWsrvUrl(posterUrl, baseUrl)?.toImageSource()

            albums.add(
                Album(
                    id = href,
                    title = title,
                    cover = cover,
                    actions = setOf(ItemAction.Share),
                )
            )
        }

        val hasNext = NEXT_PAGE_REGEX.containsMatchIn(html)
        return albums.distinctBy { it.id } to hasNext
    }

    fun parseAnimeDetails(html: String, fallback: Album, baseUrl: String): Album {
        val title = TITLE_REGEX.find(html)?.groupValues?.get(1)?.let { stripTags(it).trim() }?.ifBlank { null }
            ?: fallback.title
        val animeId = DATA_ID_REGEX.find(html)?.groupValues?.get(1)
            ?: DATA_TIP_REGEX.find(html)?.groupValues?.get(1)
            ?: fallback.extras["animeId"]
        val posterUrl = POSTER_BLOCK_REGEX.find(html)?.groupValues?.get(1)?.let { block ->
            IMG_TAG_REGEX.find(block)?.groupValues?.get(0)?.let { img ->
                attr(img, "data-src")?.ifBlank { null } ?: attr(img, "src")
            }
        }
        val cover = AnikotoUtils.toWsrvUrl(posterUrl, baseUrl)?.toImageSource() ?: fallback.cover

        val studios = STUDIOS_BLOCK_REGEX.find(html)?.groupValues?.get(1)?.let { block ->
            ANCHOR_TEXT_REGEX.findAll(block).map { stripTags(it.groupValues[1]).trim() }
                .filter { it.isNotBlank() }.toList()
        }.orEmpty()

        val synopsis = SYNOPSIS_REGEX.find(html)?.groupValues?.get(1)?.let { stripTags(it).trim() }
            ?.ifBlank { null }

        val malId = MAL_LINK_REGEX.find(html)?.groupValues?.get(1) ?: fallback.extras["mal_id"]

        return fallback.copy(
            title = title,
            cover = cover,
            artists = studios.map { Artist(id = it, name = it) },
            description = synopsis,
            actions = setOf(ItemAction.Share),
            extras = fallback.extras + buildMap {
                animeId?.let { put("animeId", it) }
                malId?.let { put("mal_id", it) }
            },
        )
    }

    fun parseWatchOrder(html: String, currentPath: String, baseUrl: String): List<Album> {
        val results = mutableListOf<Album>()
        for (block in html.split(FLEX_ITEM_SPLIT_REGEX).drop(1)) {
            val chunk = block.take(2000)
            val href = WATCH_HREF_REGEX.find(chunk)?.groupValues?.get(1)
                ?.substringBefore("?")?.trim() ?: continue
            if (href == currentPath) continue
            val name = INFO_NAME_REGEX.find(chunk)?.groupValues?.get(1)?.let { stripTags(it).trim() }
                ?.ifBlank { null } ?: continue
            val imgUrl = IMG_TAG_REGEX.find(chunk)?.groupValues?.get(0)?.let { img ->
                attr(img, "data-src")?.ifBlank { null } ?: attr(img, "src")
            }
            val relation = BADGE_REGEX.find(chunk)?.groupValues?.get(1)?.let { stripTags(it).trim() }
                ?.ifBlank { null } ?: AnikotoUtils.detectRelationFromTitle(name)
            results.add(
                Album(
                    id = href,
                    title = name,
                    subtitle = relation,
                    cover = AnikotoUtils.toWsrvUrl(imgUrl, baseUrl)?.toImageSource(),
                    actions = setOf(ItemAction.Share),
                )
            )
        }
        return results.distinctBy { it.id }
    }

    fun parseRecommended(html: String, currentPath: String, baseUrl: String): List<Album> {
        val section = SIDE_SECTION_REGEX.findAll(html).firstOrNull {
            it.value.contains("Recommended", ignoreCase = true)
        }?.value ?: return emptyList()

        val results = mutableListOf<Album>()
        for (m in REC_ITEM_REGEX.findAll(section)) {
            val href = m.groupValues[1].substringBefore("?").trim()
            if (href.isBlank() || href == currentPath) continue
            val inner = m.groupValues[2]
            val name = INFO_NAME_REGEX.find(inner)?.groupValues?.get(1)?.let { stripTags(it).trim() }
                ?.ifBlank { null } ?: continue
            val imgUrl = IMG_TAG_REGEX.find(inner)?.groupValues?.get(0)?.let { img ->
                attr(img, "data-src")?.ifBlank { null } ?: attr(img, "src")
            }
            results.add(
                Album(
                    id = href,
                    title = name,
                    subtitle = "Recommended",
                    cover = AnikotoUtils.toWsrvUrl(imgUrl, baseUrl)?.toImageSource(),
                    actions = setOf(ItemAction.Share),
                )
            )
        }
        return results.distinctBy { it.id }
    }

    fun parseEpisodes(html: String): List<RawEpisode> {
        val results = mutableListOf<RawEpisode>()
        for (m in EPISODE_LI_REGEX.findAll(html)) {
            val liAttrs = m.groupValues[1]
            val liInner = m.groupValues[2]
            val aMatch = EPISODE_A_REGEX.find(liInner) ?: continue
            val aAttrs = aMatch.groupValues[1]
            val ids = attr(aAttrs, "data-ids")?.trim() ?: continue
            if (ids.isBlank()) continue
            val num = attr(aAttrs, "data-num")?.trim().orEmpty()
            val classes = attr(aAttrs, "class").orEmpty()
            val isFiller = "filler" in classes.split(WHITESPACE_REGEX)
            val malId = attr(aAttrs, "data-mal")?.trim()?.ifBlank { null }
            val slug = attr(aAttrs, "data-slug")?.trim().orEmpty()
            val ts = attr(aAttrs, "data-timestamp")?.trim().orEmpty()

            var title = D_TITLE_REGEX.find(liInner)?.groupValues?.get(1)?.let { stripTags(it).trim() }.orEmpty()
            if (title.isBlank()) {
                val tooltip = attr(liAttrs, "title").orEmpty()
                if (tooltip.isNotEmpty()) {
                    title = tooltip.substringBefore("Release:").substringBefore("Softsub").trim()
                }
            }
            results.add(RawEpisode(num, ids, title, isFiller, malId, slug, ts))
        }
        return results
    }

    fun parseServers(html: String): List<RawServer> {
        val results = mutableListOf<RawServer>()
        for (typeMatch in SERVER_TYPE_REGEX.findAll(html)) {
            val typeAttr = typeMatch.groupValues[1]
            val isDub = typeAttr.equals("dub", ignoreCase = true)
            val block = typeMatch.groupValues[2]
            for (liMatch in SERVER_LI_REGEX.findAll(block)) {
                val liAttrs = liMatch.groupValues[1]
                val linkId = attr(liAttrs, "data-link-id")?.trim() ?: continue
                val text = stripTags(liMatch.groupValues[2]).trim()
                val name = text.ifBlank { attr(liAttrs, "data-sv-id").orEmpty() }
                if (linkId.isNotBlank()) {
                    results.add(RawServer(linkId, name, isDub))
                }
            }
        }
        return results
    }

    private fun attr(tag: String, name: String): String? {
        val regex = Regex("""\b$name\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
        val match = regex.find(tag) ?: return null
        val value = match.groupValues[1].ifEmpty { match.groupValues[2].ifEmpty { match.groupValues[3] } }
        return unescapeHtml(value)
    }

    private fun stripTags(html: String): String =
        unescapeHtml(html.replace(TAG_REGEX, " ").replace(WHITESPACE_REGEX, " "))

    fun unescapeHtml(input: String): String = input
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#039;", "'")
        .replace("&#x27;", "'")
        .replace("&nbsp;", " ")

    private val TAG_REGEX = Regex("<[^>]+>")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val EP_SUFFIX_REGEX = Regex("""/ep-\d+$""")
    private val ITEM_SPLIT_REGEX = Regex("""<div[^>]+class="[^"]*\bitem\b[^"]*"[^>]*>""", RegexOption.IGNORE_CASE)
    private val FLEX_ITEM_SPLIT_REGEX = Regex("""<div[^>]+class="[^"]*\bflexserieslist\b[^"]*"[^>]*>""", RegexOption.IGNORE_CASE)
    private val A_NAME_REGEX = Regex("""<a[^>]+href="([^"]+)"[^>]+class="[^"]*\bname\b[^"]*"[^>]*>(.*?)</a>|<a[^>]+class="[^"]*\bname\b[^"]*"[^>]+href="([^"]+)"[^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val IMG_TAG_REGEX = Regex("""<img[^>]+>""", RegexOption.IGNORE_CASE)
    private val NEXT_PAGE_REGEX = Regex("""<li[^>]+class="[^"]*\bactive\b[^"]*"[^>]*>.*?</li>\s*<li\b""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val TITLE_REGEX = Regex("""<h[12][^>]+class="[^"]*\btitle\b[^"]*"[^>]*>(.*?)</h[12]>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val DATA_ID_REGEX = Regex("""\bdata-id="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val DATA_TIP_REGEX = Regex("""\bdata-tip="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val POSTER_BLOCK_REGEX = Regex("""<div[^>]+class="[^"]*\bposter\b[^"]*"[^>]*>(.*?)</div>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val STUDIOS_BLOCK_REGEX = Regex("""Studios:?\s*</span>(.*?)</div>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val ANCHOR_TEXT_REGEX = Regex("""<a[^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val SYNOPSIS_REGEX = Regex("""<div[^>]+class="[^"]*\bcontent\b[^"]*"[^>]*>(.*?)</div>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val MAL_LINK_REGEX = Regex("""myanimelist\.net/anime/(\d+)""", RegexOption.IGNORE_CASE)
    private val WATCH_HREF_REGEX = Regex("""href="(/watch/[^"]+)"""", RegexOption.IGNORE_CASE)
    private val INFO_NAME_REGEX = Regex("""class="[^"]*\bname\b[^"]*"[^>]*>(.*?)</""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val BADGE_REGEX = Regex("""class="[^"]*\b(?:badge|type)\b[^"]*"[^>]*>(.*?)</""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val SIDE_SECTION_REGEX = Regex("""<section[^>]+class="[^"]*\bw-side-section\b[^"]*"[^>]*>.*?</section>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val REC_ITEM_REGEX = Regex("""<a[^>]+href="([^"]+)"[^>]+class="[^"]*\bitem\b[^"]*"[^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val EPISODE_LI_REGEX = Regex("""<li\b([^>]*)>(.*?)</li>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val EPISODE_A_REGEX = Regex("""<a\b([^>]+data-ids=[^>]*)>""", RegexOption.IGNORE_CASE)
    private val D_TITLE_REGEX = Regex("""<span[^>]+class="[^"]*\bd-title\b[^"]*"[^>]*>(.*?)</span>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val SERVER_TYPE_REGEX = Regex("""<div[^>]+class="[^"]*\btype\b[^"]*"[^>]+data-type="([^"]+)"[^>]*>(.*?)</div>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val SERVER_LI_REGEX = Regex("""<li\b([^>]+data-link-id=[^>]*)>(.*?)</li>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
}
