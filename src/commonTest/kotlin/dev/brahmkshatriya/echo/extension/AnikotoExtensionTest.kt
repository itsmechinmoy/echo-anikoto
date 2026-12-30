package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.testing.textResponse
import dev.brahmkshatriya.echo.testing.test
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class AnikotoExtensionTest {

    @Test
    fun generatesNonEmptyVrf() {
        val vrf = AnikotoUtils.vrfEncrypt("one piece")
        assertTrue(vrf.isNotBlank())
    }

    @Test
    fun parsesAnimeListingHtml() {
        val html = """
            <div class="ani items">
              <div class="item">
                <div class="poster"><img data-src="https://cdn.example.com/1.jpg" /></div>
                <a class="name" href="/watch/one-piece">One Piece</a>
              </div>
            </div>
            <nav><ul class="pagination"><li class="active">1</li><li>2</li></ul></nav>
        """.trimIndent()

        val (albums, hasNext) = HtmlParsers.parseAnimeListing(html, "https://anikototv.bz")
        assertEquals(1, albums.size)
        assertEquals("/watch/one-piece", albums.first().id)
        assertEquals("One Piece", albums.first().title)
        assertTrue(hasNext)
    }

    @Test
    fun searchUsesVrfAndParsesResults() = runTest {
        anikoto.test(
            start = true,
            configure = {
                id = "anikoto"
                packageId = "dev.brahmkshatriya.echo.extension.anikoto"
                name = "Anikoto"
                version = "1.0.0"
                permissions { http("*") }
                http {
                    textResponse(
                        """<div class="ani items"><div class="item"><a class="name" href="/watch/naruto">Naruto</a></div></div>"""
                    )
                }
            },
        ) {
            val items = extension.searchResults("Naruto").items
                .filterIsInstance<StandardFeedItem.Media>()
                .map { it.item.title }

            assertEquals(listOf("Naruto"), items)
        }
    }
}
