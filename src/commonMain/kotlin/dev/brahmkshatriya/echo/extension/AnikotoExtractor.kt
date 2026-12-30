@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.io.encoding.ExperimentalEncodingApi::class)

package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Streamable
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Url
import io.ktor.http.encodeURLQueryComponent
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlinx.serialization.json.Json

internal data class ExtractedStream(
    val videoUrl: String,
    val headers: Map<String, String>,
    val isHls: Boolean,
    val subtitles: List<Streamable> = emptyList(),
)

internal class AnikotoExtractor(
    private val http: HttpClient,
    private val json: Json,
) {
    suspend fun getEmbedData(baseUrl: String, serverId: String, epUrl: String): ServerResultDto? =
        runCatching {
            val encodedId = serverId.encodeURLQueryComponent()
            val response = http.get("$baseUrl/ajax/server?get=$encodedId") {
                header("Accept", "application/json, text/javascript, */*; q=0.01")
                header("Referer", "$baseUrl$epUrl")
                header("X-Requested-With", "XMLHttpRequest")
                header("User-Agent", USER_AGENT)
            }
            if (response.status.value !in 200..299) null
            else json.decodeFromString<ServerResponseDto>(response.bodyAsText()).result
        }.getOrNull()

    suspend fun fetchMapperServers(
        mapperUrl: String,
        baseUrl: String,
        malId: String,
        slug: String,
        ts: String,
    ): Map<String, MapperServerDto> = runCatching {
        val response = http.get("$mapperUrl/mal/$malId/$slug/$ts") {
            header("Accept", "application/json, text/javascript, */*; q=0.01")
            header("Referer", "$baseUrl/")
            header("Origin", baseUrl)
            header("User-Agent", USER_AGENT)
        }
        if (response.status.value !in 200..299) emptyMap()
        else json.decodeFromString<Map<String, MapperServerDto?>>(response.bodyAsText())
            .filterValues { it != null }
            .mapValues { it.value!! }
    }.getOrDefault(emptyMap())

    suspend fun extract(embedUrl: String, serverName: String, referer: String): ExtractedStream? =
        runCatching {
            when {
                isMegaPlayServer(serverName) || MEGAPLAY_HOST_REGEX.containsMatchIn(embedUrl) ->
                    extractFromMegaPlay(embedUrl)
                embedUrl.contains("mewcdn.online/player/plyr.php") ->
                    extractFromMewcdn(embedUrl)
                embedUrl.endsWith(".m3u8") || (embedUrl.contains(".m3u8") && !embedUrl.contains("/stream/")) ->
                    ExtractedStream(
                        videoUrl = embedUrl,
                        headers = mapOf("Referer" to referer, "User-Agent" to USER_AGENT),
                        isHls = true,
                    )
                else -> extractFromMegaPlay(embedUrl)
            }
        }.getOrNull()

    private fun isMegaPlayServer(serverName: String): Boolean {
        val name = serverName.lowercase().replace(" ", "").replace("-", "")
        return name in setOf("vidstream2", "hd1", "hd2") ||
            "vidstream" in name || "hd1" in name || "hd2" in name
    }

    private fun parseMegaPlayMediaId(html: String): String? {
        val dataId = DATA_ID_REGEX.find(html)?.groupValues?.get(1)?.trim()
        if (!dataId.isNullOrBlank()) return dataId
        return FILE_ID_REGEX.find(html)?.groupValues?.get(1)
    }

    private fun buildMegaPlayGetSourcesUrl(embedUrl: String, id: String): String {
        val parsed = runCatching { Url(embedUrl) }.getOrNull()
        val host = parsed?.host ?: "megaplay.buzz"
        val scheme = parsed?.protocol?.name ?: "https"
        val sParam = parsed?.parameters?.get("s")
        val suffix = if (sParam != null) "&s=${sParam.encodeURLQueryComponent()}" else ""
        return "$scheme://$host/stream/getSources?id=${id.encodeURLQueryComponent()}$suffix"
    }

    private fun processMegaPlaySource(enc: String?, source: String?): String? {
        var m3u8: String? = null
        var wasDecrypted = false

        if (!enc.isNullOrBlank()) {
            runCatching {
                val keyBytes = ByteArray(32)
                val keySrc = MEGAPLAY_AES_KEY.encodeToByteArray()
                keySrc.copyInto(keyBytes, 0, 0, keySrc.size.coerceAtMost(32))
                val iv = MEGAPLAY_AES_IV.encodeToByteArray()

                var b64 = enc.replace('-', '+').replace('_', '/')
                while (b64.length % 4 != 0) b64 += "="
                val encrypted = Base64.Mime.decode(b64)
                if (encrypted.isNotEmpty() && encrypted.size % 16 == 0) {
                    val decrypted = Crypto.aesCbcDecrypt(encrypted, keyBytes, iv).decodeToString()
                    FILE_JSON_REGEX.find(decrypted)?.let {
                        m3u8 = it.groupValues[1]
                        wasDecrypted = true
                    }
                }
            }
        }

        if (m3u8.isNullOrBlank()) m3u8 = source
        val url = m3u8 ?: return null

        if (!wasDecrypted || TOKEN_PARAM_REGEX.containsMatchIn(url)) return url
        val match = PATH_KEY_REGEX.find(url) ?: return url

        val pathKey = "${match.groupValues[1].lowercase()}/${match.groupValues[2].lowercase()}"
        val expiry = Clock.System.now().epochSeconds + 90
        val payload = "$expiry|$pathKey"

        return runCatching {
            val sigBytes = Crypto.hmacSha256(MEGAPLAY_TOKEN_SECRET.encodeToByteArray(), payload.encodeToByteArray())
            val sig = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(sigBytes)
            val payloadB64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
                .encode(payload.encodeToByteArray())
            val sep = if ('?' in url) '&' else '?'
            "$url${sep}token=$payloadB64.$sig"
        }.getOrDefault(url)
    }

    private suspend fun extractFromMegaPlay(embedUrl: String): ExtractedStream? {
        val host = runCatching { Url(embedUrl).host }.getOrDefault("megaplay.buzz")
        val pageResp = http.get(embedUrl) {
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header("X-Requested-With", "XMLHttpRequest")
            header("Referer", "https://$host/")
            header("User-Agent", USER_AGENT)
        }
        if (pageResp.status.value !in 200..299) return null
        val mediaId = parseMegaPlayMediaId(pageResp.bodyAsText()) ?: return null

        val apiResp = http.get(buildMegaPlayGetSourcesUrl(embedUrl, mediaId)) {
            header("Accept", "application/json,*/*")
            header("X-Requested-With", "XMLHttpRequest")
            header("Referer", embedUrl)
            header("User-Agent", USER_AGENT)
        }
        if (apiResp.status.value !in 200..299) return null
        val sourcesDto = json.decodeFromString<MegaPlaySourcesDto>(apiResp.bodyAsText())
        val m3u8 = processMegaPlaySource(sourcesDto.enc, sourcesDto.sources) ?: return null

        val subtitles = sourcesDto.tracks.orEmpty()
            .filter { it.label.isNotBlank() }
            .mapIndexed { idx, track ->
                Streamable(
                    id = "sub_$idx",
                    kind = Streamable.Kind.Subtitle,
                    label = track.label.ifBlank { "Subtitle" },
                    extras = mapOf("url" to track.file, "label" to track.label),
                )
            }

        return ExtractedStream(
            videoUrl = m3u8,
            headers = mapOf(
                "Referer" to "https://$host/",
                "Origin" to "https://$host",
                "User-Agent" to USER_AGENT,
            ),
            isHls = true,
            subtitles = subtitles,
        )
    }

    private suspend fun extractFromMewcdn(embedUrl: String): ExtractedStream? {
        val fragment = embedUrl.substringAfter("#").substringBefore("#").takeIf { it.isNotEmpty() }
            ?: return null
        val rawM3u8 = runCatching { Base64.Mime.decode(fragment).decodeToString().trim() }.getOrNull()
            ?: return null
        if (!rawM3u8.startsWith("http")) return null

        val hostMap = runCatching {
            val response = http.get(embedUrl) {
                header("Referer", embedUrl)
                header("User-Agent", USER_AGENT)
            }
            if (response.status.value !in 200..299) emptyMap()
            else parseHostMap(response.bodyAsText())
        }.getOrDefault(emptyMap())

        var m3u8 = rawM3u8
        for ((origin, proxy) in hostMap) {
            if (origin in m3u8) {
                m3u8 = m3u8.replace(origin, proxy)
                break
            }
        }

        return ExtractedStream(
            videoUrl = m3u8,
            headers = mapOf(
                "Referer" to "https://mewcdn.online/",
                "Origin" to "https://mewcdn.online",
                "User-Agent" to USER_AGENT,
            ),
            isHls = true,
        )
    }

    private fun parseHostMap(html: String): Map<String, String> {
        val mapMatch = HOST_MAP_REGEX.find(html) ?: return emptyMap()
        return HOST_ENTRY_REGEX.findAll(mapMatch.groupValues[1]).associate {
            it.groupValues[1] to it.groupValues[2]
        }
    }

    companion object {
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0"
        private const val MEGAPLAY_AES_KEY = "i?LMTAx0Q6,:}50U"
        private const val MEGAPLAY_AES_IV = "W0;27ToaUpl_P%'c"
        private const val MEGAPLAY_TOKEN_SECRET = "MpCdnT0k3n!9f2K#xQ7vL5mR8wN1pY4s"

        private val MEGAPLAY_HOST_REGEX = Regex("""megaplay\.[^/]+/stream/""", RegexOption.IGNORE_CASE)
        private val DATA_ID_REGEX = Regex("""data-id=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val FILE_ID_REGEX = Regex("""File\s+(\d+)""", RegexOption.IGNORE_CASE)
        private val FILE_JSON_REGEX = Regex(""""file"\s*:\s*"([^"]+)"""")
        private val TOKEN_PARAM_REGEX = Regex("""[?&]token=""", RegexOption.IGNORE_CASE)
        private val PATH_KEY_REGEX = Regex("""/([a-f0-9]{32})/([a-f0-9]{32})/""", RegexOption.IGNORE_CASE)
        private val HOST_MAP_REGEX = Regex("""var HOST_MAP\s*=\s*\{([^}]+)\}""")
        private val HOST_ENTRY_REGEX = Regex("""'([^']+)'\s*:\s*'([^']+)'""")
    }
}

internal fun ExtractedStream.toStreamMedia(): StreamMedia.Http = StreamMedia.Http(
    url = videoUrl,
    headers = headers,
    format = if (isHls) StreamMedia.Http.Format.Hls else StreamMedia.Http.Format.Auto,
    isVideo = true,
)
