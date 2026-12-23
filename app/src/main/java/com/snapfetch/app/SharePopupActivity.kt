package com.snapfetch.app

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage

class SharePopupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val rawText = intent?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val url = FastExtractor.extractAllUrls(rawText).firstOrNull().orEmpty()

        if (url.isBlank()) {
            Toast.makeText(this, "No valid link found", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        if (SettingsStore.quickDownloadMode.value &&
            !FastExtractor.isPlaylistUrl(url) &&
            !SettingsStore.isDuplicateUrl(url)
        ) {
            val opt = FastExtractor.quickDefaultOption()
            DownloadEngine.enqueue(applicationContext, url, "Quick Download", "", opt)
            Toast.makeText(this, "Quick Download Started (${opt.label})", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContent {
            SnapFetchTheme {
                var showDuplicateWarn by remember { mutableStateOf(SettingsStore.isDuplicateUrl(url)) }

                if (showDuplicateWarn) {
                    AlertDialog(
                        onDismissRequest = { finish() },
                        title = { Text("Already Downloaded") },
                        text = { Text("Ei video-ti agei download kora hoyeche. Abar download korben?") },
                        confirmButton = {
                            TextButton(onClick = { showDuplicateWarn = false }) { Text("Download Again") }
                        },
                        dismissButton = {
                            TextButton(onClick = { finish() }) { Text("Cancel") }
                        }
                    )
                } else {
                    FormatPickerSheet(
                        url = url,
                        onDismiss = { finish() },
                        onStartDownload = { media, opt, trim ->
                            DownloadEngine.enqueue(applicationContext, url, media.title, media.uploader, opt, trim)
                            Toast.makeText(this, "Queued: ${opt.label} (${opt.ext})", Toast.LENGTH_SHORT).show()
                            finish()
                        }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FormatPickerSheet(
    url: String,
    onDismiss: () -> Unit,
    onStartDownload: (ExtractedMedia, MediaFormatOption, String?) -> Unit
) {
    val context = LocalContext.current
    var media by remember { mutableStateOf<ExtractedMedia?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var activeFilter by remember { mutableStateOf("All") }
    var selectedOption by remember { mutableStateOf<MediaFormatOption?>(null) }
    var showTrim by remember { mutableStateOf(false) }
    var trimInput by remember { mutableStateOf("") }
    var retryTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(url, retryTick) {
        errorMsg = null
        media = null
        try {
            val res = FastExtractor.extract(context, url)
            media = res
            selectedOption = res.videoOptions.firstOrNull() ?: res.audioOptions.firstOrNull()
        } catch (e: Exception) {
            errorMsg = e.message ?: "Failed to load formats"
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp)
        ) {
            when {
                errorMsg != null -> {
                    Text(errorMsg!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { retryTick++ }) { Text("Retry") }
                        OutlinedButton(onClick = {
                            context.startActivity(Intent(context, YtLoginActivity::class.java))
                        }) { Text("YT Login") }
                    }
                }
                media == null -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(28.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        Spacer(Modifier.width(12.dp))
                        Text("Fetching all codecs & formats...", style = MaterialTheme.typography.bodyMedium)
                    }
                }
                else -> {
                    val m = media!!
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AsyncImage(
                            model = m.thumbnailUrl,
                            contentDescription = null,
                            modifier = Modifier.size(96.dp, 58.dp).clip(RoundedCornerShape(12.dp)),
                            contentScale = ContentScale.Crop
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(m.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                            Text(m.uploader, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    TabRow(selectedTabIndex = selectedTab) {
                        Tab(selected = selectedTab == 0, onClick = {
                            selectedTab = 0
                            activeFilter = "All"
                            selectedOption = m.videoOptions.firstOrNull()
                        }, text = { Text("Video (${m.videoOptions.size})") })
                        Tab(selected = selectedTab == 1, onClick = {
                            selectedTab = 1
                            activeFilter = "All"
                            selectedOption = m.audioOptions.firstOrNull()
                        }, text = { Text("Audio (${m.audioOptions.size})") })
                    }

                    if (selectedTab == 0) {
                        Spacer(Modifier.height(6.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(listOf("All", "MP4", "MKV", "WEBM", "AV1", "VP9", "H.264")) { f ->
                                FilterChip(
                                    selected = activeFilter == f,
                                    onClick = { activeFilter = f },
                                    label = { Text(f) }
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(6.dp))

                    val itemsList = if (selectedTab == 0) {
                        m.videoOptions.filter {
                            activeFilter == "All" ||
                                it.ext.equals(activeFilter, true) ||
                                it.codec.equals(activeFilter, true)
                        }
                    } else m.audioOptions

                    LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
                        items(itemsList) { opt ->
                            val isSelected = selectedOption?.id == opt.id
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                else MaterialTheme.colorScheme.surface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 3.dp)
                                    .clickable { selectedOption = opt }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(selected = isSelected, onClick = { selectedOption = opt })
                                    Spacer(Modifier.width(6.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("${opt.label} • ${opt.ext}", fontWeight = FontWeight.Medium)
                                        Text(
                                            if (opt.isMuxed) "${opt.codec} • Instant" else opt.codec,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    AssistChip(onClick = { selectedOption = opt }, label = { Text(opt.sizeText) })
                                }
                            }
                        }
                    }

                    if (showTrim) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = trimInput,
                            onValueChange = { trimInput = it },
                            label = { Text("Cut Time Range (e.g. 00:15-01:30)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedIconButton(
                            onClick = { showTrim = !showTrim },
                            modifier = Modifier.size(50.dp)
                        ) {
                            Icon(Icons.Rounded.ContentCut, contentDescription = "Trim / Cut")
                        }
                        Button(
                            onClick = {
                                selectedOption?.let {
                                    onStartDownload(m, it, trimInput.trim().takeIf { t -> showTrim && t.contains("-") })
                                }
                            },
                            enabled = selectedOption != null,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).height(50.dp)
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Download Now", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}
