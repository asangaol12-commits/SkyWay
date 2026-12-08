package com.ht.walkie.ui.screens

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.ContentScale
import com.ht.walkie.AppStrings
import com.ht.walkie.ChatMessage
import com.ht.walkie.RoomParticipant
import com.ht.walkie.SkyWayManager
import com.ht.walkie.WalkieUiState
import com.ht.walkie.ui.components.AudioVisualizer
import com.ht.walkie.ui.components.hyprlandBorder
import com.ht.walkie.ui.theme.*
import coil.compose.AsyncImage
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.VerticalDivider
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WalkieScreen(
    uiState: WalkieUiState,
    waveform: ByteArray,
    audioLevel: Float,
    onPttDown: () -> Unit,
    onPttUp: () -> Unit,
    onPttReset: () -> Unit,
    onJoinRoom: (String) -> Unit,
    onSignInClick: () -> Unit,
    onAnonymousSignInClick: () -> Unit,
    onSaveNickname: (String) -> Unit,
    onRetryInit: () -> Unit,
    isSignedIn: Boolean,
    isSigningIn: Boolean,
    onSendChat: (String) -> Unit,
    onChatInputChange: (String) -> Unit,
    onSelectPhoto: () -> Unit
) {
    var roomInputText by rememberSaveable(uiState.roomName) { mutableStateOf(uiState.roomName) }
    var showNicknameOverlay by rememberSaveable { mutableStateOf(false) }
    var previewUser by remember { mutableStateOf<RoomParticipant?>(null) }
    var showOwnPhotoPreview by remember { mutableStateOf(false) }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CyberBg)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .padding(12.dp)
        ) {
           // ===== HEADER CARD =====
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .hyprlandBorder(cornerRadius = 12.dp),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = CyberSurface)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        AsyncImage(
                            model = uiState.photoUrl,
                            contentDescription = AppStrings.PHOTO_DESC,
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .combinedClickable(
                                    onClick = onSelectPhoto,
                                    onLongClick = {
                                        if (uiState.photoUrl.isNotBlank()) {
                                            showOwnPhotoPreview = true
                                        }
                                    }
                                ),
                            contentScale = ContentScale.Crop
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${AppStrings.CHANNEL_LABEL}${uiState.roomName}",
                                color = CyberPrimary,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = uiState.nickname,
                                    color = CyberAccent,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "[${AppStrings.BUTTON_CHANGE}]",
                                    color = CyberPrimary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable { showNicknameOverlay = true }
                                        .padding(horizontal = 4.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = getStatusText(uiState),
                            color = getStatusColor(uiState.status),
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f)
                        )
                        PingIndicator(
                            ping = uiState.ping,
                            hasError = uiState.status == SkyWayManager.ConnectionStatus.ERROR
                        )
                        if (uiState.status == SkyWayManager.ConnectionStatus.ERROR) {
                            TextButton(
                                onClick = onRetryInit,
                                modifier = Modifier.height(20.dp),
                                contentPadding = PaddingValues(horizontal = 6.dp)
                            ) {
                                Text(
                                    text = AppStrings.BUTTON_RETRY,
                                    color = CyberRed,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }

            // Audio Visualizer
            Spacer(modifier = Modifier.height(6.dp))
            Box(modifier = Modifier.height(40.dp)) {
                val emptyWave = remember { ByteArray(0) }
                if (uiState.isVisualizerActive) {
                    val activeWaveform = if (uiState.status == SkyWayManager.ConnectionStatus.TRANSMITTING) waveform else emptyWave
                    AudioVisualizer(waveform = activeWaveform, audioLevel = audioLevel)
                } else {
                    Spacer(modifier = Modifier.fillMaxSize())
                }
            }

            // ===== CARD PESERTA + CHAT =====
            Spacer(modifier = Modifier.height(6.dp))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .hyprlandBorder(cornerRadius = 12.dp),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = CyberSurface)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(12.dp)
                ) {
                    ParticipantList(
                        users = uiState.roomUsers,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        onAvatarClick = { previewUser = it }
                    )

                    // Pemisah vertikal
                    VerticalDivider(
                        color = CyberDim.copy(alpha = 0.5f),
                        thickness = 1.dp,
                        modifier = Modifier.padding(horizontal = 8.dp)
                    )

                    ChatPanel(
                        messages = uiState.chatMessages,
                        inputText = uiState.chatInputText,
                        onInputChange = onChatInputChange,
                        onSend = onSendChat,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                }
            }

            // ===== INPUT ROOM =====
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = roomInputText,
                onValueChange = { roomInputText = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp),
                label = { Text(AppStrings.HINT_ROOM_INPUT, fontSize = 13.sp) },
                singleLine = true,
                textStyle = LocalTextStyle.current.copy(fontSize = 13.sp),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    imeAction = androidx.compose.ui.text.input.ImeAction.Done
                ),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                    onDone = {
                        if (roomInputText.isNotBlank()) {
                            onJoinRoom(roomInputText.trim())
                            focusManager.clearFocus()
                        }
                    }
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = CyberPrimary,
                    unfocusedBorderColor = CyberDim,
                    focusedLabelColor = CyberPrimary,
                    focusedTextColor = CyberTextPrimary,
                    unfocusedTextColor = CyberTextPrimary
                ),
                trailingIcon = {
                    TextButton(onClick = {
                        if (roomInputText.isNotBlank()) {
                            onJoinRoom(roomInputText.trim())
                            focusManager.clearFocus()
                        }
                    }) {
                        Text(AppStrings.BUTTON_JOIN, color = CyberPrimary, fontSize = 13.sp)
                    }
                }
            )

            // ===== PTT BUTTON =====
            Spacer(modifier = Modifier.height(6.dp))
            PttButton(
                isLocked = uiState.isPttLocked,
                isEnabled = isPttEnabled(uiState.status),
                onPttDown = onPttDown,
                onPttUp = onPttUp,
                onPttReset = onPttReset
            )
        }

        // Overlay Sign-In
        AnimatedVisibility(
            visible = !isSignedIn,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            SignInOverlay(
                onSignInClick = onSignInClick,
                onAnonymousSignInClick = onAnonymousSignInClick,
                isLoading = isSigningIn
            )
        }

        // Overlay Ubah Nama Panggilan
        AnimatedVisibility(visible = isSignedIn && showNicknameOverlay) {
            NicknameOverlay(
                currentNickname = uiState.nickname,
                onSave = { newNickname ->
                    if (newNickname.isNotBlank()) {
                        onSaveNickname(newNickname)
                        showNicknameOverlay = false
                    }
                },
                onDismiss = { showNicknameOverlay = false }
            )
        }

        previewUser?.let { user ->
            PhotoPreviewDialog(
                photoUrl = user.photoUrl,
                name = user.name,
                onDismiss = { previewUser = null }
            )
        }
        if (showOwnPhotoPreview) {
            PhotoPreviewDialog(
                photoUrl = uiState.photoUrl,
                name = uiState.nickname,
                onDismiss = { showOwnPhotoPreview = false }
            )
        }
    }
}

// ========== KOMPONEN LAINNYA ==========

@Composable
private fun PingIndicator(ping: Long?, hasError: Boolean) {
    if (!hasError && ping != null) {
        val pingColor = when {
            ping < 100 -> CyberGreen
            ping < 250 -> CyberAccent
            else -> CyberRed
        }
        Text(
            text = "${AppStrings.PING_LABEL}${ping}ms",
            color = pingColor,
            fontSize = 11.sp
        )
    }
}

@Composable
private fun ParticipantList(
    users: List<RoomParticipant>,
    modifier: Modifier = Modifier,
    onAvatarClick: (RoomParticipant) -> Unit
) {
    Column(modifier = modifier) {
        Text(
            text = AppStrings.USERS_TITLE,
            color = CyberAccent,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp
        )
        Spacer(modifier = Modifier.height(4.dp))
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            if (users.isEmpty()) {
                Text(
                    text = AppStrings.NO_PARTICIPANTS,
                    color = CyberTextPrimary.copy(alpha = 0.5f),
                    fontSize = 14.sp
                )
            } else {
                users.forEach { user ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(vertical = 2.dp)
                    ) {
                        ProfileAvatar(user.photoUrl, 24.dp, Modifier.clickable(
                            enabled = user.photoUrl.isNotBlank()
                        ) { onAvatarClick(user) })
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = user.name,
                            color = CyberTextPrimary,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatPanel(
    messages: List<ChatMessage>,
    inputText: String,
    onInputChange: (String) -> Unit,
    onSend: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val visibleMessages = remember(messages) { messages.takeLast(50) }

    Column(modifier = modifier) {
        Text(
            text = AppStrings.CHAT_TITLE,
            color = CyberAccent,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp
        )
        Spacer(modifier = Modifier.height(4.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
        ) {
            if (visibleMessages.isEmpty()) {
                Text(
                    text = AppStrings.NO_MESSAGES,
                    color = CyberTextPrimary.copy(alpha = 0.5f),
                    fontSize = 14.sp,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            } else {
                visibleMessages.forEach { msg ->
                    Text(
                        text = "${msg.senderName}: ${msg.text}",
                        color = CyberTextPrimary,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(vertical = 1.dp)
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            OutlinedTextField(
                value = inputText,
                onValueChange = onInputChange,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 32.dp),
                placeholder = { Text(AppStrings.CHAT_PLACEHOLDER, fontSize = 13.sp) },
                singleLine = true,
                textStyle = LocalTextStyle.current.copy(fontSize = 13.sp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = CyberPrimary,
                    unfocusedBorderColor = CyberDim,
                    focusedTextColor = CyberTextPrimary,
                    unfocusedTextColor = CyberTextPrimary
                )
            )
            Spacer(modifier = Modifier.width(6.dp))
            @Suppress("DEPRECATION")
            IconButton(
                onClick = {
                    if (inputText.isNotBlank()) {
                        onSend(inputText)
                    }
                },
                enabled = inputText.isNotBlank(),
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Send,
                    contentDescription = AppStrings.CHAT_SEND,
                    tint = CyberPrimary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun ProfileAvatar(
    photoUrl: String,
    size: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier
) {
    if (photoUrl.isBlank()) {
        Surface(
            modifier = modifier.size(size),
            shape = CircleShape,
            color = CyberDim
        ) {}
    } else {
        AsyncImage(
            model = photoUrl,
            contentDescription = AppStrings.PHOTO_DESC,
            modifier = modifier
                .size(size)
                .clip(CircleShape),
            contentScale = ContentScale.Crop
        )
    }
}

@Composable
private fun PhotoPreviewDialog(
    photoUrl: String,
    name: String,
    onDismiss: () -> Unit
) {
    if (photoUrl.isBlank()) return

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.72f))
                .clickable { onDismiss() },
            contentAlignment = Alignment.Center
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .clickable { },
                shape = RoundedCornerShape(12.dp),
                color = CyberSurface
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        AsyncImage(
                            model = photoUrl,
                            contentDescription = AppStrings.PHOTO_DESC,
                            modifier = Modifier
                                .fillMaxWidth()
                                .wrapContentHeight(),
                            contentScale = ContentScale.Fit
                        )
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.align(Alignment.TopEnd)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = AppStrings.BUTTON_CANCEL,
                                tint = Color.White
                            )
                        }
                    }
                    Text(
                        text = name,
                        color = CyberTextPrimary,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun PttButton(
    isLocked: Boolean,
    isEnabled: Boolean,
    onPttDown: () -> Unit,
    onPttUp: () -> Unit,
    onPttReset: () -> Unit
) {
    val view = LocalView.current
    val buttonText = if (isLocked) AppStrings.PTT_LOCKED else AppStrings.PTT_NORMAL
    val currentEnabled by rememberUpdatedState(isEnabled)

    val bgColor = when {
        !isEnabled -> CyberDim
        isLocked -> CyberAccent
        else -> CyberPrimary
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .height(60.dp)
            .clip(RoundedCornerShape(30.dp))
            .background(bgColor)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!currentEnabled) {
                        view.performHapticFeedback(HapticFeedbackConstants.REJECT)
                        return@awaitEachGesture
                    }
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onPttDown()

                    var isCleanRelease = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val pointerChange = event.changes.firstOrNull { it.id == down.id }
                                ?: continue

                            if (!pointerChange.pressed) {
                                isCleanRelease = true
                                break
                            }
                        }
                    } finally {
                        if (isCleanRelease) {
                            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY_RELEASE)
                            onPttUp()
                        } else {
                            onPttReset()
                        }
                    }
                }
            }
    ) {
        Text(
            text = buttonText,
            color = CyberBg,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun SignInOverlay(onSignInClick: () -> Unit, onAnonymousSignInClick: () -> Unit, isLoading: Boolean) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CyberBg.copy(alpha = 0.94f))
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = {}
            )
            .systemBarsPadding()
            .padding(horizontal = 24.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 400.dp)
                .hyprlandBorder(cornerRadius = 20.dp),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = CyberSurface)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "WALKIE // PTT",
                    color = CyberAccent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = AppStrings.OVERLAY_TITLE,
                    color = CyberPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Pilih metode masuk untuk bergabung ke saluran suara",
                    color = CyberTextSecondary,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(24.dp))
                Button(
                    onClick = onSignInClick,
                    enabled = !isLoading,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CyberPrimary,
                        contentColor = CyberBg,
                        disabledContainerColor = CyberPrimary.copy(alpha = 0.4f),
                        disabledContentColor = CyberBg.copy(alpha = 0.7f)
                    )
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            color = CyberBg,
                            strokeWidth = 2.5.dp
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                    }
                    Text(
                        text = if (isLoading) AppStrings.SIGN_IN_BUTTON_LOADING else AppStrings.SIGN_IN_BUTTON_LABEL,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedButton(
                    onClick = onAnonymousSignInClick,
                    enabled = !isLoading,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, CyberAccent),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = CyberTextPrimary,
                        disabledContentColor = CyberTextSecondary
                    )
                ) {
                    Text(
                        text = AppStrings.ANONYMOUS_SIGN_IN_BUTTON_LABEL,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun NicknameOverlay(
    currentNickname: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var text by rememberSaveable(currentNickname) { mutableStateOf(currentNickname) }
    var showEmptyError by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.85f)),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .padding(32.dp)
                .fillMaxWidth()
                .hyprlandBorder(cornerRadius = 20.dp),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = CyberSurface)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = AppStrings.OVERLAY_NICKNAME_TITLE,
                    color = CyberPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        showEmptyError = false
                    },
                    label = { Text(AppStrings.OVERLAY_NICKNAME_HINT) },
                    singleLine = true,
                    isError = showEmptyError,
                    supportingText = {
                        if (showEmptyError) {
                            Text(AppStrings.ERROR_EMPTY_NICKNAME, color = CyberRed)
                        }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = CyberPrimary,
                        unfocusedBorderColor = CyberDim,
                        focusedLabelColor = CyberPrimary,
                        focusedTextColor = CyberTextPrimary,
                        unfocusedTextColor = CyberTextPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(20.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) {
                        Text(AppStrings.BUTTON_CANCEL, color = CyberDim)
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = {
                            if (text.isBlank()) {
                                showEmptyError = true
                            } else {
                                onSave(text.trim())
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = CyberAccent)
                    ) {
                        Text(AppStrings.OVERLAY_NICKNAME_BUTTON)
                    }
                }
            }
        }
    }
}

@Composable
private fun getStatusText(state: WalkieUiState): String {
    return when (state.status) {
        SkyWayManager.ConnectionStatus.TRANSMITTING -> AppStrings.STATUS_TRANSMITTING
        SkyWayManager.ConnectionStatus.RECEIVING -> AppStrings.statusReceiving(state.speakerName.ifEmpty { state.statusDetail })
        SkyWayManager.ConnectionStatus.CONNECTED -> AppStrings.STATUS_CONNECTED
        SkyWayManager.ConnectionStatus.DISCONNECTED -> AppStrings.STATUS_DISCONNECTED
        SkyWayManager.ConnectionStatus.CONNECTING -> state.statusDetail.ifEmpty { AppStrings.STATUS_CONNECTING }
        SkyWayManager.ConnectionStatus.RECONNECTING -> state.statusDetail
        SkyWayManager.ConnectionStatus.ERROR -> AppStrings.statusError(state.statusDetail)
        else -> AppStrings.STATUS_INITIALIZING
    }
}

private fun getStatusColor(status: SkyWayManager.ConnectionStatus): Color {
    return when (status) {
        SkyWayManager.ConnectionStatus.TRANSMITTING, SkyWayManager.ConnectionStatus.ERROR -> CyberRed
        SkyWayManager.ConnectionStatus.RECEIVING -> CyberPrimary
        SkyWayManager.ConnectionStatus.CONNECTED -> CyberGreen
        SkyWayManager.ConnectionStatus.DISCONNECTED -> CyberDim
        else -> CyberAccent
    }
}

private fun isPttEnabled(status: SkyWayManager.ConnectionStatus): Boolean {
    return status == SkyWayManager.ConnectionStatus.TRANSMITTING ||
            status == SkyWayManager.ConnectionStatus.CONNECTED ||
            status == SkyWayManager.ConnectionStatus.RECEIVING
}
