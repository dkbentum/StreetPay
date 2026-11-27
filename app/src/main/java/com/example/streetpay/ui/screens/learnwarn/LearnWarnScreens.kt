package com.example.streetpay.ui.screens.learnwarn

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.streetpay.learnwarn.CommunityPostEntity
import com.example.streetpay.learnwarn.LearnWarnRules
import com.example.streetpay.learnwarn.Lessons
import com.example.streetpay.learnwarn.MyPostEntity
import com.example.streetpay.learnwarn.VoiceRecorder
import com.example.streetpay.ui.screens.settings.*
import com.example.streetpay.ui.viewmodel.LearnWarnViewModel
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

private fun formatDate(at: Long) = SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(at))

// ======================= Learn =======================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LearnScreen(viewModel: LearnWarnViewModel, onBack: () -> Unit, onOpenLesson: (String) -> Unit) {
    val posts by viewModel.published.collectAsState()
    val online by viewModel.online.collectAsState()
    val refreshing by viewModel.refreshing.collectAsState()
    val playing by viewModel.playing.collectAsState()
    var reporting by remember { mutableStateOf<CommunityPostEntity?>(null) }
    var reportNote by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { viewModel.refresh() }
    DisposableEffect(Unit) { onDispose { viewModel.stopAudio() } }

    reporting?.let { p ->
        ReportDialog(
            onSend = { reason ->
                reporting = null
                viewModel.report(p, reason) { ok ->
                    reportNote = if (ok) "Thanks. TransPay will review it." else "Couldn't send the report. Check the internet and try again."
                }
            },
            onDismiss = { reporting = null }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Learn") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                actions = {
                    if (refreshing) CircularProgressIndicator(modifier = Modifier.size(20.dp).padding(end = 4.dp), strokeWidth = 2.dp)
                    else IconButton(onClick = { viewModel.refresh() }) { Icon(Icons.Default.Refresh, contentDescription = "Refresh") }
                }
            )
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                SettingsSection(title = "Lessons") {
                    Lessons.all.forEachIndexed { i, lesson ->
                        if (i > 0) SettingsDivider()
                        SettingsNavRow(icon = Icons.AutoMirrored.Filled.MenuBook, title = lesson.title, supporting = lesson.summary) {
                            onOpenLesson(lesson.id)
                        }
                    }
                }
            }
            item {
                SectionTitle("Warnings from users")
                Text(
                    when {
                        online == false && posts.isEmpty() -> "Connect to the internet to download warnings shared by other users."
                        online == false -> "Offline. Showing the warnings saved on this phone."
                        posts.isEmpty() && online == true -> "No shared warnings yet."
                        else -> LearnWarnRules.DISCLAIMER
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 32.dp)
                )
                reportNote?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 32.dp, vertical = 4.dp))
                }
                Spacer(Modifier.height(8.dp))
            }
            items(posts, key = { it.id }) { post ->
                WarningCard(
                    post = post,
                    isPlaying = playing == post.id,
                    onPlay = { viewModel.playShared(post) },
                    onListen = { viewModel.listen(post.text) },
                    onReport = { reporting = post }
                )
            }
        }
    }
}

@Composable
private fun WarningCard(
    post: CommunityPostEntity,
    isPlaying: Boolean,
    onPlay: () -> Unit,
    onListen: () -> Unit,
    onReport: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Campaign, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                Spacer(Modifier.width(8.dp))
                Text(
                    LearnWarnRules.author(post.firstName, post.area) + " · " + formatDate(post.publishedAt),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (post.text.isNotBlank()) Text(post.text, style = MaterialTheme.typography.bodyLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (post.hasAudio) {
                    FilledTonalButton(onClick = onPlay) {
                        Icon(if (isPlaying) Icons.Default.Stop else Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (isPlaying) "Stop" else "Play ${post.audioDurationSec}s")
                    }
                }
                if (post.text.isNotBlank()) {
                    OutlinedButton(onClick = onListen) {
                        Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Listen")
                    }
                }
                Spacer(Modifier.weight(1f))
                TextButton(enabled = !post.reported, onClick = onReport) { Text(if (post.reported) "Reported" else "Report") }
            }
            Text("Shared by a user. Not a confirmed fraud record.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ReportDialog(onSend: (String) -> Unit, onDismiss: () -> Unit) {
    val reasons = listOf("False or misleading", "Names an innocent person", "Abusive or offensive", "Not about a scam")
    var selected by remember { mutableStateOf(reasons.first()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Report this warning") },
        text = {
            Column {
                reasons.forEach { r ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        RadioButton(selected = selected == r, onClick = { selected = r })
                        Text(r)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSend(selected) }) { Text("Send report") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

// ======================= Lesson =======================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LessonScreen(lessonId: String, viewModel: LearnWarnViewModel, onBack: () -> Unit) {
    val lesson = Lessons.get(lessonId)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(lesson?.title ?: "Lesson") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } }
            )
        }
    ) { padding ->
        if (lesson == null) {
            Text("This lesson is not available.", modifier = Modifier.padding(padding).padding(24.dp))
            return@Scaffold
        }
        LazyColumn(modifier = Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            itemsIndexed(lesson.parts) { i, part ->
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("${i + 1}. ${part.title}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(part.body, style = MaterialTheme.typography.bodyLarge)
                        OutlinedButton(onClick = { viewModel.listen("${part.title}. ${part.body}") }) {
                            Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Listen")
                        }
                    }
                }
            }
        }
    }
}

// ======================= Warn =======================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WarnScreen(viewModel: LearnWarnViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val mine by viewModel.mine.collectAsState()
    val playing by viewModel.playing.collectAsState()
    val recorder = remember { VoiceRecorder(context) }

    var text by rememberSaveable { mutableStateOf("") }
    var firstName by rememberSaveable { mutableStateOf("") }
    var area by rememberSaveable { mutableStateOf("") }
    var clip by remember { mutableStateOf<File?>(null) }
    var clipSeconds by remember { mutableStateOf<Int?>(null) }
    var recording by remember { mutableStateOf(false) }
    var elapsed by remember { mutableIntStateOf(0) }
    var problem by remember { mutableStateOf<String?>(null) }
    var sentNote by remember { mutableStateOf<String?>(null) }

    fun stopRecording() {
        val secs = recorder.stop()
        recording = false
        if (secs != null) { clip = recorder.file; clipSeconds = secs } else { clip = null; clipSeconds = null }
    }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            recording = recorder.start(onAutoStop = { stopRecording() })
            if (!recording) problem = "Couldn't start recording."
        } else problem = "Microphone permission is needed to record. You can still type your warning."
    }

    LaunchedEffect(recording) {
        while (recording) { elapsed = recorder.elapsedSeconds(); delay(250) }
    }
    LaunchedEffect(Unit) { viewModel.refresh() }
    DisposableEffect(Unit) { onDispose { if (recorder.isRecording) recorder.stop(); viewModel.stopAudio() } }

    val masked = LearnWarnRules.maskPhoneNumbers(text)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Warn others") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Share a scam you experienced so others can avoid it. TransPay checks every warning before others can see it.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(LearnWarnRules.MAX_TEXT); problem = null; sentNote = null },
                    label = { Text("What happened?") },
                    minLines = 4,
                    supportingText = { Text("${text.length} / ${LearnWarnRules.MAX_TEXT}") },
                    modifier = Modifier.fillMaxWidth()
                )
                if (LearnWarnRules.containsPhoneNumber(text)) {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(12.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Text("Phone numbers will be hidden like this:", style = MaterialTheme.typography.labelMedium)
                            Text(masked, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }

                // Voice message
                Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(16.dp)) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Mic, contentDescription = null,
                            tint = if (recording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                when {
                                    recording -> "Recording... ${elapsed}s / ${LearnWarnRules.MAX_AUDIO_SECONDS}s"
                                    clipSeconds != null -> "Voice message: ${clipSeconds}s"
                                    else -> "Voice message (optional, up to ${LearnWarnRules.MAX_AUDIO_SECONDS}s)"
                                },
                                style = MaterialTheme.typography.bodyLarge
                            )
                            if (!recording && clipSeconds == null) {
                                Text("Don't say anyone's full phone number.", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        when {
                            recording -> FilledTonalButton(onClick = { stopRecording() }) { Text("Stop") }
                            clip != null -> Row {
                                IconButton(onClick = { clip?.let { viewModel.playLocal("draft", it) } }) {
                                    Icon(if (playing == "draft") Icons.Default.Stop else Icons.Default.PlayArrow, contentDescription = "Play")
                                }
                                IconButton(onClick = { viewModel.stopAudio(); recorder.discard(); clip = null; clipSeconds = null }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete recording")
                                }
                            }
                            else -> FilledTonalButton(onClick = {
                                problem = null
                                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                    recording = recorder.start(onAutoStop = { stopRecording() })
                                    if (!recording) problem = "Couldn't start recording."
                                } else micPermission.launch(Manifest.permission.RECORD_AUDIO)
                            }) { Text("Record") }
                        }
                    }
                }

                OutlinedTextField(firstName, { firstName = it.take(LearnWarnRules.MAX_FIRST_NAME) },
                    label = { Text("Your first name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text("Leave empty to share as \"${LearnWarnRules.ANONYMOUS}\"") })
                OutlinedTextField(area, { area = it.take(LearnWarnRules.MAX_AREA) },
                    label = { Text("Town or area (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())

                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                sentNote?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }

                Button(
                    enabled = !recording,
                    onClick = {
                        when (val check = viewModel.share(text, clip, clipSeconds, firstName, area)) {
                            is LearnWarnRules.Check.Problem -> problem = check.message
                            LearnWarnRules.Check.Ok -> {
                                text = ""; firstName = ""; area = ""; clip = null; clipSeconds = null
                                sentNote = "Saved. It will be sent when you're online, then reviewed before others can see it."
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp)
                ) { Text("Share warning") }
                Text("You can share up to ${LearnWarnRules.MAX_POSTS_PER_DAY} warnings a day.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            if (mine.isNotEmpty()) {
                SettingsSection(title = "My warnings") {
                    mine.forEachIndexed { i, post ->
                        if (i > 0) SettingsDivider()
                        MyPostRow(post, viewModel)
                    }
                }
            }
        }
    }
}

@Composable
private fun MyPostRow(post: MyPostEntity, viewModel: LearnWarnViewModel) {
    val label = LearnWarnRules.statusLabel(post.state, post.remoteStatus, post.rejectReason, post.lastError)
    val tone = when {
        post.state == LearnWarnRules.SendState.FAILED -> StatusTone.ERROR
        post.remoteStatus == "published" -> StatusTone.POSITIVE
        post.remoteStatus == "rejected" || post.remoteStatus == "unpublished" -> StatusTone.NEUTRAL
        else -> StatusTone.WARNING
    }
    SettingsRow(
        icon = Icons.Default.Campaign,
        title = post.text.ifBlank { "Voice message (${post.audioDurationSec}s)" },
        supporting = "${formatDate(post.createdAt)} · $label",
        supportingMaxLines = 3
    ) {
        Column(horizontalAlignment = Alignment.End) {
            StatusPill(
                text = when {
                    post.state == LearnWarnRules.SendState.FAILED -> "Not sent"
                    post.state != LearnWarnRules.SendState.SENT -> "Queued"
                    post.remoteStatus == "published" -> "Published"
                    post.remoteStatus == "rejected" || post.remoteStatus == "unpublished" -> "Not published"
                    else -> "In review"
                },
                tone = tone
            )
            if (post.state == LearnWarnRules.SendState.FAILED) {
                Row {
                    TextButton(onClick = { viewModel.retry(post) }) { Text("Retry") }
                    TextButton(onClick = { viewModel.discard(post) }) { Text("Delete") }
                }
            }
        }
    }
}
