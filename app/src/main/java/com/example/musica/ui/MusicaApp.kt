package com.example.musica.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.musica.R
import com.example.musica.data.Episode
import com.example.musica.data.DevicePreferences
import com.example.musica.data.DeviceSettings
import com.example.musica.data.DlnaDevice
import com.example.musica.data.ProgramRepository
import com.example.musica.data.RssParser
import com.example.musica.data.Show
import com.example.musica.player.DemoPlayerState
import com.example.musica.dlna.DeviceClient
import com.example.musica.dlna.DlnaClient
import com.example.musica.dlna.DlnaException
import com.example.musica.ui.theme.MusicaTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import android.graphics.BitmapFactory
import android.util.Log
import android.os.Build
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

private val playerSaver = listSaver<DemoPlayerState, Any>(
    save = { listOf(it.episodeId.orEmpty(), it.isPlaying, it.positionSeconds, it.volume) },
    restore = {
        DemoPlayerState(
            episodeId = (it[0] as String).ifEmpty { null },
            isPlaying = it[1] as Boolean,
            positionSeconds = it[2] as Int,
            volume = it[3] as Float
        )
    }
)

private enum class SettingsPage { MENU, DEVICES, PROGRAMS, PROGRAM_EDITOR }

@Composable
fun MusicaApp(repository: ProgramRepository? = null, deviceClient: DeviceClient? = null) {
    var selectedShowId by rememberSaveable { mutableStateOf<String?>(null) }
    var settingsPage by rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    var editingProgramId by rememberSaveable { mutableStateOf<String?>(null) }
    var player by rememberSaveable(stateSaver = playerSaver) { mutableStateOf(DemoPlayerState()) }
    val context = LocalContext.current
    val devicePreferences = remember(context) { DevicePreferences(context) }
    val dlna = remember(context, deviceClient) { deviceClient ?: DlnaClient(context) }
    val playerMutex = remember { Mutex() }
    val programRepository = remember(context, repository) { repository ?: ProgramRepository(context) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var shows by remember { mutableStateOf<List<Show>>(emptyList()) }
    var programsLoaded by remember { mutableStateOf(false) }
    var activeRefreshes by remember { mutableStateOf(0) }
    val refreshing = activeRefreshes > 0
    var programSaveFailed by remember { mutableStateOf(false) }
    var devices by remember(devicePreferences) { mutableStateOf(devicePreferences.load()) }
    var saveFailed by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var playerError by remember { mutableStateOf<String?>(null) }
    var playerBusy by remember { mutableStateOf(false) }
    var deviceVolume by remember { mutableStateOf<Int?>(null) }
    var devicePosition by remember { mutableStateOf<Int?>(null) }
    var deviceDuration by remember { mutableStateOf<Int?>(null) }
    var pendingPermissionAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingPermissionAction
        pendingPermissionAction = null
        if (granted) {
            scanError = null
            playerError = null
            action?.invoke()
        } else {
            val message = context.getString(R.string.local_network_denied)
            scanError = message
            playerError = message
        }
    }
    fun hasLocalAccess(): Boolean = Build.VERSION.SDK_INT < 37 ||
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
    fun withLocalAccess(action: () -> Unit) {
        if (hasLocalAccess()) action() else {
            pendingPermissionAction = action
            permissionLauncher.launch(android.Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }
    fun saveDevices(updated: DeviceSettings): Boolean {
        if (devicePreferences.save(updated)) {
            devices = updated
            saveFailed = false
            return true
        } else {
            saveFailed = true
            return false
        }
    }
    val selectedShow = shows.firstOrNull { it.id == selectedShowId }
    val currentShow = shows.firstOrNull { show -> show.episodes.any { it.id == player.episodeId } }
    val currentEpisode = currentShow?.episodes?.firstOrNull { it.id == player.episodeId }
    val selectedDevice = devices.devices.firstOrNull { it.id == devices.selectedId && it.included }
    val latestShows by rememberUpdatedState(shows)

    fun executePlayer(action: String, operation: suspend (DlnaDevice) -> Unit) {
        val device = selectedDevice
        if (device == null) {
            playerError = context.getString(R.string.select_device_first)
            return
        }
        withLocalAccess {
            if (devices.selectedId == device.id) {
                playerBusy = true
                scope.launch {
                    try {
                        playerMutex.withLock { operation(device) }
                        if (devices.selectedId == device.id) playerError = null
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Log.w("Musica", "$action failed for ${device.name}", e)
                        if (devices.selectedId == device.id) playerError = context.getString(
                            R.string.player_operation_failed, action, device.name, e.message ?: e.javaClass.simpleName
                        )
                    } finally {
                        playerBusy = false
                    }
                }
            }
        }
    }

    LaunchedEffect(selectedDevice?.id, selectedDevice?.transportUrl, selectedDevice?.renderingUrl, lifecycle) {
        deviceVolume = null
        devicePosition = null
        deviceDuration = null
        if (selectedDevice != null) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    if (!hasLocalAccess()) throw DlnaException(context.getString(R.string.local_network_denied))
                    val status = playerMutex.withLock { dlna.status(selectedDevice) }
                    deviceVolume = status.volume
                    devicePosition = status.position
                    deviceDuration = status.duration
                    if (status.volumeError != null && playerError == null) {
                        playerError = context.getString(R.string.player_operation_failed, context.getString(R.string.volume), selectedDevice.name, status.volumeError)
                    }
                    val matchingEpisode = latestShows.asSequence().flatMap { it.episodes.asSequence() }
                        .firstOrNull { it.streamUrl == status.uri }
                    player = player.copy(episodeId = matchingEpisode?.id, isPlaying = status.playing)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w("Musica", "Unable to read device status", e)
                    playerError = context.getString(R.string.player_operation_failed, context.getString(R.string.read_status), selectedDevice.name, e.message ?: e.javaClass.simpleName)
                }
                delay(5000)
            }
        }
    }

    suspend fun refreshPrograms(programId: String? = null) {
        activeRefreshes++
        try {
            shows = programRepository.refresh(programId)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e("Musica", "Unable to update programs", e)
            programSaveFailed = true
        } finally {
            activeRefreshes--
        }
    }

    LaunchedEffect(programRepository, lifecycle) {
        try {
            shows = programRepository.load()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e("Musica", "Unable to load programs", e)
            programSaveFailed = true
        }
        programsLoaded = true
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            refreshPrograms()
            while (true) {
                delay(24 * 60 * 60 * 1_000L)
                refreshPrograms()
            }

        }
    }

    LaunchedEffect(shows, programsLoaded) {
        if (programsLoaded && player.episodeId != null && currentEpisode == null) {
            player = DemoPlayerState(volume = player.volume)
        }
    }

    fun navigateBack() {
        when (settingsPage) {
            SettingsPage.DEVICES, SettingsPage.PROGRAMS -> settingsPage = SettingsPage.MENU
            SettingsPage.PROGRAM_EDITOR -> settingsPage = SettingsPage.PROGRAMS
            SettingsPage.MENU -> settingsPage = null
            null -> selectedShowId = null
        }
    }

    BackHandler(enabled = settingsPage != null || selectedShow != null) {
        navigateBack()
    }

    Scaffold(
        topBar = {
            AppHeader(
                title = when (settingsPage) {
                    SettingsPage.MENU -> stringResource(R.string.settings)
                    SettingsPage.DEVICES -> stringResource(R.string.playback_devices)
                    SettingsPage.PROGRAMS -> stringResource(R.string.programs)
                    SettingsPage.PROGRAM_EDITOR -> stringResource(if (editingProgramId == null) R.string.add_program else R.string.edit_program)
                    null -> selectedShow?.title ?: stringResource(R.string.app_name)
                },
                showBack = settingsPage != null || selectedShow != null,
                onBack = { navigateBack() },
                onSettings = { settingsPage = SettingsPage.MENU },
                showSettings = settingsPage == null
            )
        },
        bottomBar = {
            DemoPlayer(
                state = player,
                episode = currentEpisode,
                show = currentShow,
                devices = devices,
                saveFailed = saveFailed,
                error = playerError,
                busy = playerBusy,
                position = devicePosition,
                duration = deviceDuration,
                volume = deviceVolume,
                onSelectDevice = {
                    if (saveDevices(devices.copy(selectedId = it))) {
                        player = DemoPlayerState()
                        playerError = null
                    }
                },
                onPlayPause = {
                    executePlayer(context.getString(if (player.isPlaying) R.string.pause else R.string.play)) { device ->
                        if (player.isPlaying) dlna.pause(device) else dlna.resume(device)
                        if (devices.selectedId == device.id) player = player.copy(isPlaying = !player.isPlaying)
                    }
                },
                onSeek = { offset ->
                    executePlayer(context.getString(R.string.seek_action)) { device ->
                        val status = dlna.status(device)
                        val position = status.position ?: throw DlnaException(context.getString(R.string.position_unavailable))
                        val target = (position.toLong() + offset).coerceIn(0, (status.duration ?: Int.MAX_VALUE).toLong()).toInt()
                        dlna.seek(device, target)
                        if (devices.selectedId == device.id) devicePosition = target
                    }
                },
                onVolumeChange = {
                    player = player.setVolume(it)
                    deviceVolume = (it * 100).toInt()
                },
                onVolumeCommit = {
                    executePlayer(context.getString(R.string.volume)) { device ->
                        val volume = (player.volume * 100).toInt()
                        dlna.setVolume(device, volume)
                        if (devices.selectedId == device.id) deviceVolume = volume
                    }
                }
            )
        }
    ) { padding ->
        if (settingsPage == SettingsPage.MENU) {
            SettingsScreen(
                onPlaybackDevices = { settingsPage = SettingsPage.DEVICES },
                onPrograms = { settingsPage = SettingsPage.PROGRAMS },
                modifier = Modifier.padding(padding)
            )
        } else if (settingsPage == SettingsPage.DEVICES) {
            PlaybackDevicesScreen(
                devices = devices,
                saveFailed = saveFailed,
                scanning = scanning,
                scanError = scanError,
                onScan = {
                    withLocalAccess {
                        scanning = true
                        scanError = null
                        scope.launch {
                            try {
                                val result = dlna.scan()
                                val old = devices.devices.associateBy { it.id }
                                val found = result.devices.map { it.copy(included = old[it.id]?.included ?: false, found = true) }
                                val missing = devices.devices.filter { it.included && found.none { fresh -> fresh.id == it.id } }.map { it.copy(found = false) }
                                saveDevices(devices.copy(devices = (found + missing).sortedBy { it.name.lowercase() }))
                                if (result.warnings.isNotEmpty()) scanError = context.getString(R.string.scan_warnings, result.warnings.joinToString("\n"))
                            } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                Log.w("Musica", "Device scan failed", e)
                                scanError = context.getString(R.string.scan_failed, e.message ?: e.javaClass.simpleName)
                            } finally {
                                scanning = false
                            }
                        }
                    }
                },
                onInclude = { device, include ->
                    val updated = devices.devices.map { if (it.id == device.id) it.copy(included = include) else it }
                    val selectedId = devices.selectedId?.takeUnless { it == device.id && !include }
                    if (saveDevices(devices.copy(devices = updated, selectedId = selectedId)) && selectedId == null) {
                        player = DemoPlayerState()
                    }
                },
                modifier = Modifier.padding(padding)
            )
        } else if (settingsPage == SettingsPage.PROGRAMS) {
            ProgramsScreen(
                shows = shows,
                refreshing = refreshing,
                saveFailed = programSaveFailed,
                onAdd = { editingProgramId = null; programSaveFailed = false; settingsPage = SettingsPage.PROGRAM_EDITOR },
                onEdit = { editingProgramId = it.id; programSaveFailed = false; settingsPage = SettingsPage.PROGRAM_EDITOR },
                onMove = { id, offset ->
                    scope.launch {
                        try {
                            shows = programRepository.move(id, offset)
                            programSaveFailed = false
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Log.e("Musica", "Unable to reorder programs", e)
                            programSaveFailed = true
                        }
                    }
                },
                onRemove = { show ->
                    scope.launch {
                        try {
                            shows = programRepository.remove(show.id)
                            if (selectedShowId == show.id) selectedShowId = null
                            if (currentShow?.id == show.id) player = DemoPlayerState(volume = player.volume)
                            programSaveFailed = false
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Log.e("Musica", "Unable to remove program", e)
                            programSaveFailed = true
                        }
                    }
                },
                modifier = Modifier.padding(padding)
            )
        } else if (settingsPage == SettingsPage.PROGRAM_EDITOR) {
            ProgramEditorScreen(
                show = shows.firstOrNull { it.id == editingProgramId },
                shows = shows,
                repository = programRepository,
                onSave = { id, url, name, image, onComplete ->
                    scope.launch {
                        try {
                            shows = programRepository.save(id, url, name, image)
                            programSaveFailed = false
                            onComplete(true)
                            settingsPage = SettingsPage.PROGRAMS
                            refreshPrograms()
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Log.e("Musica", "Unable to save program", e)
                            programSaveFailed = true
                            onComplete(false)
                        }
                    }
                },
                modifier = Modifier.padding(padding)
            )
        } else if (selectedShow == null) {
            ShowsScreen(
                shows = shows,
                refreshing = refreshing,
                saveFailed = programSaveFailed,
                onShowClick = { selectedShowId = it.id },
                modifier = Modifier.padding(padding)
            )
        } else {
            EpisodesScreen(
                show = selectedShow,
                selectedEpisodeId = player.episodeId,
                refreshing = refreshing,
                saveFailed = programSaveFailed,
                onRefresh = { scope.launch { refreshPrograms(selectedShow.id) } },
                onEpisodeClick = { episode ->
                    executePlayer(context.getString(R.string.start_playback)) { device ->
                        dlna.play(device, requireNotNull(episode.streamUrl), episode.title)
                        if (devices.selectedId == device.id) {
                            player = player.selectEpisode(episode.id)
                            devicePosition = 0
                            deviceDuration = episode.durationSeconds
                        }
                    }
                },
                modifier = Modifier.padding(padding)
            )
        }
    }
}

@Composable
private fun AppHeader(
    title: String,
    showBack: Boolean,
    onBack: () -> Unit,
    onSettings: () -> Unit,
    showSettings: Boolean
) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        Row(
            modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showBack) {
                TextButton(onClick = onBack) { Text(stringResource(R.string.back)) }
            }
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = if (showBack) 4.dp else 0.dp)
            )
            if (showSettings) {
                IconButton(onClick = onSettings) {
                    Icon(
                        painter = painterResource(R.drawable.ic_settings),
                        contentDescription = stringResource(R.string.settings)
                    )
                }
            }
        }
    }
}

@Composable
private fun ShowsScreen(shows: List<Show>, refreshing: Boolean, saveFailed: Boolean, onShowClick: (Show) -> Unit, modifier: Modifier = Modifier) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)
    ) {
        if (refreshing) item { Text(stringResource(R.string.refreshing_programs)) }
        if (saveFailed) item { Text(stringResource(R.string.program_save_failed), color = MaterialTheme.colorScheme.error) }
        if (shows.isEmpty() && !refreshing) item { Text(stringResource(R.string.no_programs)) }
        items(shows, key = { it.id }) { show ->
            Surface(
                modifier = Modifier.fillMaxWidth().clickable { onShowClick(show) },
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(show)
                    Column(Modifier.weight(1f).padding(start = 16.dp)) {
                        Text(show.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(show.description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (show.refreshFailed) Text(stringResource(R.string.program_refresh_failed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                        Text(
                            stringResource(R.string.episode_count, show.episodes.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                    Text(">", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }
}

@Composable
private fun SettingsScreen(
    onPlaybackDevices: () -> Unit,
    onPrograms: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onPlaybackDevices),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.playback_devices), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(">", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleLarge)
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onPrograms),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.programs), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(">", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleLarge)
            }
        }
        Text(stringResource(R.string.backup_description), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ProgramsScreen(
    shows: List<Show>,
    refreshing: Boolean,
    saveFailed: Boolean,
    onAdd: () -> Unit,
    onEdit: (Show) -> Unit,
    onMove: (String, Int) -> Unit,
    onRemove: (Show) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.programs), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onAdd) {
                    Icon(painterResource(R.drawable.ic_add), contentDescription = stringResource(R.string.add_program))
                }
            }
        }
        if (saveFailed) item { Text(stringResource(R.string.program_save_failed), color = MaterialTheme.colorScheme.error) }
        if (refreshing) item { Text(stringResource(R.string.refreshing_programs)) }
        if (shows.isEmpty()) item { Text(stringResource(R.string.no_programs)) }
        items(shows, key = { it.id }) { show ->
            val index = shows.indexOf(show)
            Column {
                Text(show.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(show.url, style = MaterialTheme.typography.bodySmall)
                if (show.refreshFailed) Text(stringResource(R.string.program_refresh_failed), color = MaterialTheme.colorScheme.error)
                Row {
                    val editDescription = stringResource(R.string.edit_named_program, show.title)
                    val removeDescription = stringResource(R.string.remove_named_program, show.title)
                    TextButton(
                        onClick = { onEdit(show) },
                        modifier = Modifier.semantics { contentDescription = editDescription }
                    ) { Text(stringResource(R.string.edit)) }
                    TextButton(
                        onClick = { onRemove(show) },
                        modifier = Modifier.semantics { contentDescription = removeDescription }
                    ) { Text(stringResource(R.string.remove)) }
                    val up = stringResource(R.string.move_program_up, show.title)
                    val down = stringResource(R.string.move_program_down, show.title)
                    TextButton(onClick = { onMove(show.id, -1) }, enabled = index > 0,
                        modifier = Modifier.semantics { contentDescription = up }) { Text("↑") }
                    TextButton(onClick = { onMove(show.id, 1) }, enabled = index < shows.lastIndex,
                        modifier = Modifier.semantics { contentDescription = down }) { Text("↓") }
                }
            }
        }
    }
}

@Composable
private fun ProgramEditorScreen(
    show: Show?,
    shows: List<Show>,
    repository: ProgramRepository,
    onSave: (String?, String, String?, ProgramRepository.ImageChange, (Boolean) -> Unit) -> Unit,
    modifier: Modifier = Modifier
) {
    var url by rememberSaveable(show?.id) { mutableStateOf(show?.url.orEmpty()) }
    var name by rememberSaveable(show?.id) { mutableStateOf(show?.customName.orEmpty()) }
    var image by remember(show?.id) { mutableStateOf<ProgramRepository.ImageChange>(ProgramRepository.ImageChange.Keep) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var saveFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            busy = true
            scope.launch {
                try {
                    image = ProgramRepository.ImageChange.Chosen(repository.loadArtwork(uri), custom = true)
                    error = null
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w("Musica", "Could not load chosen artwork", e)
                    error = context.getString(R.string.artwork_error, e.message ?: e.javaClass.simpleName)
                } finally { busy = false }
            }
        }
    }
    val trimmedUrl = url.trim()
    val validUrl = RssParser.resolveHttp(trimmedUrl, trimmedUrl) != null
    val duplicate = shows.any { it.id != show?.id && it.url.equals(trimmedUrl, ignoreCase = true) }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)
    ) {
        item {
            OutlinedTextField(
                value = url, onValueChange = { url = it }, enabled = !busy,
                label = { Text(stringResource(R.string.rss_address)) }, singleLine = true,
                isError = trimmedUrl.isNotEmpty() && (!validUrl || duplicate),
                supportingText = when {
                    duplicate -> ({ Text(stringResource(R.string.program_already_exists)) })
                    trimmedUrl.isNotEmpty() && !validUrl -> ({ Text(stringResource(R.string.invalid_rss_address)) })
                    else -> null
                }, modifier = Modifier.fillMaxWidth()
            )
        }
        item {
            OutlinedTextField(value = name, onValueChange = { name = it }, enabled = !busy,
                label = { Text(stringResource(R.string.optional_program_name)) },
                singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        item {
            val bytes = (image as? ProgramRepository.ImageChange.Chosen)?.bytes ?: show?.artwork
            if (bytes != null) {
                val preview = show?.copy(artwork = bytes) ?: Show("", "", null, null, "", bytes, emptyList(), false)
                Artwork(preview)
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    busy = true
                    scope.launch {
                        try {
                            image = ProgramRepository.ImageChange.Chosen(repository.fetchArtwork(trimmedUrl), custom = false)
                            error = null
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Log.w("Musica", "Could not fetch artwork", e)
                            error = context.getString(R.string.artwork_error, e.message ?: e.javaClass.simpleName)
                        } finally { busy = false }
                    }
                }, enabled = validUrl && !busy) { Text(stringResource(R.string.fetch_image)) }
                OutlinedButton(onClick = { picker.launch("image/*") }, enabled = !busy) {
                    Text(stringResource(R.string.choose_image))
                }
                Text(stringResource(R.string.artwork_behavior), style = MaterialTheme.typography.bodySmall)
            }
        }
        error?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
        if (saveFailed) item { Text(stringResource(R.string.program_save_failed), color = MaterialTheme.colorScheme.error) }
        item {
            Button(onClick = {
                busy = true
                onSave(show?.id, trimmedUrl, name.trim().ifBlank { null }, image) { succeeded ->
                    busy = false
                    saveFailed = !succeeded
                }
            }, enabled = validUrl && !duplicate && !busy) { Text(stringResource(R.string.save_program)) }
        }
    }
}

@Composable
private fun PlaybackDevicesScreen(
    devices: DeviceSettings,
    saveFailed: Boolean,
    scanning: Boolean,
    scanError: String?,
    onScan: () -> Unit,
    onInclude: (DlnaDevice, Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)
    ) {
        item {
            Text(stringResource(R.string.device_settings_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            Button(onClick = onScan, enabled = !scanning) {
                Text(stringResource(if (scanning) R.string.scanning_devices else R.string.scan_devices))
            }
        }
        if (scanError != null) item { Text(scanError, color = MaterialTheme.colorScheme.error) }
        if (saveFailed) {
            item { Text(stringResource(R.string.device_save_failed), color = MaterialTheme.colorScheme.error) }
        }
        if (devices.devices.isEmpty()) {
            item { Text(stringResource(R.string.no_devices)) }
        }
        items(devices.devices, key = { it.id }) { device ->
            Row(
                Modifier.fillMaxWidth().clickable { onInclude(device, !device.included) },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(checked = device.included, onCheckedChange = { onInclude(device, it) })
                Column(Modifier.weight(1f)) {
                    Text(device.name)
                    if (!device.found) Text(stringResource(R.string.device_not_found), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun EpisodesScreen(
    show: Show,
    selectedEpisodeId: String?,
    refreshing: Boolean,
    saveFailed: Boolean,
    onRefresh: () -> Unit,
    onEpisodeClick: (Episode) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 12.dp)) {
                Artwork(show)
                Column(Modifier.padding(start = 16.dp)) {
                    Text(show.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(show.description, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.episodes), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                TextButton(onClick = onRefresh, enabled = !refreshing) {
                    Text(stringResource(if (refreshing) R.string.refreshing else R.string.refresh))
                }
            }
        }
        if (show.refreshFailed) item { Text(stringResource(R.string.program_refresh_failed), color = MaterialTheme.colorScheme.error) }
        if (saveFailed) item { Text(stringResource(R.string.program_save_failed), color = MaterialTheme.colorScheme.error) }
        if (show.episodes.isEmpty()) item { Text(stringResource(R.string.no_episodes)) }
        items(show.episodes, key = { it.id }) { episode ->
            Surface(
                modifier = Modifier.fillMaxWidth().clickable(enabled = episode.streamUrl != null) { onEpisodeClick(episode) },
                shape = RoundedCornerShape(16.dp),
                color = if (episode.id == selectedEpisodeId) MaterialTheme.colorScheme.secondaryContainer
                    else MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(episode.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(episode.description, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (episode.streamUrl == null) {
                            Text(stringResource(R.string.no_audio), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    episode.durationSeconds?.let {
                        Text(formatDuration(it), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

@Composable
private fun Artwork(show: Show) {
    val bitmap = remember(show.artwork) {
        show.artwork?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
    }
    Surface(
        modifier = Modifier.size(72.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (bitmap != null) {
                Image(bitmap = bitmap, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Text(show.title.take(2).uppercase(), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
    }
}

@Composable
private fun DemoPlayer(
    state: DemoPlayerState,
    episode: Episode?,
    show: Show?,
    devices: DeviceSettings,
    saveFailed: Boolean,
    error: String?,
    busy: Boolean,
    position: Int?,
    duration: Int?,
    volume: Int?,
    onSelectDevice: (String) -> Unit,
    onPlayPause: () -> Unit,
    onSeek: (Int) -> Unit,
    onVolumeChange: (Float) -> Unit,
    onVolumeCommit: () -> Unit
) {
    val volumeDescription = LocalContext.current.getString(R.string.volume)
    val seekBackDescription = LocalContext.current.getString(R.string.seek_back_description)
    val seekForwardDescription = LocalContext.current.getString(R.string.seek_forward_description)
    var deviceMenuExpanded by remember { mutableStateOf(false) }
    var errorDialogOpen by remember { mutableStateOf(false) }
    if (errorDialogOpen && error != null) {
        AlertDialog(
            onDismissRequest = { errorDialogOpen = false },
            title = { Text(stringResource(R.string.playback_error)) },
            text = { Text(error) },
            confirmButton = { TextButton(onClick = { errorDialogOpen = false }) { Text(stringResource(R.string.close)) } }
        )
    }
    Surface(shadowElevation = 8.dp, tonalElevation = 3.dp) {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            Box {
                TextButton(onClick = { deviceMenuExpanded = true }) {
                    Text(
                        stringResource(R.string.selected_device, devices.devices.firstOrNull { it.id == devices.selectedId }?.name ?: stringResource(R.string.select_device)),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                DropdownMenu(expanded = deviceMenuExpanded, onDismissRequest = { deviceMenuExpanded = false }) {
                    devices.devices.filter { it.included }.forEach { device ->
                        DropdownMenuItem(
                            text = { Text(device.name) },
                            onClick = {
                                onSelectDevice(device.id)
                                deviceMenuExpanded = false
                            }
                        )
                    }
                    if (devices.devices.none { it.included }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.no_devices_in_menu)) },
                            onClick = {},
                            enabled = false
                        )
                    }
                }
            }
            if (saveFailed) {
                Text(stringResource(R.string.device_save_failed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
            }
            if (error != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(error, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { errorDialogOpen = true }) { Text(stringResource(R.string.details)) }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        episode?.title ?: stringResource(R.string.nothing_selected),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        show?.title ?: stringResource(R.string.choose_episode),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (position != null) {
                    Text(
                        duration?.let {
                            stringResource(R.string.player_time, formatDuration(position), formatDuration(it))
                        } ?: formatDuration(position),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = { onSeek(-30) },
                    enabled = devices.selectedId != null && position != null && !busy,
                    modifier = Modifier.weight(1f).semantics { contentDescription = seekBackDescription }
                ) {
                    Text(stringResource(R.string.seek_back))
                }
                Button(onClick = onPlayPause, enabled = devices.selectedId != null && !busy, modifier = Modifier.weight(1f)) {
                    val description = stringResource(if (state.isPlaying) R.string.pause else R.string.play)
                    PlaybackIcon(isPlaying = state.isPlaying, description = description)
                }
                OutlinedButton(
                    onClick = { onSeek(30) },
                    enabled = devices.selectedId != null && position != null && !busy,
                    modifier = Modifier.weight(1f).semantics { contentDescription = seekForwardDescription }
                ) {
                    Text(stringResource(R.string.seek_forward))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.volume), style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = volume?.div(100f) ?: state.volume,
                    onValueChange = onVolumeChange,
                    onValueChangeFinished = onVolumeCommit,
                    enabled = devices.selectedId != null && volume != null && !busy,
                    modifier = Modifier.weight(1f).padding(start = 12.dp).semantics { contentDescription = volumeDescription }
                )
                Text(
                    stringResource(R.string.volume_percent, (state.volume * 100).toInt()),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun PlaybackIcon(isPlaying: Boolean, description: String) {
    val color = androidx.compose.material3.LocalContentColor.current
    Canvas(Modifier.size(24.dp).semantics { contentDescription = description }) {
        if (isPlaying) {
            drawRect(color, topLeft = Offset(size.width * 0.25f, size.height * 0.15f), size = androidx.compose.ui.geometry.Size(size.width * 0.18f, size.height * 0.7f))
            drawRect(color, topLeft = Offset(size.width * 0.57f, size.height * 0.15f), size = androidx.compose.ui.geometry.Size(size.width * 0.18f, size.height * 0.7f))
        } else {
            val triangle = Path().apply {
                moveTo(size.width * 0.3f, size.height * 0.12f)
                lineTo(size.width * 0.8f, size.height * 0.5f)
                lineTo(size.width * 0.3f, size.height * 0.88f)
                close()
            }
            drawPath(triangle, color)
        }
    }
}

private fun formatDuration(seconds: Int): String =
    "%d:%02d".format(seconds / 60, seconds % 60)

@Preview(showBackground = true)
@Composable
private fun MusicaAppPreview() {
    MusicaTheme { MusicaApp() }
}
