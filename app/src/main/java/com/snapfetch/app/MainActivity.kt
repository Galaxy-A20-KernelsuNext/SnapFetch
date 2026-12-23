package com.snapfetch.app

import android.Manifest
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }
        setContent {
            SnapFetchTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    HomeScreen()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val windowInfo = LocalWindowInfo.current

    var urlInput by remember { mutableStateOf("") }
    var clipboardUrl by remember { mutableStateOf<String?>(null) }
    var activeSheetUrl by remember { mutableStateOf<String?>(null) }
    var duplicatePendingUrl by remember { mutableStateOf<String?>(null) }
    var playlistPendingUrl by remember { mutableStateOf<String?>(null) }
    var loadingPlaylist by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var selectedDlTab by remember { mutableIntStateOf(0) }
    var startupRelease by remember { mutableStateOf<AppReleaseInfo?>(null) }
    var updateDownloadPct by remember { mutableIntStateOf(-1) }

    val incognito by SettingsStore.incognitoMode.collectAsState()
    val tasks by DownloadEngine.tasks.collectAsState()

    LaunchedEffect(Unit) {
        if (SettingsStore.shouldAutoCheckAppUpdate(context)) {
            SettingsStore.markAppUpdateChecked(context)
            startupRelease = AppUpdater.checkLatestRelease(context)
        }
    }

    LaunchedEffect(windowInfo.isWindowFocused) {
        if (windowInfo.isWindowFocused) {
            val cm = context.getSystemService(ClipboardManager::class.java)
            val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            val found = FastExtractor.extractAllUrls(clipText).firstOrNull()
            clipboardUrl = if (found != null && found != urlInput) found else null
        }
    }

    fun triggerFetch(urls: List<String>) {
        if (urls.isEmpty()) {
            Toast.makeText(context, "Valid link din", Toast.LENGTH_SHORT).show()
            return
        }
        if (urls.size > 1) {
            val opt = FastExtractor.quickDefaultOption()
            urls.forEachIndexed { idx, u ->
                DownloadEngine.enqueue(context.applicationContext, u, "Batch Video #${idx + 1}", "", opt)
            }
            Toast.makeText(context, "${urls.size} links added to queue!", Toast.LENGTH_SHORT).show()
            urlInput = ""
            return
        }
        val single = urls.first()
        if (FastExtractor.isPlaylistUrl(single)) {
            playlistPendingUrl = single
            return
        }
        if (SettingsStore.isDuplicateUrl(single)) {
            duplicatePendingUrl = single
            return
        }
        if (SettingsStore.quickDownloadMode.value) {
            val opt = FastExtractor.quickDefaultOption()
            DownloadEngine.enqueue(context.applicationContext, single, "Quick Download", "", opt)
            Toast.makeText(context, "Quick Download Started (${opt.label})", Toast.LENGTH_SHORT).show()
            urlInput = ""
        } else {
            activeSheetUrl = single
        }
    }

    val runningTasks = tasks.filter { it.state == TaskState.DOWNLOADING || it.state == TaskState.PAUSED }
    val queuedTasks = tasks.filter { it.state == TaskState.QUEUED }
    val doneTasks = tasks.filter { it.state == TaskState.COMPLETED || it.state == TaskState.ERROR }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("SnapFetch", fontWeight = FontWeight.Bold)
                        if (incognito) {
                            Spacer(Modifier.width(8.dp))
                            AssistChip(onClick = { SettingsStore.setIncognitoMode(context, false) }, label = { Text("Incognito") })
                        }
                    }
                },
                actions = {
                    IconButton(onClick = {
                        val next = !incognito
                        SettingsStore.setIncognitoMode(context, next)
                        Toast.makeText(context, if (next) "Incognito ON" else "Incognito OFF", Toast.LENGTH_SHORT).show()
                    }) {
                        Icon(
                            Icons.Rounded.VisibilityOff,
                            contentDescription = "Incognito",
                            tint = if (incognito) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Settings")
                    }
                }
            )
        }
    ) { pad ->
        Column(modifier = Modifier.padding(pad).padding(horizontal = 16.dp).fillMaxSize()) {
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        label = { Text("Paste Link(s) or Playlist") },
                        maxLines = 3,
                        shape = RoundedCornerShape(14.dp),
                        trailingIcon = {
                            if (urlInput.isNotEmpty()) {
                                IconButton(onClick = { urlInput = "" }) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Clear")
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )

                    clipboardUrl?.let { clip ->
                        Spacer(Modifier.height(8.dp))
                        SuggestionChip(
                            onClick = {
                                urlInput = clip
                                clipboardUrl = null
                            },
                            icon = { Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp)) },
                            label = { Text("Paste Link", maxLines = 1) }
                        )
                    }

                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = {
                            val urls = FastExtractor.extractAllUrls(urlInput)
                            if (urls.isNotEmpty()) triggerFetch(urls)
                            else if (urlInput.contains(".")) triggerFetch(listOf(FastExtractor.normalizeUrl(urlInput)))
                            else Toast.makeText(context, "Valid link din", Toast.LENGTH_SHORT).show()
                        },
                        enabled = !loadingPlaylist,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    ) {
                        if (loadingPlaylist) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("Loading Playlist...")
                        } else {
                            Icon(Icons.Rounded.Download, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Fetch / Queue", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            TabRow(selectedTabIndex = selectedDlTab) {
                Tab(selected = selectedDlTab == 0, onClick = { selectedDlTab = 0 }, text = { Text("Running (${runningTasks.size})") })
                Tab(selected = selectedDlTab == 1, onClick = { selectedDlTab = 1 }, text = { Text("In Queue (${queuedTasks.size})") })
                Tab(selected = selectedDlTab == 2, onClick = { selectedDlTab = 2 }, text = { Text("Done (${doneTasks.size})") })
            }

            if (selectedDlTab == 2 && doneTasks.isNotEmpty()) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { DownloadEngine.clearDoneTasks(context) }) {
                        Text("Clear History")
                    }
                }
            } else {
                Spacer(Modifier.height(10.dp))
            }

            val displayList = when (selectedDlTab) {
                0 -> runningTasks
                1 -> queuedTasks
                else -> doneTasks
            }

            if (displayList.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        when (selectedDlTab) {
                            0 -> "No active downloads"
                            1 -> "Queue is empty"
                            else -> "No completed or failed tasks"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                    itemsIndexed(displayList, key = { _, item -> item.id }) { index, task ->
                        DownloadItemCard(
                            task = task,
                            canMoveUp = selectedDlTab == 1 && index > 0,
                            canMoveDown = selectedDlTab == 1 && index < displayList.lastIndex
                        )
                    }
                }
            }
        }
    }

    startupRelease?.let { rel ->
        AlertDialog(
            onDismissRequest = { if (updateDownloadPct < 0) startupRelease = null },
            title = { Text("New SnapFetch v${rel.versionName}") },
            text = {
                Column {
                    Text(rel.releaseNotes.ifBlank { "A new version with extractor & engine updates is available." })
                    if (updateDownloadPct >= 0) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(progress = { updateDownloadPct / 100f }, modifier = Modifier.fillMaxWidth())
                        Text("Downloading APK: $updateDownloadPct%")
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = updateDownloadPct < 0,
                    onClick = {
                        updateDownloadPct = 0
                        scope.launch {
                            val ok = AppUpdater.downloadAndInstallApk(context, rel.downloadUrl) { pct ->
                                updateDownloadPct = pct
                            }
                            updateDownloadPct = -1
                            startupRelease = null
                            if (!ok) Toast.makeText(context, "Update download failed", Toast.LENGTH_SHORT).show()
                        }
                    }
                ) { Text("Update Now") }
            },
            dismissButton = {
                if (updateDownloadPct < 0) {
                    TextButton(onClick = { startupRelease = null }) { Text("Later") }
                }
            }
        )
    }

    duplicatePendingUrl?.let { dupUrl ->
        AlertDialog(
            onDismissRequest = { duplicatePendingUrl = null },
            title = { Text("Already Downloaded") },
            text = { Text("Already downloaded, download again?") },
            confirmButton = {
                TextButton(onClick = {
                    duplicatePendingUrl = null
                    activeSheetUrl = dupUrl
                }) { Text("Download Again") }
            },
            dismissButton = {
                TextButton(onClick = { duplicatePendingUrl = null }) { Text("Cancel") }
            }
        )
    }

    playlistPendingUrl?.let { plUrl ->
        AlertDialog(
            onDismissRequest = { playlistPendingUrl = null },
            title = { Text("Playlist Detected") },
            text = { Text("Puro playlist ekshathe queue-te add korben, naki shudhu ei video-ta?") },
            confirmButton = {
                TextButton(onClick = {
                    playlistPendingUrl = null
                    loadingPlaylist = true
                    scope.launch {
                        val items = runCatching { FastExtractor.extractPlaylistEntries(context, plUrl) }.getOrDefault(emptyList())
                        loadingPlaylist = false
                        if (items.isEmpty()) {
                            activeSheetUrl = plUrl
                        } else {
                            val opt = FastExtractor.quickDefaultOption()
                            items.forEach { entry ->
                                DownloadEngine.enqueue(context.applicationContext, entry.url, entry.title, "", opt)
                            }
                            Toast.makeText(context, "${items.size} playlist items queued!", Toast.LENGTH_SHORT).show()
                            urlInput = ""
                        }
                    }
                }) { Text("Queue Playlist") }
            },
            dismissButton = {
                TextButton(onClick = {
                    playlistPendingUrl = null
                    activeSheetUrl = plUrl
                }) { Text("Single Video") }
            }
        )
    }

    activeSheetUrl?.let { targetUrl ->
        FormatPickerSheet(
            url = targetUrl,
            onDismiss = { activeSheetUrl = null },
            onStartDownload = { media, opt, trim ->
                DownloadEngine.enqueue(context.applicationContext, targetUrl, media.title, media.uploader, opt, trim)
                Toast.makeText(context, "Queued: ${opt.label}", Toast.LENGTH_SHORT).show()
                activeSheetUrl = null
                urlInput = ""
            }
        )
    }

    if (showSettings) {
        SettingsBottomSheet(onDismiss = { showSettings = false })
    }
}

@Composable
fun DownloadItemCard(
    task: DownloadTaskItem,
    canMoveUp: Boolean = false,
    canMoveDown: Boolean = false
) {
    val context = LocalContext.current
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(task.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "${task.option.label} • ${task.option.ext}  |  ${task.status}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (task.state == TaskState.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                when (task.state) {
                    TaskState.DOWNLOADING -> {
                        IconButton(onClick = { DownloadEngine.pauseTask(context, task.id) }) {
                            Icon(Icons.Rounded.Pause, contentDescription = "Pause")
                        }
                        IconButton(onClick = { DownloadEngine.cancelTask(context, task.id) }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Cancel")
                        }
                    }
                    TaskState.PAUSED -> {
                        IconButton(onClick = { DownloadEngine.resumeOrRetry(context, task.id) }) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = "Resume")
                        }
                        IconButton(onClick = { DownloadEngine.deleteTask(context, task.id) }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Delete")
                        }
                    }
                    TaskState.QUEUED -> {
                        if (canMoveUp) {
                            IconButton(onClick = { DownloadEngine.moveQueueItem(task.id, moveUp = true) }) {
                                Icon(Icons.Rounded.ArrowUpward, contentDescription = "Move Up")
                            }
                        }
                        if (canMoveDown) {
                            IconButton(onClick = { DownloadEngine.moveQueueItem(task.id, moveUp = false) }) {
                                Icon(Icons.Rounded.ArrowDownward, contentDescription = "Move Down")
                            }
                        }
                        IconButton(onClick = { DownloadEngine.cancelTask(context, task.id) }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Cancel")
                        }
                    }
                    TaskState.ERROR -> {
                        IconButton(onClick = { DownloadEngine.resumeOrRetry(context, task.id) }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Retry")
                        }
                        IconButton(onClick = { DownloadEngine.deleteTask(context, task.id) }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Delete")
                        }
                    }
                    TaskState.COMPLETED -> {
                        IconButton(onClick = { StorageHelper.openMedia(context, task.savedUri, task.mimeType) }) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = "Play")
                        }
                        IconButton(onClick = { DownloadEngine.deleteTask(context, task.id) }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Delete")
                        }
                    }
                }
            }

            if (task.state == TaskState.DOWNLOADING || task.state == TaskState.PAUSED) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { task.progress },
                    modifier = Modifier.fillMaxWidth().height(6.dp)
                )
            }

            task.errorMsg?.let { err ->
                Spacer(Modifier.height(6.dp))
                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
