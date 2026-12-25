package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Book
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.AttachedFileDraft
import com.example.AttachmentMeta
import com.example.ChatMessage
import com.example.ChatUiState
import com.example.InstalledModelInfo
import com.example.ModelRoleBadge
import com.example.ModelState
import com.example.ModelWeightClassifier
import com.example.R
import com.example.SafeDocumentRunner
import com.example.Sender
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    uiState: ChatUiState,
    onOpenSettings: () -> Unit,
    onOpenCalendar: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onCreateChat: () -> Unit,
    onSelectChat: (String) -> Unit,
    onRenameChat: (chatId: String, newTitle: String) -> Unit,
    onPinChat: (String) -> Unit,
    onDeleteChat: (String) -> Unit,
    onSendMessage: (String) -> Unit,
    onStopGeneration: () -> Unit,
    onAttachFiles: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onToggleThinking: (Boolean) -> Unit,
    onSelectInstalledModel: (String) -> Unit,
    onOpenDiary: () -> Unit,
    onUpdateDiaryNow: () -> Unit,
    onClearChat: () -> Unit,
    onNoticeShown: () -> Unit,
    snackbarHostState: SnackbarHostState
) {
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val coroutineScope = rememberCoroutineScope()
    var inputText by rememberSaveable { mutableStateOf("") }
    var showClearDialog by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(uiState.userNotice) {
        val notice = uiState.userNotice
        if (!notice.isNullOrBlank()) {
            snackbarHostState.showSnackbar(notice)
            onNoticeShown()
        }
    }

    // При открытии/смене чата показываем конец истории, но НЕ скроллим при стриминге или длинном ответе модели
    LaunchedEffect(uiState.activeChatId) {
        if (uiState.messages.isNotEmpty()) {
            listState.scrollToItem(uiState.messages.lastIndex)
        }
    }

    LaunchedEffect(uiState.messages.size) {
        val lastMsg = uiState.messages.lastOrNull()
        if (lastMsg?.sender == Sender.USER && uiState.messages.isNotEmpty()) {
            listState.animateScrollToItem(uiState.messages.lastIndex)
        }
    }

    val isCurrentPinned = uiState.activeChatId.isNotBlank() && uiState.activeChatId == uiState.pinnedChatId
    val chatTitle = uiState.activeChat?.title ?: stringResource(R.string.app_name)

    val subtitleText = when {
        uiState.diaryState.isUpdating -> stringResource(R.string.subtitle_updating_diary)
        uiState.isGenerating -> stringResource(R.string.subtitle_generating)
        uiState.modelState is ModelState.Loading -> stringResource(R.string.subtitle_loading_model)
        uiState.modelState is ModelState.PermissionRequired -> stringResource(R.string.subtitle_permission_needed)
        uiState.modelState is ModelState.Ready -> stringResource(R.string.subtitle_ready)
        else -> stringResource(R.string.subtitle_no_model)
    }

    val statusDotColor = when {
        uiState.modelState is ModelState.Error -> MaterialTheme.colorScheme.error
        uiState.diaryState.isUpdating -> MaterialTheme.colorScheme.secondary
        uiState.modelState is ModelState.Ready -> MaterialTheme.colorScheme.primary
        uiState.modelState is ModelState.Loading || uiState.modelState is ModelState.PermissionRequired ->
            MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.outline
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ChatDrawerContent(
                chats = uiState.chats,
                activeChatId = uiState.activeChatId,
                pinnedChatId = uiState.pinnedChatId,
                developerModeEnabled = uiState.developerModeEnabled,
                onOpenSettings = {
                    coroutineScope.launch { drawerState.close() }
                    onOpenSettings()
                },
                onOpenCalendar = {
                    coroutineScope.launch { drawerState.close() }
                    onOpenCalendar()
                },
                onOpenDiagnostics = {
                    coroutineScope.launch { drawerState.close() }
                    onOpenDiagnostics()
                },
                onCreateChat = {
                    onCreateChat()
                    coroutineScope.launch { drawerState.close() }
                },
                onSelectChat = { id ->
                    onSelectChat(id)
                    coroutineScope.launch { drawerState.close() }
                },
                onRenameChat = onRenameChat,
                onPinChat = onPinChat,
                onDeleteChat = onDeleteChat
            )
        }
    ) {
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing.only(
                WindowInsetsSides.Top + WindowInsetsSides.Horizontal
            ),
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            topBar = {
                Column(modifier = Modifier.background(MaterialTheme.colorScheme.surface)) {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                            titleContentColor = MaterialTheme.colorScheme.onSurface
                        ),
                        navigationIcon = {
                            IconButton(
                                onClick = {
                                    coroutineScope.launch { drawerState.open() }
                                },
                                modifier = Modifier.testTag("open_menu_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Menu,
                                    contentDescription = stringResource(R.string.cd_open_menu)
                                )
                            }
                        },
                        title = {
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    if (isCurrentPinned) {
                                        Icon(
                                            imageVector = Icons.Rounded.PushPin,
                                            contentDescription = stringResource(R.string.cd_pin_icon),
                                            tint = MaterialTheme.colorScheme.secondary,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                    Text(
                                        text = chatTitle,
                                        style = MaterialTheme.typography.titleLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(statusDotColor)
                                    )
                                    Text(
                                        text = subtitleText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        },
                        actions = {
                            if (uiState.messages.isNotEmpty()) {
                                IconButton(
                                    onClick = { showClearDialog = true },
                                    modifier = Modifier.testTag("clear_chat_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.DeleteOutline,
                                        contentDescription = stringResource(R.string.cd_clear_chat),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            IconButton(
                                onClick = onUpdateDiaryNow,
                                enabled = uiState.activeDiaryEnabled && !uiState.diaryState.isUpdating,
                                modifier = Modifier.testTag("update_diary_button")
                            ) {
                                Box {
                                    DiarySyncIcon(
                                        isUpdating = uiState.diaryState.isUpdating,
                                        reduceAnimations = uiState.isGenerating,
                                        contentDescription = stringResource(R.string.cd_update_diary),
                                        tint = when {
                                            uiState.diaryState.isUpdating -> MaterialTheme.colorScheme.secondary
                                            !uiState.activeDiaryEnabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                            else -> MaterialTheme.colorScheme.onSurface
                                        }
                                    )
                                    if (uiState.pendingConsolidationCount > 0 && !uiState.diaryState.isUpdating) {
                                        Box(
                                            modifier = Modifier
                                                .size(7.dp)
                                                .align(Alignment.TopEnd)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.tertiary)
                                        )
                                    }
                                }
                            }
                            IconButton(
                                onClick = onOpenDiary,
                                modifier = Modifier.testTag("open_diary_button")
                            ) {
                                Box {
                                    Icon(
                                        imageVector = if (uiState.diaryState.content.isNotBlank()) {
                                            Icons.Rounded.Book
                                        } else {
                                            Icons.Outlined.Book
                                        },
                                        contentDescription = stringResource(R.string.cd_open_diary),
                                        tint = if (uiState.diaryState.content.isNotBlank()) {
                                            MaterialTheme.colorScheme.secondary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        }
                                    )
                                    if (uiState.diaryState.content.isNotBlank()) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .align(Alignment.TopEnd)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.secondary)
                                        )
                                    }
                                }
                            }
                        }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            },
            bottomBar = {
                ChatComposer(
                    text = inputText,
                    onTextChange = { inputText = it },
                    enabled = uiState.canSend,
                    modelState = uiState.modelState,
                    installedModels = uiState.installedModels,
                    modelRoleBadges = uiState.modelRoleBadges,
                    isGenerating = uiState.isGenerating,
                    pendingAttachments = uiState.pendingAttachments,
                    isExtractingAttachments = uiState.isExtractingAttachments,
                    supportsThinking = uiState.supportsThinkingForActiveModel,
                    thinkingEnabled = uiState.thinkingEnabled,
                    onAttachFiles = onAttachFiles,
                    onRemoveAttachment = onRemoveAttachment,
                    onToggleThinking = onToggleThinking,
                    onSelectInstalledModel = onSelectInstalledModel,
                    onSend = {
                        val trimmed = inputText.trim()
                        if ((trimmed.isNotEmpty() || uiState.pendingAttachments.isNotEmpty()) && uiState.canSend) {
                            inputText = ""
                            onSendMessage(trimmed)
                        }
                    },
                    onStop = onStopGeneration
                )
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.TopCenter
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 720.dp)
                ) {
                    CompactModelStrip(
                        uiState = uiState,
                        onOpenSettings = onOpenSettings
                    )

                    if (uiState.messages.isEmpty() && !uiState.isGenerating) {
                        EmptyChatView(
                            modelState = uiState.modelState,
                            hasDiaryFacts = uiState.diaryState.content.isNotBlank(),
                            onOpenSettings = onOpenSettings,
                            onOpenDiary = onOpenDiary,
                            modifier = Modifier.weight(1f)
                        )
                    } else {
                        val lastAssistantId = if (
                            uiState.developerModeEnabled &&
                            uiState.showCompactMetricsStrip &&
                            !uiState.isGenerating &&
                            uiState.lastInferenceMetrics != null
                        ) {
                            uiState.messages.lastOrNull { it.sender == Sender.ASSISTANT }?.id
                        } else {
                            null
                        }
                        val compactMetricsText = remember(lastAssistantId, uiState.lastInferenceMetrics) {
                            if (lastAssistantId != null) {
                                uiState.lastInferenceMetrics?.formatCompactStrip()
                            } else {
                                null
                            }
                        }
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(
                                items = uiState.messages,
                                key = { it.id }
                            ) { message ->
                                MessageBubble(
                                    message = message,
                                    compactMetricsText = if (message.id == lastAssistantId) {
                                        compactMetricsText
                                    } else {
                                        null
                                    }
                                )
                            }

                            if (uiState.isGenerating) {
                                val docProgress = uiState.documentProcessingProgress
                                val hasStreamingContent = uiState.streamingResponseText.isNotEmpty() ||
                                    uiState.streamingThinkingText.isNotEmpty()
                                if (docProgress != null && !hasStreamingContent) {
                                    item(key = "document_progress_indicator") {
                                        DocumentProgressBubble(
                                            progress = docProgress,
                                            reduceAnimations = true
                                        )
                                    }
                                } else if (hasStreamingContent) {
                                    item(key = "streaming_assistant_bubble") {
                                        MessageBubble(
                                            message = ChatMessage(
                                                id = "streaming_assistant_bubble",
                                                sender = Sender.ASSISTANT,
                                                text = uiState.streamingResponseText,
                                                thinkingText = uiState.streamingThinkingText
                                            ),
                                            isStreaming = true
                                        )
                                    }
                                } else {
                                    item(key = "typing_indicator") {
                                        ThinkingBubble(reduceAnimations = true)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.clear_chat_title),
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.clear_chat_body),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearDialog = false
                        onClearChat()
                    },
                    modifier = Modifier.testTag("confirm_clear_chat_button")
                ) {
                    Text(
                        text = stringResource(R.string.action_clear_chat),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text(
                        text = stringResource(R.string.action_cancel),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        )
    }
}

@Composable
private fun CompactModelStrip(
    uiState: ChatUiState,
    onOpenSettings: () -> Unit
) {
    when (val state = uiState.modelState) {
        is ModelState.Loading -> {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.5.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(12.dp))
                        val pctSuffix = state.progressPercent?.let { " $it%" } ?: ""
                        Text(
                            text = "${state.statusMessage ?: stringResource(R.string.subtitle_loading_model)}$pctSuffix",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    state.progressPercent?.let { pct ->
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { (pct / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        is ModelState.Ready -> Unit

        is ModelState.Error -> {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.Top) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = stringResource(R.string.cd_error_icon),
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        SelectionContainer {
                            Text(
                                text = state.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(max = 180.dp)
                                    .verticalScroll(rememberScrollState())
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = onOpenSettings,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("error_open_settings_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.action_settings),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        is ModelState.PermissionRequired,
        ModelState.NotSelected -> Unit
    }
}

@Composable
private fun EmptyChatView(
    modelState: ModelState,
    hasDiaryFacts: Boolean,
    onOpenSettings: () -> Unit,
    onOpenDiary: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isReady = modelState is ModelState.Ready
    val isBusy = modelState is ModelState.Loading

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_diary_empty),
            contentDescription = stringResource(R.string.cd_empty_illustration),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 280.dp)
                .clip(RoundedCornerShape(24.dp)),
            contentScale = ContentScale.Crop
        )

        Spacer(Modifier.height(20.dp))

        Text(
            text = stringResource(if (isReady) R.string.empty_ready_title else R.string.empty_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center
        )

        Spacer(Modifier.height(8.dp))

        Text(
            text = stringResource(if (isReady) R.string.empty_ready_body else R.string.empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp)
        )

        Spacer(Modifier.height(22.dp))

        AnimatedVisibility(visible = !isReady && !isBusy, enter = fadeIn(), exit = fadeOut()) {
            Button(
                onClick = onOpenSettings,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 300.dp)
                    .heightIn(min = 52.dp)
                    .testTag("empty_connect_model_button"),
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Settings,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.action_connect_model),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (!isReady && !isBusy) {
            Spacer(Modifier.height(10.dp))
        }

        OutlinedButton(
            onClick = onOpenDiary,
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 300.dp)
                .heightIn(min = 48.dp)
                .testTag("empty_open_diary_button"),
            shape = RoundedCornerShape(16.dp)
        ) {
            Icon(
                imageVector = if (hasDiaryFacts) Icons.Rounded.Book else Icons.Outlined.Book,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (hasDiaryFacts) {
                    "${stringResource(R.string.action_open_diary)} (заполнен)"
                } else {
                    stringResource(R.string.action_open_diary)
                },
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun MessageBubble(
    message: ChatMessage,
    isStreaming: Boolean = false,
    compactMetricsText: String? = null
) {
    val clipboard = LocalClipboardManager.current
    val timeText = remember(message.timestampMillis) {
        SimpleDateFormat("HH:mm", Locale.forLanguageTag("ru")).format(Date(message.timestampMillis))
    }

    val isUser = message.sender == Sender.USER
    val isError = message.sender == Sender.ERROR

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Bottom
    ) {
        Column(
            horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
            modifier = Modifier.widthIn(max = 580.dp)
        ) {
            Surface(
                color = when {
                    isUser -> MaterialTheme.colorScheme.primaryContainer
                    isError -> MaterialTheme.colorScheme.errorContainer
                    else -> MaterialTheme.colorScheme.surfaceContainer
                },
                shape = RoundedCornerShape(
                    topStart = 20.dp,
                    topEnd = 20.dp,
                    bottomStart = if (isUser) 20.dp else 6.dp,
                    bottomEnd = if (isUser) 6.dp else 20.dp
                )
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    val resolvedMetas = if (message.attachmentMetas.isNotEmpty()) {
                        message.attachmentMetas
                    } else {
                        message.attachmentNames.map { AttachmentMeta(fileName = it) }
                    }
                    if (resolvedMetas.isNotEmpty()) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(bottom = if (message.text.isNotBlank()) 8.dp else 0.dp)
                        ) {
                            resolvedMetas.forEach { meta ->
                                Surface(
                                    color = if (isUser) {
                                        MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Description,
                                            contentDescription = null,
                                            tint = if (isUser) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Column(modifier = Modifier.weight(1f, fill = false)) {
                                            Text(
                                                text = meta.fileName,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (isUser) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                },
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            val metaSub = formatAttachmentMetaLine(meta.sizeBytes, meta.charCount)
                                            if (metaSub.isNotEmpty()) {
                                                Text(
                                                    text = metaSub,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = if (isUser) {
                                                        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f)
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurfaceVariant
                                                    },
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (!isUser && !isError && message.thinkingText.isNotBlank()) {
                        var thinkingExpanded by remember(message.id) { mutableStateOf(false) }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = if (message.text.isNotBlank()) 8.dp else 0.dp)
                        ) {
                            Column {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clickable { thinkingExpanded = !thinkingExpanded }
                                        .padding(horizontal = 12.dp, vertical = 8.dp)
                                        .testTag("thinking_spoiler_toggle"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Psychology,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = stringResource(
                                            if (isStreaming && message.text.isBlank()) {
                                                R.string.thinking_spoiler_streaming_title
                                            } else {
                                                R.string.thinking_spoiler_title
                                            }
                                        ),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Icon(
                                        imageVector = if (thinkingExpanded) {
                                            Icons.Rounded.KeyboardArrowUp
                                        } else {
                                            Icons.Rounded.KeyboardArrowDown
                                        },
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                AnimatedVisibility(visible = thinkingExpanded) {
                                    SelectionContainer {
                                        Text(
                                            text = message.thinkingText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
                                                .testTag("thinking_spoiler_content")
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (message.text.isNotBlank()) {
                        SelectionContainer {
                            if (isUser || isError) {
                                Text(
                                    text = message.text,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (isUser) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onErrorContainer
                                    }
                                )
                            } else {
                                MarkdownText(
                                    markdown = message.text,
                                    textColor = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }

                    if (!isUser && !isError && !isStreaming && message.analysisSummary.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.testTag("analysis_summary_badge")
                        ) {
                            Text(
                                text = message.analysisSummary,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                if (isStreaming) {
                    Text(
                        text = stringResource(R.string.subtitle_generating),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
                    )
                } else {
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                    if (!isUser) {
                        Spacer(Modifier.width(4.dp))
                        IconButton(
                            onClick = { clipboard.setText(AnnotatedString(message.text)) },
                            modifier = Modifier.testTag("copy_message_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ContentCopy,
                                contentDescription = stringResource(R.string.action_copy),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            if (!isStreaming && !isUser && !compactMetricsText.isNullOrBlank()) {
                Text(
                    text = compactMetricsText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(horizontal = 6.dp)
                        .testTag("compact_metrics_strip")
                )
            }
        }
    }
}

@Composable
private fun ThinkingBubble(reduceAnimations: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 20.dp, bottomStart = 6.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (reduceAnimations) {
                    Icon(
                        imageVector = Icons.Rounded.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                } else {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    text = stringResource(R.string.subtitle_generating),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun DocumentProgressBubble(
    progress: SafeDocumentRunner.DocumentProcessingProgress,
    reduceAnimations: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 20.dp, bottomStart = 6.dp),
            modifier = Modifier
                .widthIn(max = 420.dp)
                .testTag("document_progress_card")
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (reduceAnimations) {
                        Icon(
                            imageVector = Icons.Outlined.Description,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                    } else {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Text(
                        text = progress.detailMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Spacer(Modifier.height(8.dp))
                val isFinalStage = progress.stageLabel.equals("Финал", ignoreCase = true)
                if (isFinalStage && !reduceAnimations) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                    )
                } else {
                    val fraction = when {
                        isFinalStage -> 1f
                        progress.totalParts > 0 ->
                            (progress.currentPart.toFloat() / progress.totalParts.toFloat()).coerceIn(0f, 1f)
                        else -> 0f
                    }
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatComposer(
    text: String,
    onTextChange: (String) -> Unit,
    enabled: Boolean,
    modelState: ModelState,
    installedModels: List<InstalledModelInfo>,
    modelRoleBadges: Map<String, com.example.ModelRoleBadge>,
    isGenerating: Boolean,
    pendingAttachments: List<AttachedFileDraft>,
    isExtractingAttachments: Boolean,
    supportsThinking: Boolean,
    thinkingEnabled: Boolean,
    onAttachFiles: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onToggleThinking: (Boolean) -> Unit,
    onSelectInstalledModel: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit
) {
    val isModelReady = modelState is ModelState.Ready
    val isModelLoading = modelState is ModelState.Loading
    var modelMenuExpanded by remember { mutableStateOf(false) }
    var thinkingMenuExpanded by remember { mutableStateOf(false) }
    val resolvedBadges = remember(installedModels, modelRoleBadges) {
        if (modelRoleBadges.isNotEmpty() || installedModels.size < 2) {
            modelRoleBadges
        } else {
            ModelWeightClassifier.resolveRoleBadges(installedModels)
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
    ) {
        Column {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (isExtractingAttachments) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (pendingAttachments.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 12.dp, end = 12.dp, top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    pendingAttachments.forEach { file ->
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 10.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Description,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                Column(modifier = Modifier.widthIn(max = 200.dp)) {
                                    Text(
                                        text = file.fileName,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = formatAttachmentMetaLine(file.sizeBytes, file.charCount),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.78f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(
                                    onClick = { onRemoveAttachment(file.id) },
                                    modifier = Modifier.testTag("remove_attachment_${file.id}")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = stringResource(R.string.action_delete),
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 720.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        IconButton(
                            onClick = onAttachFiles,
                            enabled = !isGenerating && !isExtractingAttachments,
                            modifier = Modifier.testTag("attach_file_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AttachFile,
                                contentDescription = stringResource(R.string.cd_attach_file),
                                tint = if (!isGenerating && !isExtractingAttachments) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                }
                            )
                        }

                        TextField(
                            value = text,
                            onValueChange = onTextChange,
                            enabled = !isGenerating,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("message_input"),
                            placeholder = {
                                Text(
                                    text = stringResource(
                                        if (isModelReady) R.string.input_placeholder
                                        else R.string.input_placeholder_no_model
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            singleLine = false,
                            maxLines = 6,
                            shape = RoundedCornerShape(24.dp),
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                                disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                                disabledIndicatorColor = Color.Transparent
                            ),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default)
                        )

                        if (isGenerating) {
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                shape = CircleShape,
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .clickable(onClick = onStop)
                                    .testTag("stop_generation_button")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Rounded.Stop,
                                        contentDescription = stringResource(R.string.cd_stop_generation),
                                        tint = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                        } else {
                            val canTapSend = enabled && (text.isNotBlank() || pendingAttachments.isNotEmpty())
                            Surface(
                                color = if (canTapSend) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                                shape = CircleShape,
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = canTapSend, onClick = onSend)
                                    .testTag("send_message_button")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.Send,
                                        contentDescription = stringResource(R.string.cd_send_message),
                                        tint = if (canTapSend) {
                                            MaterialTheme.colorScheme.onPrimary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                        },
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Простой выпадающий список выбора модели в нижней части поля ввода
                    val selectorLabel = when (modelState) {
                        is ModelState.Ready -> modelState.fileName
                        is ModelState.Loading -> {
                            val pct = modelState.progressPercent?.let { " $it%" } ?: ""
                            "${modelState.statusMessage ?: modelState.fileName}$pct"
                        }
                        else -> stringResource(R.string.composer_model_none)
                    }
                    val canOpenSelector = !isGenerating && !isModelLoading && installedModels.isNotEmpty()

                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, bottom = 4.dp)
                    ) {
                        val modelButtonWidth = (maxWidth * 0.50f).coerceIn(148.dp, 240.dp)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(modifier = Modifier.width(modelButtonWidth)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable(enabled = canOpenSelector) {
                                            modelMenuExpanded = true
                                        }
                                        .padding(horizontal = 8.dp, vertical = 6.dp)
                                        .testTag("composer_model_dropdown"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Memory,
                                        contentDescription = stringResource(R.string.cd_select_model_dropdown),
                                        tint = if (isModelReady) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = selectorLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (isModelReady) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (installedModels.isNotEmpty()) {
                                        Icon(
                                            imageVector = if (modelMenuExpanded) {
                                                Icons.Rounded.KeyboardArrowUp
                                            } else {
                                                Icons.Rounded.KeyboardArrowDown
                                            },
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }

                            StyledAnchoredPopup(
                                expanded = modelMenuExpanded,
                                onDismissRequest = { modelMenuExpanded = false },
                                placement = PopupAnchorPlacement.ABOVE,
                                minWidth = 240.dp,
                                maxWidth = 340.dp,
                                popupTestTag = "composer_model_popup"
                            ) {
                                installedModels.forEach { model ->
                                    val isCurrent = (modelState as? ModelState.Ready)?.filePath == model.path
                                    val roleBadge = resolvedBadges[model.path]
                                    StyledPopupMenuItem(
                                        selected = isCurrent,
                                        leadingIcon = {
                                            Icon(
                                                imageVector = if (isCurrent) Icons.Rounded.Check else Icons.Rounded.Memory,
                                                contentDescription = null,
                                                tint = if (isCurrent) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                                modifier = Modifier.size(18.dp)
                                            )
                                        },
                                        onClick = {
                                            modelMenuExpanded = false
                                            onSelectInstalledModel(model.path)
                                        },
                                        modifier = Modifier.testTag("composer_model_item_${model.fileName}")
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = model.fileName,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = if (isCurrent) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                },
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            if (roleBadge != null) {
                                                Surface(
                                                    color = if (roleBadge == ModelRoleBadge.FAST) {
                                                        MaterialTheme.colorScheme.secondaryContainer
                                                    } else {
                                                        MaterialTheme.colorScheme.primaryContainer
                                                    },
                                                    shape = RoundedCornerShape(6.dp)
                                                ) {
                                                    Text(
                                                        text = roleBadge.label,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = if (roleBadge == ModelRoleBadge.FAST) {
                                                            MaterialTheme.colorScheme.onSecondaryContainer
                                                        } else {
                                                            MaterialTheme.colorScheme.onPrimaryContainer
                                                        },
                                                        maxLines = 1,
                                                        softWrap = false,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = formatCompactModelSize(model.sizeBytes),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (isCurrent) {
                                                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        // Выпадающий список режима размышлений для всех поддерживающих его моделей
                        AnimatedVisibility(
                            visible = supportsThinking,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier.weight(1f, fill = false)
                        ) {
                            Box {
                                val modeLabel = if (thinkingEnabled) {
                                    stringResource(R.string.thinking_mode_label)
                                } else {
                                    stringResource(R.string.thinking_mode_simple_label)
                                }
                                Row(
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable(enabled = !isGenerating && !isModelLoading) {
                                            thinkingMenuExpanded = true
                                        }
                                        .padding(horizontal = 8.dp, vertical = 6.dp)
                                        .testTag("composer_thinking_dropdown"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Psychology,
                                        contentDescription = stringResource(R.string.cd_toggle_thinking),
                                        tint = if (thinkingEnabled) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = modeLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (thinkingEnabled) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Icon(
                                        imageVector = if (thinkingMenuExpanded) {
                                            Icons.Rounded.KeyboardArrowUp
                                        } else {
                                            Icons.Rounded.KeyboardArrowDown
                                        },
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }

                                StyledAnchoredPopup(
                                    expanded = thinkingMenuExpanded,
                                    onDismissRequest = { thinkingMenuExpanded = false },
                                    placement = PopupAnchorPlacement.ABOVE,
                                    minWidth = 216.dp,
                                    maxWidth = 280.dp,
                                    popupTestTag = "composer_thinking_popup"
                                ) {
                                    val modeOptions = listOf(
                                        Triple(
                                            false,
                                            stringResource(R.string.thinking_mode_simple_label),
                                            stringResource(R.string.thinking_mode_simple_desc)
                                        ) to "thinking_mode_simple",
                                        Triple(
                                            true,
                                            stringResource(R.string.thinking_mode_label),
                                            stringResource(R.string.thinking_mode_thinking_desc)
                                        ) to "thinking_mode_thinking"
                                    )
                                    modeOptions.forEach { (option, tag) ->
                                        val (optionThinking, title, desc) = option
                                        val isCurrent = thinkingEnabled == optionThinking
                                        StyledPopupMenuItem(
                                            selected = isCurrent,
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = if (isCurrent) Icons.Rounded.Check else Icons.Rounded.Psychology,
                                                    contentDescription = null,
                                                    tint = if (isCurrent) {
                                                        MaterialTheme.colorScheme.primary
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurfaceVariant
                                                    },
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            },
                                            onClick = {
                                                thinkingMenuExpanded = false
                                                if (thinkingEnabled != optionThinking) {
                                                    onToggleThinking(optionThinking)
                                                }
                                            },
                                            modifier = Modifier.testTag(tag)
                                        ) {
                                            Text(
                                                text = title,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = if (isCurrent) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                }
                                            )
                                            Text(
                                                text = desc,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (isCurrent) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

private fun formatCompactModelSize(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        String.format(Locale.US, "%.2f ГБ", mb / 1024.0)
    } else {
        String.format(Locale.US, "%.0f МБ", mb.coerceAtLeast(0.1))
    }
}

private fun formatAttachmentMetaLine(sizeBytes: Long, charCount: Int): String {
    val parts = mutableListOf<String>()
    if (sizeBytes > 0L) {
        val sizeStr = when {
            sizeBytes < 1024L -> "$sizeBytes Б"
            sizeBytes < 1024L * 1024L -> String.format(Locale.US, "%.1f КБ", sizeBytes / 1024.0)
            else -> String.format(Locale.US, "%.2f МБ", sizeBytes / (1024.0 * 1024.0))
        }
        parts.add(sizeStr)
    }
    if (charCount > 0) {
        val formattedChars = NumberFormat.getIntegerInstance(Locale.forLanguageTag("ru")).format(charCount)
        parts.add("$formattedChars симв.")
    }
    return parts.joinToString(" · ")
}

@Composable
private fun DiarySyncIcon(
    isUpdating: Boolean,
    reduceAnimations: Boolean,
    contentDescription: String,
    tint: androidx.compose.ui.graphics.Color
) {
    if (isUpdating && !reduceAnimations) {
        val spinTransition = rememberInfiniteTransition(label = "diary_sync_spin")
        val syncRotation by spinTransition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1000, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "sync_rotation"
        )
        Icon(
            imageVector = Icons.Rounded.Sync,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.rotate(syncRotation)
        )
    } else {
        Icon(
            imageVector = Icons.Rounded.Sync,
            contentDescription = contentDescription,
            tint = tint
        )
    }
}

