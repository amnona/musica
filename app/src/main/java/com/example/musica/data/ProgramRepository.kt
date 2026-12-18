package com.example.musica.data

import android.content.ContentValues
import android.content.Context
import android.app.backup.BackupManager
import android.net.Uri
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.AtomicFile
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import org.jsoup.Jsoup
import org.json.JSONArray
import org.json.JSONObject

class ProgramRepository(
    context: Context,
    databaseName: String = "programs.db",
    defaultUrls: List<String> = DEFAULT_URLS
) {
    private val appContext = context.applicationContext
    private val snapshot = AtomicFile(File(appContext.filesDir, "backup-$databaseName.json"))
    private val helper = Database(context.applicationContext, databaseName, defaultUrls, snapshot)
    private val mutex = Mutex()

    fun close() = helper.close()

    suspend fun load(): List<Show> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val db = helper.writableDatabase
            writeBackup(db)
            readShows(db)
        }
    }

    suspend fun save(id: String?, url: String, name: String?, image: ImageChange = ImageChange.Keep): List<Show> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                val oldUrl = id?.let { existingId ->
                    db.rawQuery("SELECT url, custom_artwork FROM programs WHERE id = ?", arrayOf(existingId)).use {
                        if (it.moveToFirst()) it.getString(0) to (it.getInt(1) != 0) else throw IllegalStateException("Program no longer exists")
                    }
                }
                val values = ContentValues().apply {
                    put("url", url)
                    put("custom_name", name)
                    if (oldUrl?.first != url) {
                        putNull("feed_title")
                        putNull("description")
                        putNull("image_url")
                        if (oldUrl?.second != true) putNull("artwork")
                        putNull("image_episode_key")
                        put("refresh_failed", 0)
                        if (oldUrl?.second != true) put("custom_artwork", 0)
                    }
                    when (image) {
                        ImageChange.Keep -> Unit
                        is ImageChange.Chosen -> {
                            put("artwork", image.bytes)
                            put("custom_artwork", if (image.custom) 1 else 0)
                            putNull("image_url")
                            putNull("image_episode_key")
                        }
                    }
                    if (id == null) {
                        db.rawQuery("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM programs", null).use {
                            it.moveToFirst()
                            put("sort_order", it.getLong(0))
                        }
                    }
                }
                if (id == null) {
                    values.put("id", UUID.randomUUID().toString())
                    db.insertOrThrow("programs", null, values)
                } else {
                    db.update("programs", values, "id = ?", arrayOf(id))
                    if (oldUrl?.first != url) db.delete("episodes", "program_id = ?", arrayOf(id))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            writeBackup(db)
            readShows(db)
        }
    }

    suspend fun remove(id: String): List<Show> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val db = helper.writableDatabase
            db.delete("programs", "id = ?", arrayOf(id))
            writeBackup(db)
            readShows(db)
        }
    }

    suspend fun refresh(programId: String? = null): List<Show> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val db = helper.writableDatabase
            val sources = db.rawQuery(
                "SELECT id, url, image_url, artwork IS NOT NULL, image_episode_key, custom_artwork FROM programs" +
                    if (programId != null) " WHERE id = ?" else "",
                programId?.let { arrayOf(it) }
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(Source(cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getInt(3) != 0, cursor.getString(4), cursor.getInt(5) != 0))
                }
            }
            for (source in sources) {
                try {
                    val feed = download(source.url, MAX_FEED_BYTES) { RssParser.parse(it.inputStream(), source.url) }
                    var imageFailed = false
                    val latest = feed.episodes.maxByOrNull { it.publishedAt ?: Long.MIN_VALUE }
                    var imageUrl: String? = null
                    var artwork: ByteArray? = null
                    if (!source.customArtwork) try {
                        imageUrl = latest?.imageUrl ?: latest?.pageUrl?.let { page ->
                            download(page, MAX_PAGE_BYTES) { bytes ->
                                val document = Jsoup.parse(bytes.inputStream(), null, page)
                                val image = document.selectFirst("meta[property=og:image], meta[name=twitter:image]")
                                    ?.attr("content")
                                RssParser.resolveHttp(page, image)
                            }
                        }
                        if (imageUrl != null && (imageUrl != source.imageUrl || !source.hasArtwork || source.imageEpisodeKey != latest?.key)) {
                            artwork = download(imageUrl, MAX_IMAGE_BYTES, ::resizeImage)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Unable to retrieve latest episode artwork", e)
                        imageFailed = true
                    }
                    db.beginTransaction()
                    try {
                        val values = ContentValues().apply {
                            put("feed_title", feed.title)
                            put("description", android.text.Html.fromHtml(feed.description, android.text.Html.FROM_HTML_MODE_COMPACT).toString().trim())
                            put("refresh_failed", if (imageFailed) 1 else 0)
                            if (artwork != null) {
                                put("image_url", imageUrl)
                                put("artwork", artwork)
                                put("image_episode_key", latest?.key)
                            } else if (!source.customArtwork && !imageFailed && imageUrl == null) {
                                putNull("image_url")
                                putNull("artwork")
                                putNull("image_episode_key")
                            }
                        }
                        db.update("programs", values, "id = ?", arrayOf(source.id))
                        feed.episodes.forEach { episode ->
                            val episodeValues = ContentValues().apply {
                                put("program_id", source.id)
                                put("key", episode.key)
                                put("title", episode.title)
                                put("published", episode.date)
                                put("published_at", episode.publishedAt)
                                put("stream_url", episode.streamUrl)
                                put("duration", episode.durationSeconds)
                            }
                            db.insertWithOnConflict("episodes", null, episodeValues, SQLiteDatabase.CONFLICT_REPLACE)
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to refresh program feed", e)
                    db.update("programs", ContentValues().apply { put("refresh_failed", 1) }, "id = ?", arrayOf(source.id))
                }
            }
            readShows(db)
        }
    }

    private fun readShows(db: SQLiteDatabase): List<Show> {
        val result = mutableListOf<Show>()
        db.rawQuery("SELECT id, url, custom_name, feed_title, description, artwork, refresh_failed, custom_artwork FROM programs ORDER BY sort_order, rowid", null).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val episodes = db.rawQuery(
                    "SELECT key, title, published, stream_url, duration FROM episodes WHERE program_id = ? ORDER BY published_at DESC, rowid DESC",
                    arrayOf(id)
                ).use { items ->
                    buildList {
                        while (items.moveToNext()) {
                            add(Episode(
                                id = "$id:${items.getString(0)}",
                                title = items.getString(1),
                                description = items.getString(2) ?: "",
                                streamUrl = items.getString(3),
                                durationSeconds = if (items.isNull(4)) null else items.getInt(4)
                            ))
                        }
                    }
                }
                result.add(Show(id, cursor.getString(1), cursor.getString(2), cursor.getString(3), cursor.getString(4) ?: "", cursor.getBlob(5), episodes, cursor.getInt(6) != 0, cursor.getInt(7) != 0))
            }
        }
        return result
    }

    suspend fun move(id: String, offset: Int): List<Show> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                val ids = db.rawQuery("SELECT id FROM programs ORDER BY sort_order, rowid", null).use {
                    buildList { while (it.moveToNext()) add(it.getString(0)) }.toMutableList()
                }
                val from = ids.indexOf(id)
                val to = from + offset
                require(from >= 0 && to in ids.indices)
                ids.add(to, ids.removeAt(from))
                ids.forEachIndexed { index, programId ->
                    db.update("programs", ContentValues().apply { put("sort_order", index) }, "id = ?", arrayOf(programId))
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            writeBackup(db)
            readShows(db)
        }
    }

    private fun writeBackup(db: SQLiteDatabase) {
        val programs = JSONArray()
        db.rawQuery("SELECT id, url, custom_name, custom_artwork, artwork FROM programs ORDER BY sort_order, rowid", null).use {
            while (it.moveToNext()) {
                programs.put(JSONObject().apply {
                    put("id", it.getString(0))
                    put("url", it.getString(1))
                    if (!it.isNull(2)) put("name", it.getString(2))
                    if (it.getInt(3) != 0 && !it.isNull(4)) {
                        put("artwork", Base64.encodeToString(it.getBlob(4), Base64.NO_WRAP))
                    }
                })
            }
        }
        val output = snapshot.startWrite()
        try {
            output.write(programs.toString().toByteArray(Charsets.UTF_8))
            snapshot.finishWrite(output)
        } catch (e: IOException) {
            snapshot.failWrite(output)
            throw e
        }
        BackupManager.dataChanged(appContext.packageName)
    }

    suspend fun fetchArtwork(url: String): ByteArray = withContext(Dispatchers.IO) {
        val feed = download(url, MAX_FEED_BYTES) { RssParser.parse(it.inputStream(), url) }
        val latest = feed.episodes.maxByOrNull { it.publishedAt ?: Long.MIN_VALUE }
            ?: throw IOException("The feed has no episodes.")
        val imageUrl = latest.imageUrl ?: latest.pageUrl?.let { page ->
            download(page, MAX_PAGE_BYTES) { bytes ->
                val doc = Jsoup.parse(bytes.inputStream(), null, page)
                RssParser.resolveHttp(page, doc.selectFirst("meta[property=og:image], meta[name=twitter:image]")?.attr("content"))
            }
        } ?: throw IOException("The latest episode has no image.")
        download(imageUrl, MAX_IMAGE_BYTES, ::resizeImage)
    }

    suspend fun loadArtwork(uri: Uri): ByteArray = withContext(Dispatchers.IO) {
        val bytes = appContext.contentResolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > MAX_IMAGE_BYTES) throw IOException("Image exceeds 5 MB.")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: throw IOException("Could not open selected image.")
        resizeImage(bytes)
    }

    private fun <T> download(url: String, limit: Int, process: (ByteArray) -> T): T {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 20_000
        connection.setRequestProperty("User-Agent", "Musica/1.0")
        try {
            if (connection.responseCode !in 200..299) throw IOException("HTTP ${connection.responseCode}")
            val bytes = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (bytes.size() + count > limit) throw IOException("Response exceeds size limit")
                    bytes.write(buffer, 0, count)
                }
            }
            return process(bytes.toByteArray())
        } finally {
            connection.disconnect()
        }
    }

    private fun resizeImage(bytes: ByteArray): ByteArray {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) throw IOException("Invalid artwork image")
        var sample = 1
        while (options.outWidth / sample > 512 || options.outHeight / sample > 512) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IOException("Invalid artwork image")
        return try {
            ByteArrayOutputStream().use {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("Unable to save artwork")
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    sealed interface ImageChange {
        data object Keep : ImageChange
        data class Chosen(val bytes: ByteArray, val custom: Boolean) : ImageChange
    }

    private data class Source(val id: String, val url: String, val imageUrl: String?, val hasArtwork: Boolean, val imageEpisodeKey: String?, val customArtwork: Boolean)

    private class Database(context: Context, name: String, private val defaultUrls: List<String>, private val snapshot: AtomicFile) : SQLiteOpenHelper(context, name, null, 4) {
        override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE programs (id TEXT PRIMARY KEY, url TEXT NOT NULL UNIQUE, custom_name TEXT, feed_title TEXT, description TEXT, image_url TEXT, artwork BLOB, image_episode_key TEXT, refresh_failed INTEGER NOT NULL DEFAULT 0, sort_order INTEGER NOT NULL DEFAULT 0, custom_artwork INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE episodes (program_id TEXT NOT NULL REFERENCES programs(id) ON DELETE CASCADE, key TEXT NOT NULL, title TEXT NOT NULL, published TEXT, published_at INTEGER, stream_url TEXT, duration INTEGER, PRIMARY KEY (program_id, key))")
            if (snapshot.baseFile.exists() || File(snapshot.baseFile.path + ".bak").exists()) {
                val programs = JSONArray(snapshot.readFully().toString(Charsets.UTF_8))
                for (index in 0 until programs.length()) {
                    val program = programs.getJSONObject(index)
                    db.insertOrThrow("programs", null, ContentValues().apply {
                        put("id", program.getString("id"))
                        put("url", program.getString("url"))
                        if (program.has("name")) put("custom_name", program.getString("name"))
                        if (program.has("artwork")) {
                            put("artwork", Base64.decode(program.getString("artwork"), Base64.NO_WRAP))
                            put("custom_artwork", 1)
                        }
                        put("sort_order", index)
                    })
                }
            } else {
                defaultUrls.forEachIndexed { index, url ->
                    db.insertOrThrow("programs", null, ContentValues().apply {
                        put("id", UUID.randomUUID().toString())
                        put("url", url)
                        put("sort_order", index)
                    })
                }
            }
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) db.execSQL("ALTER TABLE episodes ADD COLUMN published_at INTEGER")
            if (oldVersion < 3) db.execSQL("ALTER TABLE programs ADD COLUMN image_episode_key TEXT")
            if (oldVersion < 4) {
                db.execSQL("ALTER TABLE programs ADD COLUMN sort_order INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE programs SET sort_order = rowid")
                db.execSQL("ALTER TABLE programs ADD COLUMN custom_artwork INTEGER NOT NULL DEFAULT 0")
            }
        }
    }

    companion object {
        private const val TAG = "ProgramRepository"
        private const val MAX_FEED_BYTES = 10 * 1024 * 1024
        private const val MAX_IMAGE_BYTES = 5 * 1024 * 1024
        private const val MAX_PAGE_BYTES = 2 * 1024 * 1024
        private val DEFAULT_URLS = listOf(
            "https://www.kzradio.net/shows/funintended/feed",
            "https://www.kzradio.net/shows/goldman/feed"
        )
    }
}
