package com.snapfetch.app

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsBottomSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val currentTheme by SettingsStore.themeMode.collectAsState()
    val concurrent by SettingsStore.concurrentLimit.collectAsState()
    val videoTpl by SettingsStore.videoTemplate.collectAsState()
    val audioTpl by SettingsStore.audioTemplate.collectAsState()
    val trimNames by SettingsStore.trimFilenames.collectAsState()
    val restrictNames by SettingsStore.restrictFilenames.collectAsState()
    val saveSubdir by SettingsStore.saveToSubdir.collectAsState()
    val quickMode by SettingsStore.quickDownloadMode.collectAsState()
    val quickHeight by SettingsStore.quickVideoHeight.collectAsState()
    val incognito by SettingsStore.incognitoMode.collectAsState()
    val sponsorBlock by SettingsStore.sponsorBlock.collectAsState()
    val embedSubs by SettingsStore.embedSubtitles.collectAsState()
    val autoUpdateYtDlp by SettingsStore.autoUpdateYtDlp.collectAsState()
    val preferYtDlp by SettingsStore.preferYtDlpEngine.collectAsState()

    var videoTplInput by remember(videoTpl) { mutableStateOf(videoTpl) }
    var audioTplInput by remember(audioTpl) { mutableStateOf(audioTpl) }
    var videoFolder by remember { mutableStateOf(StorageHelper.getFolderDisplayName(context, false)) }
    var audioFolder by remember { mutableStateOf(StorageHelper.getFolderDisplayName(context, true)) }
    var cacheSize by remember { mutableStateOf(StorageHelper.getCacheSizeMb(context)) }
    var updatingYtDlp by remember { mutableStateOf(false) }
    var ytDlpVer by remember {
        mutableStateOf(runCatching { YoutubeDL.getInstance().version(context) }.getOrNull() ?: "Built-in")
    }
    var checkingAppUpdate by remember { mutableStateOf(false) }
    var pendingAppRelease by remember { mutableStateOf<AppReleaseInfo?>(null) }
    var appDownloadPct by remember { mutableIntStateOf(-1) }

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
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp)
        ) {
            Text("Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(
                "SnapFetch v${AppUpdater.currentVersion(context)}  •  yt-dlp: $ytDlpVer",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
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
            Text("Folders & Filename", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { videoPicker.launch(null) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                    Text("Video: $videoFolder", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(onClick = { audioPicker.launch(null) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                    Text("Audio: $audioFolder", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = videoTplInput,
                onValueChange = {
                    videoTplInput = it
                    SettingsStore.setVideoTemplate(context, it)
                },
                label = { Text("Filename Template [Video]") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = audioTplInput,
                onValueChange = {
                    audioTplInput = it
                    SettingsStore.setAudioTemplate(context, it)
                },
                label = { Text("Filename Template [Audio]") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            SettingSwitchRow("Trim Filenames", trimNames) { SettingsStore.setTrimFilenames(context, it) }
            SettingSwitchRow("Clean / Restrict Filenames", restrictNames) { SettingsStore.setRestrictFilenames(context, it) }
            SettingSwitchRow("Save to Subdirectory (Channel)", saveSubdir) { SettingsStore.setSaveToSubdir(context, it) }

            OutlinedButton(
                onClick = {
                    SettingsStore.resetFolderAndFilenamePrefs(context)
                    videoFolder = StorageHelper.getFolderDisplayName(context, false)
                    audioFolder = StorageHelper.getFolderDisplayName(context, true)
                    Toast.makeText(context, "Folder & filename reset to default", Toast.LENGTH_SHORT).show()
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Reset Folder Preferences")
            }

            Spacer(Modifier.height(14.dp))
            HorizontalDivider()
            Spacer(Modifier.height(10.dp))

            SettingSwitchRow("Quick Download Mode", quickMode) { SettingsStore.setQuickDownloadMode(context, it) }
            if (quickMode) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1080, 720, 480, 360).forEach { h ->
                        FilterChip(
                            selected = quickHeight == h,
                            onClick = { SettingsStore.setQuickVideoHeight(context, h) },
                            label = { Text("${h}p") }
                        )
                    }
                }
            }
            SettingSwitchRow("Incognito Download Mode", incognito) { SettingsStore.setIncognitoMode(context, it) }
            SettingSwitchRow("SponsorBlock (Skip Sponsors)", sponsorBlock) { SettingsStore.setSponsorBlock(context, it) }
            SettingSwitchRow("Embed Subtitles (EN / BN)", embedSubs) { SettingsStore.setEmbedSubtitles(context, it) }

            Spacer(Modifier.height(10.dp))
            HorizontalDivider()
            Spacer(Modifier.height(10.dp))

            Text("Engine & Updates", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            SettingSwitchRow("Auto-update yt-dlp (Every 3 days)", autoUpdateYtDlp) { SettingsStore.setAutoUpdateYtDlp(context, it) }
            SettingSwitchRow("Always Use yt-dlp Engine (Backup)", preferYtDlp) { SettingsStore.setPreferYtDlpEngine(context, it) }

            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                FilledTonalButton(
                    onClick = {
                        if (updatingYtDlp) return@FilledTonalButton
                        updatingYtDlp = true
                        scope.launch(Dispatchers.IO) {
                            val msg = try {
                                val st = YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.NIGHTLY)
                                SettingsStore.markYtDlpUpdated(context)
                                ytDlpVer = runCatching { YoutubeDL.getInstance().version(context) }.getOrNull() ?: ytDlpVer
                                "yt-dlp: $st ($ytDlpVer)"
                            } catch (e: Exception) {
                                "Update failed: ${e.message?.take(40)}"
                            }
                            withContext(Dispatchers.Main) {
                                updatingYtDlp = false
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (updatingYtDlp) "Updating..." else "Update yt-dlp")
                }
                OutlinedButton(
                    onClick = {
                        if (checkingAppUpdate) return@OutlinedButton
                        checkingAppUpdate = true
                        scope.launch {
                            val release = AppUpdater.checkLatestRelease(context)
                            checkingAppUpdate = false
                            if (release != null) {
                                pendingAppRelease = release
                            } else {
                                Toast.makeText(context, "App is up to date ✓", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (checkingAppUpdate) "Checking..." else "App Update")
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = {
                        StorageHelper.clearUnusedCache(context, DownloadEngine.getActiveTempIds())
                        cacheSize = StorageHelper.getCacheSizeMb(context)
                        Toast.makeText(context, "Temp cache cleared!", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Clear Temp ($cacheSize)")
                }
                OutlinedButton(
                    onClick = { context.startActivity(Intent(context, YtLoginActivity::class.java)) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("YT Login (Bot Fix)")
                }
            }
        }
    }

    pendingAppRelease?.let { rel ->
        AlertDialog(
            onDismissRequest = { if (appDownloadPct < 0) pendingAppRelease = null },
            title = { Text("Update Available: v${rel.versionName}") },
            text = {
                Column {
                    Text(rel.releaseNotes.ifBlank { "New fixes and extractor updates available." })
                    if (appDownloadPct >= 0) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(progress = { appDownloadPct / 100f }, modifier = Modifier.fillMaxWidth())
                        Text("Downloading APK: $appDownloadPct%")
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = appDownloadPct < 0,
                    onClick = {
                        appDownloadPct = 0
                        scope.launch {
                            val ok = AppUpdater.downloadAndInstallApk(context, rel.downloadUrl) { pct ->
                                appDownloadPct = pct
                            }
                            appDownloadPct = -1
                            pendingAppRelease = null
                            if (!ok) Toast.makeText(context, "Update download failed", Toast.LENGTH_SHORT).show()
                        }
                    }
                ) { Text("Update Now") }
            },
            dismissButton = {
                if (appDownloadPct < 0) {
                    TextButton(onClick = { pendingAppRelease = null }) { Text("Later") }
                }
            }
        )
    }
}

@Composable
private fun SettingSwitchRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
