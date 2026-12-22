package com.snapfetch.app

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
        val url = Regex("https?://\\S+").find(rawText)?.value ?: ""

        if (url.isBlank()) {
            Toast.makeText(this, "No valid link found", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContent {
            MaterialTheme {
                FormatPickerSheet(
                    url = url,
                    onDismiss = { finish() },
                    onSelectFormat = { media, opt ->
                        DownloadEngine.startDownload(applicationContext, url, media.title, opt)
                        Toast.makeText(this, "Downloading: ${opt.label} (${opt.ext})", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FormatPickerSheet(
    url: String,
    onDismiss: () -> Unit,
    onSelectFormat: (ExtractedMedia, MediaFormatOption) -> Unit
) {
    val context = LocalContext.current
    var media by remember { mutableStateOf<ExtractedMedia?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var selectedTab by remember { mutableIntStateOf(0) }

    LaunchedEffect(url) {
        try {
            media = FastExtractor.extract(context, url)
        } catch (e: Exception) {
            errorMsg = e.message ?: "Failed to load formats"
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp)
        ) {
            when {
                errorMsg != null -> {
                    Text("Error: $errorMsg", color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(12.dp))
                }
                media == null -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(24.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        Spacer(Modifier.width(12.dp))
                        Text("Fetching fast resolutions...")
                    }
                }
                else -> {
                    val m = media!!
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AsyncImage(
                            model = m.thumbnailUrl,
                            contentDescription = null,
                            modifier = Modifier.size(88.dp, 54.dp).clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(m.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                            Text(m.uploader, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    TabRow(selectedTabIndex = selectedTab) {
                        Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Video (${m.videoOptions.size})") })
                        Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Audio (${m.audioOptions.size})") })
                    }

                    Spacer(Modifier.height(8.dp))

                    val itemsList = if (selectedTab == 0) m.videoOptions else m.audioOptions
                    LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                        items(itemsList) { opt ->
                            ListItem(
                                headlineContent = { Text("${opt.label}  •  ${opt.ext}", fontWeight = FontWeight.Medium) },
                                supportingContent = { Text("Codec: ${opt.codec}") },
                                trailingContent = {
                                    AssistChip(onClick = { onSelectFormat(m, opt) }, label = { Text(opt.sizeText) })
                                },
                                modifier = Modifier.clickable { onSelectFormat(m, opt) }
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
}
