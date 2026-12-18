package com.example.musica.data

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.net.URI
import java.net.URISyntaxException
import java.text.SimpleDateFormat
import java.util.Locale

data class FeedEpisode(
    val key: String,
    val title: String,
    val date: String,
    val publishedAt: Long?,
    val pageUrl: String?,
    val imageUrl: String?,
    val streamUrl: String?,
    val durationSeconds: Int?
)

data class Feed(val title: String, val description: String, val imageUrl: String?, val episodes: List<FeedEpisode>)

object RssParser {
    private const val ITUNES = "http://www.itunes.com/dtds/podcast-1.0.dtd"

    fun parse(input: InputStream, sourceUrl: String): Feed {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(input, null)
        var channelDepth = -1
        var title = ""
        var description = ""
        var image: String? = null
        var itunesImage: String? = null
        val episodes = mutableListOf<FeedEpisode>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG) continue
            if (parser.name == "channel" && parser.namespace.isNullOrEmpty()) {
                channelDepth = parser.depth
            } else if (channelDepth > 0 && parser.depth == channelDepth + 1) {
                when {
                    parser.name == "title" && parser.namespace.isNullOrEmpty() -> title = parser.nextText().trim()
                    parser.name == "description" && parser.namespace.isNullOrEmpty() -> description = parser.nextText().trim()
                    parser.name == "image" && parser.namespace == ITUNES ->
                        itunesImage = resolveHttp(sourceUrl, parser.getAttributeValue(null, "href"))
                    parser.name == "image" && parser.namespace.isNullOrEmpty() -> image = readImage(parser, sourceUrl)
                    parser.name == "item" && parser.namespace.isNullOrEmpty() -> readItem(parser, sourceUrl)?.let(episodes::add)
                }
            }
        }
        require(channelDepth > 0 && title.isNotBlank()) { "RSS channel title is missing" }
        return Feed(title, description, itunesImage ?: image, episodes.distinctBy { it.key })
    }

    private fun readImage(parser: XmlPullParser, sourceUrl: String): String? {
        val depth = parser.depth
        var url: String? = null
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == depth) break
            if (parser.eventType == XmlPullParser.START_TAG && parser.depth == depth + 1 && parser.name == "url") {
                url = resolveHttp(sourceUrl, parser.nextText())
            }
        }
        return url
    }

    private fun readItem(parser: XmlPullParser, sourceUrl: String): FeedEpisode? {
        val depth = parser.depth
        var title = ""
        var guid = ""
        var link = ""
        var date = ""
        var stream: String? = null
        var duration: Int? = null
        var image: String? = null
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == depth) break
            if (parser.eventType != XmlPullParser.START_TAG || parser.depth != depth + 1) continue
            when {
                parser.name == "title" && parser.namespace.isNullOrEmpty() -> title = parser.nextText().trim()
                parser.name == "guid" && parser.namespace.isNullOrEmpty() -> guid = parser.nextText().trim()
                parser.name == "link" && parser.namespace.isNullOrEmpty() -> link = parser.nextText().trim()
                parser.name == "pubDate" && parser.namespace.isNullOrEmpty() -> date = parser.nextText().trim()
                parser.name == "enclosure" && parser.namespace.isNullOrEmpty() ->
                    stream = resolveHttp(sourceUrl, parser.getAttributeValue(null, "url"))
                parser.name == "duration" && parser.namespace == ITUNES -> duration = parseDuration(parser.nextText())
                parser.name == "image" && parser.namespace == ITUNES ->
                    image = resolveHttp(sourceUrl, parser.getAttributeValue(null, "href"))
                parser.name == "thumbnail" && parser.namespace == "http://search.yahoo.com/mrss/" ->
                    if (image == null) image = resolveHttp(sourceUrl, parser.getAttributeValue(null, "url"))
                parser.name == "content" && parser.namespace == "http://search.yahoo.com/mrss/" &&
                    (parser.getAttributeValue(null, "medium") == "image" || parser.getAttributeValue(null, "type")?.startsWith("image/") == true) ->
                    if (image == null) image = resolveHttp(sourceUrl, parser.getAttributeValue(null, "url"))
            }
        }
        val key = guid.ifBlank { stream ?: link }
        val publishedAt = try {
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).apply { isLenient = false }.parse(date)?.time
        } catch (_: java.text.ParseException) {
            null
        }
        return if (key.isNotBlank() && title.isNotBlank()) FeedEpisode(key, title, date, publishedAt, resolveHttp(sourceUrl, link), image, stream, duration) else null
    }

    private fun parseDuration(value: String): Int? {
        val parts = value.trim().split(':')
        if (parts.size !in 1..3) return null
        val numbers = parts.map { it.toLongOrNull() ?: return null }
        if (numbers.any { it < 0 } || numbers.drop(1).any { it >= 60 }) return null
        val seconds = numbers.fold(0L) { total, part ->
            if (total > Int.MAX_VALUE / 60) return null
            total * 60 + part
        }
        return seconds.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
    }

    fun resolveHttp(base: String, value: String?): String? {
        if (value.isNullOrBlank()) return null
        return try {
            val uri = URI(base).resolve(value.trim())
            uri.takeIf { it.scheme?.lowercase() in listOf("http", "https") && !it.host.isNullOrBlank() }?.toString()
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: URISyntaxException) {
            null
        }
    }
}
