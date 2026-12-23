package com.snapfetch.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
    val windowInfo = LocalWindowInfo.current
    var urlInput by remember { mutableStateOf("") }
    var clipboardUrl by remember { mutableStateOf<String?>(null) }
    var activeSheetUrl by remember { mutableStateOf<String?>(null) }
    var showSettings by remember { mutableStateOf(false) }

    LaunchedEffect(windowInfo.isWindowFocused) {
        if (windowInfo.isWindowFocused) {
            val cm = context.getSystemService(ClipboardManager::class.java)
            val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            val found = Regex("https?://\\S+").find(clipText)?.value
            clipboardUrl = if (found != null && found != urlInput) found else null
        }
    }

    val tasks by DownloadEngine.tasks.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("SnapFetch", fontWeight = FontWeight.Bold) },
                actions = {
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
                        label = { Text("Paste Video / Audio Link") },
                        singleLine = true,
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
                            val clean = FastExtractor.normalizeUrl(urlInput)
                            if (clean.contains(".")) activeSheetUrl = clean
                            else Toast.makeText(context, "Valid link din", Toast.LENGTH_SHORT).show()
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    ) {
                        Icon(Icons.Rounded.Download, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Fetch Formats", fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            Spacer(Modifier.height(18.dp))
            Text("Downloads (${tasks.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))

            if (tasks.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "No downloads yet.\nShare any link from YouTube / FB / IG!",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                    items(tasks, key = { it.id }) { task ->
                        DownloadItemCard(task)
                    }
                }
            }
        }
    }

    activeSheetUrl?.let { targetUrl ->
        FormatPickerSheet(
            url = targetUrl,
            onDismiss = { activeSheetUrl = null },
            onStartDownload = { media, opt ->
                DownloadEngine.enqueue(context.applicationContext, targetUrl, media.title, opt)
                Toast.makeText(context, "Started: ${opt.label}", Toast.LENGTH_SHORT).show()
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
fun DownloadItemCard(task: DownloadTaskItem) {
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsBottomSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val currentTheme by SettingsStore.themeMode.collectAsState()
    val concurrent by SettingsStore.concurrentLimit.collectAsState()
    var videoFolder by remember { mutableStateOf(StorageHelper.getFolderDisplayName(context, false)) }
    var audioFolder by remember { mutableStateOf(StorageHelper.getFolderDisplayName(context, true)) }
    var cacheSize by remember { mutableStateOf(StorageHelper.getCacheSizeMb(context)) }

    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            StorageHelper.saveFolderUri(context, uri, false)
            videoFolder = StorageHelper.getFolderDisplayName(context, false)
        }
    }
    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            StorageHelper.saveFolderUri(context, uri, true)
            audioFolder = StorageHelper.getFolderDisplayName(context, true)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text("Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(14.dp))

            Text("App Theme", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                AppThemeMode.entries.forEachIndexed { idx, mode ->
                    SegmentedButton(
                        selected = currentTheme == mode,
                        onClick = { SettingsStore.setThemeMode(context, mode) },
                        shape = SegmentedButtonDefaults.itemShape(idx, AppThemeMode.entries.size)
                    ) {
                        Text(
                            when (mode) {
                                AppThemeMode.SYSTEM -> "Auto"
                                AppThemeMode.LIGHT -> "Light"
                                AppThemeMode.DARK_AMOLED -> "AMOLED"
                            },
                            maxLines = 1
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            Text("Storage Folders (Scoped)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { videoPicker.launch(null) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                    Text("Video: $videoFolder", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(onClick = { audioPicker.launch(null) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                    Text("Audio: $audioFolder", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            Spacer(Modifier.height(16.dp))
            Text("Concurrent Downloads: $concurrent", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1, 2, 3).forEach { count ->
                    FilterChip(
                        selected = concurrent == count,
                        onClick = { SettingsStore.setConcurrentLimit(context, count) },
                        label = { Text("$count at once") }
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = {
                        StorageHelper.clearUnusedCache(context, DownloadEngine.getActiveTempIds())
                        cacheSize = StorageHelper.getCacheSizeMb(context)
                        Toast.makeText(context, "Cache cleared!", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Clear Cache ($cacheSize)")
                }
                FilledTonalButton(
                    onClick = { context.startActivity(Intent(context, YtLoginActivity::class.java)) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("YT Login (Bot Fix)")
                }
            }
        }
    }
}
