package com.example.musica

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import kotlin.concurrent.thread

class TestFeedServer : AutoCloseable {
    private val server = ServerSocket(0)
    val url = "http://127.0.0.1:${server.localPort}/feed"
    @Volatile var feed = fixture()
    @Volatile var failFeed = false
    @Volatile var imageRequests = 0
    @Volatile var feedRequests = 0
    @Volatile var pageRequests = 0
    @Volatile var failPage = false
    @Volatile var imageOnPage = true
    private val worker = thread {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: java.net.SocketException) { break }
            socket.use {
                val reader = it.getInputStream().bufferedReader()
                val path = reader.readLine()?.split(" ")?.getOrNull(1)
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val isImage = path == "/image" || path == "/image2"
                val isPage = path == "/episode1" || path == "/episode2"
                if (isPage) pageRequests++
                if (!isImage && !isPage) feedRequests++
                if (isImage) imageRequests++
                val failed = (!isImage && !isPage && failFeed) || (isPage && failPage)
                val bytes = when {
                    failed -> "unavailable".toByteArray()
                    isImage -> imageBytes(path == "/image2")
                    isPage -> (if (imageOnPage) """<html><head><meta property="og:image" content="${if (path == "/episode2") "/image2" else "/image"}"></head></html>""" else "<html></html>").toByteArray()
                    else -> feed.toByteArray()
                }
                val status = if (failed) "503 Service Unavailable" else "200 OK"
                val output = it.getOutputStream()
                output.write("HTTP/1.1 $status\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                output.write(bytes)
                output.flush()
            }
        }
    }

    fun fixture(includeFirst: Boolean = true): String = """
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>
        <title>Fixture Show</title><description>Fixture description</description>
        <itunes:image href="/image" />
        ${if (includeFirst) """<item><title>Episode One</title><guid>one</guid><link>/episode1</link><pubDate>Sun, 13 Dec 2026 15:05:41 +0000</pubDate><itunes:duration>32:00</itunes:duration><enclosure url="/audio.mp3" type="audio/mpeg"/></item>""" else ""}
        <item><title>Episode Two</title><guid>two</guid><link>/episode2</link><pubDate>Sun, 06 Dec 2026 15:05:41 +0000</pubDate><enclosure url="/other.mp3"/></item>
        </channel></rss>
    """.trimIndent()

    private fun imageBytes(second: Boolean): ByteArray {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(if (second) android.graphics.Color.BLUE else android.graphics.Color.RED)
        return ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            bitmap.recycle()
            it.toByteArray()
        }
    }

    override fun close() {
        server.close()
        worker.join(3_000)
    }
}
