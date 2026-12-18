package io.github.thatsfguy.reticulum.android.ui.screens

import android.graphics.BitmapFactory
import io.github.thatsfguy.reticulum.android.MainActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import io.github.thatsfguy.reticulum.android.R
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.thatsfguy.reticulum.android.ui.audio.VoiceClipPlayback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.github.thatsfguy.reticulum.android.platform.ImageCompress
import io.github.thatsfguy.reticulum.android.storage.UnreadTally
import io.github.thatsfguy.reticulum.android.ui.ReticulumViewModel
import io.github.thatsfguy.reticulum.android.ui.RoomLinkConfirmDialog
import io.github.thatsfguy.reticulum.android.ui.displayableExternalUrl
import io.github.thatsfguy.reticulum.android.ui.linkify
import io.github.thatsfguy.reticulum.android.ui.UnreadPill
import io.github.thatsfguy.reticulum.engine.AudioMode
import io.github.thatsfguy.reticulum.engine.ImageResolutionTier
import io.github.thatsfguy.reticulum.engine.SendPipe
import io.github.thatsfguy.reticulum.engine.SendTimeEstimate
import io.github.thatsfguy.reticulum.store.StoredDestination
import io.github.thatsfguy.reticulum.store.StoredMessage
import io.github.thatsfguy.reticulum.util.avatarColors
import io.github.thatsfguy.reticulum.util.shortHash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun MessagesScreen(viewModel: ReticulumViewModel) {
    val conversations by viewModel.conversations.collectAsState(initial = emptyList())
    val pinned by viewModel.pinnedConversations.collectAsState(initial = emptySet())
    val search by viewModel.messageSearch.collectAsState(initial = "")
    val propagationSyncing by viewModel.propagationSyncing.collectAsState(initial = false)
    val propagationSyncResult by viewModel.propagationSyncResult.collectAsState(initial = null)
    val allDestinations by viewModel.allDestinations.collectAsState(initial = emptyList())
    val selectedHash by viewModel.selectedDestination.collectAsState()
    val unreadCounts by viewModel.unreadCounts.collectAsState(initial = emptyMap())
    // Fall back to the global destinations list when the selected hash
    // isn't in the conversation list — e.g. the user just tapped a row
    // on the Nodes tab to start a chat with a peer they've never
    // messaged. The override is conversation-view only.
    val selected = selectedHash?.let { hash ->
        conversations.firstOrNull { it.hash == hash }
            ?: allDestinations.firstOrNull { it.hash == hash }
    }
    var pendingNodeDelete by remember { mutableStateOf<StoredDestination?>(null) }
    var detailDest by remember { mutableStateOf<StoredDestination?>(null) }
    var pendingRename by remember { mutableStateOf<StoredDestination?>(null) }

    if (selected == null) {
        ThreadsList(
            conversations = conversations,
            pinned = pinned,
            unreadCounts = unreadCounts,
            search = search,
            onSearch = { viewModel.setMessageSearch(it) },
            onSync = { viewModel.syncPropagationAuto() },
            syncing = propagationSyncing,
            syncResult = propagationSyncResult,
            onPick = { hash -> viewModel.selectDestination(hash) },
            onShowDetail = { dest -> detailDest = dest },
        )
    } else {
        // System back / predictive-back returns to the conversation list
        // instead of falling through to the NavHost (which would leave the
        // Messages tab / exit the app). Issue #23.
        BackHandler { viewModel.selectDestination(null) }
        ConversationView(viewModel, selected, onBack = { viewModel.selectDestination(null) })
    }

    // Long-pressing a thread row opens the shared detail sheet.
    detailDest?.let { dest ->
        DestinationDetailSheet(
            dest = dest,
            onDismiss = { detailDest = null },
            onMessage = { hash -> viewModel.selectDestination(hash) },
            onOpenAsRrcHub = null,
            onRename = { d -> pendingRename = d },
            onToggleFavorite = { hash, fav -> viewModel.toggleFavorite(hash, fav) },
            onDelete = { d -> pendingNodeDelete = d },
            pinned = dest.hash in pinned,
            onTogglePin = { hash, p -> viewModel.setPinned(hash, p) },
        )
    }

    pendingNodeDelete?.let { dest ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingNodeDelete = null },
            title = { Text("Delete this destination?") },
            text = {
                Text(
                    "Removes ${dest.effectiveDisplayName.ifBlank { "(unnamed)" }} from local storage along with " +
                        "all message history. If they announce again later they'll reappear in Nodes " +
                        "(without prior history).",
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    val hash = dest.hash
                    pendingNodeDelete = null
                    viewModel.deleteDestinationAndMessages(hash)
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingNodeDelete = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    pendingRename?.let { dest ->
        var draft by remember(dest.hash) { mutableStateOf(dest.userLabel ?: "") }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingRename = null },
            title = { Text("Set a private nickname") },
            text = {
                Column {
                    Text(
                        "Stored on this device only — never sent on the wire.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "Announced name: ${dest.displayName.ifBlank { "(none)" }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        singleLine = true,
                        label = { Text("Nickname") },
                    )
                    Text(
                        "Leave empty to clear the nickname.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    val h = dest.hash
                    val label = draft.trim().ifBlank { null }
                    pendingRename = null
                    viewModel.setUserLabel(h, label)
                }) { Text("Save") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingRename = null }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun ThreadsList(
    conversations: List<StoredDestination>,
    pinned: Set<String>,
    unreadCounts: Map<String, UnreadTally>,
    search: String,
    onSearch: (String) -> Unit,
    onSync: () -> Unit,
    syncing: Boolean,
    syncResult: String?,
    onPick: (String) -> Unit,
    onShowDetail: (StoredDestination) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = search,
                onValueChange = onSearch,
                placeholder = { Text("Search conversations") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = if (search.isNotEmpty()) {
                    {
                        IconButton(onClick = { onSearch("") }) {
                            Icon(Icons.Default.Clear, contentDescription = "Clear search")
                        }
                    }
                } else null,
                singleLine = true,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.weight(1f),
            )
            // Pull queued messages from a propagation node (auto-picks
            // the best one). Shows a spinner while the sync runs.
            IconButton(onClick = onSync, enabled = !syncing) {
                if (syncing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = "Sync from propagation node",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
        syncResult?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
            )
        }
        if (conversations.isEmpty()) {
            if (search.isNotBlank()) {
                EmptyState(Icons.Default.Search, "No conversations match \"$search\".")
            } else {
                EmptyState(
                    Icons.Default.Email,
                    "No conversations yet — open a node on the Nodes tab and tap Message.",
                )
            }
        } else {
            // Pinned conversations on top, then the recency-sorted rest.
            val pinnedRows = conversations.filter { it.hash in pinned }
            val rest = conversations.filter { it.hash !in pinned }
            LazyColumn(Modifier.fillMaxSize()) {
                if (pinnedRows.isNotEmpty()) {
                    item("pinned_header") { SectionHeader("Pinned") }
                    items(pinnedRows, key = { "p-${it.hash}" }) { dest ->
                        ThreadRow(dest, unreadCounts[dest.hash] ?: UnreadTally(), onPick, onShowDetail)
                    }
                    if (rest.isNotEmpty()) {
                        item("recent_header") { SectionHeader("Recent") }
                    }
                }
                items(rest, key = { "r-${it.hash}" }) { dest ->
                    ThreadRow(dest, unreadCounts[dest.hash] ?: UnreadTally(), onPick, onShowDetail)
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ThreadRow(
    dest: StoredDestination,
    unread: UnreadTally,
    onPick: (String) -> Unit,
    onShowDetail: (StoredDestination) -> Unit,
) {
    // Tap opens the conversation; long-press opens the shared
    // destination detail sheet (contact / rename / delete actions) —
    // no more inline star + trash crowding the row (REDESIGN.md §6).
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = { onPick(dest.hash) },
                onLongClick = { onShowDetail(dest) },
            )
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(label = dest.effectiveDisplayName.ifBlank { dest.hash.take(2) }, seed = dest.hash)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            // Drop the resolveDisplayName service-type fallback
            // ("LXMF delivery") through to short-hash — every entry
            // in the Messages list is an LXMF delivery dest by
            // definition, so the label is misleading noise that makes
            // distinct unnamed peers look identical.
            Text(messagesContactName(dest), style = MaterialTheme.typography.titleMedium)
            Text(
                shortHash(dest.hash),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        UnreadPill(unread)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}


/** Pick the right name to render for [dest] in the Messages list.
 *  See iosApp MessagesView.name for the matching iOS implementation. */
private fun messagesContactName(dest: StoredDestination): String {
    val name = dest.effectiveDisplayName
    if (name.isBlank() || name == dest.appLabel) return shortHash(dest.hash)
    return name
}

@Composable
private fun ConversationView(viewModel: ReticulumViewModel, dest: StoredDestination, onBack: () -> Unit) {
    val messages by viewModel.messagesForSelected.collectAsState(initial = emptyList())
    // Seeded from the ViewModel's retained draft so text typed before
    // leaving the conversation comes back (issue #23). Re-keyed on
    // dest.hash so switching conversations loads the right draft.
    var draft by remember(dest.hash) { mutableStateOf(viewModel.draftFor(dest.hash)) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    // Long-press → Info / Delete targets (issue #23).
    var infoMessage by remember { mutableStateOf<StoredMessage?>(null) }
    var pendingDeleteMessage by remember { mutableStateOf<StoredMessage?>(null) }
    // Peer-supplied http(s) link awaiting a leave-the-mesh confirmation
    // before we open the system browser (audit L8).
    var pendingUrl by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    // LocalSoftwareKeyboardController is the Compose primitive for
    // imperative keyboard dismissal — equivalent to UIKit's
    // resignFirstResponder. Used by the Send button below so tapping
    // Send minimises the IME the way iMessage / WhatsApp do, matching
    // the iOS app shipped in v1.0.13.
    val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current

    // Image-attach state. `pendingImage` is the already-compressed JPEG
    // bytes (≤ 20 KB) ready to ship as LXMF field 6 alongside the next
    // Send; `compressing` shows a spinner during the decode + ladder
    // walk; `imageError` surfaces a user-visible refusal when even the
    // smallest ladder step can't fit. All three are conversation-local
    // and cleared when the user switches threads (the `remember` block
    // is keyed on the Composable identity, which recomposes per dest).
    var pendingImage by remember { mutableStateOf<ByteArray?>(null) }
    var compressing by remember { mutableStateOf(false) }
    var imageError by remember { mutableStateOf<String?>(null) }
    // File-attach state — `pendingFileBytes` rides the next Send as
    // LXMF field 5. A pending image and a pending file are mutually
    // exclusive (the engine rejects both); whichever was picked last
    // clears the other.
    var pendingFileBytes by remember(dest.hash) { mutableStateOf<ByteArray?>(null) }
    var pendingFileName by remember(dest.hash) { mutableStateOf<String?>(null) }
    // A picked photo URI parked while the resolution-tier chooser is
    // open; compression runs once the user picks a tier.
    var pendingPhotoUri by remember { mutableStateOf<android.net.Uri?>(null) }
    // A picked file URI parked synchronously by the OpenDocument callback;
    // the bytes are read by a LaunchedEffect below. Parking it in state
    // (instead of reading in the callback) keeps the read off a
    // rememberCoroutineScope() that an Activity recreation during the SAF
    // pick would have cancelled — the "pick a file, nothing happens" bug.
    var pendingFileUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var showAttachMenu by remember { mutableStateOf(false) }
    // Reply-to state — populated by swiping right on a bubble.
    // The composer area renders a "Replying to <name>: <preview>"
    // banner above the input field, with an X to cancel. The next
    // Send packages the reply with FIELD_REPLY_TO (0x30, SPEC §5.9.9).
    // Audit reference: 2026-05-13 reactions + replies feature.
    var replyingTo by remember(dest.hash) { mutableStateOf<StoredMessage?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Voice clips (LXMF FIELD_AUDIO) — Signal-style hold-to-record on the
    // composer's mic: press and hold records, release sends, slide left
    // cancels. Opus/OGG output needs API 29+, so the mic is gated on that.
    //
    // The clip exists only while the finger is down. Anything that cuts it
    // short (screen off, app backgrounded, conversation closed, Activity
    // recreated) cancels it and deletes the temp file, so unsent audio is
    // never left on disk — this replaces 1.2.123's persisted voice drafts
    // (#63). The screen is kept awake only for the length of the hold, and
    // MAX_VOICE_CLIP_MS caps a TalkBack-toggled (hands-free) recording.
    var voiceRecorder by remember(dest.hash) { mutableStateOf<android.media.MediaRecorder?>(null) }
    var voiceStartedAtMs by remember(dest.hash) { mutableStateOf(0L) }
    var voiceCancelArmed by remember(dest.hash) { mutableStateOf(false) }
    val recording = voiceRecorder != null
    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            android.widget.Toast.makeText(
                context, "Hold the mic to record", android.widget.Toast.LENGTH_SHORT,
            ).show()
        } else {
            imageError = "Microphone permission is needed to record voice clips"
        }
    }
    /** End the current recording. [send] = release (true) vs cancel /
     *  interruption (false). [autoStopped] = MediaRecorder already stopped
     *  itself at the duration cap, so its stop() is expected to throw. */
    fun finishVoiceRecording(send: Boolean, autoStopped: Boolean = false) {
        val rec = voiceRecorder ?: return
        voiceRecorder = null
        voiceCancelArmed = false
        val heldMs = android.os.SystemClock.elapsedRealtime() - voiceStartedAtMs
        val file = voiceRecordingFile(context)
        val stopped = stopVoiceRecording(rec) || autoStopped
        val bytes = if (send && stopped && heldMs >= MIN_VOICE_CLIP_MS) {
            runCatching { file.readBytes() }.getOrNull()
        } else null
        runCatching { file.delete() }
        when {
            !send -> Unit
            heldMs < MIN_VOICE_CLIP_MS -> android.widget.Toast.makeText(
                context, "Hold to record, release to send", android.widget.Toast.LENGTH_SHORT,
            ).show()
            bytes == null || bytes.isEmpty() -> imageError = "Recording failed — nothing to send"
            else -> viewModel.sendVoiceClip(bytes)
        }
    }
    /** Start recording; false if it couldn't (e.g. the permission prompt
     *  was shown instead), in which case the hold gesture does nothing. */
    fun beginVoiceRecording(): Boolean {
        if (voiceRecorder != null) return true
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            micPermLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
            return false
        }
        VoiceClipPlayback.stop() // don't record a clip that's playing
        val rec = startVoiceRecording(context, voiceRecordingFile(context)) {
            finishVoiceRecording(send = true, autoStopped = true)
        }
        if (rec == null) {
            imageError = "Couldn't start recording"
            return false
        }
        voiceStartedAtMs = android.os.SystemClock.elapsedRealtime()
        voiceCancelArmed = false
        voiceRecorder = rec
        return true
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, dest.hash) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) finishVoiceRecording(send = false)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            finishVoiceRecording(send = false)
        }
    }
    val view = LocalView.current
    DisposableEffect(recording) {
        if (recording) view.keepScreenOn = true
        onDispose { if (recording) view.keepScreenOn = false }
    }

    // Camera — the system camera app (ACTION_IMAGE_CAPTURE via TakePicture)
    // writes a full-size shot into a private cache/camera/ temp file served
    // by our non-exported FileProvider. It then goes through the same tier
    // chooser + ImageCompress re-encode as a picked photo (the re-encode
    // drops all EXIF, GPS included), and the temp file is deleted as soon as
    // that finishes or is cancelled. CAMERA is already declared for QR
    // scanning, so the capture intent needs it granted at runtime.
    var cameraPhotoPath by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf<String?>(null)
    }
    fun discardCameraPhoto() {
        cameraPhotoPath?.let { runCatching { java.io.File(it).delete() } }
        cameraPhotoPath = null
    }
    // The capture is launched from MainActivity's Activity-level launcher,
    // NOT a Compose rememberLauncherForActivityResult: on the A42 the
    // Compose launcher's TakePicture result was never delivered (the camera
    // saved the shot, but the chooser never opened) — the same failure the
    // file picker hit (see ReticulumViewModel.pickedFileUri). The finished
    // shot's path arrives via the ViewModel.
    LaunchedEffect(Unit) {
        viewModel.cameraPhotoPath.collect { path ->
            cameraPhotoPath = path
            pendingPhotoUri = cameraCaptureUri(context, java.io.File(path))
        }
    }
    fun launchCamera() {
        discardCameraPhoto()
        val activity = context.findActivity() as? MainActivity ?: return
        val file = newCameraCaptureFile(context)
        activity.takePhoto(file, cameraCaptureUri(context, file))
    }
    val cameraPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) launchCamera()
        else imageError = "Camera permission is needed to take a photo"
    }
    fun onCameraClick() {
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.CAMERA,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) launchCamera() else cameraPermLauncher.launch(android.Manifest.permission.CAMERA)
    }

    // PickVisualMedia (Android 13 photo picker, polyfilled on older
    // versions by Google Play Services) — read-only, scoped to the
    // chosen image, NO storage permission required. The picked Uri is
    // parked in `pendingPhotoUri`; the resolution-tier chooser dialog
    // then runs ImageCompress for the tier the user selects.
    val pickImage = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) pendingPhotoUri = uri
    }

    // File picker — OpenDocument (Storage Access Framework), the same
    // launcher Settings uses to import an identity archive. Any MIME
    // type; the bytes are read off the IO dispatcher and capped at
    // FILE_ATTACH_MAX_BYTES (the 4 MB receive ceiling).
    // File picking is launched from MainActivity's Activity-level launcher
    // (see ReticulumViewModel.pickedFileUri for why the Compose-remembered
    // launcher was unreliable here). The picked Uri arrives via the
    // ViewModel and is parked in pendingFileUri; the LaunchedEffect below
    // reads its bytes off the IO dispatcher.
    LaunchedEffect(Unit) {
        viewModel.pickedFileUri.collect { uri -> pendingFileUri = uri }
    }

    // Read a picked file's bytes once a URI lands. Runs in the live
    // composition scope (survives the recreation the SAF picker can
    // trigger); capped at FILE_ATTACH_MAX_BYTES. Clears pendingFileUri so
    // re-picking the same file re-triggers.
    LaunchedEffect(pendingFileUri) {
        val uri = pendingFileUri ?: return@LaunchedEffect
        val picked = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes == null) null else bytes to queryDisplayName(context, uri)
            }.getOrNull()
        }
        pendingFileUri = null
        when {
            picked == null ->
                imageError = "Couldn't read that file."
            picked.first.size > FILE_ATTACH_MAX_BYTES ->
                imageError = "File too large to send (max 4 MB)."
            else -> {
                pendingFileBytes = picked.first
                pendingFileName = picked.second
                pendingImage = null   // image and file are mutually exclusive
                imageError = null
            }
        }
    }

    // Newest-message visibility (issue #30) is now structural, not a
    // scroll effect: the message list below uses `reverseLayout = true`
    // with `bubbles.asReversed()` (index 0 = newest, rendered at the
    // bottom). The list is therefore anchored to the bottom by the
    // layout itself — the newest bubble's bottom edge stays pinned to the
    // viewport bottom through conversation entry, new-message arrival,
    // keyboard open (adjustResize shrinks the viewport from the bottom),
    // AND async row growth (images/reply-previews/reactions grow upward,
    // away from the anchor). This replaces the one-shot `scrollToItem`
    // pin that #30 was patched with three times (f15662b/d3e8065/22a9138)
    // and kept re-breaking.

    // imePadding() at the column level + windowSoftInputMode=adjustResize
    // in the manifest makes the keyboard shrink the LazyColumn instead of
    // pushing the header off-screen. With weight(1f) on the list, the
    // header and compose row stay anchored to top/bottom respectively
    // and only the messages area shrinks.
    Column(Modifier.fillMaxSize().imePadding()) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f).clickable(onClick = onBack),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("← ", style = MaterialTheme.typography.titleMedium)
                Avatar(label = dest.effectiveDisplayName.ifBlank { dest.hash.take(2) }, seed = dest.hash)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(messagesContactName(dest), style = MaterialTheme.typography.titleMedium)
                    Text(dest.hash, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
            androidx.compose.material3.TextButton(
                onClick = { showDeleteConfirm = true },
                enabled = messages.isNotEmpty(),
            ) {
                Text(
                    "Clear",
                    color = if (messages.isEmpty())
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                    else
                        MaterialTheme.colorScheme.error,
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        if (showDeleteConfirm) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showDeleteConfirm = false },
                title = { Text("Clear conversation?") },
                text = {
                    Text(
                        "Removes ${messages.size} message(s) with " +
                            "${dest.effectiveDisplayName.ifBlank { "this destination" }} from local " +
                            "storage. The destination itself stays in your contacts/inbox " +
                            "(long-press it on the threads list to delete the destination too).",
                    )
                },
                confirmButton = {
                    androidx.compose.material3.TextButton(onClick = {
                        showDeleteConfirm = false
                        viewModel.deleteMessagesForDestination(dest.hash)
                    }) { Text("Clear", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    androidx.compose.material3.TextButton(onClick = { showDeleteConfirm = false }) {
                        Text("Cancel")
                    }
                },
            )
        }

        // Single-message delete confirm (issue #23).
        pendingDeleteMessage?.let { target ->
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { pendingDeleteMessage = null },
                title = { Text("Delete message?") },
                text = {
                    Text(
                        "Removes this message from local storage on this device. It can't be " +
                            "unsent — the other side keeps their copy.",
                    )
                },
                confirmButton = {
                    androidx.compose.material3.TextButton(onClick = {
                        viewModel.deleteMessage(target.id)
                        pendingDeleteMessage = null
                    }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    androidx.compose.material3.TextButton(onClick = { pendingDeleteMessage = null }) {
                        Text("Cancel")
                    }
                },
            )
        }

        // New-hub confirmation for a tapped room link (audit M3). Driven
        // by the ViewModel so Messages and Rooms cannot drift.
        RoomLinkConfirmDialog(viewModel)

        // Leave-the-mesh confirmation for a peer-supplied http(s) link
        // (audit L8). Opening it reveals the user's real IP to an
        // attacker-chosen server — the one egress channel in an otherwise
        // zero-HTTP app — so make it a deliberate choice, not a stray tap.
        pendingUrl?.let { url ->
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { pendingUrl = null },
                title = { Text("Open link?") },
                text = {
                    Text(
                        "This opens in your browser and leaves the mesh. The site — chosen by " +
                            "the sender, not you — will see your real IP address and network.\n\n" +
                            displayableExternalUrl(url),
                    )
                },
                confirmButton = {
                    androidx.compose.material3.TextButton(onClick = {
                        runCatching {
                            context.startActivity(
                                android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse(url),
                                ),
                            )
                        }
                        pendingUrl = null
                    }) { Text("Open in browser") }
                },
                dismissButton = {
                    androidx.compose.material3.TextButton(onClick = { pendingUrl = null }) {
                        Text("Cancel")
                    }
                },
            )
        }

        // Single-message info sheet (issue #23).
        infoMessage?.let { target ->
            MessageInfoSheet(msg = target, onDismiss = { infoMessage = null })
        }

        // Filter out:
        //   - "outgoing-reaction" shadow rows — delivery-state
        //     tracking only, applied locally to the target bubble's
        //     reactionsJson on send.
        //   - totally-empty inbound rows — no text, no image, no
        //     file attachment. Some peers ship zero-body LXMF (we
        //     don't currently decode them into a meaningful
        //     payload); rendering blanks is just noise. The engine
        //     log still records "MessageReceived" so a curious user
        //     can see them in Diagnostics.
        val bubbles = messages.filter { msg ->
            if (msg.direction == "outgoing-reaction") return@filter false
            val hasText = msg.content.isNotEmpty()
            val hasImage = !msg.imageToken.isNullOrEmpty() || msg.imageBytes != null
            val hasFile = !msg.attachmentToken.isNullOrEmpty() || msg.attachmentBytes != null
            hasText || hasImage || hasFile
        }
        // Quick-lookup map for reply previews. Recomputed when
        // `messages` changes; cheap on the ~hundreds-of-rows scale a
        // conversation lives at. Lifted above LazyColumn because
        // `remember` needs a @Composable context and the
        // `LazyListScope` block isn't one.
        val byMessageId = remember(messages) {
            messages.mapNotNull { m -> m.messageId?.let { it to m } }.toMap()
        }
        // In-flight Resource-send progress, keyed by StoredMessage.id.
        // Populated from EngineEvent.ResourceProgress; the bubble
        // renders `↑ 47% · 215 B/s · ~1.3 min` next to the state glyph
        // until the row hits a terminal state and the ViewModel drops
        // the entry. Plain text sends (no Resource) never appear here.
        val resourceProgress by viewModel.outboundResourceProgress.collectAsState(initial = emptyMap())
        // What each in-flight send is doing ("connecting · try 2/3"),
        // from EngineEvent.SendStatus. Shown beside the state glyph.
        val sendStatuses by viewModel.sendStatus.collectAsState(initial = emptyMap())
        // Inbound Resource progress for THIS conversation — see the
        // receiving banner below the message list.
        val inboundProgress by viewModel.inboundResourceProgress.collectAsState(initial = emptyMap())

        // `reverseLayout` pins the EXISTING bottom content in place, but
        // a freshly-prepended message (the new list index 0) lands just
        // past the bottom anchor — off-screen behind the composer — so a
        // newly sent/received bubble appears "below the message text box".
        // reverseLayout alone can't fix that; it only preserves the
        // position of already-laid-out keyed items. Nudge to index 0 when
        // the newest message changes, but ONLY when the user is already
        // near the bottom, so reading back through history isn't yanked
        // down by an incoming message. This is the targeted complement to
        // the structural anchor (issue #30), not the old one-shot
        // scrollToItem-on-entry that kept re-breaking.
        val newestBubbleId = bubbles.lastOrNull()?.id
        LaunchedEffect(newestBubbleId) {
            if (newestBubbleId != null && listState.firstVisibleItemIndex <= 2) {
                listState.animateScrollToItem(0)
            }
        }

        // Being composed is what makes this conversation "on screen".
        // Opening it used to be the ONLY moment it was marked read, so a
        // message that arrived while the user sat here was instantly
        // newer than the read marker and raised an unread pill on the
        // conversation they were looking at — which then cleared when
        // they left and came back. Marking read as messages land fixes
        // that; the ViewModel ANDs in the Activity's started state, so a
        // conversation left open in a pocket still counts its unreads.
        DisposableEffect(dest.hash) {
            viewModel.setConversationOnScreen(dest.hash)
            onDispose {
                viewModel.setConversationOnScreen(null)
                VoiceClipPlayback.stop()
            }
        }
        LaunchedEffect(dest.hash, newestBubbleId) {
            if (newestBubbleId != null) viewModel.markConversationRead(dest.hash)
        }

        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp),
            state = listState,
            // reverseLayout anchors the list to the bottom (issue #30):
            // index 0 renders at the bottom, so feed newest-first via
            // asReversed() and the latest message stays just above the
            // composer with no manual scroll. See the #30 note above.
            reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp),
        ) {
            items(bubbles.asReversed(), key = { it.id }) { msg ->
                MessageBubble(
                    msg = msg,
                    quotedMessage = msg.replyToMessageId?.let { byMessageId[it] },
                    quotedSenderLabel = { other ->
                        // Best-effort label for the quoted message:
                        // "You" for outgoing rows, otherwise the
                        // contact's display name. Falls back to "Peer"
                        // when neither is available.
                        when (other.direction) {
                            "outgoing" -> "You"
                            else -> dest.effectiveDisplayName.ifBlank { "Peer" }
                        }
                    },
                    onReact = { emoji ->
                        val targetMsgId = msg.messageId
                        if (targetMsgId != null) {
                            viewModel.sendReaction(dest.hash, targetMsgId, emoji)
                        }
                    },
                    onSwipeReply = { replyingTo = msg },
                    onNomadLinkClick = { hash, path ->
                        viewModel.openNomadPageFromLink(hash, path)
                    },
                    onHttpLinkClick = { url -> pendingUrl = url },
                    onRrcRoomClick = { hubHash, room ->
                        viewModel.openRrcRoomFromLink(hubHash, room)
                    },
                    attachmentStore = viewModel.attachmentStore,
                    sendProgress = resourceProgress[msg.id],
                    sendStatus = sendStatuses[msg.id],
                    onShowInfo = { infoMessage = msg },
                    onDelete = { pendingDeleteMessage = msg },
                )
            }
        }

        // Receiving-attachment banner. An inbound LoRa image is minutes
        // of dead air before its bubble materializes — this surfaces
        // the in-flight transfer for THIS conversation while parts
        // land. Keyed by contact hash from LINKIDENTIFY; a transfer
        // from a peer that never identified can't be attributed to a
        // conversation and simply doesn't show (the message itself
        // still arrives). Entry drops at 100% when the bubble lands.
        inboundProgress[dest.hash]?.let { p ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        RoundedCornerShape(8.dp),
                    )
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Receiving attachment… " + transferReadout("↓", p),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                )
            }
        }

        // Reply banner — appears when the user swiped-right on a
        // bubble. Shows the target's sender + content preview, with
        // an X to cancel. The next Send packages the reply with
        // FIELD_REPLY_TO (0x30, SPEC §5.9.9).
        replyingTo?.let { target ->
            val targetLabel = if (target.direction == "outgoing") "You"
                              else dest.effectiveDisplayName.ifBlank { "Peer" }
            val preview = if (target.content.isNotEmpty()) target.content.take(80)
                          else if (target.hasImage) "📷 Image"
                          else if (target.hasFile) "📎 ${target.attachmentName ?: "File"}"
                          else "(empty)"
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        RoundedCornerShape(8.dp),
                    )
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Replying to $targetLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        preview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = { replyingTo = null }) {
                    Icon(Icons.Default.Clear, contentDescription = "Cancel reply")
                }
            }
        }

        // Preview chip for the pending image (or compress-error
        // message) — sits between the LazyColumn and the input Row so
        // the user can confirm what they're about to attach + dismiss
        // it with the × button before pressing Send.
        // Resolution-tier chooser — shown after a photo is picked, so
        // the user picks Full / Medium / Small / Micro before the
        // compress runs.
        pendingPhotoUri?.let { photoUri ->
            // The route this conversation's sends take, read once when
            // the chooser opens: null on TCP (every tier offered).
            val pipe = remember(photoUri) { sendPipeFor(viewModel, dest, messages) }
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { pendingPhotoUri = null; discardCameraPhoto() },
                title = { Text("Image quality") },
                text = {
                    Column {
                        Text(
                            SendTimeEstimate.chooserMessage(pipe),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                        ImageResolutionTier.entries.forEach { tier ->
                            val allowed = SendTimeEstimate.tierAllowed(tier, pipe)
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .alpha(if (allowed) 1f else 0.38f)
                                    .clickable(enabled = allowed) {
                                        pendingPhotoUri = null
                                        compressing = true
                                        imageError = null
                                        scope.launch {
                                            val bytes = withContext(Dispatchers.Default) {
                                                ImageCompress.compressForLxmf(
                                                    photoUri, context.contentResolver, tier,
                                                )
                                            }
                                            // Camera shot re-encoded (or failed):
                                            // the full-size original goes now.
                                            discardCameraPhoto()
                                            compressing = false
                                            if (bytes == null) {
                                                pendingImage = null
                                                imageError = "Image too large even at ${tier.label}."
                                            } else {
                                                pendingImage = bytes
                                                pendingFileBytes = null
                                                pendingFileName = null
                                                imageError = null
                                            }
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                            ) {
                                Column {
                                    Text(tier.label, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        SendTimeEstimate.tierCaption(tier, pipe),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    androidx.compose.material3.TextButton(onClick = {
                        pendingPhotoUri = null
                        discardCameraPhoto()
                    }) {
                        Text("Cancel")
                    }
                },
            )
        }

        // Warn when what's attached would take over a minute on this
        // route. Not a refusal: a file can't be shrunk, and the user may
        // want to send it anyway.
        val attachedSize = pendingImage?.size ?: pendingFileBytes?.size
        val slowWarning = remember(attachedSize, dest.hash) {
            attachedSize?.let { SendTimeEstimate.slowWarning(it, sendPipeFor(viewModel, dest, messages)) }
        }
        ImageAttachmentRow(
            pendingImage = pendingImage,
            pendingFileName = pendingFileName,
            pendingFileSize = pendingFileBytes?.size ?: 0,
            compressing = compressing,
            imageError = imageError,
            slowWarning = slowWarning,
            onClear = {
                pendingImage = null
                pendingFileBytes = null
                pendingFileName = null
                imageError = null
            },
        )

        // Composer, Signal-style:
        //   empty:  [ Message…        (camera)(mic) ] (+)
        //   typing: [ Message…                  (+) ] (send)
        // The round button is Attach until there's something to send, then
        // Send; once typing, camera + mic collapse into an in-field (+) so
        // attaching stays one tap away. Material core has Add/Send; the mic
        // and camera glyphs are inlined Apache-2.0 vector drawables.
        val hasPayload = draft.isNotBlank() || pendingImage != null || pendingFileBytes != null
        val canSend = hasPayload && !compressing
        val iconTint = MaterialTheme.colorScheme.onSurfaceVariant
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it; viewModel.setDraft(dest.hash, it) },
                    placeholder = {
                        Text(
                            "Message ${dest.effectiveDisplayName.ifBlank { "" }}".trim(),
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    // The in-field buttons are NOT in this slot: anything inside
                    // the text field also gets the field's own press handling,
                    // which focused it and popped the keyboard mid-hold — the
                    // layout jump then cancelled the mic press. The slot only
                    // reserves their width; the real buttons are a sibling
                    // overlay below, so the field never sees those touches.
                    trailingIcon = {
                        val micShown = draft.isBlank() && android.os.Build.VERSION.SDK_INT >= 29
                        Spacer(Modifier.width(if (micShown) 96.dp else 48.dp))
                    },
                )
                // While recording, a live indicator covers the field (but not
                // the mic, which owns the in-progress press).
                if (recording) {
                    VoiceRecordingIndicator(
                        startedAtMs = voiceStartedAtMs,
                        cancelArmed = voiceCancelArmed,
                        modifier = Modifier
                            .matchParentSize()
                            .padding(end = 56.dp, top = 4.dp, bottom = 4.dp, start = 4.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(MaterialTheme.colorScheme.surface),
                    )
                }
                Row(
                    Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (draft.isBlank()) {
                        if (!recording) {
                            IconButton(onClick = { onCameraClick() }, enabled = !compressing) {
                                Icon(
                                    painterResource(R.drawable.ic_composer_camera),
                                    contentDescription = "Take photo",
                                    tint = iconTint,
                                )
                            }
                        }
                        if (android.os.Build.VERSION.SDK_INT >= 29) {
                            // key(): the mic must keep its identity while the row
                            // around it changes mid-hold (camera hides), or
                            // recomposition would cancel the press gesture.
                            androidx.compose.runtime.key("mic") {
                                HoldToRecordMicButton(
                                    recording = recording,
                                    onStart = { beginVoiceRecording() },
                                    onCancelArmed = { voiceCancelArmed = it },
                                    // Belt and braces: only a release while we're in
                                    // the foreground with window focus sends.
                                    onEnd = { cancelled ->
                                        val foreground = lifecycleOwner.lifecycle.currentState
                                            .isAtLeast(Lifecycle.State.RESUMED) && view.hasWindowFocus()
                                        finishVoiceRecording(send = !cancelled && foreground)
                                    },
                                    idleTint = iconTint,
                                )
                            }
                        }
                    } else {
                        IconButton(onClick = { showAttachMenu = true }, enabled = !compressing) {
                            Icon(Icons.Default.Add, contentDescription = "Attach", tint = iconTint)
                        }
                    }
                }
            }
            Spacer(Modifier.width(6.dp))
            // Round Attach / Send button. The attach menu anchors here for
            // both the round (+) and the in-field (+).
            Box {
                val primary = MaterialTheme.colorScheme.primary
                IconButton(
                    onClick = {
                        if (hasPayload) {
                            if (!canSend) return@IconButton
                            viewModel.sendMessage(
                                draft.trim(),
                                pendingImage,
                                pendingFileBytes,
                                pendingFileName,
                                replyToMessageId = replyingTo?.messageId,
                            )
                            draft = ""
                            viewModel.setDraft(dest.hash, "")
                            pendingImage = null
                            pendingFileBytes = null
                            pendingFileName = null
                            imageError = null
                            replyingTo = null
                            // Send was the user's "I'm done typing" cue —
                            // collapse the IME so they're back to the
                            // conversation view, matching iMessage and the
                            // iOS counterpart shipped in v1.0.13.
                            keyboardController?.hide()
                        } else {
                            showAttachMenu = true
                        }
                    },
                    enabled = !recording && (if (hasPayload) canSend else !compressing),
                    modifier = Modifier
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(
                            if (hasPayload && !canSend) primary.copy(alpha = 0.3f) else primary,
                        ),
                ) {
                    Icon(
                        if (hasPayload) Icons.Default.Send else Icons.Default.Add,
                        contentDescription = if (hasPayload) "Send" else "Attach",
                        tint = MaterialTheme.colorScheme.onPrimary,
                    )
                }
                androidx.compose.material3.DropdownMenu(
                    expanded = showAttachMenu,
                    onDismissRequest = { showAttachMenu = false },
                ) {
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text("Photo") },
                        onClick = {
                            showAttachMenu = false
                            pickImage.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                    )
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text("Camera") },
                        onClick = {
                            showAttachMenu = false
                            onCameraClick()
                        },
                    )
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text("File") },
                        onClick = {
                            showAttachMenu = false
                            (context.findActivity() as? MainActivity)?.pickFile()
                        },
                    )
                }
            }
        }
    }
}

/** Signal-style tap-back palette. Six emoji is the sweet spot —
 *  enough breadth that the user usually finds the right one without
 *  drilling into a full picker, but small enough to render inline
 *  on a narrow phone without scrolling. Order is by rough usage
 *  frequency: thumb / heart for affirmation, laugh / surprise / sad
 *  for reactions to content, hands as a generic acknowledgement. */
internal val REACTION_PALETTE: List<String> =
    listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

/** Compact human size for a file-attachment chip — "938 B" / "204 KB". */
private fun fileSizeLabel(bytes: Int): String =
    if (bytes < 1024) "$bytes B" else "${bytes / 1024} KB"

/**
 * One-line transfer readout: "↑ 42% · 215 B/s · ~1.3 min". Rate and
 * ETA appear once ≥1 s of byte flow has been observed (before that a
 * division by a tiny elapsed reads as a nonsense-huge rate); percent
 * alone renders until then. Matches the webclient v0.33.7 bubble
 * format. Recomputed at composition time — every progress event
 * recomposes the caller, so the readout stays fresh without a ticker.
 */
internal fun transferReadout(
    arrow: String,
    p: io.github.thatsfguy.reticulum.android.ui.TransferProgress,
    nowMs: Long = System.currentTimeMillis(),
): String {
    val parts = mutableListOf("$arrow ${p.percent}%")
    val elapsedMs = nowMs - p.startedAtMs
    if (p.startedAtMs > 0L && p.bytesTransferred > 0L && elapsedMs >= 1_000L) {
        val bps = p.bytesTransferred * 1000.0 / elapsedMs
        parts += if (bps >= 1024) "%.1f KB/s".format(bps / 1024) else "${bps.toInt()} B/s"
        val remaining = p.totalBytes - p.bytesTransferred
        if (bps > 0.0 && remaining > 0) {
            val etaSec = (remaining / bps).toLong()
            parts += when {
                etaSec >= 3600 -> "~%.1f h".format(etaSec / 3600.0)
                etaSec >= 60 -> "~%.1f min".format(etaSec / 60.0)
                else -> "~$etaSec s"
            }
        }
    }
    return parts.joinToString(" · ")
}

/** 4 MB — mirrors the engine's `INBOUND_ATTACHMENT_MAX_BYTES` receive
 *  ceiling (that constant is `internal` to the shared module, so the
 *  app re-states it). A file past this our own receiver would drop. */
private const val FILE_ATTACH_MAX_BYTES: Int = 4 * 1024 * 1024

/** The slow route a send to [dest] would take, or null over TCP / with
 *  nothing attached. See [SendTimeEstimate.pipeFor]. */
private fun sendPipeFor(
    viewModel: ReticulumViewModel,
    dest: StoredDestination,
    messages: List<StoredMessage>,
): SendPipe? = viewModel.service.value?.sendPipe(dest, messages)

/** Storage Access Framework display name for [uri], or "attachment"
 *  when the provider doesn't supply one. */
private fun queryDisplayName(context: android.content.Context, uri: android.net.Uri): String {
    val name = runCatching {
        context.contentResolver.query(
            uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null,
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()
    return name?.takeIf { it.isNotBlank() } ?: "attachment"
}

/** Walk the ContextWrapper chain to the host Activity. LocalContext in
 *  Compose is the Activity (possibly wrapped); callers need it to reach
 *  MainActivity's Activity-level file picker / save launcher. `internal` so
 *  Settings/Nomad (same module) can reuse it for their saves. */
internal fun android.content.Context.findActivity(): android.app.Activity? {
    var ctx: android.content.Context? = this
    while (ctx is android.content.ContextWrapper) {
        if (ctx is android.app.Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

/** Tap-to-play bubble for a received LXMF audio clip (FIELD_AUDIO, §5.9.3).
 *  The clip bytes live in the attachment store (or legacy blob); Opus/OGG
 *  plays via the system MediaPlayer, Codec2 is labelled unsupported until a
 *  decoder is bundled. */
@Composable
private fun AudioBubble(
    msg: StoredMessage,
    attachmentStore: io.github.thatsfguy.reticulum.store.AttachmentStore?,
    fg: androidx.compose.ui.graphics.Color,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val playing = VoiceClipPlayback.playingId == msg.id
    // Guards the async attachment load so a double-tap can't start two loads.
    var loading by remember(msg.id) { mutableStateOf(false) }
    val mode = msg.audioMode ?: 0
    val supported = AudioMode.isOpus(mode)
    val sizeLabel = fileSizeLabel(msg.attachmentSize ?: msg.attachmentBytes?.size ?: 0)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(fg.copy(alpha = 0.10f))
            .clickable {
                if (!supported) {
                    android.widget.Toast.makeText(
                        ctx, "This audio codec (Codec2) isn't supported yet",
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                    return@clickable
                }
                // Already loaded → this tap is pause / resume (#64).
                if (VoiceClipPlayback.pauseOrResume(msg.id)) return@clickable
                if (loading) return@clickable
                loading = true
                scope.launch {
                    val bytes = withContext(Dispatchers.IO) {
                        msg.attachmentToken?.let { attachmentStore?.load(it) } ?: msg.attachmentBytes
                    }
                    loading = false
                    if (bytes == null || bytes.isEmpty()) {
                        android.widget.Toast.makeText(
                            ctx, "No audio data", android.widget.Toast.LENGTH_SHORT,
                        ).show()
                        return@launch
                    }
                    VoiceClipPlayback.play(msg.id, bytes) {
                        android.widget.Toast.makeText(
                            ctx, "Couldn't play this audio clip", android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(if (playing) "⏸" else "▶", style = MaterialTheme.typography.bodyLarge, color = fg)
        Spacer(Modifier.width(8.dp))
        Column {
            Text(
                if (supported) "Voice clip" else "Voice clip · Codec2 (unsupported)",
                style = MaterialTheme.typography.bodyMedium,
                color = fg,
            )
            Text(
                "$sizeLabel · tap to play",
                style = MaterialTheme.typography.labelSmall,
                color = fg.copy(alpha = 0.7f),
            )
        }
    }
}

/** Shortest press that counts as a recording; anything shorter is a tap,
 *  answered with a "hold to record" hint instead of a near-empty clip. */
private const val MIN_VOICE_CLIP_MS = 600L

/** Hard cap on one voice clip. Bounds both the clip size and how long a
 *  hands-free (TalkBack-toggled) recording can hold the screen awake. */
private const val MAX_VOICE_CLIP_MS = 5 * 60 * 1000

/** The live recording target. Lives only for one hold: read and deleted on
 *  release, deleted on cancel, swept at cold start (sweepCaptureTempFiles). */
private fun voiceRecordingFile(context: android.content.Context): java.io.File =
    java.io.File(context.cacheDir, "voice-rec.ogg")

/** Start recording an Opus/OGG voice clip to [file], capped at
 *  MAX_VOICE_CLIP_MS ([onMaxDuration] fires on the main looper when the cap
 *  stops it). Opus output needs API 29+ (the mic is gated on that). Null on
 *  failure. */
private fun startVoiceRecording(
    context: android.content.Context,
    file: java.io.File,
    onMaxDuration: () -> Unit,
): android.media.MediaRecorder? {
    var rec: android.media.MediaRecorder? = null
    return runCatching {
        @Suppress("DEPRECATION")
        val r = if (android.os.Build.VERSION.SDK_INT >= 31)
            android.media.MediaRecorder(context) else android.media.MediaRecorder()
        rec = r
        r.setAudioSource(android.media.MediaRecorder.AudioSource.MIC)
        r.setOutputFormat(android.media.MediaRecorder.OutputFormat.OGG)
        r.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.OPUS)
        r.setOutputFile(file.absolutePath)
        r.setMaxDuration(MAX_VOICE_CLIP_MS)
        r.setOnInfoListener { _, what, _ ->
            if (what == android.media.MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) onMaxDuration()
        }
        r.prepare()
        r.start()
        r
    }.onFailure {
        runCatching { rec?.release() }
        runCatching { file.delete() }
    }.getOrNull()
}

/** Stop + release [rec]. False if the recorder had captured nothing usable
 *  (MediaRecorder.stop() throws when stopped before any data was written). */
private fun stopVoiceRecording(rec: android.media.MediaRecorder): Boolean {
    val ok = runCatching { rec.stop() }.isSuccess
    runCatching { rec.release() }
    return ok
}

/** Private directory the system camera app writes captures into, via the
 *  FileProvider scoped to exactly this path (res/xml/camera_capture_paths). */
private fun cameraCaptureDir(context: android.content.Context): java.io.File =
    java.io.File(context.cacheDir, "camera").apply { mkdirs() }

private fun newCameraCaptureFile(context: android.content.Context): java.io.File =
    java.io.File(cameraCaptureDir(context), "shot-${System.nanoTime()}.jpg")

private fun cameraCaptureUri(context: android.content.Context, file: java.io.File): android.net.Uri =
    androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.camera", file)

/**
 * Delete every capture/playback temp file the composer can leave behind if
 * the process dies mid-operation: the live voice recording, 1.2.123's
 * persisted `voice-draft-*.ogg` files, pre-1.2.123 `clip-play*` playback
 * copies, and camera captures. Call on a cold start only (not on Activity
 * recreation, when a camera capture may still be in flight).
 */
internal fun sweepCaptureTempFiles(context: android.content.Context) {
    val cache = context.cacheDir
    cache.listFiles()?.forEach { f ->
        val n = f.name
        if (n == "voice-rec.ogg" || (n.startsWith("voice-draft-") && n.endsWith(".ogg")) ||
            n.startsWith("clip-play")
        ) runCatching { f.delete() }
    }
    java.io.File(cache, "camera").listFiles()?.forEach { runCatching { it.delete() } }
}

/** Composer mic: press-and-hold records, release sends, slide left past
 *  ~96dp arms cancel (release then discards). For TalkBack, the semantic
 *  click toggles start / stop-and-send instead, since hold gestures are
 *  awkward there; MAX_VOICE_CLIP_MS still bounds that mode. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun HoldToRecordMicButton(
    recording: Boolean,
    onStart: () -> Boolean,
    onCancelArmed: (Boolean) -> Unit,
    onEnd: (cancelled: Boolean) -> Unit,
    idleTint: Color,
) {
    val start by rememberUpdatedState(onStart)
    val armCancel by rememberUpdatedState(onCancelArmed)
    val end by rememberUpdatedState(onEnd)
    val cancelPx = with(LocalDensity.current) { 96.dp.toPx() }
    // Per-gesture state; plain holders, not snapshot state (no recomposition).
    var downX by remember { mutableStateOf(0f) }
    var cancelArmed by remember { mutableStateOf(false) }
    var active by remember { mutableStateOf(false) }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(if (recording) MaterialTheme.colorScheme.errorContainer else Color.Transparent)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = if (recording) "Stop and send voice clip"
                else "Voice clip. Hold to record, release to send"
                onClick(label = if (recording) "Stop and send" else "Start recording") {
                    if (recording) end(false) else start()
                    true
                }
            }
            // Raw MotionEvents rather than pointerInput: Compose's
            // pointerInput reports a system cancel (screen off, window
            // focus lost) as an ordinary Release, which this button would
            // treat as "send". pointerInteropFilter surfaces ACTION_CANCEL
            // distinctly, and a cancel always discards.
            .pointerInteropFilter { ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downX = ev.x
                        cancelArmed = false
                        active = start()
                        true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        if (active) {
                            val nowArmed = ev.x - downX < -cancelPx
                            if (nowArmed != cancelArmed) {
                                cancelArmed = nowArmed
                                armCancel(nowArmed)
                            }
                        }
                        true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (active) { active = false; end(cancelArmed) }
                        true
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        if (active) { active = false; end(true) }
                        true
                    }
                    else -> true
                }
            },
    ) {
        Icon(
            painterResource(R.drawable.ic_composer_mic),
            contentDescription = null,
            tint = if (recording) MaterialTheme.colorScheme.error else idleTint,
        )
    }
}

/** "● 0:07   ‹ Slide to cancel" — shown over the message field while a
 *  voice clip is recording. */
@Composable
private fun VoiceRecordingIndicator(startedAtMs: Long, cancelArmed: Boolean, modifier: Modifier) {
    var elapsedMs by remember(startedAtMs) { mutableStateOf(0L) }
    LaunchedEffect(startedAtMs) {
        while (true) {
            elapsedMs = android.os.SystemClock.elapsedRealtime() - startedAtMs
            kotlinx.coroutines.delay(250)
        }
    }
    val secs = elapsedMs / 1000
    Row(modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("●", color = MaterialTheme.colorScheme.error)
        Spacer(Modifier.width(8.dp))
        Text("%d:%02d".format(secs / 60, secs % 60), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.weight(1f))
        Text(
            if (cancelArmed) "Release to cancel" else "‹ Slide to cancel",
            style = MaterialTheme.typography.bodyMedium,
            color = if (cancelArmed) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** True when this row carries an image — either an attachment-store
 *  token (current write path) or a legacy in-row blob (pre-store
 *  rows). docs/ATTACHMENT-STORE.md §3.3 dual-read. */
private val StoredMessage.hasImage: Boolean
    get() = imageToken != null || imageBytes != null

/** True when this row carries an audio clip (FIELD_AUDIO). The clip bytes
 *  reuse the attachment-store columns, so [audioMode] is the marker. */
private val StoredMessage.hasAudio: Boolean
    get() = audioMode != null

/** True when this row carries a (non-audio) file attachment — token or
 *  legacy blob. Audio clips reuse the same columns but render as a play
 *  bubble, so they're excluded here. */
private val StoredMessage.hasFile: Boolean
    get() = audioMode == null && (attachmentToken != null || attachmentBytes != null)

/**
 * Decode this row's attachment image at [maxDimPx] longer-edge.
 * Prefers the off-row `imageToken` (downsampled decode straight from
 * the store file); falls back to the legacy in-row `imageBytes` blob
 * for rows saved before the attachment store landed. Returns null when
 * the row carries no image or it can't be decoded. Does file I/O +
 * bitmap decode — call off the main thread.
 */
private fun decodeAttachmentImage(
    msg: StoredMessage,
    store: io.github.thatsfguy.reticulum.store.AttachmentStore?,
    maxDimPx: Int,
): android.graphics.Bitmap? {
    val token = msg.imageToken
    if (token != null) {
        val path = store?.pathFor(token) ?: return null
        return ImageCompress.decodeDownsampledFile(path, maxDimPx)
    }
    val legacy = msg.imageBytes ?: return null
    return ImageCompress.decodeOriented(legacy)
}

/** First [n] bytes of this row's attachment image (token file or legacy
 *  blob), for cheap format sniffing without loading a multi-MB JPEG.
 *  Call off the main thread. */
private fun attachmentImageHeader(
    msg: StoredMessage,
    store: io.github.thatsfguy.reticulum.store.AttachmentStore?,
    n: Int,
): ByteArray? {
    val token = msg.imageToken
    if (token != null) {
        val path = store?.pathFor(token) ?: return null
        return runCatching {
            java.io.File(path).inputStream().use { input ->
                val buf = ByteArray(n)
                val read = input.read(buf)
                if (read <= 0) null else buf.copyOf(read)
            }
        }.getOrNull()
    }
    val legacy = msg.imageBytes ?: return null
    return legacy.copyOf(minOf(n, legacy.size))
}

/** Full raw bytes of this row's attachment image. Only call once
 *  [attachmentImageHeader] + [isGifHeader] confirm a GIF — a GIF is well
 *  within our inbound size cap, unlike an arbitrary JPEG. Off-thread. */
private fun attachmentImageRawBytes(
    msg: StoredMessage,
    store: io.github.thatsfguy.reticulum.store.AttachmentStore?,
): ByteArray? {
    val token = msg.imageToken
    if (token != null) {
        val path = store?.pathFor(token) ?: return null
        return runCatching { java.io.File(path).readBytes() }.getOrNull()
    }
    return msg.imageBytes
}

/** GIF magic header: "GIF87a" / "GIF89a". `AnimatedImageDrawable` plays
 *  both still and animated GIFs, so "is it a GIF" is all we need. */
private fun isGifHeader(b: ByteArray): Boolean =
    b.size >= 6 &&
        b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() &&
        b[2] == 'F'.code.toByte() && b[3] == '8'.code.toByte() &&
        (b[4] == '7'.code.toByte() || b[4] == '9'.code.toByte()) &&
        b[5] == 'a'.code.toByte()

/** Decode [bytes] to an (animated) drawable via AOSP `ImageDecoder` — no
 *  third-party image lib (FOSS rule). API 28+; every call site is gated
 *  on `SDK_INT`. Null on decode failure. Off-thread. */
@androidx.annotation.RequiresApi(28)
private fun decodeAnimatedImage(bytes: ByteArray): android.graphics.drawable.Drawable? =
    runCatching {
        android.graphics.ImageDecoder.decodeDrawable(
            android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes)),
        )
    }.getOrNull()

/** Renders a (possibly animated) [drawable] in an `ImageView` and starts
 *  it, so received GIFs play instead of showing a frozen first frame.
 *  `AnimatedImageDrawable` is API 28+; callers gate on `SDK_INT` (the
 *  drawable is only ever non-null on 28+). */
@androidx.annotation.RequiresApi(28)
@Composable
private fun AnimatedGifImage(drawable: android.graphics.drawable.Drawable, modifier: Modifier) {
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { ctx ->
            android.widget.ImageView(ctx).apply {
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                adjustViewBounds = true
            }
        },
        update = { iv ->
            iv.setImageDrawable(drawable)
            (drawable as? android.graphics.drawable.AnimatedImageDrawable)?.start()
        },
        modifier = modifier,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    msg: StoredMessage,
    /** The locally-found target of this row's reply, if it's a
     *  reply and the target exists. Used to render the small
     *  quote-preview block at the top of the bubble. Null when
     *  this isn't a reply OR when the target hasn't arrived
     *  locally (in which case we render a "Replying to message
     *  …" fallback rather than the full preview). */
    quotedMessage: StoredMessage? = null,
    /** Label for the quoted message's sender — "You" for outgoing
     *  rows, the contact's display name for incoming. */
    quotedSenderLabel: (StoredMessage) -> String = { "" },
    onReact: (emoji: String) -> Unit,
    /** Invoked when the user swipes right past the threshold —
     *  the conversation view stores `msg` as the reply target
     *  and the composer banner appears above the text input. */
    onSwipeReply: () -> Unit = {},
    /** Invoked when the user taps a NomadNet cross-node link
     *  embedded in the message body (e.g.
     *  `dc77...c44f:/page/index.mu`). ConversationView routes it
     *  to `viewModel.openNomadPageFromLink`, which switches to the
     *  Nomad tab and loads the page. */
    onNomadLinkClick: (hash: String, path: String) -> Unit,
    /** Invoked when the user taps an http(s) link in the message body.
     *  ConversationView shows a leave-the-mesh confirmation before opening
     *  the browser (audit L8) — the link is never opened directly. */
    onHttpLinkClick: (url: String) -> Unit,
    /** Invoked when the user taps an RRC room link (`rrc://<hash>/<room>`,
     *  `rrc-room-links.md`) in the message body. ConversationView routes it
     *  to `viewModel.openRrcRoomFromLink`, which adds the hub if it is new,
     *  joins, and switches to the Rooms tab.
     *
     *  This defaulted to a no-op and was never wired here when room links
     *  shipped in 1.2.112, so a shared link rendered underlined and
     *  tappable in a DM and then did nothing — the one surface people
     *  actually share rooms into. Rooms had it; Messages did not.
     *
     *  The wiring was fixed then but the default was left in place, so
     *  the hazard survived one layer up from `linkify` — which takes
     *  these three without defaults for exactly this reason. All three
     *  are required here now too (audit 2026-09-02 L4). */
    onRrcRoomClick: (hubHash: String, room: String) -> Unit,
    /** Outbound delivery progress for this row's attachment send.
     *  Sourced from [ReticulumViewModel.outboundResourceProgress] by
     *  the calling screen. Null when there's no in-flight send for
     *  this msgId — the bubble shows only the state glyph. When set,
     *  renders `↑ 47% · 215 B/s · ~1.3 min` next to the glyph so a
     *  slow LoRa transfer is visibly progressing (and visibly HEALTHY
     *  — at LoRa speeds the rate is the health signal) rather than
     *  looking hung. */
    sendProgress: io.github.thatsfguy.reticulum.android.ui.TransferProgress? = null,
    /** What the engine is doing with this outgoing message right now
     *  ("connecting · try 2/3"), or null. No default, so a new call
     *  site has to decide where it comes from. */
    sendStatus: String?,
    /** Off-row attachment store. When this row carries an
     *  `imageToken` / `attachmentToken`, the bubble decodes the
     *  image (downsampled) and loads the file payload from here.
     *  Null before the service binds — the bubble then falls back
     *  to the legacy in-row `imageBytes` / `attachmentBytes`. */
    attachmentStore: io.github.thatsfguy.reticulum.store.AttachmentStore? = null,
    /** Long-press → Delete. Local-only delete of this row (issue #23). */
    onDelete: () -> Unit = {},
    /** Long-press → Info. Opens the metadata sheet for this row (#23). */
    onShowInfo: () -> Unit = {},
) {
    val outgoing = msg.direction == "outgoing"
    // MED-6 affordance: an "unverified" incoming bubble means the
    // signature on the LXMF body couldn't be matched against any
    // known announce yet. An attacker can craft this from an
    // attacker-chosen display name on first contact. Tint the
    // bubble background amber and prepend a warning row so the user
    // can't mistake it for a vouched-for message. Audit reference:
    // 2026-05-13 MED-6.
    val unverified = !outgoing && msg.state == "unverified"
    val bg = when {
        outgoing -> MaterialTheme.colorScheme.primary
        // Amber tint over the surface — 0x22 alpha keeps the text
        // readable while making the bubble visibly distinct from
        // verified-sender messages. ARGB order: alpha in the top
        // byte, so 0x22FFB300 = ~13% opacity amber.
        unverified -> androidx.compose.ui.graphics.Color(0x22FFB300).compositeOver(
            MaterialTheme.colorScheme.surface
        )
        else -> MaterialTheme.colorScheme.surface
    }
    val fg = if (outgoing) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    val align = if (outgoing) Alignment.CenterEnd else Alignment.CenterStart

    var showZoom by remember(msg.id) { mutableStateOf(false) }
    val attachScope = rememberCoroutineScope()
    // Attachment image decode — attachment-store phase 2
    // (docs/ATTACHMENT-STORE.md §3.3 dual-read, §3.6 downsampled
    // decode). An `imageToken` row decodes downsampled straight from
    // the store file: a multi-MB JPEG would otherwise full-decode to a
    // ~40 MB ARGB_8888 bitmap and OOM a scrolled conversation. A
    // legacy `imageBytes` row (saved before the store landed) still
    // decodes from the in-row blob. Both run off the main thread via
    // produceState — keyed on the row identity AND the store ref so a
    // late service bind re-triggers the decode. The timeline copy is
    // bubble-sized (~720 px); the zoom dialog re-decodes at screen
    // size only once it's actually opened.
    val imageBitmap by androidx.compose.runtime.produceState<android.graphics.Bitmap?>(
        initialValue = null, msg.id, attachmentStore,
    ) {
        value = withContext(Dispatchers.IO) {
            decodeAttachmentImage(msg, attachmentStore, maxDimPx = 720)
        }
    }
    val zoomBitmap by androidx.compose.runtime.produceState<android.graphics.Bitmap?>(
        initialValue = null, msg.id, attachmentStore, showZoom,
    ) {
        value = if (!showZoom) null else withContext(Dispatchers.IO) {
            decodeAttachmentImage(msg, attachmentStore, maxDimPx = 2048)
        }
    }
    // Animated-GIF support (no third-party image lib). If the attachment
    // is a GIF, decode it to an AnimatedImageDrawable via AOSP
    // ImageDecoder (API 28+) so it plays instead of rendering a frozen
    // first frame through BitmapFactory. Non-GIF rows leave this null and
    // use the bitmap path above; on API < 28 it also stays null and the
    // bitmap path shows the GIF's first frame (graceful degradation).
    // Sniffs the 6-byte header first so a big JPEG isn't fully read just
    // to be rejected. The zoom copy decodes only while the dialog is open.
    val gifDrawable by androidx.compose.runtime.produceState<android.graphics.drawable.Drawable?>(
        initialValue = null, msg.id, attachmentStore,
    ) {
        value = withContext(Dispatchers.IO) {
            if (!msg.hasImage || android.os.Build.VERSION.SDK_INT < 28) return@withContext null
            val header = attachmentImageHeader(msg, attachmentStore, 6) ?: return@withContext null
            if (!isGifHeader(header)) return@withContext null
            val full = attachmentImageRawBytes(msg, attachmentStore) ?: return@withContext null
            decodeAnimatedImage(full)
        }
    }
    val zoomGifDrawable by androidx.compose.runtime.produceState<android.graphics.drawable.Drawable?>(
        initialValue = null, msg.id, attachmentStore, showZoom,
    ) {
        value = if (!showZoom) null else withContext(Dispatchers.IO) {
            if (!msg.hasImage || android.os.Build.VERSION.SDK_INT < 28) return@withContext null
            val header = attachmentImageHeader(msg, attachmentStore, 6) ?: return@withContext null
            if (!isGifHeader(header)) return@withContext null
            val full = attachmentImageRawBytes(msg, attachmentStore) ?: return@withContext null
            decodeAnimatedImage(full)
        }
    }
    // Long-press opens an actions popup: Copy (for any text-bearing
    // bubble) plus the tap-back reaction palette. Reactions are gated on:
    //   - msg.messageId != null (reactions need a target id; pre-
    //     1.1.33 rows don't carry one)
    //   - !outgoing (don't let the user react to their own
    //     messages — every reaction costs an LXMF round-trip, and
    //     self-reactions are a UX foot-gun without a clear use case)
    var showActions by remember(msg.id) { mutableStateOf(false) }
    var showEmojiPicker by remember(msg.id) { mutableStateOf(false) }
    val canReact = msg.messageId != null && !outgoing
    val canCopy = msg.content.isNotEmpty()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current

    // Decode the reactions JSON once per change; same `remember` key
    // pattern as the image decode above.
    val reactions = remember(msg.reactionsJson) {
        io.github.thatsfguy.reticulum.store.ReactionsJson.decode(msg.reactionsJson)
    }

    // Swipe-right-to-reply gesture state. Threshold + visual
    // pull animation. Accumulates horizontal drag; on release, if
    // we crossed the threshold AND there's a target msg_id to
    // reply to, fire onSwipeReply. Pre-1.1.33 rows (null
    // messageId) can't be replied to, so we suppress the gesture
    // for them — keeps the bubble visually stable.
    val canReply = msg.messageId != null
    val density = androidx.compose.ui.platform.LocalDensity.current
    val thresholdPx = with(density) { 64.dp.toPx() }
    var dragOffsetX by remember(msg.id) { androidx.compose.runtime.mutableStateOf(0f) }
    val animatedOffset by androidx.compose.animation.core.animateFloatAsState(
        targetValue = dragOffsetX,
        label = "swipe-reply-offset-${msg.id}",
    )

    Box(Modifier.fillMaxWidth(), contentAlignment = align) {
        Column(
            Modifier
                .offset { androidx.compose.ui.unit.IntOffset(animatedOffset.toInt(), 0) }
                .let { mod ->
                    if (canReply) {
                        // Modifier.draggable consumes horizontal drags and
                        // surfaces them via a state callback — higher-
                        // level than pointerInput + detectHorizontalDrag-
                        // Gestures, with built-in interaction-source
                        // bookkeeping. We accumulate the rightward-only
                        // drag into dragOffsetX (visual pull) and check
                        // the threshold on stop.
                        val dragState = rememberDraggableState { delta ->
                            if (delta > 0f || dragOffsetX > 0f) {
                                dragOffsetX = (dragOffsetX + delta)
                                    .coerceIn(0f, thresholdPx * 1.5f)
                            }
                        }
                        mod.draggable(
                            state = dragState,
                            orientation = Orientation.Horizontal,
                            onDragStopped = {
                                if (dragOffsetX >= thresholdPx) onSwipeReply()
                                dragOffsetX = 0f
                            },
                        )
                    } else mod
                }
                .clip(RoundedCornerShape(
                    topStart = 14.dp, topEnd = 14.dp,
                    bottomStart = if (outgoing) 14.dp else 4.dp,
                    bottomEnd   = if (outgoing) 4.dp else 14.dp,
                ))
                .background(bg)
                .let { mod ->
                    if (unverified) mod.border(
                        width = 1.dp,
                        color = androidx.compose.ui.graphics.Color(0xFFFFB300),
                        shape = RoundedCornerShape(
                            topStart = 14.dp, topEnd = 14.dp,
                            bottomStart = 4.dp, bottomEnd = 14.dp,
                        ),
                    ) else mod
                }
                .combinedClickable(
                    // Always long-pressable now — Delete / Info apply to any
                    // message, not just reactable/copyable ones (#23).
                    onClick = {},
                    onLongClick = { showActions = true },
                )
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .wrapContentSize(),
        ) {
            // Reply-preview block at the top of a reply bubble.
            // When we have the target locally, show the sender label
            // + truncated content. When we don't (target never
            // arrived), show a faded "Replying to a message…"
            // fallback so the user knows it WAS a reply even
            // without context. Audit reference: 2026-05-13.
            if (msg.replyToMessageId != null) {
                val quotedText = quotedMessage?.let {
                    val label = quotedSenderLabel(it)
                    val preview = if (it.content.isNotEmpty()) it.content.take(80)
                                  else if (it.hasImage) "📷 Image"
                                  else if (it.hasFile) "📎 ${it.attachmentName ?: "File"}"
                                  else "(empty)"
                    "$label: $preview"
                } ?: "Replying to a message…"
                Column(
                    modifier = Modifier
                        .padding(bottom = 4.dp)
                        .background(
                            fg.copy(alpha = 0.08f),
                            RoundedCornerShape(6.dp),
                        )
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Text(
                        quotedText,
                        style = MaterialTheme.typography.bodySmall,
                        color = fg.copy(alpha = 0.7f),
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
            if (unverified) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "⚠ Unverified sender",
                        color = androidx.compose.ui.graphics.Color(0xFFFFB300),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                Spacer(Modifier.height(4.dp))
            }
            if (msg.title.isNotEmpty()) {
                Text(msg.title, style = MaterialTheme.typography.labelMedium, color = fg)
                Spacer(Modifier.height(2.dp))
            }
            // Image renders ABOVE the text content — matches iMessage /
            // WhatsApp layout (caption-below-image). Image-only messages
            // (no text content) still get the bubble background; the
            // empty Text below collapses cleanly because content == "".
            val timelineGif = gifDrawable
            val timelineImage = imageBitmap
            if (timelineGif != null && android.os.Build.VERSION.SDK_INT >= 28) {
                AnimatedGifImage(
                    drawable = timelineGif,
                    modifier = Modifier
                        .heightIn(max = 220.dp)
                        .widthIn(max = 240.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showZoom = true },
                )
                if (msg.content.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                }
            } else if (timelineImage != null) {
                Image(
                    bitmap = timelineImage.asImageBitmap(),
                    contentDescription = "Attached image",
                    modifier = Modifier
                        .heightIn(max = 220.dp)
                        .widthIn(max = 240.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showZoom = true },
                )
                if (msg.content.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                }
            } else if (msg.hasImage) {
                // Token present but the downsampled decode is still in
                // flight (or the store file is unreadable) — keep the
                // bubble from collapsing to nothing for an image-only
                // message.
                Box(
                    Modifier
                        .heightIn(min = 80.dp)
                        .widthIn(min = 160.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(fg.copy(alpha = 0.06f)),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = fg.copy(alpha = 0.5f),
                    )
                }
                if (msg.content.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                }
            }
            if (msg.content.isNotEmpty()) {
                Text(
                    linkify(
                        content = msg.content,
                        fg = fg,
                        onNomadLink = onNomadLinkClick,
                        onHttpLink = onHttpLinkClick,
                        onRrcRoom = onRrcRoomClick,
                    ),
                    color = fg,
                )
            }
            // LXMF audio clip (FIELD_AUDIO, SPEC §5.9.3) — a tap-to-play
            // bubble. Opus/OGG plays via the system MediaPlayer; Codec2 is
            // not decodable without a bundled lib yet, so it's labelled
            // unsupported rather than played.
            if (msg.hasAudio) {
                if (msg.content.isNotEmpty() || msg.hasImage) {
                    Spacer(Modifier.height(6.dp))
                }
                AudioBubble(msg = msg, attachmentStore = attachmentStore, fg = fg)
            }
            // LXMF file attachment (FIELD_FILE_ATTACHMENTS, SPEC §5.9.7)
            // — a tappable chip. Tapping opens the system document
            // picker (SAF) so the user explicitly chooses where the
            // file lands; the bytes are never auto-opened or
            // auto-saved. The file name was sanitised on receive
            // (engine/sanitizeAttachmentName).
            if (msg.hasFile) {
                val attachName = msg.attachmentName ?: "attachment"
                // Byte count for the chip label: the off-row token
                // path carries it as `attachmentSize`; legacy rows
                // read it off the in-row blob.
                val attachSize = msg.attachmentSize ?: msg.attachmentBytes?.size ?: 0
                val ctx = androidx.compose.ui.platform.LocalContext.current
                // Save goes through MainActivity's Activity-level
                // CreateDocument launcher (MainActivity.saveFile): the
                // per-composition rememberLauncherForActivityResult used here
                // dropped its result on some devices (Activity recreation
                // during the SAF pick), leaving SAF's pre-created file at
                // 0 B. We resolve the bytes here (we have the attachment
                // store) and hand them to the Activity, which stages them in
                // the ViewModel and writes them when the picker returns. See
                // the chip onClick below.
                if (msg.content.isNotEmpty() || msg.hasImage) {
                    Spacer(Modifier.height(6.dp))
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(fg.copy(alpha = 0.10f))
                        .clickable {
                            // Resolve the bytes (we have the attachment store)
                            // then hand them to MainActivity's recreation-safe
                            // Activity-level save launcher.
                            attachScope.launch {
                                val token = msg.attachmentToken
                                val bytes = withContext(Dispatchers.IO) {
                                    if (token != null) attachmentStore?.load(token)
                                    else msg.attachmentBytes
                                }
                                val activity = ctx.findActivity() as? MainActivity
                                if (bytes == null || bytes.isEmpty() || activity == null) {
                                    android.widget.Toast.makeText(
                                        ctx, "Can't save — no data for this attachment",
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                    return@launch
                                }
                                activity.saveFile(attachName, bytes)
                            }
                        }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Text("📎", style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text(
                            attachName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = fg,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                        Text(
                            "${fileSizeLabel(attachSize)} · tap to save",
                            style = MaterialTheme.typography.labelSmall,
                            color = fg.copy(alpha = 0.7f),
                        )
                    }
                }
            }
            // Partial-delivery indicator. The engine writes the
            // IMAGE_DROPPED_MARKER prefix to lastError when an
            // image-bearing send had to fall back to opportunistic
            // (which strips images). The PROOF eventually flips state
            // to "delivered" but leaves lastError untouched, so this
            // condition holds for the lifetime of the row. The local
            // image bitmap stays rendered above — the sender DID try
            // to send it; we just couldn't get it to the recipient.
            val droppedFile = outgoing && msg.state == "delivered" &&
                msg.lastError?.startsWith("file dropped — ") == true
            val droppedImage = outgoing && msg.state == "delivered" &&
                msg.lastError?.startsWith("image dropped — ") == true
            val droppedAudio = outgoing && msg.state == "delivered" &&
                msg.lastError?.startsWith("voice clip dropped — ") == true
            if (droppedFile || droppedImage || droppedAudio) {
                Spacer(Modifier.height(4.dp))
                // Amber 700 — readable against both primary-tinted
                // outgoing bubbles (this warning only fires on
                // outgoing) AND surface-tinted ones (other themes /
                // future surface-only outgoing styling). Material 3
                // doesn't expose amber natively; inlining the hex is
                // simpler than registering a custom theme token for
                // a single one-line warning.
                Text(
                    "⚠ ${if (droppedFile) "File" else if (droppedAudio) "Voice clip" else "Image"} " +
                        "not delivered — link unreachable, text only",
                    color = androidx.compose.ui.graphics.Color(0xFFFFB300),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(formatTime(msg.timestamp), style = MaterialTheme.typography.bodySmall, color = fg.copy(alpha = 0.7f))
                if (outgoing) {
                    Spacer(Modifier.width(6.dp))
                    Text(stateGlyph(msg.state), style = MaterialTheme.typography.bodySmall, color = fg.copy(alpha = 0.7f))
                    // What the send is doing, while it is still going:
                    // a retry or a slow link is visible instead of a
                    // glyph that never changes. "sent" is included
                    // because a message sent without a link stays
                    // "sent" while it waits for its receipt and retries.
                    val inFlight = msg.state != "delivered" && msg.state != "failed"
                    val statusText = if (inFlight) sendStatus ?: queuedReason(msg) else null
                    if (statusText != null) {
                        Spacer(Modifier.width(4.dp))
                        Text(
                            statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = fg.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    // In-flight Resource (image / file) progress. Hidden
                    // once the row reaches a terminal state — the
                    // engine emits a clear on success (sendResource's
                    // 100% finally block drops the map entry), but on
                    // failure the map can hold a stale partial value
                    // (e.g. 87 %) until the process restarts; without
                    // this guard the bubble would render "✗ 87 %"
                    // long after the send abandoned. Plain text sends
                    // never enter the Resource flow so the map entry
                    // is null and this block doesn't fire.
                    val terminalState = msg.state == "delivered" ||
                        msg.state == "failed" ||
                        msg.state == "sent"
                    if (!terminalState) {
                        sendProgress?.let { p ->
                            Spacer(Modifier.width(4.dp))
                            Text(
                                transferReadout("↑", p),
                                style = MaterialTheme.typography.bodySmall,
                                color = fg.copy(alpha = 0.7f),
                            )
                        }
                    }
                }
                // Link metadata: on incoming bubbles, how the message
                // arrived; on delivered outgoing bubbles, how its receipt
                // (delivery proof) came back. Null over TCP (no radio
                // metrics) and on rows saved before the columns existed.
                val quality = linkQuality(msg)
                if (quality != null && (!outgoing || msg.state == "delivered")) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "· $quality",
                        style = MaterialTheme.typography.bodySmall,
                        color = fg.copy(alpha = 0.55f),
                    )
                }
            }
            // Aggregated reactions, rendered as `👍 2` chips below
            // the time row. Empty `reactions` collapses cleanly —
            // no spacing artifact for messages without reactions.
            if (reactions.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for ((emoji, senders) in reactions) {
                        Row(
                            modifier = Modifier
                                .background(
                                    fg.copy(alpha = 0.1f),
                                    RoundedCornerShape(10.dp),
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(emoji, style = MaterialTheme.typography.bodySmall)
                            if (senders.size > 1) {
                                Spacer(Modifier.width(2.dp))
                                Text(
                                    senders.size.toString(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = fg.copy(alpha = 0.7f),
                                )
                            }
                        }
                    }
                }
            }
        }
        // Long-press actions popup. Anchored to the bubble's Box;
        // dismisses on outside-tap. Shows a Copy action for any bubble
        // carrying text, plus the six-emoji tap-back palette for
        // reactable (incoming) messages.
        if (showActions) {
            androidx.compose.ui.window.Popup(
                alignment = Alignment.TopCenter,
                offset = androidx.compose.ui.unit.IntOffset(0, -120),
                onDismissRequest = { showActions = false },
                properties = androidx.compose.ui.window.PopupProperties(focusable = true),
            ) {
                Column(
                    modifier = Modifier
                        .background(
                            MaterialTheme.colorScheme.surface,
                            RoundedCornerShape(24.dp),
                        )
                        .border(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.outline,
                            shape = RoundedCornerShape(24.dp),
                        )
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    // Reaction palette (incoming messages) on its own row so
                    // it can't push the text actions off-screen (#23).
                    if (canReact) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            for (emoji in REACTION_PALETTE) {
                                Text(
                                    text = emoji,
                                    modifier = Modifier
                                        .clickable {
                                            showActions = false
                                            onReact(emoji)
                                        }
                                        .padding(8.dp),
                                    style = MaterialTheme.typography.titleLarge,
                                )
                            }
                            // Overflow into the full system emoji grid — the
                            // wire format (REACTION_CONTENT, §5.9.8) accepts any
                            // UTF-8, so senders aren't limited to the 6 quick
                            // picks. Keeps the popup open conceptually; the
                            // dialog handles the actual choice.
                            Text(
                                text = "＋",
                                modifier = Modifier
                                    .clickable {
                                        showActions = false
                                        showEmojiPicker = true
                                    }
                                    .padding(8.dp),
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (canCopy) {
                            Text(
                                text = "Copy",
                                modifier = Modifier
                                    .clickable {
                                        showActions = false
                                        clipboard.setText(AnnotatedString(msg.content))
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Text(
                            text = "Info",
                            modifier = Modifier
                                .clickable {
                                    showActions = false
                                    onShowInfo()
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Delete",
                            modifier = Modifier
                                .clickable {
                                    showActions = false
                                    onDelete()
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }

    // Full system emoji picker — the "+" overflow from the quick palette.
    // EmojiPickerView (androidx.emoji2:emoji2-emojipicker) is a View that
    // renders the entire emoji set with search + recents; host it via
    // AndroidView in a Dialog. Any pick flows into the same onReact path
    // as the quick palette — REACTION_CONTENT (SPEC §5.9.8) is arbitrary
    // UTF-8, so nothing downstream cares the emoji came from the full grid.
    if (showEmojiPicker) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { showEmojiPicker = false }) {
            androidx.compose.material3.Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth().height(360.dp),
            ) {
                androidx.compose.ui.viewinterop.AndroidView(
                    factory = { ctx ->
                        androidx.emoji2.emojipicker.EmojiPickerView(ctx).apply {
                            setOnEmojiPickedListener { picked ->
                                showEmojiPicker = false
                                onReact(picked.emoji)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    // Full-screen zoom dialog. The screen-sized copy (`zoomBitmap`) is
    // decoded by its own produceState the moment showZoom flips true —
    // a generous 2048 px cap, so even a multi-MB source stays well
    // short of an OOM. While that decode is in flight the dialog shows
    // a spinner rather than blocking the open.
    if (showZoom) {
        val zoom = zoomBitmap
        val zoomGif = zoomGifDrawable
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { showZoom = false },
            properties = androidx.compose.ui.window.DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnBackPress = true,
                dismissOnClickOutside = true,
            ),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.9f))
                    .clickable { showZoom = false },
                contentAlignment = Alignment.Center,
            ) {
                if (zoomGif != null && android.os.Build.VERSION.SDK_INT >= 28) {
                    // Animated GIF, full-screen — the ImageView's
                    // FIT_CENTER scales it to fit the screen, same as the
                    // bitmap path's ContentScale.Fit.
                    AnimatedGifImage(
                        drawable = zoomGif,
                        modifier = Modifier.fillMaxSize().padding(16.dp),
                    )
                } else if (zoom != null) {
                    // fillMaxSize + ContentScale.Fit grows the image to
                    // the largest size that fits the screen while
                    // preserving its aspect ratio — a tall portrait
                    // shot fills the height, a wide landscape one fills
                    // the width, neither is cropped or stretched.
                    Image(
                        bitmap = zoom.asImageBitmap(),
                        contentDescription = "Attached image (full size)",
                        contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                        modifier = Modifier.fillMaxSize().padding(16.dp),
                    )
                } else {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}

/**
 * Renders the pending-attachment state above the compose Row:
 *   - [compressing] = true → a small spinner + "Compressing…" label
 *   - [pendingImage] != null → a thumbnail of the compressed JPEG,
 *     the rendered byte size, and an × button to discard
 *   - [pendingFileName] != null → a 📎 chip with the file name + size
 *     and an × to discard
 *   - [imageError] != null → a red error caption (e.g. "Image too
 *     large to send"). The row collapses entirely when none apply.
 */
@Composable
private fun ImageAttachmentRow(
    pendingImage: ByteArray?,
    pendingFileName: String?,
    pendingFileSize: Int,
    compressing: Boolean,
    imageError: String?,
    slowWarning: String?,
    onClear: () -> Unit,
) {
    // "~4 min over LoRa, 3 hops" under the attachment name, in the
    // error colour: the user sees the cost before pressing Send.
    @Composable
    fun Caption(text: String, modifier: Modifier) {
        Column(modifier) {
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            if (slowWarning != null) {
                Text(
                    slowWarning,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
    when {
        compressing -> {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(8.dp))
                Text("Compressing image…", style = MaterialTheme.typography.bodySmall)
            }
        }
        pendingFileName != null -> {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("📎", style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.width(8.dp))
                Caption(
                    "$pendingFileName · ${fileSizeLabel(pendingFileSize)}",
                    Modifier.weight(1f),
                )
                IconButton(onClick = onClear) {
                    Icon(
                        Icons.Default.Clear,
                        contentDescription = "Remove file",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        pendingImage != null -> {
            // Decode the in-memory JPEG to a Bitmap once per byte-array
            // identity. `remember(pendingImage)` keys on the array ref;
            // a new pick replaces the bytes and re-decodes.
            val thumb = remember(pendingImage) {
                BitmapFactory.decodeByteArray(pendingImage, 0, pendingImage.size)
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb.asImageBitmap(),
                        contentDescription = "Pending image attachment",
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(6.dp)),
                    )
                    Spacer(Modifier.width(10.dp))
                }
                Caption("${pendingImage.size / 1024} KB image attached", Modifier.weight(1f))
                IconButton(onClick = onClear) {
                    Icon(
                        Icons.Default.Clear,
                        contentDescription = "Remove image",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        imageError != null -> {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    imageError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onClear) {
                    Icon(
                        Icons.Default.Clear,
                        contentDescription = "Dismiss error",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun Avatar(label: String, seed: String) {
    // Hash-derived background per Meshtastic-Android Node.colors — see
    // commonMain/util/AvatarColors.kt for the algorithm. Each
    // destination gets a stable colour from its hash; falls back to
    // the label's hashCode for non-hex seeds. useDarkText flag picks
    // black vs white text so initials stay legible regardless of
    // background luminance.
    val avatarColors = remember(seed) { avatarColors(seed) }
    val bg = Color(avatarColors.backgroundArgb)
    val fg = if (avatarColors.useDarkText) Color.Black else Color.White
    val initials = label.take(2).uppercase()
    Box(
        Modifier
            .size(34.dp).clip(CircleShape)
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        Text(initials, color = fg, style = MaterialTheme.typography.labelMedium)
    }
}

private fun formatTime(epochMs: Long): String {
    val cal = java.util.Calendar.getInstance().apply { timeInMillis = epochMs }
    return "%02d:%02d".format(cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE))
}

/** Why a queued message is waiting, from its stored lastError, for
 *  a bubble with no live status (e.g. after an app restart). */
private fun queuedReason(msg: io.github.thatsfguy.reticulum.store.StoredMessage): String? {
    if (msg.state != "queued") return null
    val err = msg.lastError ?: return null
    return when {
        "announce" in err -> "waiting for their announce"
        "transport" in err -> "waiting for a connection"
        else -> null
    }
}

private fun stateGlyph(state: String?): String = when (state) {
    "queued"      -> "🕒"
    "pending"     -> "⏳"
    "sending"     -> "↑"
    "sent"        -> "✓"
    "delivered"   -> "✓✓"
    "failed"      -> "✗"
    else          -> ""
}

// Link recognition + tappable-span construction moved to
// ui/MessageLinks.kt on 2026-08-31, so the Rooms screen can share one
// implementation instead of rendering peer text as inert plain Text.
// The audit-L8 http confirmation below is still the caller's job.

/** "-63 dBm · 2 mesh hops · 1 hop", or null when nothing is known.
 *  ALN mesh hops (issue #70): Reticulum sees the mesh as one link, so
 *  its own count reads 0 and is dropped in favour of the mesh count;
 *  Reticulum hops beyond the mesh still show. */
internal fun linkQuality(msg: StoredMessage): String? {
    val parts = buildList {
        msg.rssi?.let { add("$it dBm") }
        msg.meshHops?.let { add("$it mesh hop${if (it != 1) "s" else ""}") }
        msg.hopCount?.takeUnless { msg.meshHops != null && it == 0 }?.let {
            add("$it hop${if (it != 1) "s" else ""}")
        }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/** Send to receipt for a delivered outgoing message, or null. A
 *  delivered row's lastAttempt is set when the receipt arrives. */
internal fun roundTripText(msg: StoredMessage): String? {
    if (msg.direction != "outgoing" || msg.state != "delivered") return null
    val ms = msg.lastAttempt - msg.timestamp
    if (ms < 0) return null
    return when {
        ms < 10_000L -> "%.1f s".format(java.util.Locale.ROOT, ms / 1000.0)
        ms < 60_000L -> "${ms / 1000} s"
        ms < 3_600_000L -> "${ms / 60_000} min ${(ms / 1000) % 60} s"
        else -> "${ms / 3_600_000} h ${(ms / 60_000) % 60} min"
    }
}

/** Bottom sheet of a single message's metadata (issue #23 — "message
 *  info", à la Columba). Shows direction, time, delivery state, link
 *  metadata (RSSI/hops), and identifiers. Rows with no value are hidden. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun MessageInfoSheet(msg: StoredMessage, onDismiss: () -> Unit) {
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss) {
        val df = remember {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
        }
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Message info", style = MaterialTheme.typography.titleLarge)
            InfoRow("Direction", if (msg.direction == "outgoing") "Sent" else "Received")
            InfoRow("Time", df.format(java.util.Date(msg.timestamp)))
            InfoRow("State", msg.state)
            // On an outgoing row these describe the receipt.
            val receipt = if (msg.direction == "outgoing") "Receipt " else ""
            InfoRow("${receipt}RSSI", msg.rssi?.let { "$it dBm" })
            InfoRow(if (receipt.isEmpty()) "Hops" else "Receipt hops", msg.hopCount?.toString())
            InfoRow(if (receipt.isEmpty()) "Mesh hops" else "Receipt mesh hops", msg.meshHops?.toString())
            if (msg.direction == "outgoing") {
                if (msg.state == "delivered") {
                    InfoRow("Delivered", df.format(java.util.Date(msg.lastAttempt)))
                }
                InfoRow("Round trip", roundTripText(msg))
                InfoRow("Attempts", msg.attempts.takeIf { it > 0 }?.toString())
                InfoRow("Last error", msg.lastError)
            }
            InfoRow("Arrived via", msg.arrivedViaDest, mono = true)
            InfoRow("Message ID", msg.messageId, mono = true)
            InfoRow("Packet hash", msg.packetHash, mono = true)
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String?, mono: Boolean = false) {
    if (value.isNullOrBlank()) return
    Row(Modifier.fillMaxWidth()) {
        Text(
            label,
            modifier = Modifier.width(110.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            modifier = Modifier.weight(1f),
        )
    }
}
