package com.snapfetch.app

import android.Manifest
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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        setContent {
            MaterialTheme {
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
    var urlInput by remember { mutableStateOf("") }
    var activeSheetUrl by remember { mutableStateOf<String?>(null) }

    var videoFolderName by remember { mutableStateOf(StorageHelper.getFolderDisplayName(context, false)) }
    var audioFolderName by remember { mutableStateOf(StorageHelper.getFolderDisplayName(context, true)) }

    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            StorageHelper.saveFolderUri(context, uri, isAudio = false)
            videoFolderName = StorageHelper.getFolderDisplayName(context, false)
        }
    }

    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            StorageHelper.saveFolderUri(context, uri, isAudio = true)
            audioFolderName = StorageHelper.getFolderDisplayName(context, true)
        }
    }

    val tasks by DownloadEngine.tasks.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("SnapFetch") },
                actions = {
                    TextButton(onClick = {
                        context.startActivity(Intent(context, YtLoginActivity::class.java))
                    }) {
                        Text("Fix Bot (YT Login)")
                    }
                }
            )
        }
    ) { pad ->
        Column(modifier = Modifier.padding(pad).padding(16.dp).fillMaxSize()) {
            OutlinedTextField(
                value = urlInput,
                onValueChange = { urlInput = it },
                label = { Text("Paste YouTube / FB / IG / TikTok Link") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    val clean = FastExtractor.normalizeUrl(urlInput)
                    if (clean.contains(".")) activeSheetUrl = clean
                    else Toast.makeText(context, "Valid link din", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Fetch Formats (Fast)")
            }

            Spacer(Modifier.height(16.dp))
            Text("Download Folders (No Full Access Needed)", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(6.dp))

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { videoPicker.launch(null) }, modifier = Modifier.weight(1f)) {
                    Text("Video: $videoFolderName", maxLines = 1)
                }
                OutlinedButton(onClick = { audioPicker.launch(null) }, modifier = Modifier.weight(1f)) {
                    Text("Audio: $audioFolderName", maxLines = 1)
                }
            }

            Spacer(Modifier.height(16.dp))
            Text("Downloads", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))

            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(tasks) { task ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(task.title, maxLines = 1, fontWeight = FontWeight.SemiBold)
                            Text("${task.formatLabel}  •  ${task.status}", style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(6.dp))
                            LinearProgressIndicator(
                                progress = { task.progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }
    }

    activeSheetUrl?.let { targetUrl ->
        FormatPickerSheet(
            url = targetUrl,
            onDismiss = { activeSheetUrl = null },
            onSelectFormat = { media, opt ->
                DownloadEngine.startDownload(context.applicationContext, targetUrl, media.title, opt)
                Toast.makeText(context, "Downloading ${opt.label}", Toast.LENGTH_SHORT).show()
                activeSheetUrl = null
                urlInput = ""
            }
        )
    }
}
