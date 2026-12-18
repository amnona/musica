package com.example.musica

import androidx.test.platform.app.InstrumentationRegistry
import com.example.musica.data.ProgramRepository
import com.example.musica.data.RssParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.UUID

class ProgramRepositoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var server: TestFeedServer
    private lateinit var repository: ProgramRepository
    private lateinit var databaseName: String

    @Before fun setup() {
        server = TestFeedServer()
        databaseName = "repo-${UUID.randomUUID()}.db"
        repository = ProgramRepository(context, databaseName, listOf(server.url))
    }

    @After fun cleanup() {
        repository.close()
        context.deleteDatabase(databaseName)
        context.deleteFile("backup-$databaseName.json")
        server.close()
    }

    @Test fun refreshPersistsMergesAndDeletesCatalogAndArtwork() = runBlocking {
        var show = repository.refresh().single()
        assertEquals("Fixture Show", show.title)
        assertEquals(listOf("Episode One", "Episode Two"), show.episodes.map { it.title })
        assertEquals("http://127.0.0.1:${java.net.URI(server.url).port}/audio.mp3", show.episodes.first().streamUrl)
        assertEquals(1920, show.episodes.first().durationSeconds)
        assertNull(show.episodes.last().durationSeconds)
        assertNotNull(show.artwork)
        assertEquals(1, server.imageRequests)
        val initialArtwork = show.artwork!!
        show = repository.refresh().single()
        assertEquals(1, server.imageRequests)
        assertTrue(initialArtwork.contentEquals(show.artwork))
        server.failPage = true
        show = repository.refresh().single()
        assertTrue(show.refreshFailed)
        assertTrue(initialArtwork.contentEquals(show.artwork))
        server.failPage = false
        server.feed = server.fixture(includeFirst = false)
        show = repository.refresh().single()
        assertEquals(2, show.episodes.size)
        assertEquals(2, server.imageRequests)
        assertFalse(initialArtwork.contentEquals(show.artwork))
        server.failFeed = true
        show = repository.refresh().single()
        assertTrue(show.refreshFailed)
        assertEquals(2, show.episodes.size)
        assertNotNull(show.artwork)
        repository.close()
        repository = ProgramRepository(context, databaseName, emptyList())
        assertEquals(2, repository.load().single().episodes.size)
        assertTrue(repository.remove(show.id).isEmpty())
        val db = context.openOrCreateDatabase(databaseName, 0, null)
        db.rawQuery("SELECT count(*) FROM episodes", null).use {
            assertTrue(it.moveToFirst())
            assertEquals(0, it.getInt(0))
        }

        db.close()
    }

    @Test fun itemArtworkIsPreferredAndMissingArtworkDoesNotUseChannelImage() = runBlocking {
        server.feed = server.fixture().replace("<link>/episode1</link>", """<link>/episode1</link><itunes:image href="/image2" />""")
        val show = repository.refresh().single()
        assertNotNull(show.artwork)
        assertEquals(0, server.pageRequests)
        assertEquals(android.graphics.Color.BLUE, android.graphics.BitmapFactory.decodeByteArray(show.artwork, 0, show.artwork!!.size).getPixel(0, 0))
        server.feed = server.fixture()
        server.imageOnPage = false
        val withoutImage = repository.refresh().single()
        assertNull(withoutImage.artwork)
        assertFalse(withoutImage.refreshFailed)
    }

    @Test fun refreshOnlyUpdatesRequestedProgram() = runBlocking {
        val programs = repository.save(null, "${server.url}?second", null)
        repository.refresh()
        val before = server.feedRequests
        repository.refresh(programs.first().id)
        assertEquals(before + 1, server.feedRequests)
        assertEquals(2, repository.load().size)
    }

    @Test fun parserRejectsInvalidAddressesAndParsesFeedArtwork() {
        assertNull(RssParser.resolveHttp("bad url", "bad url"))
        assertNull(RssParser.resolveHttp(server.url, "file:///etc/passwd"))
        val feed = RssParser.parse(server.fixture().byteInputStream(), server.url)
        assertEquals(server.url.replace("/feed", "/image"), feed.imageUrl)
        assertEquals(2, feed.episodes.size)
    }

    @Test fun namesCanBeCustomizedAndChangingSourceClearsOldData() = runBlocking {
        var show = repository.refresh().single()
        show = repository.save(show.id, show.url, "My show").single()
        assertEquals("My show", show.title)
        assertEquals(2, show.episodes.size)
        show = repository.save(show.id, "$url/another", null).single()
        assertEquals("$url/another", show.title)
        assertTrue(show.episodes.isEmpty())
        assertNull(show.artwork)
    }

    @Test fun newProgramUsesFeedTitleUnlessCustomNameIsProvided() = runBlocking {
        val created = repository.save(null, "${server.url}?second", "Second program")
        assertEquals(2, created.size)
        val refreshed = repository.refresh()
        val added = refreshed.single { it.url.endsWith("?second") }
        assertEquals("Second program", added.title)
        assertEquals("Fixture Show", added.feedTitle)
        assertEquals(2, added.episodes.size)
        val renamed = repository.save(added.id, added.url, null).single { it.id == added.id }
        assertEquals("Fixture Show", renamed.title)
    }

    @Test fun customArtworkSurvivesRefreshAndExplicitFetchResumesAutomaticArtwork() = runBlocking {
        var show = repository.refresh().single()
        val chosen = repository.fetchArtwork(server.url)
        show = repository.save(show.id, show.url, null, ProgramRepository.ImageChange.Chosen(chosen, true)).single()
        server.feed = server.fixture(includeFirst = false)
        val imageRequests = server.imageRequests
        show = repository.refresh().single()
        assertTrue(show.customArtwork)
        assertTrue(chosen.contentEquals(show.artwork))
        assertEquals(imageRequests, server.imageRequests)
        assertEquals(2, show.episodes.size)
        show = repository.save(show.id, "${server.url}?updated", null).single()
        assertTrue(show.customArtwork)
        assertTrue(chosen.contentEquals(show.artwork))
        show = repository.refresh().single()
        assertTrue(show.customArtwork)
        val fetched = repository.fetchArtwork(server.url)
        assertFalse(chosen.contentEquals(fetched))
        show = repository.save(show.id, show.url, null, ProgramRepository.ImageChange.Chosen(fetched, false)).single()
        assertFalse(show.customArtwork)
        server.feed = server.fixture()
        show = repository.refresh().single()
        assertTrue(chosen.contentEquals(show.artwork))
    }

    @Test fun programSettingsRestoreWithoutCachedEpisodes() = runBlocking {
        val first = repository.refresh().single()
        val artwork = repository.fetchArtwork(server.url)
        val second = repository.save(null, "${server.url}?second", "Second", ProgramRepository.ImageChange.Chosen(artwork, true)).last()
        repository.move(second.id, -1)
        repository.close()
        context.deleteDatabase(databaseName)
        repository = ProgramRepository(context, databaseName, emptyList())
        val restored = repository.load()
        assertEquals(listOf(second.id, first.id), restored.map { it.id })
        assertEquals("Second", restored.first().customName)
        assertTrue(restored.first().customArtwork)
        assertArrayEquals(artwork, restored.first().artwork)
        assertTrue(restored.all { it.episodes.isEmpty() })
        restored.forEach { repository.remove(it.id) }
        repository.close()
        context.deleteDatabase(databaseName)
        repository = ProgramRepository(context, databaseName)
        assertTrue(repository.load().isEmpty())
    }

    @Test fun migrationPreservesExistingProgramOrder() = runBlocking {
        repository.close()
        context.deleteDatabase(databaseName)
        context.openOrCreateDatabase(databaseName, 0, null).use { db ->
            db.execSQL("CREATE TABLE programs (id TEXT PRIMARY KEY, url TEXT NOT NULL UNIQUE, custom_name TEXT, feed_title TEXT, description TEXT, image_url TEXT, artwork BLOB, image_episode_key TEXT, refresh_failed INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE episodes (program_id TEXT NOT NULL REFERENCES programs(id) ON DELETE CASCADE, key TEXT NOT NULL, title TEXT NOT NULL, published TEXT, published_at INTEGER, stream_url TEXT, duration INTEGER, PRIMARY KEY (program_id, key))")
            db.execSQL("INSERT INTO programs (id, url) VALUES ('z', 'https://example.com/first'), ('a', 'https://example.com/second')")
            db.version = 3
        }
        repository = ProgramRepository(context, databaseName, emptyList())
        assertEquals(listOf("z", "a"), repository.load().map { it.id })
        assertEquals(listOf("a", "z"), repository.move("a", -1).map { it.id })
        repository.close()
        repository = ProgramRepository(context, databaseName, emptyList())
        assertEquals(listOf("a", "z"), repository.load().map { it.id })
    }

    private val url get() = server.url

    @Test fun defaultSourcesAreSeededOnlyOnce() = runBlocking {
        repository.close()
        context.deleteDatabase(databaseName)
        repository = ProgramRepository(context, databaseName)
        val sources = repository.load()
        assertEquals(
            listOf("https://www.kzradio.net/shows/funintended/feed", "https://www.kzradio.net/shows/goldman/feed"),
            sources.map { it.url }
        )
        repository.remove(sources.first().id)
        repository.close()
        repository = ProgramRepository(context, databaseName)
        assertEquals(listOf(sources.last().url), repository.load().map { it.url })
    }
}
