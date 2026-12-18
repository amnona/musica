package com.example.musica

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import com.example.musica.data.ProgramRepository
import com.example.musica.data.DlnaDevice
import com.example.musica.dlna.DeviceClient
import com.example.musica.dlna.DeviceStatus
import com.example.musica.dlna.DiscoveryResult
import com.example.musica.dlna.DlnaException
import com.example.musica.ui.MusicaApp
import com.example.musica.ui.theme.MusicaTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class MusicaAppTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var server: TestFeedServer
    private lateinit var repository: ProgramRepository
    private lateinit var databaseName: String
    private lateinit var player: FakeDeviceClient

    @Before
    fun setup() {
        server = TestFeedServer()
        databaseName = "ui-${UUID.randomUUID()}.db"
        repository = ProgramRepository(context, databaseName, listOf(server.url))
        check(context.getSharedPreferences("dlna_devices", android.content.Context.MODE_PRIVATE).edit().clear().commit())
        player = FakeDeviceClient()
        compose.setContent { MusicaTheme { MusicaApp(repository, player) } }
        compose.waitUntil(20_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("Fixture Show")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @After
    fun cleanup() {
        server.close()
        repository.close()
        context.deleteDatabase(databaseName)
        context.deleteFile("backup-$databaseName.json")
    }

    @Test
    fun browsingAndPlayerStayInSync() {
        compose.onNodeWithText("Nothing selected").assertIsDisplayed()
        compose.onNodeWithContentDescription("Play").assertIsNotEnabled()
        compose.onNodeWithText("Fixture Show").performClick()
        compose.onNodeWithText("Episode One").performClick()
        compose.onNodeWithText("Select a playback device before playing an episode.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Playback devices").performClick()
        compose.onNodeWithText("Scan").performClick()
        compose.onNodeWithText("Kitchen").performClick()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Device: Choose device").performClick()
        compose.onNodeWithText("Kitchen").performClick()
        compose.onNodeWithText("Episode One").performClick()
        compose.waitUntil(5_000) { player.playedUrl != null }
        compose.waitUntil(5_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Pause")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Pause").performClick()
        compose.waitUntil(5_000) { player.paused }
        compose.onNodeWithContentDescription("Seek forward 30 seconds").performClick()
        compose.waitUntil(5_000) { player.seekTo == 30 }
        compose.onNodeWithText("0:30 / 32:00").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Episode One").assertIsDisplayed()
    }

    @Test
    fun programsCanBeEditedAndRemoved() {
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Programs").performClick()
        compose.onNodeWithContentDescription("Edit Fixture Show").performClick()
        compose.onNodeWithText("Name (optional)").performTextInput("Custom name")
        compose.onNodeWithText("Save program").performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("Custom name")).fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithContentDescription("Remove Custom name").performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("No programs. Add one in Settings.")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Add program").performClick()
        compose.onNodeWithText("RSS address").performTextClearance()
        compose.onNodeWithText("RSS address").performTextInput("invalid url")
        compose.onNodeWithText("Enter a valid HTTP or HTTPS address.").assertIsDisplayed()
        compose.onNodeWithText("Save program").assertIsNotEnabled()
    }

    @Test
    fun addProgramHasSeparateEditorAndFetchesArtwork() {
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Programs").performClick()
        compose.onNodeWithContentDescription("Add program").performClick()
        compose.onNodeWithText("RSS address").performTextInput("${server.url}?second")
        val before = server.imageRequests
        compose.onNodeWithText("Fetch image from RSS").performClick()
        compose.waitUntil(20_000) { server.imageRequests > before }
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasText("Save program") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Save program").performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("${server.url}?second")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun episodeScreenRefreshesSelectedFeed() {
        compose.onNodeWithText("Fixture Show").performClick()
        val before = server.feedRequests
        server.feed = server.fixture().replace("Episode One", "Updated Episode")
        compose.onNodeWithText("Refresh").performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("Updated Episode")).fetchSemanticsNodes().isNotEmpty()
        }
        org.junit.Assert.assertTrue(server.feedRequests > before)
    }

    @Test
    fun playbackDeviceManagementRemainsAccessible() {
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Playback devices").performClick()
        compose.onNodeWithText("Scan").performClick()
        compose.onNodeWithText("Kitchen").performClick()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Device: Choose device").performClick()
        compose.onNodeWithText("Kitchen").performClick()
        compose.onNodeWithText("Device: Kitchen").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Playback devices").performClick()
        compose.onNodeWithText("Kitchen").performClick()
        compose.onNodeWithText("Device: Choose device").assertIsDisplayed()
    }

    @Test
    fun playbackErrorsAreVisible() {
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Playback devices").performClick()
        compose.onNodeWithText("Scan").performClick()
        compose.onNodeWithText("Kitchen").performClick()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Device: Choose device").performClick()
        compose.onNodeWithText("Kitchen").performClick()
        player.failPlay = true
        compose.onNodeWithText("Fixture Show").performClick()
        compose.onNodeWithText("Episode One").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("Starting playback on Kitchen failed: Device not responding", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun missingIncludedDeviceIsKeptAfterRescan() {
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Playback devices").performClick()
        compose.onNodeWithText("Scan").performClick()
        compose.onNodeWithText("Kitchen").performClick()
        player.discovered = emptyList()
        compose.onNodeWithText("Scan").performClick()
        compose.onNodeWithText("Not found in the last scan; it may be unavailable.").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Device: Choose device").performClick()
        compose.onNodeWithText("Kitchen").assertIsDisplayed()
    }
}

private class FakeDeviceClient : DeviceClient {
    val device = DlnaDevice("uuid:kitchen", "Kitchen", "http://127.0.0.1/device", "transport", "http://127.0.0.1/control", "rendering", "http://127.0.0.1/volume")
    @Volatile var playedUrl: String? = null
    @Volatile var paused = false
    @Volatile var seekTo: Int? = null
    @Volatile var failPlay = false
    @Volatile var discovered = listOf(device)
    override suspend fun scan() = DiscoveryResult(discovered, emptyList())
    override suspend fun play(device: DlnaDevice, url: String, title: String) {
        if (failPlay) throw DlnaException("Device not responding")
        playedUrl = url
    }
    override suspend fun pause(device: DlnaDevice) { paused = true }
    override suspend fun resume(device: DlnaDevice) { paused = false }
    override suspend fun seek(device: DlnaDevice, seconds: Int) { seekTo = seconds }
    override suspend fun setVolume(device: DlnaDevice, volume: Int) = Unit
    override suspend fun status(device: DlnaDevice) = DeviceStatus(!paused && playedUrl != null, seekTo ?: 0, 1920, 50, playedUrl)
}
