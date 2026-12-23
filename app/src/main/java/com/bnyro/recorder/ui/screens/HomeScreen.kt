package com.bnyro.recorder.ui.screens

import android.view.SoundEffectConstants
import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.bnyro.recorder.App
import com.bnyro.recorder.R
import com.bnyro.recorder.enums.RecorderState
import com.bnyro.recorder.enums.RecorderType
import com.bnyro.recorder.ui.Destination
import com.bnyro.recorder.ui.common.ClickableIcon
import com.bnyro.recorder.ui.models.RecorderModel
import com.bnyro.recorder.util.Preferences
import com.bnyro.recorder.util.SegmentState
import com.bnyro.recorder.util.WavFinalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    initialRecorder: RecorderType,
    onNavigate: (Destination) -> Unit,
    recorderModel: RecorderModel = viewModel(LocalContext.current as ComponentActivity)
) {
    val pagerState =
        rememberPagerState(initialPage = if (initialRecorder == RecorderType.VIDEO) 1 else 0) { 2 }
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val context = LocalContext.current
    var showDiscardDialog by remember { mutableStateOf(false) }

    // Core recording must be usable on the first frame: everything else (pending
    // scan, WAV self-heal) runs in the background and only surfaces through banners.
    LaunchedEffect(Unit) {
        if (Preferences.prefs.getBoolean(Preferences.autoRecordOnStartKey, false) &&
            recorderModel.recorderState == RecorderState.IDLE
        ) {
            recorderModel.startAudioRecorder(context)
        }
        (context.applicationContext as App).appScope.launch {
            withContext(Dispatchers.IO) {
                recorderModel.checkPendingRecordings(context)
            }
            if (!recorderModel.isSaving && recorderModel.pendingRecordings.isNotEmpty()) {
                recorderModel.pendingBannerDismissed = false
            }
            // Cheap and runs once per process.
            WavFinalizer.repairBrokenWavs(context)
        }
    }

    val appTitle = buildAnnotatedString {
        append(stringResource(R.string.app_name).substringBefore("-pro"))
        pushStyle(
            SpanStyle(
                fontSize = 10.sp,
                fontWeight = FontWeight.ExtraBold,
                color = Color(0x99D4AF37),
                baselineShift = BaselineShift.Superscript
            )
        )
        append("PRO")
        pop()
    }

    Scaffold(modifier = Modifier.fillMaxSize(), topBar = {
        TopAppBar(title = { Text(appTitle) }, actions = {
            ClickableIcon(
                imageVector = Icons.Default.Settings,
                contentDescription = stringResource(R.string.settings)
            ) {
                onNavigate(Destination.Settings)
            }
            ClickableIcon(
                imageVector = Icons.Default.VideoLibrary,
                contentDescription = stringResource(R.string.recordings)
            ) {
                onNavigate(Destination.RecordingPlayer)
            }
        })
    }, bottomBar = {
        Column {
            AnimatedVisibility(recorderModel.recorderState == RecorderState.IDLE) {
                NavigationBar {
                    NavigationBarItem(
                        icon = {
                            Icon(
                                imageVector = Icons.Default.Mic,
                                contentDescription = stringResource(
                                    id = R.string.record_sound
                                )
                            )
                        },
                        label = { Text(stringResource(R.string.record_sound)) },
                        selected = (pagerState.currentPage == 0),
                        onClick = {
                            view.playSoundEffect(SoundEffectConstants.CLICK)
                            scope.launch {
                                pagerState.animateScrollToPage(0)
                            }
                        }
                    )
                    NavigationBarItem(
                        icon = {
                            Icon(
                                imageVector = Icons.Default.Videocam,
                                contentDescription = stringResource(
                                    id = R.string.record_screen
                                )
                            )
                        },
                        label = { Text(stringResource(R.string.record_screen)) },
                        selected = (pagerState.currentPage == 1),
                        onClick = {
                            view.playSoundEffect(SoundEffectConstants.CLICK)
                            scope.launch {
                                pagerState.animateScrollToPage(1)
                            }
                        }
                    )
                }
            }
        }
    }) { paddingValues ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            // Lightweight segment publish status: in-progress / failed with explicit retry.
            // Finished segments waiting to be published never appear in the recovery prompt.
            val activeSegments = recorderModel.segmentTasks.filter {
                it.state == SegmentState.READY || it.state == SegmentState.PUBLISHING
            }
            val failedSegments = recorderModel.segmentTasks.filter { it.state == SegmentState.FAILED }
            if (activeSegments.isNotEmpty() || failedSegments.isNotEmpty()) {
                val hasFailed = failedSegments.isNotEmpty()
                val container = if (hasFailed) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.secondaryContainer
                }
                val content = if (hasFailed) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.onSecondaryContainer
                }
                Surface(
                    color = container,
                    contentColor = content,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (hasFailed) {
                            Icon(
                                imageVector = Icons.Default.Error,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        } else {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        val text = if (hasFailed) {
                            val first = failedSegments.first()
                            if (failedSegments.size == 1) {
                                val detail = first.error
                                if (detail.isNullOrBlank()) {
                                    stringResource(R.string.segment_save_failed_single, first.index)
                                } else {
                                    stringResource(R.string.segment_save_failed_detail, first.index, detail)
                                }
                            } else {
                                stringResource(R.string.segment_save_failed_many, failedSegments.size)
                            }
                        } else {
                            val first = activeSegments.first()
                            if (activeSegments.size > 1) {
                                stringResource(R.string.segment_saving_many, activeSegments.size)
                            } else {
                                val mb = String.format("%.1f MB", first.sourceBytes / 1024.0 / 1024.0)
                                val percent = if (first.state == SegmentState.PUBLISHING &&
                                    first.sourceBytes > 0 && first.copiedBytes > 0
                                ) {
                                    ((first.copiedBytes * 100) / first.sourceBytes)
                                        .toInt()
                                        .coerceIn(0, 100)
                                } else {
                                    null
                                }
                                if (percent != null) {
                                    stringResource(R.string.segment_saving_progress, first.index, mb, percent)
                                } else {
                                    stringResource(R.string.segment_saving_single, first.index, mb)
                                }
                            }
                        }
                        Text(
                            text = text,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (hasFailed) {
                            TextButton(onClick = {
                                recorderModel.retryFailedSegments(context)
                            }) {
                                Text(stringResource(R.string.retry))
                            }
                        }
                    }
                }
            }

            // Saving / saved / failed banner - dismisses itself after a moment.
            val saveFeedback = recorderModel.saveDone
            AnimatedVisibility(
                visible = (recorderModel.isSaving || saveFeedback != null) &&
                    recorderModel.segmentTasks.isEmpty()
            ) {
                val ok = saveFeedback?.ok ?: true
                val container = if (ok) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.errorContainer
                }
                val content = if (ok) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onErrorContainer
                }
                Surface(
                    color = container,
                    contentColor = content,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (recorderModel.isSaving) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = stringResource(R.string.saving_recording),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        } else {
                            Icon(
                                imageVector = if (ok) Icons.Default.Check else Icons.Default.Error,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            val name = saveFeedback?.name
                            val text = when {
                                !ok -> stringResource(R.string.save_failed)
                                name != null -> stringResource(R.string.saved_recording, name)
                                else -> stringResource(R.string.saved)
                            }
                            Text(
                                text = text,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Interrupted-recording prompt - stays until saved, deleted or dismissed.
            if (recorderModel.pendingRecordings.isNotEmpty() && !recorderModel.pendingBannerDismissed) {
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Restore,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        val count = recorderModel.pendingRecordings.size
                        val totalMb = recorderModel.pendingRecordings.sumOf { it.sizeMb }
                        Text(
                            text = stringResource(
                                R.string.unfinished_recordings_banner,
                                count,
                                String.format("%.1f MB", totalMb)
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            recorderModel.savePendingRecordings(context)
                        }) {
                            Text(stringResource(R.string.save))
                        }
                        IconButton(onClick = {
                            showDiscardDialog = true
                        }) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = stringResource(R.string.delete),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(onClick = {
                            recorderModel.pendingBannerDismissed = true
                        }) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(R.string.cancel),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            if (showDiscardDialog) {
                AlertDialog(
                    onDismissRequest = { showDiscardDialog = false },
                    title = { Text(stringResource(R.string.discard_pending_title)) },
                    text = {
                        val count = recorderModel.pendingRecordings.size
                        val totalMb = recorderModel.pendingRecordings.sumOf { it.sizeMb }
                        Text(
                            stringResource(
                                R.string.discard_pending_message,
                                count,
                                String.format("%.1f MB", totalMb)
                            )
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            showDiscardDialog = false
                            recorderModel.discardPendingRecordings(context)
                        }) {
                            Text(stringResource(R.string.delete))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showDiscardDialog = false }) {
                            Text(stringResource(R.string.cancel))
                        }
                    }
                )
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize()
            ) { index ->
                RecorderView(recordScreenMode = (index == 1))
            }
        }
    }
}